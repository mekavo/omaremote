package io.omaremote.android

import org.json.JSONObject
import kotlin.math.roundToInt

import android.app.Activity
import android.app.Instrumentation
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray

/** Emulator-only acceptance runner. No test endpoints or seed hooks ship in the app. */
class InputSmokeInstrumentation : Instrumentation() {
    @Volatile private var resumedActivity: Activity? = null
    override fun callActivityOnResume(activity: Activity) {
        super.callActivityOnResume(activity)
        if (activity is MainActivity) resumedActivity = activity
    }
    private lateinit var arguments: Bundle
    private lateinit var pin: String
    private val actionTrace=java.util.ArrayDeque<String>()
    private var phase = "initialization"
        set(value) {
            field = value
            sendStatus(0, Bundle().apply { putString("phase", value) })
        }
    override fun onCreate(arguments: Bundle?) {
        this.arguments = arguments ?: Bundle()
        start()
    }

    private fun checkStaleLibraryWrites() {
        val directory = java.io.File(targetContext.cacheDir, "library-test-${System.nanoTime()}")
        check(directory.mkdir())
        val fixture = object : android.content.ContextWrapper(targetContext) {
            override fun getFilesDir() = directory
            override fun getSharedPreferences(name: String, mode: Int) =
                targetContext.getSharedPreferences(directory.name, mode)
        }
        val preferences = fixture.getSharedPreferences("omaremote", 0)
        val model = Class.forName("io.omaremote.android.OmaremoteState")
        val constructor = model.getDeclaredConstructor().apply { isAccessible = true }
        val initialize = model.getDeclaredMethod("initialize", android.content.Context::class.java).apply { isAccessible = true }
        val refresh = model.getDeclaredMethod("refreshLibraryIfStale", android.content.Context::class.java,
            android.content.SharedPreferences::class.java).apply { isAccessible = true }
        val save = model.getDeclaredMethod("saveCurrentLibrary", android.content.Context::class.java,
            android.content.SharedPreferences::class.java, List::class.java, List::class.java,
            Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val servers = model.getDeclaredMethod("getServers").apply { isAccessible = true }
        val newerHost = ServerProfile("newer", "Newer host", "192.0.2.10", "")
        val staleHost = ServerProfile("stale", "Stale host", "192.0.2.11", "")
        try {
            HostTransport.configure(preferences)
            val first = constructor.newInstance()
            val second = constructor.newInstance()
            initialize.invoke(first, fixture)
            initialize.invoke(second, fixture)
            check(refresh.invoke(first, fixture, preferences) == true)
            check(save.invoke(second, fixture, preferences, listOf(newerHost), emptyList<CredentialProfile>(), false) == true)
            check(save.invoke(first, fixture, preferences, listOf(staleHost), emptyList<CredentialProfile>(), false) == false)
            check(refresh.invoke(first, fixture, preferences) == true)
            check(servers.invoke(first) == listOf(newerHost))
        } finally {
            HostTransport.configure(targetContext.getSharedPreferences("omaremote", 0))
            targetContext.deleteSharedPreferences(directory.name)
            directory.deleteRecursively()
        }
    }

    override fun onStart() {
        val result = Bundle()
        try {
            check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.PRODUCT.startsWith("sdk")) { "Emulator required" }
            check(arguments.getString("fixture") == "loopback") { "Explicit loopback fixture required" }
            if (arguments.getString("mode") == "backup-pipe") {
                val (reader, writer) = android.os.ParcelFileDescriptor.createPipe()
                writer.use {
                    val reading = java.util.concurrent.CountDownLatch(1)
                    val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
                    val restore = java.util.concurrent.FutureTask {
                        readBackupDescriptor(reader) {
                            reading.countDown()
                            if (cancelled.get()) throw java.util.concurrent.CancellationException()
                        }
                    }
                    Thread(restore, "backup-pipe-test").apply { isDaemon = true; start() }
                    check(reading.await(2, java.util.concurrent.TimeUnit.SECONDS))
                    Thread.sleep(200)
                    check(!restore.isDone) { "Open pipe returned before cancellation" }
                    cancelled.set(true)
                    val outcome = runCatching { restore.get(2, java.util.concurrent.TimeUnit.SECONDS) }
                    check(outcome.exceptionOrNull()?.cause is java.util.concurrent.CancellationException) {
                        "Restore did not cancel while the provider held the pipe open"
                    }
                }
                val payload = byteArrayOf(1, 2, 3)
                for (failed in listOf(false, true)) {
                    val (reliableReader, reliableWriter) = android.os.ParcelFileDescriptor.createReliablePipe()
                    reliableReader.use {
                        reliableWriter.use {
                            check(android.system.Os.write(reliableWriter.fileDescriptor, payload, 0, payload.size) == payload.size)
                            if (failed) reliableWriter.closeWithError("Test provider failure")
                        }
                        val restore = runCatching { readBackupDescriptor(reliableReader) {} }
                        if (failed) {
                            check(restore.exceptionOrNull() is java.io.IOException) {
                                "Backup read accepted data after a provider error"
                            }
                        } else {
                            check(restore.getOrThrow().contentEquals(payload))
                        }
                    }
                }
                val (blockedReader, blockedWriter) = android.os.ParcelFileDescriptor.createPipe()
                blockedReader.use {
                    val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
                    val export = java.util.concurrent.FutureTask {
                        writeBackupDescriptor(blockedWriter, ByteArray(MAX_BACKUP_BYTES)) {
                            if (cancelled.get()) throw java.util.concurrent.CancellationException()
                        }
                    }
                    Thread(export, "backup-export-pipe-test").apply { isDaemon = true; start() }
                    val poll = android.system.StructPollfd().apply {
                        fd = blockedReader.fileDescriptor
                        events = android.system.OsConstants.POLLIN.toShort()
                    }
                    check(android.system.Os.poll(arrayOf(poll), 2_000) == 1)
                    // Withhold reads after observing a partial write.
                    check(!export.isDone)
                    cancelled.set(true)
                    val outcome = runCatching { export.get(2, java.util.concurrent.TimeUnit.SECONDS) }
                    check(outcome.exceptionOrNull()?.cause is java.util.concurrent.CancellationException)
                }
                val (retryReader, retryWriter) = android.os.ParcelFileDescriptor.createPipe()
                retryReader.use {
                    writeBackupDescriptor(retryWriter, payload) {}
                    check(readBackupDescriptor(retryReader) {}.contentEquals(payload))
                }
                result.putString("stream", "Backup pipe read and write cancellation, terminal status, and retry passed")
                finish(Activity.RESULT_OK, result)
                return
            }
            if (arguments.getString("mode") == "stale-library") {
                checkStaleLibraryWrites()
                result.putString("library", "Stale library save was rejected and reload preserved the newer host")
                finish(Activity.RESULT_OK, result)
                return
            }
            if (arguments.getString("mode") == "malformed-library") {
                val preferences = targetContext.getSharedPreferences("omaremote", 0)
                val keys = listOf("credential_count", "credential_storage_version")
                val previous = preferences.all.filterKeys { it in keys }
                try {
                    check(preferences.edit().putInt(keys[0], 1).putString(keys[1], "invalid version").commit())
                    uiAutomation
                    val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    try {
                        waitUntil { findNode { it.text?.toString() == "Saved connections need attention" } != null }
                        check(preferences.getString(keys[1], null) == "invalid version")
                        check(preferences.getInt(keys[0], 0) == 1)
                    } finally {
                        runOnMainSync { activity.finish() }
                    }
                } finally {
                    val editor = preferences.edit()
                    for (key in keys) when (val value = previous[key]) {
                        is String -> editor.putString(key, value)
                        is Int -> editor.putInt(key, value)
                        null -> editor.remove(key)
                        else -> error("Unexpected fixture metadata type")
                    }
                    check(editor.commit())
                }
                result.putString("stream", "Malformed library recovery passed")
                finish(Activity.RESULT_OK, result)
                return
            }
            pin = normalizedFingerprint(arguments.getString("pin").orEmpty())
            check(pin.length == 64 && pin.all { it in '0'..'9' || it in 'a'..'f' }) { "Fixture pin required" }
            if (arguments.getString("mode") in setOf("webrtc", "webrtc-host")) {
                runRealtime(result)
                finish(Activity.RESULT_OK, result)
                return
            }
            // Attach before activity launch so API-28 receives its initial
            // window/focus events rather than caching a missing active window.
            val automation = uiAutomation
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
            val preferences = targetContext.getSharedPreferences("omaremote", 0)
            arguments.getString("archive_migration")?.let { stage ->
                verifyArchiveMigration(stage,result)
                finish(Activity.RESULT_OK,result)
                return
            }
            val upgradeProbe=arguments.getString("upgrade_probe")
            if(upgradeProbe!=null) {
                check(upgradeProbe in setOf("seed","verify"))
                val probe=targetContext.getSharedPreferences("omaremote-release-upgrade-probe",0)
                fun digestLibrary():String {
                    val text=preferences.all.toSortedMap().entries.joinToString("\n") {"${it.key}=${it.value}"}
                    return java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
                        .joinToString("") {"%02x".format(it.toInt() and 255)}
                }
                if(upgradeProbe=="seed") {
                    check(preferences.edit().clear().putInt("server_count",1).putInt("credential_count",1)
                        .putString("credential_0_id","upgrade-fixture")
                        .putString("credential_0_name","Upgrade fixture access")
                        .putString("credential_0_username","fixture")
                        .putString("credential_0_secret",SecureTokenStore.encrypt(targetContext,"synthetic upgrade password"))
                        .putString("server_0_id","upgrade-fixture").putString("server_0_name","Upgrade fixture desktop")
                        .putString("server_0_address","127.0.0.1:47991").putString("server_0_credential","upgrade-fixture")
                        .putString("server_0_fingerprint",pin).commit())
                    startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    awaitNode {it.text?.toString()=="Your desktops"}
                    waitUntil {preferences.getInt("credential_storage_version",0)==2}
                    check(savedCredential(0).secret=="synthetic upgrade password")
                    check(probe.edit().putString("library_sha256",digestLibrary())
                        .putString("ciphertext",SecureTokenStore.encrypt(targetContext,"synthetic retained keystore probe")).commit())
                    result.putString("upgrade_fixture_encrypted_state_seeded","PASS")
                } else {
                    check(digestLibrary()==probe.getString("library_sha256",null)) {"Library changed across package update"}
                    check(SecureTokenStore.decrypt(targetContext,checkNotNull(probe.getString("ciphertext",null)))=="synthetic retained keystore probe")
                    check(savedCredential(0).secret=="synthetic upgrade password")
                    startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    awaitNode {it.text?.toString()=="Your desktops"}
                    awaitNode {it.text?.toString()=="Upgrade fixture desktop"}
                    check(preferences.getString("server_0_credential",null)=="upgrade-fixture")
                    check(savedCredential(0).id=="upgrade-fixture" && savedCredential(0).username=="fixture" &&
                        savedCredential(0).secret=="synthetic upgrade password") {"Startup lost upgraded credentials"}
                    check(digestLibrary()==probe.getString("library_sha256",null)) {"Startup changed upgraded encrypted library"}
                    result.putString("same_signer_upgrade_encrypted_library_and_keystore","PASS")
                }
                finish(Activity.RESULT_OK,result)
                return
            }
            val restoreLibrary = arguments.getString("restore_library") == "true"
            if (!restoreLibrary) {
                check(preferences.edit().clear().putInt("server_count", 1)
                    .putBoolean("dark_theme", arguments.getString("dark_theme") == "true")
                    .putInt("credential_count",1)
                    .putString("credential_0_id","fixture-credential")
                    .putString("credential_0_name","Synthetic device access")
                    .putString("credential_0_secret",SecureTokenStore.encrypt(targetContext,"a".repeat(48)))
                    .putString("server_0_id", "input-smoke")
                    .putString("server_0_name", "Synthetic input test")
                    .putString("server_0_address", "127.0.0.1:47991")
                    .putString("server_0_credential", "fixture-credential")
                    .putString("server_0_fingerprint", pin).commit())
                if (arguments.getString("mode") == "credential-security") {
                    check(preferences.edit().putString("credential_0_name", "private credential label")
                        .putString("credential_0_username", "private_account_name")
                        .putString("credential_0_secret", SecureTokenStore.encrypt(targetContext, "private credential password")).commit())
                }
                if (arguments.getString("linux_fixture") == "true") {
                    check(preferences.edit()
                        .putString("credential_0_username", arguments.getString("login_username")!!)
                        .putString("credential_0_secret", SecureTokenStore.encrypt(targetContext, "synthetic fixture password"))
                        .putString("server_0_device_token", SecureTokenStore.encrypt(targetContext, "a".repeat(48))).commit())
                }
                if (arguments.getString("mode") == "groups") {
                    check(preferences.edit().putInt("server_count", 2)
                        .putString("credential_0_username", "fixture")
                        .putString("credential_0_secret", SecureTokenStore.encrypt(targetContext, "synthetic group password"))
                        .putString("server_0_device_token", SecureTokenStore.encrypt(targetContext, "b".repeat(48)))
                        .putString("server_1_id", "second-host").putString("server_1_name", "Second synthetic host")
                        .putString("server_1_address", "127.0.0.2:47991").putString("server_1_credential", "fixture-credential")
                        .putString("server_1_fingerprint", pin).putString("server_1_group", "Personal")
                        .putString("server_1_device_token", SecureTokenStore.encrypt(targetContext, "c".repeat(48))).commit())
                }
                if (arguments.getString("mode") == "onboarding") {
                    check(preferences.edit().clear().putInt("server_count", 0).putInt("credential_count", 0)
                        .putBoolean("dark_theme", arguments.getString("dark_theme") == "true").commit())
                }
                if(arguments.getString("release_assets")=="true") {
                    check(preferences.edit().clear().putInt("server_count",0).putInt("credential_count",0)
                        .putBoolean("dark_theme", arguments.getString("dark_theme")=="true").commit())
                }
            } else {
                check(preferences.getInt("server_count", 0) == 1 && preferences.getInt("credential_count", 0) == 1)
                check(preferences.getInt("credential_storage_version", 0) == 2)
                check(preferences.getString("server_0_fingerprint", null) == pin)
                check(savedCredential(0).username == arguments.getString("login_username"))
                check(savedCredential(0).secret == "synthetic fixture password")
                result.putString("retained_encrypted_library_after_process_death", "PASS")
            }
            if(arguments.getString("mode") in setOf("adaptive-layout","private-adaptive-layout"))
                check(preferences.edit().putBoolean("lock_on_exit",false).putBoolean("match_device_size",true).commit())
            if(arguments.getString("shared_zoom")=="true")
                check(preferences.edit().putBoolean("match_device_size",true).commit())
            var offset = events().length()
            var activity = startActivitySync(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            if(arguments.getString("release_assets")=="true") {
                createCaptureProfile()
                result.putString("release_profiles_created_via_app", "PASS")
            }
            if(arguments.getString("watermark_proof")=="true" || arguments.getString("release_assets")=="true") {
                phase="synthetic library watermark screens"
                awaitNode {it.text?.toString()=="Your desktops"}
                SystemClock.sleep(400)
                saveScreenshot("input-smoke-servers-watermark.png",activity)
                click(awaitNode {it.text?.toString()=="Credentials"})
                awaitNode {it.text?.toString()=="Saved credentials"}
                SystemClock.sleep(400)
                if(arguments.getString("release_assets")!="true") saveScreenshot("input-smoke-credentials-watermark.png",activity)
                else { awaitSecureWindow(true); result.putString("release_credentials_capture_protected", "PASS; omitted") }
                click(awaitNode {it.text?.toString()=="Back"})
                awaitNode {it.text?.toString()=="Your desktops"}
                result.putString("servers_credentials_watermarks","PASS; synthetic emulator-only data")
                if(arguments.getString("release_assets")!="true") {finish(Activity.RESULT_OK,result);return}
            }

            if(arguments.getString("mode") in setOf("adaptive-layout","private-adaptive-layout")) {
                verifyAdaptiveLayout(result)
                finish(Activity.RESULT_OK,result)
                return
            }
            if (arguments.getString("mode") != "onboarding") {
                awaitNode {it.text?.toString()=="Your desktops"}
                assertHomeAddressesHidden()
                result.putString("home_hides_saved_server_addresses","PASS")
            }
            if (arguments.getString("mode") == "onboarding") {
                verifyFirstConnection(result)
                finish(Activity.RESULT_OK, result)
                return
            }
            if(arguments.getString("mode")=="credential-security") {
                phase="encrypted credential migration, tamper detection, and cleartext policy"
                waitUntil { preferences.getInt("credential_storage_version", 0) == 2 }
                val credential=savedCredential(0)
                check(credential.name=="private credential label" && credential.username=="private_account_name" && credential.secret=="private credential password")
                check(listOf("name","username","secret").none { preferences.contains("credential_0_$it") })
                val disk=java.io.File(targetContext.applicationInfo.dataDir,"shared_prefs/omaremote.xml").readText()
                for(value in listOf(credential.name,credential.username,credential.secret)) {
                    check(!disk.contains(value) && !credential.toString().contains(value))
                }
                check(!android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted)
                check(targetContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP == 0)
                val store=java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                check(store.getKey("omaremote-host-token",null).encoded==null)
                val payload=preferences.getString("credential_0_payload",null)!!
                val parts=payload.split('.',limit=2)
                val ciphertext=android.util.Base64.decode(parts[1],android.util.Base64.NO_WRAP)
                ciphertext[ciphertext.size/2]=(ciphertext[ciphertext.size/2].toInt() xor 1).toByte()
                val altered=parts[0]+"."+android.util.Base64.encodeToString(ciphertext,android.util.Base64.NO_WRAP)
                check(SecureTokenStore.decryptBytes(altered)==null)
                val plaintext=checkNotNull(SecureTokenStore.decryptBytes(payload))
                try {
                    var rejected=false
                    try { CredentialRecordCodec.decode(plaintext,"another-credential") } catch(_:IllegalArgumentException){rejected=true}
                    check(rejected)
                } finally {plaintext.fill(0)}
                check(preferences.edit().putString("credential_0_payload",altered).commit())
                runOnMainSync { activity.finish() }
                activity=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                awaitNode { it.text?.toString()=="Saved connections need attention" }
                check(preferences.getInt("credential_count",0)==1 && preferences.getInt("server_count",0)==1)
                check(preferences.getString("credential_0_payload",null)==altered)
                check(preferences.edit().putString("credential_0_payload",payload).commit())
                result.putString("credential_migration_keystore_tamper_and_cleartext_policy","PASS")
                finish(Activity.RESULT_OK,result)
                return
            }
            if(arguments.getString("mode")=="legacy-rejections") {
                verifyNativeRejections(result)
                verifyLegacyRejections(result)
                finish(Activity.RESULT_OK,result)
                return
            }
            if(arguments.getString("mode")=="unlock") {
                phase="legacy access migration after locked-screen response"
                click(awaitScrollableNode { it.text?.toString()=="Connect" })
                awaitNode { it.text?.toString()=="Edit host" }
                awaitNode { it.text?.toString()?.contains("older device access")==true }
                for((tag,value) in listOf("login-username" to "fixture","login-password" to "synthetic fixture password")) {
                    val field=awaitScrollableNode { it.isEditable && it.viewIdResourceName?.endsWith(tag)==true }
                    check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value)}))
                    waitUntil {
                        val current=findNode { it.isEditable && it.viewIdResourceName?.endsWith(tag)==true }
                        val text=current?.text?.toString().orEmpty()
                        if(tag=="login-password")text.length>=value.length else text.contains(value)
                    }
                }
                click(awaitNode { it.text?.toString()=="Save & connect" && it.isEnabled })
                phase="automatic Linux reauthentication after late screen lock"
                awaitNode { it.contentDescription?.toString()=="Remote desktop session" }
                val reference=preferences.getString("server_0_credential",null)
                val index=(0 until preferences.getInt("credential_count",0)).first { preferences.getString("credential_${it}_id",null)==reference }
                check(savedCredential(index).username=="fixture")
                check(savedCredential(index).secret=="synthetic fixture password")
                val count=preferences.getInt("credential_count",0)
                repeat(3) {
                    phase="saved credential disconnect/reconnect ${it+1}"
                    openSessionControls()
                    click(awaitScrollableNode { it.text?.toString()=="Disconnect & lock" })
                    awaitNode { it.text?.toString()=="Your desktops" }
                    waitUntil {
                        val data=events()
                        (0 until data.length()).count { data.getJSONObject(it).optString("path")=="/session/close" }>=it+1
                    }
                    click(awaitScrollableNode { it.text?.toString()=="Connect" })
                    awaitNode { it.contentDescription?.toString()=="Remote desktop session" }
                    check(findNode { it.text?.toString()=="Edit host" }==null)
                }
                check(preferences.getInt("credential_count",0)==count)
                val data=events()
                check((0 until data.length()).count { data.getJSONObject(it).optString("path")=="/login" && data.getJSONObject(it).optBoolean("accepted") }==5)
                result.putString("legacy_upgrade_and_locked_reconnect","PASS")
                finish(Activity.RESULT_OK,result)
                return
            }
            if(arguments.getString("mode")=="connections") {
                phase="simple host editor"
                click(awaitScrollableNode { it.contentDescription?.toString()=="Options for Synthetic input test" })
                click(awaitNode { it.text?.toString()=="Edit host" })
                awaitNode { it.text?.toString()=="Edit host" }
                awaitSecureWindow(true)
                check(awaitNode { it.text?.toString()=="Save" }.isVisibleToUser)
                click(awaitScrollableNode { it.text?.toString()=="Existing saved access" })
                click(awaitNode { it.text?.toString()=="New username and password" })
                fun edit(label:String,value:String) {
                    val tag=if(label=="Linux username")"login-username" else "login-password"
                    val field=awaitScrollableNode { it.isEditable && it.viewIdResourceName?.endsWith(tag)==true }
                    check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value)}))
                    waitUntil {
                        val current=findNode { it.isEditable && it.viewIdResourceName?.endsWith(tag)==true }
                        val text=current?.text?.toString().orEmpty()
                        if(label=="Linux password")text.length>=value.length else text.contains(value)
                    }
                }
                edit("Linux username","fixture");edit("Linux password","synthetic fixture password")
                click(awaitNode { it.text?.toString()=="Save" && it.isEnabled })
                awaitNode { it.text?.toString()=="Your desktops" }
                awaitSecureWindow(false)
                val reference=preferences.getString("server_0_credential",null)!!
                fun savedIndex():Int=(0 until preferences.getInt("credential_count",0)).first { preferences.getString("credential_${it}_id",null)==reference }
                var index=savedIndex()
                check(savedCredential(index).username=="fixture")
                check(savedCredential(index).secret=="synthetic fixture password")
                check(preferences.getString("server_0_device_token",null)==null)
                phase="one action login using saved Linux credentials"
                click(awaitScrollableNode { it.text?.toString()=="Connect" })
                waitUntil { preferences.getString("server_0_device_token",null)!=null }
                check(SecureTokenStore.decrypt(targetContext,preferences.getString("server_0_device_token",null)!!)=="c".repeat(48))
                check(savedCredential(index).secret=="synthetic fixture password")
                click(awaitNode { it.contentDescription?.toString()=="Return to connections" || it.text?.toString()=="Return to connections" })
                awaitNode { it.text?.toString()=="Your desktops" }
                click(awaitNode { it.text?.toString()=="Credentials" })
                fun actionForProfile(label:String,action:String) {
                    fun descendant(node:AccessibilityNodeInfo):AccessibilityNodeInfo? {
                        if(node.contentDescription?.toString()=="$action $label" || node.text?.toString()==action)return node
                        for(i in 0 until node.childCount)node.getChild(i)?.let { child -> descendant(child)?.let {return it} }
                        return null
                    }
                    awaitScrollableNode { it.text?.toString()==label }
                    waitUntil {
                        var parent=findNode { it.text?.toString()==label }?.parent
                        var clicked=false
                        while(parent!=null && !clicked) {
                            var button=descendant(parent)
                            if(button!=null) {
                                // Repeated Edit/Delete labels belong to their
                                // own profile card, not the first global match.
                                while(button!=null && !clicked) {
                                    if(button.isVisibleToUser && button.isEnabled && button.actionList.any {it.id==AccessibilityNodeInfo.ACTION_CLICK})
                                        clicked=button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                    button=button.parent
                                }
                                break
                            }
                            parent=parent.parent
                        }
                        clicked
                    }
                }
                phase="edit reusable credentials"
                actionForProfile("fixture","Edit")
                awaitNode { it.text?.toString()=="Edit credentials" }
                edit("Linux password","replacement synthetic password")
                click(awaitNode { it.text?.toString()=="Save" && it.isEnabled })
                awaitNode { it.text?.toString()=="Saved credentials" }
                index=savedIndex()
                check(savedCredential(index).secret=="replacement synthetic password")
                check(preferences.getString("server_0_device_token",null)==null)
                phase="remove credentials while retaining host"
                actionForProfile("fixture","Delete")
                click(awaitNode { it.text?.toString()=="Remove credentials" })
                waitUntil { preferences.getString("server_0_credential",null)=="" }
                check(preferences.getInt("server_count",0)==1)
                click(awaitNode { it.text?.toString()=="Back" })
                click(awaitScrollableNode { it.text?.toString()=="Connect" })
                awaitNode { it.text?.toString()=="Edit host" }
                awaitNode { it.isEditable && it.viewIdResourceName?.endsWith("login-username")==true }
                var saveButton: AccessibilityNodeInfo? = awaitNode { it.text?.toString()=="Save" }
                while(saveButton != null && !saveButton.isClickable && saveButton.className?.toString() != "android.widget.Button")
                    saveButton = saveButton.parent
                check(saveButton != null && !saveButton.isEnabled) { "Missing credentials allowed the host to be saved" }
                result.putString("host_and_credential_crud","PASS")
                verifyBackupStorage(result)
                finish(Activity.RESULT_OK,result)
                return
            }
            if (arguments.getString("mode") == "groups") {
                verifyHostGroups(result, activity)
                finish(Activity.RESULT_OK, result)
                return
            }
            if (arguments.getString("mode") == "backup-ui") {
                verifyBackupPicker(result)
                finish(Activity.RESULT_OK, result)
                return
            }
            val leaveUnlocked = arguments.getString("leave_unlocked") == "true"
            val pointerOptions = arguments.getString("pointer_options") == "true"
            if (pointerOptions) {
                phase = "saving trackpad preferences"
                click(awaitNode { it.text?.toString() == "Settings" })
                val speedSlider=awaitScrollableNode { it.contentDescription?.toString()=="Mouse speed" && it.rangeInfo!=null }
                val speedArguments=Bundle().apply {
                    putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,1.5f)
                }
                check(speedSlider.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,speedArguments))
                waitUntil { preferences.getFloat("trackpad_sensitivity",0f)==1.5f }
                click(awaitNode {it.text?.toString()=="Back"})
                click(awaitNode {it.text?.toString()=="Settings"})
                awaitScrollableNode {it.contentDescription?.toString()=="Mouse speed" && it.rangeInfo?.current==1.5f}
                click(awaitScrollableNode { it.text?.toString() == "Slow" })
                click(awaitScrollableNode { it.contentDescription?.toString() == "Pointer momentum" && it.isCheckable })
                waitUntil {
                    preferences.getString("trackpad_speed", null) == "Slow" &&
                        preferences.getFloat("trackpad_sensitivity", 0f) == .75f &&
                        preferences.getBoolean("trackpad_momentum", false)
                }
                click(awaitNode { it.text?.toString() == "Back" })
            }
            if (leaveUnlocked) {
                phase = "turning off Lock on exit"
                click(awaitNode { it.text?.toString() == "Settings" })
                val exitSwitch = awaitScrollableNode { it.contentDescription?.toString() == "Lock on exit" && it.isCheckable }
                if (restoreLibrary) {
                    check(!exitSwitch.isChecked && !preferences.getBoolean("lock_on_exit", true)) {
                        "Restored Lock on exit UI and saved policy must both remain disabled"
                    }
                } else if (exitSwitch.isChecked) click(exitSwitch)
                waitUntil {
                    !preferences.getBoolean("lock_on_exit", true) &&
                        findNode { it.contentDescription?.toString() == "Lock on exit" && it.isCheckable && !it.isChecked } != null
                }
                click(awaitNode { it.text?.toString() == "Back" })
                if (restoreLibrary) result.putString("retained_exit_policy_after_process_death", "PASS")
            }
            if(arguments.getString("session_tools")=="true") {
                phase="automatic quality selection and persistence"
                click(awaitNode {it.text?.toString()=="Settings"})
                // Start from a different manual choice so the test exercises a
                // real selection change, including API28's split label nodes.
                click(awaitScrollableNode {it.contentDescription?.toString()=="Save data video quality"})
                waitUntil {preferences.getString("video_quality",null)=="save_data"}
                click(awaitScrollableNode {it.contentDescription?.toString()=="Automatic video quality"})
                waitUntil {preferences.getString("video_quality",null)=="automatic"}
                val beforeAutomaticRecreate=activity
                runOnMainSync {beforeAutomaticRecreate.recreate()}
                waitUntil {resumedActivity!==beforeAutomaticRecreate && resumedActivity?.hasWindowFocus()==true}
                activity=checkNotNull(resumedActivity)
                awaitNode {it.text?.toString()=="Settings"}
                awaitScrollableNode {it.contentDescription?.toString()=="Automatic video quality"}
                check(preferences.getString("video_quality",null)=="automatic")
                saveScreenshot("input-smoke-automatic-quality.png",activity)
                result.putString("automatic_quality_persistence","PASS")
                phase="saving next-connection manual quality preset"
                click(awaitScrollableNode {it.contentDescription?.toString()=="Save data video quality"})
                waitUntil {preferences.getString("video_quality",null)=="save_data"}
                val previous=activity
                runOnMainSync {previous.recreate()}
                waitUntil {resumedActivity!==previous && resumedActivity?.hasWindowFocus()==true}
                activity=checkNotNull(resumedActivity)
                awaitNode {it.text?.toString()=="Settings"}
                awaitScrollableNode {it.contentDescription?.toString()=="Save data video quality"}
                // API28 includes unmerged label nodes without selected flags.
                // The live host-confirmed profile below is the behavioral proof
                // that the saved choice survives recreation and is actually used.
                SystemClock.sleep(200)
                saveScreenshot("input-smoke-quality-settings.png",activity)
                click(awaitNode {it.text?.toString()=="Back"})
                result.putString("quality_preference_recreation","PASS")
            }
            phase = "opening saved connection"
            // Landscape and large text can put the card action below the fold.
            val connect = awaitScrollableNode { it.text?.toString() == "Connect" }
            check(connect.isVisibleToUser) { "Saved desktop must be connectable" }
            if(arguments.getString("release_assets")=="true") {
                captureClick(connect)
                awaitNode {it.text?.toString()=="Trust this computer?"}
                captureClick(awaitNode {it.text?.toString()=="Trust & connect"})
            } else click(connect)
            phase = "waiting for desktop"
            val desktop = awaitNode { it.contentDescription?.toString() == "Remote desktop session" }
            if ((arguments.getString("startup_stall_ms")?.toLongOrNull() ?: 0) > 0) {
                phase="one truthful waiting banner before the first frame"
                awaitNode {it.text?.toString()?.contains("Controls paused")==true}
                check(findNode {it.text?.toString()=="Connecting…"}==null) {
                    "Legacy Connecting status chip overlaps the connection banner"
                }
                saveScreenshot("input-smoke-waiting-feedback.png",activity)
                result.putString("single_waiting_banner_no_legacy_status_overlap","PASS")
            }
            waitUntil {
                findNode { it.contentDescription?.toString()=="Remote desktop session" } != null &&
                    findNode { showsConnectionStatus(it,"Connecting…","Reconnecting…") } == null
            }
            val bounds = desktopViewportBounds()
            check(bounds.width() > 0 && bounds.height() > 0)
            result.putString("desktop_bounds", bounds.toShortString())
            if(arguments.getString("video_stall")=="true") {
                phase = "pause encoded source with host transport still healthy"
                fun starts(): Int {
                    val log=events()
                    return (0 until log.length()).count {log.getJSONObject(it).optString("path")=="/media/start"}
                }
                val before=starts()
                val credential=savedCredential(0)
                val pause=openObserver("/test/video-pause").apply {
                    requestMethod="POST";doOutput=true;connectTimeout=2000;readTimeout=2000
                }
                try {
                    pause.outputStream.use {it.write("{\"recorder\":true,\"pause_ms\":4500}".toByteArray())}
                    check(pause.responseCode==204)
                } finally {pause.disconnect()}
                val health=HostTransport.open("127.0.0.1:47991","/health",pin).apply {connectTimeout=2000;readTimeout=2000}
                try {check(health.responseCode==200)} finally {health.disconnect()}
                result.putString("host_reachable_during_video_pause","PASS")
                awaitNode {showsConnectionStatus(it,"Reconnecting…")}
                phase = "automatic recovery after controlled foreground video stall"
                waitUntil {starts()>before}
                openSessionControls()
                awaitNode {it.text?.toString()=="Live desktop"}
                check(savedCredential(0)==credential)
                closeSessionPanel()
                saveScreenshot("input-smoke-video-stall-recovered.png")
                openSessionControls()
                click(awaitNode {it.text?.toString()==if(leaveUnlocked)"Disconnect" else "Disconnect & lock"})
                awaitNode {it.text?.toString()=="Disconnected"}
                result.putString("controlled_video_pause_watchdog_and_recovery","PASS")
                finish(Activity.RESULT_OK,result)
                return
            }
            if(arguments.getString("background_disconnect")=="true") {
                phase = "confirm live desktop before backgrounding"
                openSessionControls()
                awaitNode { it.text?.toString() == "Live desktop" }
                closeSessionPanel()
                phase = "short app switch retains the established session"
                fun count(path: String): Int {
                    val log = events()
                    return (0 until log.length()).count {log.getJSONObject(it).optString("path")==path}
                }
                val starts=count("/media/start")
                val logins=count("/login")
                val credential=savedCredential(0)
                uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                waitUntil { (activity as androidx.lifecycle.LifecycleOwner).lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED }
                runOnMainSync {
                    targetContext.startActivity(Intent(targetContext,MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    })
                }
                awaitNode {it.contentDescription?.toString()=="Remote desktop session"}
                openSessionControls()
                awaitNode {it.text?.toString()=="Live desktop"}
                closeSessionPanel()
                check(count("/media/start")==starts && count("/login")==logins) {"Short app switch restarted the session"}
                result.putString("short_background_return_retains_session","PASS")
                phase = "15-second background deadline closes normally"
                val closeRequests = closeRequestCount()
                uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                waitUntil { (activity as androidx.lifecycle.LifecycleOwner).lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED }
                val backgroundAt = SystemClock.elapsedRealtime()
                SystemClock.sleep(5_000)
                check(count("/media/start")==starts && count("/login")==logins) {"Background session restarted"}
                SystemClock.sleep((backgroundAt + 12_000 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                check(closeRequestCount() == closeRequests) {"Background close started before the grace deadline"}
                waitUntil(
                    timeoutMs = (backgroundAt + 22_000 - SystemClock.elapsedRealtime()).coerceAtLeast(0),
                    failureMessage = "Background close request did not arrive within the 15-second deadline tolerance",
                ) { closeRequestCount() > closeRequests }
                runOnMainSync {
                    targetContext.startActivity(Intent(targetContext,MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    })
                }
                awaitNode {it.text?.toString()=="Your desktops"}
                awaitNode {it.text?.toString()=="Disconnected in background"}
                check(awaitScrollableNode {it.text?.toString()=="Connect"}.isEnabled)
                SystemClock.sleep(1500)
                check(count("/media/start")==starts && count("/login")==logins) {"Background exit automatically reconnected"}
                check(savedCredential(0)==credential)
                saveScreenshot("input-smoke-background-return.png")
                phase = "manual connection after background exit"
                click(awaitScrollableNode {it.text?.toString()=="Connect"})
                awaitNode {it.contentDescription?.toString()=="Remote desktop session"}
                openSessionControls()
                awaitNode {it.text?.toString()=="Live desktop"}
                check(count("/login")==logins+1)
                closeSessionPanel()
                phase = "genuine active-session failure remains visible to diagnostics"
                val beforeFailure=count("/media/start")
                android.util.Log.i("OmaremoteSession","event=test_active_failure_requested")
                val crash=openObserver("/test/media-crash").apply {
                    requestMethod="POST";doOutput=true;connectTimeout=2000;readTimeout=2000
                }
                try {
                    crash.outputStream.use {it.write("{\"worker\":true}".toByteArray())}
                    check(crash.responseCode==204)
                } finally {crash.disconnect()}
                // Lock-off recovery can resume the accepted lease without a new
                // Linux login. Verify fresh media, not unnecessary authentication.
                waitUntil {count("/media/start")>beforeFailure}
                openSessionControls()
                awaitNode {it.text?.toString()=="Live desktop"}
                click(awaitNode {it.text?.toString()==if(leaveUnlocked)"Disconnect" else "Disconnect & lock"})
                awaitNode {it.text?.toString()=="Disconnected"}
                result.putString("background_exit_normal_no_autoreconnect_manual_reconnect","PASS")
                result.putString("active_failure_still_recovers","PASS")
                finish(Activity.RESULT_OK,result)
                return
            }
            if(arguments.getString("move_window")=="true") {
                verifyMoveWindow(result)
                openSessionControls()
                click(awaitNode {it.text?.toString()==if(leaveUnlocked)"Disconnect" else "Disconnect & lock"})
                awaitNode {it.text?.toString()=="Disconnected"}
                finish(Activity.RESULT_OK,result)
                return
            }
            if(arguments.getString("session_tools")=="true") {
                phase="confirmed quality and live connection statistics"
                openSessionControls()
                click(awaitScrollableNode {it.text?.toString()=="Connection details"})
                awaitScrollableNode {it.text?.toString()==if(arguments.getString("expected_quality")=="host_default") "Host default" else "Save data"}
                awaitScrollableNode {it.text?.toString()=="Decoded frames"}
                waitUntil {findNode {it.text?.toString()?.matches(Regex("[0-9]+ fps"))==true}!=null}
                saveScreenshot("input-smoke-connection-details.png",activity)
                click(awaitScrollableNode {it.text?.toString()=="Hide connection details"})
                check(findNode {it.text?.toString()=="Network RTT"}==null)
                click(awaitNode {it.contentDescription?.toString()=="Close session controls"})
                result.putString("confirmed_quality_and_visible_statistics","PASS")
            }
            if (arguments.getString("menu_scroll") == "true") {
                phase = "session preferences persist without restarting media"
                openSessionControls()
                val sessionPrefs = targetContext.getSharedPreferences("omaremote", 0)
                val preferencesOffset = events().length()
                val originalMomentum = sessionPrefs.getBoolean("trackpad_momentum", false)
                click(awaitScrollableNode {it.contentDescription?.toString()=="Pointer momentum" && it.isCheckable})
                waitUntil {sessionPrefs.getBoolean("trackpad_momentum", false) != originalMomentum}
                awaitScrollableNode {it.text?.toString()=="Mouse speed · 100%"}
                saveScreenshot("input-smoke-session-preferences.png",activity)
                // Exercise real preference changes, not an API28 action on the
                // already-selected radio. Neither change may restart media.
                click(awaitScrollableNode {it.contentDescription?.toString()=="Balanced video quality"})
                waitUntil {sessionPrefs.getString("video_quality",null)=="balanced"}
                click(awaitScrollableNode {it.contentDescription?.toString()=="Save data video quality"})
                waitUntil {sessionPrefs.getString("video_quality",null)=="save_data"}
                awaitScrollableNode {it.text?.toString()=="Applies next connection on compatible hosts. Older hosts keep their default quality."}
                saveScreenshot("input-smoke-quality-settings.png",activity)
                closeSessionPanel()
                openSessionControls()
                check(sessionPrefs.getBoolean("trackpad_momentum",false) != originalMomentum)
                val qualityChoice = awaitScrollableNode {it.contentDescription?.toString()=="Save data video quality"}
                check(sessionPrefs.getString("video_quality",null)=="save_data")
                // API28 exposes the merged label separately from Material's radio state.
                // Persisted state is asserted here; selection is reviewed in rendered evidence.
                result.putString("quality_label_accessibility", "selected=${qualityChoice.isSelected}; checked=${qualityChoice.isChecked}; extras=${qualityChoice.extras}")
                SystemClock.sleep(500)
                saveScreenshot("input-smoke-quality-settings.png")
                check(inputBodies(preferencesOffset).isEmpty()) {"Session preferences sent remote input"}
                val changes = events()
                check((preferencesOffset until changes.length()).none {changes.getJSONObject(it).optString("path")=="/media/start"}) {
                    "Quality preference restarted active media"
                }
                result.putString("session_momentum_quality_persistence_no_restart","PASS")
                phase = "settled session menu touch scrolling"
                var previous = Rect()
                var stableSince = SystemClock.uptimeMillis()
                waitUntil(8000) {
                    val panel = findNode { it.viewIdResourceName == "session-controls-scroll" }
                    val current = Rect().also { panel?.getBoundsInScreen(it) }
                    if (current != previous || current.isEmpty) {
                        stableSince = SystemClock.uptimeMillis()
                        previous = current
                    }
                    !current.isEmpty && SystemClock.uptimeMillis()-stableSince >= 500
                }
                result.putString("settled_panel_bounds",previous.toShortString())
                saveScreenshot("input-smoke-shortcuts.png",activity)
                val inputOffset = events().length()
                var swipes = 0
                val maxSwipes = if (arguments.getString("form_factor") == "landscape") 12 else 4
                while(findNode { it.text?.toString()=="Connection details" && it.isVisibleToUser }==null && swipes<maxSwipes) {
                    touchDrag(previous.exactCenterX(),previous.top+previous.height()*.8f,
                        previous.exactCenterX(),previous.top+previous.height()*.2f)
                    SystemClock.sleep(400)
                    swipes++
                }
                result.putString("menu_scroll_swipes",swipes.toString())
                saveScreenshot("input-smoke-menu.png",activity)
                check(findNode { it.text?.toString()=="Connection details" && it.isVisibleToUser }!=null) {
                    "Settled menu did not reveal connection details after finger swipes"
                }
                check(inputBodies(inputOffset).isEmpty()) { "Menu scrolling sent remote desktop input" }
                check(findNode { it.text?.toString()=="Touch gestures" }==null) { "Gesture help remains in settings controls" }
                check(findNode {it.text?.toString() in setOf("Editing","More shortcuts","Custom shortcuts","Text to send")}==null) {"Session actions remain in settings"}
                click(awaitNode { it.contentDescription?.toString()=="Help & gestures" })
                awaitNode { it.text?.toString()=="Help & gestures" }
                awaitNode { it.text?.toString()=="Three-finger tap · Toggle the keyboard" }
                saveScreenshot("input-smoke-settings.png")
                click(awaitNode { it.text?.toString()=="Done" })
                openTextTools()
                SystemClock.sleep(500) // Let the local panel fade settle before visual evidence.
                saveScreenshot("input-smoke-clipboard-tools.png")
                awaitScrollableNode {it.text?.toString()=="Editing"}
                check(findNode {it.text?.toString()=="Mouse"}==null)
                saveScreenshot("input-smoke-menu.png",activity)
                click(awaitNode { it.contentDescription?.toString()=="Help & gestures" })
                awaitNode { it.text?.toString()=="Help & gestures" }
                uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                awaitScrollableNode { it.text?.toString()=="Text to send" }
                check(inputBodies(inputOffset).isEmpty()) { "Help navigation sent remote input" }
                closeSessionPanel()
                openCustomShortcuts()
                awaitScrollableNode {it.contentDescription?.toString()=="Send custom shortcut Keybindings"}
                saveScreenshot("input-smoke-shortcuts-default.png")
                closeCustomShortcuts()
                openSessionControls()
                click(awaitNode { it.text?.toString()==if(leaveUnlocked)"Disconnect" else "Disconnect & lock" })
                awaitNode { it.text?.toString()=="Disconnected" }
                result.putString("menu_touch_scroll_and_guide","PASS")
                finish(Activity.RESULT_OK,result)
                return
            }
            if (arguments.getString("kill_client") == "true") {
                phase = "abrupt Android process death after live desktop"
                val marker = java.io.File(targetContext.cacheDir, "input-smoke-process-death.json")
                marker.writeText(JSONObject().put("pid", android.os.Process.myPid()).put("live", true).toString())
                // No Activity teardown, disconnect or finally handler: this is
                // the real application's OS process, on the guarded AVD only.
                android.os.Process.killProcess(android.os.Process.myPid())
                throw IllegalStateException("Process kill unexpectedly returned")
            }
            if (arguments.getString("measure_latency") == "true") {
                phase = "measuring synthetic touch-to-visible latency"
                fun bright(): Boolean? {
                    val image = captureWindow(activity) ?: return null
                    return try {
                        val value = android.graphics.Color.red(image.getPixel(bounds.centerX(), bounds.centerY()))
                        when { value > 150 -> true; value < 90 -> false; else -> null }
                    } finally { image.recycle() }
                }
                waitUntil { bright() == false }
                // Report startup separately from steady-state interaction.
                val measurements = (0 until 14).map { trial ->
                    val expected = trial % 2 == 0
                    val x = bounds.left + bounds.width() * .4f
                    val y = bounds.exactCenterY()
                    val down = SystemClock.uptimeMillis()
                    fun inject(action: Int, position: Float) {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, position, y, 0)
                            .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                        try { check(uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
                    }
                    inject(MotionEvent.ACTION_DOWN, x)
                    val end = x + if (expected) 64f else -64f
                    val started = SystemClock.elapsedRealtimeNanos()
                    try {
                        inject(MotionEvent.ACTION_MOVE, end)
                        val budgetMs = if (trial < 2) 8000L else
                            arguments.getString("latency_deadline_ms")?.toLongOrNull()?.coerceIn(500, 8000) ?: 2000L
                        val deadline = started + budgetMs * 1_000_000L
                        while (bright() != expected) {
                            check(SystemClock.elapsedRealtimeNanos() < deadline) { "No input-reactive frame on trial $trial" }
                            SystemClock.sleep(5)
                        }
                        (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
                    } finally { inject(MotionEvent.ACTION_UP, end) }
                }
                val samples = measurements.drop(2)
                val ordered = samples.sorted()
                result.putString("startup_touch_to_visible_ms", measurements.take(2).joinToString())
                result.putString("touch_to_visible_ms", samples.joinToString { "%.1f".format(java.util.Locale.US, it) })
                result.putString("touch_to_visible_median_ms", ((ordered[(ordered.size - 1) / 2] + ordered[ordered.size / 2]) / 2).toString())
                result.putString("touch_to_visible_max_ms", ordered.last().toString())
                openSessionControls()
                click(awaitScrollableNode { it.text?.toString() == if (leaveUnlocked) "Disconnect" else "Disconnect & lock" })
                awaitNode { it.text?.toString() == "Disconnected" }
                finish(Activity.RESULT_OK, result)
                return
            }
            val metrics = targetContext.resources.displayMetrics
            val viewportWidthDp = bounds.width() / metrics.density
            when (arguments.getString("form_factor")) {
                "expanded" -> check(viewportWidthDp >= 840) { "Expanded viewport measured ${viewportWidthDp}dp" }
                "landscape" -> check(bounds.width() > bounds.height()) { "Landscape viewport measured ${bounds.toShortString()}" }
            }
            if(arguments.getString("mode")=="session-media" && arguments.getString("release_assets")!="true") {
                // Capture the app surface before the emulator projects it onto
                // the physical display. API 28 screenshots after wm size can
                // otherwise include projected pixels and blank padding.
                val fit = minOf(bounds.width() / 960f, bounds.height() / 540f)
                val width = 960 * fit
                val height = 540 * fit
                val left = (bounds.width() - width) / 2
                val top = (bounds.height() - height) / 2
                waitUntil {
                    val screenshot = captureWindow(activity) ?: return@waitUntil false
                    try {
                        val row = (top + height / 4).toInt()
                        val colors = (1..15).map { step ->
                            val pixel = screenshot.getPixel((left + width * step / 16).toInt(), row)
                            (if(android.graphics.Color.red(pixel)>100)4 else 0) or
                                (if(android.graphics.Color.green(pixel)>100)2 else 0) or (if(android.graphics.Color.blue(pixel)>100)1 else 0)
                        }.toSet()
                        colors.size>=4
                    } finally {screenshot.recycle()}
                }
                result.putString("visible_fitted_native_video","PASS")
                fun videoSignature():Long {
                    val bitmap = checkNotNull(captureWindow(activity))
                    try {
                        val crc=java.util.zip.CRC32()
                        for(row in top.toInt() until (top + height).toInt() step 8)
                            for(column in left.toInt() until (left + width).toInt() step 8) {
                                val pixel=bitmap.getPixel(column,row)
                                crc.update(pixel and 255);crc.update((pixel shr 8) and 255);crc.update((pixel shr 16) and 255)
                            }
                        return crc.value
                    } finally {bitmap.recycle()}
                }
                val first=videoSignature()
                val motionStarted=SystemClock.uptimeMillis()
                // Observe frame progress without repeatedly copying the GPU
                // window. Keep two real pixel samples: render counters alone
                // cannot prove that the visible desktop is changing.
                fun renderedFrames():Long {
                    var frames=-1L
                    runOnMainSync {
                        fun renderer(view:View):NativeDesktopView? {
                            if(view is NativeDesktopView)return view
                            if(view is ViewGroup)for(index in 0 until view.childCount)
                                renderer(view.getChildAt(index))?.let {return it}
                            return null
                        }
                        frames=renderer(activity.window.decorView)?.renderSnapshot()?.renderedFrames ?: -1L
                    }
                    return frames
                }
                val initialFrames=renderedFrames()
                check(initialFrames>=0) {"Video view disappeared before motion observation"}
                waitUntil(3000) {renderedFrames()>=initialFrames+2 && videoSignature()?.let {it!=first}==true}
                result.putLong("motion_rendered_frames",renderedFrames()-initialFrames)
                result.putLong("first_motion_observation_ms",SystemClock.uptimeMillis()-motionStarted)
                result.putString("changing_native_video_pixels","PASS")
            }
            if(arguments.getString("review_lifecycle")=="true") {
                verifyBackgroundFailure(result,activity)
                verifyUnknownStartupFence(result)
                finish(Activity.RESULT_OK,result);return
            }
            if(arguments.getString("join_disconnect")=="true") {
                verifyJoiningDisconnect(result,activity)
                finish(Activity.RESULT_OK,result)
                return
            }
            if(arguments.getString("terminal_cleanup_failure")=="true") {
                verifyTerminalCleanupFailure(result,activity)
                finish(Activity.RESULT_OK,result)
                return
            }
            if(arguments.getString("release_assets")=="true") {
                phase="release screenshots with normal demo profile and real fixture connection"
                val admitted=events()
                check((0 until admitted.length()).any {admitted.getJSONObject(it).optString("path")=="/login" && admitted.getJSONObject(it).optBoolean("accepted")})
                result.putString("release_authenticated_connection", "PASS")
                SystemClock.sleep(4000) // Let the brief mode reminder finish before capture.
                findNode {it.contentDescription?.toString()=="Show shortcut dock"}?.let {captureClick(it)}
                awaitNode {it.contentDescription?.toString()=="Omarchy shortcut dock"}
                SystemClock.sleep(500)
                saveScreenshot("input-smoke-release-session.png",activity)
                openSessionControls()
                awaitNode {it.text?.toString()=="Mouse"}
                saveScreenshot("input-smoke-release-settings.png",activity)
                closeSessionPanel()
                openCustomShortcuts()
                // AlertDialog owns a separate window; Activity PixelCopy omits it.
                awaitNode {it.text?.toString()=="Add custom shortcut"}
                SystemClock.sleep(300)
                saveScreenshot("input-smoke-release-shortcuts.png")
                uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                openSessionControls()
                captureClick(awaitNode {it.text?.toString()==if(leaveUnlocked)"Disconnect" else "Disconnect & lock"})
                awaitNode {it.text?.toString()=="Disconnected"}
                result.putString("release_screenshots_synthetic_data","PASS")
                finish(Activity.RESULT_OK,result)
                return
            }
            val keyboardCycles=arguments.getString("keyboard_cycles")?.toIntOrNull()?:0
            if(keyboardCycles>0) {
                repeat(keyboardCycles) {cycle ->
                    phase="controls to visible IME and dismiss ${cycle+1}/$keyboardCycles"
                    openSessionControls()
                    click(awaitNode {it.contentDescription?.toString()=="Show keyboard"})
                    waitUntil {
                        uiAutomation.windows.any {window ->
                            val area=Rect().also {window.getBoundsInScreen(it)}
                            window.type==AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                                area.height()>=100 && (window.root?.childCount?:0)>0
                        }
                    }
                    uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                    waitUntil {!keyboardShowing() && findNode {it.contentDescription?.toString()=="Hide keyboard"}==null}
                }
                result.putString("controls_visible_ime_dismiss_cycles","$keyboardCycles PASS")
                openSessionControls()
                click(awaitNode {it.text?.toString()==if(leaveUnlocked)"Disconnect" else "Disconnect & lock"})
                awaitNode {it.text?.toString()=="Disconnected"}
                finish(Activity.RESULT_OK,result)
                return
            }
            if(arguments.getString("direct_touch")=="true") {
                verifyMouseModeIndicator(result, activity)
                verifyDirectTouch(result)
                openSessionControls()
                click(awaitNode {it.text?.toString()==if(leaveUnlocked)"Disconnect" else "Disconnect & lock"})
                awaitNode {it.text?.toString()=="Disconnected"}
                finish(Activity.RESULT_OK,result)
                return
            }
            if(arguments.getString("shortcut_tray")=="true") {
                verifyCustomShortcuts(result)
                verifyShortcutTray(result)
                if(arguments.getString("arrow_keys_only")=="true") {
                    openSessionControls()
                    click(awaitNode {it.text?.toString()==if(leaveUnlocked)"Disconnect" else "Disconnect & lock"})
                    awaitNode {it.text?.toString()=="Disconnected"}
                    finish(Activity.RESULT_OK,result)
                    return
                }
            }
            if(arguments.getString("shared_zoom")=="true") {
                fun layoutEvents():List<JSONObject> {
                    val values=events()
                    return (0 until values.length()).map {values.getJSONObject(it)}.filter {it.optString("path")=="/test/layout"}
                }
                fun openZoomMenu() {
                    if(findNode {it.text?.toString()=="Mouse"}==null)
                        openSessionControls()
                }
                fun closeZoomMenu() {
                    val current=checkNotNull(resumedActivity)
                    val rect=Rect();runOnMainSync {current.window.decorView.getGlobalVisibleRect(rect)}
                    click(awaitNode { it.contentDescription?.toString() == "Close session controls" })
                    waitUntil {findNode {it.text?.toString()=="Mouse"}==null}
                }
                fun zoomBounds():Rect = desktopViewportBounds()
                val before=events()
                val starts=(0 until before.length()).count {before.getJSONObject(it).optString("path")=="/media/start"}
                verifyLocalZoom(result,::layoutEvents,::zoomBounds,::openZoomMenu,::closeZoomMenu)
                closeZoomMenu()
                activity=checkNotNull(resumedActivity)
                check(layoutEvents().isEmpty()) {"Retired saved resizing preference changed the desktop"}
                val after=events()
                check((0 until after.length()).count {after.getJSONObject(it).optString("path")=="/media/start"}==starts) {"Local zoom/recreation restarted media"}
                result.putString("native_desktop_ignores_retired_resize_preference","PASS")
            }
            if (arguments.getString("recover_media") == "true") {
                fun acceptedLogins(): Int {
                    val log = events()
                    return (0 until log.length()).count { log.getJSONObject(it).optString("path") == "/login" && log.getJSONObject(it).optBoolean("accepted") }
                }
                repeat(2) { index ->
                    phase = "automatic Linux reauthentication after media crash ${index + 1}"
                    val before = acceptedLogins()
                    val request = openObserver("/test/media-crash").apply {
                        requestMethod = "POST"; doOutput = true; connectTimeout = 2000; readTimeout = 2000
                    }
                    try {
                        request.outputStream.use { it.write("{\"worker\":true}".toByteArray()) }
                        check(request.responseCode == 204)
                    } finally { request.disconnect() }
                    waitUntil { acceptedLogins() > before }
                    openSessionControls()
                    awaitNode { it.text?.toString() == "Live desktop" }
                    click(awaitNode { it.contentDescription?.toString() == "Close session controls" })
                    waitUntil { findNode { it.text?.toString() == "Mouse" } == null }
                }
                check(savedCredential(0).secret == "synthetic fixture password")
                result.putString("saved_linux_recovery_after_two_media_crashes", "PASS")
            }
            if (arguments.getString("recreate_session") == "true") activity = verifySessionRecreation(result)
            if (arguments.getString("network_outage") == "true") verifyNetworkOutage(result, activity)
            val reconnectCycles = arguments.getString("reconnect_cycles")?.toIntOrNull() ?: 0
            if (reconnectCycles > 0) verifyImmediateReconnect(result, reconnectCycles)
            saveScreenshot("input-smoke-session.png", activity)
            val x = bounds.left + bounds.width() * .3f
            val y = bounds.top + bounds.height() * .5f
            val endX = bounds.left + bounds.width() * .4f
            val down = SystemClock.uptimeMillis()
            offset = events().length()
            phase = "mouse and hardware keyboard delivery"
            mouse(MotionEvent.ACTION_HOVER_MOVE, x, y, 0, down)
            mouse(MotionEvent.ACTION_DOWN, x, y, 1, down)
            mouse(MotionEvent.ACTION_MOVE, endX, y, 1, down)
            mouse(MotionEvent.ACTION_UP, endX, y, 0, down)
            mouse(MotionEvent.ACTION_SCROLL, endX, y, 0, down, wheel = 1f)
            phase = "hardware keyboard delivery"
            waitUntil { resumedActivity?.hasWindowFocus() == true }
            activity = resumedActivity ?: activity
            runOnMainSync {
                result.putString("hardware_focus", "destroyed=${activity.isDestroyed}; focus=${activity.window.decorView.findFocus()?.javaClass?.name}")
            }
            hardwareKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))
            hardwareKey(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A))
            hardwareKey(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON))
            hardwareKey(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON))
            waitUntil {
                val bodies = inputBodies(offset)
                bodies.any { it.optString("type") == "pointer" && it.optInt("buttons") == 1 } &&
                    bodies.any { it.optString("type") == "pointer" && it.optInt("buttons") == 0 } &&
                    bodies.any { it.optString("type") == "scroll" && it.optInt("amount") == 1 } &&
                    bodies.any { it.optString("type") == "text" && it.optString("text") == "a" } &&
                    bodies.any { it.optString("type") == "key" && it.optString("key") == "ctrl+c" }
            }
            val bodies = inputBodies(offset)
            check(bodies.none { it.optString("type") == "tap" || it.optString("type") == "button" }) { "Mouse generated duplicate touch clicks" }
            phase = "desktop shortcuts"
            listOf("Omarchy menu (Super + Space)" to "meta+space", "Terminal (Super + Enter)" to "meta+enter",
                "Apps (Super + Alt + Space)" to "meta+alt+space", "Close window (Super + W)" to "meta+w").forEachIndexed { index, (label, chord) ->
                val shortcutOffset = events().length()
                val shortcut = if (chord == "meta+alt+space") {
                    openCustomShortcuts()
                    val tools=awaitScrollableNode {it.contentDescription?.toString()=="Tools shortcuts"}
                    if(findNode {it.contentDescription?.toString()=="Send Apps (Super + Alt + Space)"}==null) click(tools)
                    awaitScrollableNode { it.contentDescription?.toString()=="Send $label" }
                } else {
                    findNode {it.contentDescription?.toString()=="Close session controls"}?.let {click(it)}
                    findNode {it.contentDescription?.toString()=="Show shortcut dock"}?.let {click(it)}
                    findNode {it.contentDescription?.toString()=="Hide keyboard"}?.let {click(it)}
                    val description = ShortcutCatalog.essentials.first { it.chord == chord }.description
                    awaitDockAction(description)
                }
                if(index==0) saveScreenshot("input-smoke-shortcuts.png",checkNotNull(resumedActivity))
                click(shortcut)
                waitUntil { inputBodies(shortcutOffset).any { it.optString("type")=="key" && it.optString("key")==chord } }
                check(inputBodies(shortcutOffset).count { it.optString("type")=="key" && it.optString("key")==chord }==1) { "Shortcut was sent more than once" }
                if(chord=="meta+space") {
                    waitUntil {keyboardShowing()}
                    uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                    waitUntil {!keyboardShowing()}
                    result.putString("omarchy_menu_automatic_keyboard","PASS")
                }
                waitUntil { findNode { it.text?.toString()=="Mouse" }==null }
            }
            result.putString("super_space_shortcut","PASS")
            result.putString("desktop_shortcut_set","PASS")
            val pointer = bodies.filter { it.optString("type") == "pointer" }
            val press = pointer.indexOfFirst { it.optInt("buttons") == 1 }
            val release = pointer.indexOfLast { it.optInt("buttons") == 0 }
            check(press >= 0 && release > press)
            check(pointer[release].getInt("x") > pointer[press].getInt("x")) { "Drag motion missing" }
            val handle: (AccessibilityNodeInfo) -> Boolean = { it.contentDescription?.toString()?.startsWith("Session controls") == true }
            if(arguments.getString("mode")=="session-media") {
                phase="native fitted desktop and direct-touch/trackpad modes"
                verifyDirectTouch(result)
                fun dismissPanel() = closeSessionPanel()
                openSessionControls();awaitNode {it.text?.toString()=="Mouse"}
                click(awaitScrollableNode {it.text?.toString()?.endsWith("Trackpad")==true})
                dismissPanel()
                phase="trackpad click and pointer movement"
                val nativeCursor=arguments.getString("native_cursor")=="true"
                val beforeTrackpad=events().length()
                touch(bounds.exactCenterX(),bounds.exactCenterY())
                touchDrag(x,y,endX,y)
                waitUntil {
                    val list=inputBodies(beforeTrackpad)
                    if(nativeCursor) {
                        val points=list.filter {it.optString("type")=="pointer"}
                        points.any {it.optInt("buttons")==1} && points.any {it.optInt("buttons")==0} &&
                            points.lastOrNull()?.let {end -> points.firstOrNull()?.let {start -> end.getInt("x")>start.getInt("x")} }==true
                    } else list.any {it.optString("type")=="button"} && list.any {it.optString("type")=="move" && it.optInt("dx")>0}
                }
                result.putString("fitted_desktop_and_touch_modes","PASS")
                if (nativeCursor) verifyTapDrag(result, bounds)

                phase = "small trackpad movement reaches the host before lift"
                SystemClock.sleep(220)
                val previousCursor=inputBodies(beforeTrackpad).lastOrNull {it.optString("type")=="pointer"}
                val onset = events().length()
                fingerGesture(listOf(x to y), dx = 6 * metrics.density, beforeRelease = {
                    waitUntil { inputBodies(onset).any {
                        if(nativeCursor)it.optString("type")=="pointer" && it.optInt("buttons")==0 &&
                            previousCursor!=null && it.optInt("x")>previousCursor.getInt("x")
                        else it.optString("type")=="move" && it.optInt("dx")>0
                    } }
                })
                check(inputBodies(onset).none { it.optString("type") == "button" })
                result.putString("trackpad_motion_onset", "PASS")
                if (pointerOptions) {
                    phase = "slow pointer movement and momentum"
                    SystemClock.sleep(280)
                    fun travel(pause: Long, interval: Long = 24): Int {
                        val start = events().length()
                        val initialX = if(nativeCursor) inputBodies(0).last {it.optString("type")=="pointer"}.getInt("x") else 0
                        fingerGesture(listOf(x to y), dx = 96f, pauseBeforeReleaseMs = pause,
                            fixedTiming = true, moveIntervalMs = interval)
                        SystemClock.sleep(280)
                        val delivered=inputBodies(start)
                        return if(nativeCursor) (delivered.lastOrNull {it.optString("type")=="pointer"}?.optInt("x") ?: initialX)-initialX
                        else delivered.filter { it.optString("type") == "move" }.sumOf { it.optInt("dx") }
                    }
                    val stationaryRelease = travel(100)
                    val coordinateScale=if(nativeCursor) 960f / bounds.width() else 1f
                    check(stationaryRelease / coordinateScale in 44f..72f) { "Slow movement was ${stationaryRelease}px for a 96px gesture (scale $coordinateScale)" }
                    val slowRelease = travel(0, interval = 80)
                    check(kotlin.math.abs(slowRelease - stationaryRelease) <= 2) {
                        "An ordinary drag glided on release: $slowRelease vs $stationaryRelease"
                    }
                    val flickRelease = travel(0)
                    check(flickRelease > stationaryRelease + 4) {
                        "Flick did not glide beyond the paused release: $flickRelease vs $stationaryRelease"
                    }
                    val interrupted = events().length()
                    fingerGesture(listOf(x to y), dx = 96f, fixedTiming = true)
                    touch(x, y)
                    waitUntil { inputBodies(interrupted).any {
                        if(nativeCursor)it.optString("type")=="pointer" && it.optInt("buttons")==1
                        else it.optString("button")=="left"
                    } }
                    SystemClock.sleep(220)
                    val inputs = inputBodies(interrupted)
                    val clickIndex = inputs.indexOfFirst {
                        if(nativeCursor)it.optString("type")=="pointer" && it.optInt("buttons")==1
                        else it.optString("button")=="left"
                    }
                    val clickedX=inputs[clickIndex].optInt("x")
                    check(inputs.drop(clickIndex + 1).none {
                        if(nativeCursor)it.optString("type")=="pointer" && it.optInt("x")!=clickedX
                        else it.optString("type")=="move"
                    }) {
                        "A new touch did not stop pointer momentum"
                    }
                    result.putString("trackpad_speed_and_momentum", "PASS")
                }
                phase = "gesture guide and explicit drawer close"
                openSessionControls()
                click(awaitNode { it.contentDescription?.toString() == "Help & gestures" })
                awaitNode { it.text?.toString() == "Three-finger tap · Toggle the keyboard" }
                click(awaitNode { it.text?.toString() == "Done" })
                click(awaitNode { it.contentDescription?.toString() == "Close session controls" })
                waitUntil { findNode { it.contentDescription?.toString() == "Close session controls" } == null }
                phase = "trackpad two-finger click and scroll"
                val fingers = listOf(x to y, x + 35f to y)
                val trackpadRight = events().length()
                fingerGesture(fingers)
                waitUntil { inputBodies(trackpadRight).any {
                    if(nativeCursor)it.optString("type")=="pointer" && it.optInt("buttons")==2
                    else it.optString("button")=="right"
                } }
                if(nativeCursor)waitUntil {
                    inputBodies(trackpadRight).map {it.optString("type") to it.optInt("buttons",-1)}==listOf("pointer" to 2,"pointer" to 0)
                } else check(inputBodies(trackpadRight).size==1) {"Two-finger tap sent additional input"}
                // Scroll is a new gesture, not the second half of the supported
                // two-finger tap-and-drag sequence. Fast hosts can ACK the
                // right-click inside the double-tap recognition window.
                SystemClock.sleep(android.view.ViewConfiguration.getDoubleTapTimeout().toLong()+50)
                val trackpadScroll = events().length()
                fingerGesture(fingers, dy = -90f)
                waitUntil { inputBodies(trackpadScroll).any { it.optString("type") == "scroll" && it.optInt("amount") < 0 } }
                check(inputBodies(trackpadScroll).all { it.optString("type") == "scroll" })

                verifyDesktopSwipes(result, bounds)
                phase = "three-finger keyboard toggle without remote input"
                val keyboardOffset = events().length()
                val beforeKeyboardVideo=nativeVideoBounds()
                fingerGesture(fingers + (x + 70f to y))
                waitUntil {
                    uiAutomation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root != null }
                }
                // Dock occlusion already shortens accessibility bounds on
                // API36, even before IME resize. Await stable renderer geometry
                // so the closing gesture cannot land on the moving dock.
                var resized=nativeVideoBounds()
                var stableSince=SystemClock.uptimeMillis()
                waitUntil {
                    val current=nativeVideoBounds()
                    if(current!=resized) {resized=current;stableSince=SystemClock.uptimeMillis()}
                    current.exactCenterY()<beforeKeyboardVideo.exactCenterY() &&
                        SystemClock.uptimeMillis()-stableSince>=200
                }
                val keyboardY = resized.exactCenterY()
                fingerGesture(listOf(x to keyboardY, x + 35f to keyboardY, x + 70f to keyboardY))
                waitUntil {
                    uiAutomation.windows.none { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root != null }
                }
                check(inputBodies(keyboardOffset).isEmpty()) { "Keyboard gesture sent remote input" }
                result.putString("touch_gestures", "PASS")
            }
            phase = "opening software keyboard"
            openSessionControls()
            awaitNode { it.text?.toString() == "Mouse" }
            click(awaitNode { it.contentDescription?.toString() == "Show keyboard" })
            var keyboard: RemoteKeyboardView? = null
            waitUntil {
                runOnMainSync { keyboard = keyboardView(activity.window.decorView) }
                keyboard?.isEnabled == true && keyboard?.hasFocus() == true
            }
            waitUntil {
                uiAutomation.windows.any { window ->
                    val rectangle = Rect().also { window.getBoundsInScreen(it) }
                    window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && rectangle.height() >= 100 && window.root?.childCount?.let { it > 0 } == true
                }
            }
            SystemClock.sleep(500) // Let the IME surface finish its enter animation.
            saveScreenshot("input-smoke-keyboard.png")
            lateinit var ime: InputConnection
            phase = "IME composition and deletion"
            runOnMainSync {
                val info = EditorInfo()
                ime = keyboard!!.onCreateInputConnection(info)!!
                check(info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
                check(ime.setComposingText("pending-no-network", 1))
                check(ime.setComposingText("café", 1))
            }
            check(inputBodies(offset).none { it.optString("text") in setOf("pending-no-network", "café") })
            runOnMainSync {
                check(ime.commitText("IME café Ω", 1))
                check(ime.finishComposingText())
                check(ime.commitText("😀", 1))
                check(ime.deleteSurroundingText(2, 0))
                check(!ime.deleteSurroundingText(65, 0))
                check(ime.setComposingText("discard-on-close", 1))
                ime.closeConnection()
                check(!ime.commitText("stale-must-not-send", 1))
            }
            waitUntil {
                val observed = inputBodies(offset)
                observed.count { it.optString("text") == "IME café Ω" } == 1 &&
                    observed.count { it.optString("text") == "😀" } == 1 &&
                    observed.count { it.optString("key") == "backspace" } == 1
            }
            check(inputBodies(offset).none { it.optString("text") in setOf("pending-no-network", "café", "discard-on-close", "stale-must-not-send") })
            openSessionControls()
            awaitNode { it.text?.toString() == "Mouse" }
            waitUntil {
                var disabled=false
                runOnMainSync {disabled=keyboard?.isEnabled==false}
                disabled
            }
            runOnMainSync {check(!keyboard!!.sendNavigationKey("left")) {
                "Hidden keyboard accepted a navigation command"
            }}
            result.putString("hidden_keyboard_rejects_navigation","PASS")
            phase = "clipboard outbound and failed/successful inbound"
            openTextTools()
            val draft = "Clipboard outbound Ω"
            val draftField: (AccessibilityNodeInfo) -> Boolean = {
                it.isEditable && it.isEnabled && it.viewIdResourceName == "session-text-draft"
            }
            fun setDraft(value: String) {
                val field = awaitScrollableNode(draftField)
                field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val focused = awaitNode { draftField(it) && it.isFocused }
                check(focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                }))
                runOnMainSync {
                    val ime = targetContext.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    ime.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
                }
                awaitNode { draftField(it) && it.text?.toString()?.contains(value) == true }
            }
            setDraft(draft)
            phase = "terminal paste copies before sending the shortcut and reveals the desktop"
            val beforePaste = events().length()
            click(awaitScrollableNode { it.text?.toString() == "Paste in terminal" })
            waitUntil {
                val data = events()
                val pasteEvents = (beforePaste until data.length()).map { data.getJSONObject(it) }
                val copied = pasteEvents.indexOfFirst { it.optString("path") == "/clipboard" && it.optJSONObject("body")?.optString("text") == draft }
                val pasted = pasteEvents.indexOfFirst { it.optString("path") == "/input" && it.optJSONObject("body")?.optString("key") == "ctrl+shift+v" }
                copied >= 0 && pasted > copied
            }
            waitUntil { findNode(draftField) == null }
            openTextTools()
            phase = "clipboard outbound and failed/successful inbound"
            click(awaitScrollableNode { it.text?.toString() == "More text actions" })
            val copyToDesktop = awaitScrollableNode { it.text?.toString() == "Copy text to desktop" }
            if (arguments.getString("mode") == "session-media") saveScreenshot("input-smoke-menu.png", activity)
            click(copyToDesktop)
            waitUntil {
                val data = events()
                (offset until data.length()).any { index -> data.getJSONObject(index).let { it.optString("path") == "/clipboard" && it.optJSONObject("body")?.optString("text") == draft } }
            }
            val clipboard = targetContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            runOnMainSync { clipboard.setPrimaryClip(ClipData.newPlainText("Synthetic sentinel", "Android sentinel")) }
            fixtureClipboardFailure(true)
            val beforeRead = events().length()
            click(awaitScrollableNode { it.text?.toString() == "Copy from desktop" })
            waitUntil {
                val data = events()
                (beforeRead until data.length()).any { data.getJSONObject(it).optString("method") == "GET" && data.getJSONObject(it).optBoolean("failed") }
            }
            SystemClock.sleep(250)
            check(clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "Android sentinel") { "Failed read replaced Android clipboard" }
            fixtureClipboardFailure(false)
            click(awaitScrollableNode { it.text?.toString() == "Copy from desktop" })
            waitUntil { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == draft }
            phase = "send the draft as desktop keyboard text"
            fun sendDraft(value: String) {
                findNode { it.text?.toString() == "More text actions" }?.let { click(it) }
                click(awaitScrollableNode { it.text?.toString() == "Type text" })
                waitUntil { inputBodies(offset).any { it.optString("type") == "text" && it.optString("text") == value } }
                // Recreate the editor semantics. API 28 can cache the prior
                // editable text after a programmatic Compose value change.
                openSessionControls()
                waitUntil { findNode(draftField) == null }
                openTextTools()
                awaitNode { draftField(it) && !it.text?.toString().orEmpty().contains(value) }
            }
            sendDraft(draft)
            if (arguments.getString("mode") == "session-media" && arguments.getString("form_factor") == "phone") {
                phase = "send 4 KiB of text that requires JSON escaping"
                val escapedDraft = "\"".repeat(4096)
                setDraft(escapedDraft)
                sendDraft(escapedDraft)
                result.putString("max_escaped_text", "PASS")
            }
            // Full-screen settings closes explicitly, preserving the live session.
            click(awaitNode { it.contentDescription?.toString() == "Close session controls" })
            waitUntil { findNode { it.text?.toString() == "Copy from desktop" } == null }
            openSessionControls()
            awaitNode { it.text?.toString() == "Mouse" }
            phase = "menu dismissal and disconnect"
            val beforeDismiss = inputBodies(offset).size
            uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            waitUntil { findNode { it.text?.toString() == "Mouse" } == null }
            SystemClock.sleep(400)
            check(inputBodies(offset).size == beforeDismiss) { "Menu dismissal clicked through" }
            openSessionControls()
            val disconnectLabel = if (leaveUnlocked) "Disconnect" else "Disconnect & lock"
            click(awaitScrollableNode { it.text?.toString() == disconnectLabel })
            awaitNode { it.text?.toString() == "Your desktops" }
            awaitNode { it.text?.toString() == "Disconnected" }
            if (!leaveUnlocked) waitUntil {
                val observed = events()
                (offset until observed.length()).any { observed.getJSONObject(it).optString("path") == "/session/close" }
            }
            if(arguments.getString("session_tools")=="true") {
                awaitNode {it.text?.toString()=="Details from last connection"}
                awaitNode {it.text?.toString()=="Operating system"}
                result.putString("authenticated_cached_host_details","PASS")
            }
            saveScreenshot("input-smoke-manager.png", activity)
            if(arguments.getString("session_tools")=="true") {
                findNode {it.contentDescription?.toString()=="Show hardware details"}?.let { info ->
                    click(info)
                    awaitScrollableNode {it.contentDescription?.toString()=="Hide hardware details"}
                    saveScreenshot("input-smoke-hardware-details.png",activity)
                    click(awaitScrollableNode {it.contentDescription?.toString()=="Hide hardware details"})
                    result.putString("hardware_details_expand_collapse","PASS")
                }
            }
            result.putString("stream", "PASS")
            result.putString("mouse_hover_drag_scroll", "PASS")
            result.putString("physical_keyboard", "PASS")
            result.putString("ime_input_connection", "PASS")
            result.putString("keyboard_window", "PASS")
            result.putString("clipboard_roundtrip_and_failure", "PASS")
            result.putString("send_text_and_clear_after_ack", "PASS")
            result.putString("menu_dismissal_and_close", "PASS")
            if (leaveUnlocked) result.putString("lock_on_exit_disabled", "PASS")
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            if(Build.HARDWARE in setOf("ranchu","goldfish") && Build.PRODUCT.startsWith("sdk") && arguments.getString("fixture")=="loopback") {
                runCatching { saveScreenshot("input-smoke-failure.png",resumedActivity) }
                runCatching {
                    fun labels(node: AccessibilityNodeInfo?): List<String> {
                        if (node == null || node.isPassword) return emptyList()
                        val label = node.text?.toString()?.takeUnless { node.isEditable }
                        return listOfNotNull(label, node.contentDescription?.toString()) +
                            (0 until node.childCount).flatMap { labels(node.getChild(it)) }
                    }
                    result.putString("visible_fixture_labels", labels(uiAutomation.rootInActiveWindow).joinToString(" | ").take(3000))
                    val panel = findNode { it.viewIdResourceName == "session-controls-scroll" }
                    if (panel != null) {
                        val bounds = Rect().also { panel.getBoundsInScreen(it) }
                        result.putString("panel_state", "${bounds.toShortString()} actions=${panel.actionList.map { it.id }}")
                    }
                }
            }
            runCatching {
                result.putString("window_metadata",uiAutomation.windows.joinToString {window ->
                    val area=Rect().also {window.getBoundsInScreen(it)}
                    "type=${window.type} active=${window.isActive} focused=${window.isFocused} bounds=$area children=${window.root?.childCount}"
                })
                runOnMainSync {
                    val current=resumedActivity
                    val view=current?.window?.decorView?.let(::keyboardView)
                    result.putString("keyboard_view_metadata","activityDestroyed=${current?.isDestroyed} windowFocus=${current?.hasWindowFocus()} enabled=${view?.isEnabled} focus=${view?.hasFocus()} attached=${view?.isAttachedToWindow} shown=${view?.isShown}")
                }
            }
            result.putString("recent_ui_actions",actionTrace.joinToString(" | "))
            result.putString("failure", "$phase: $error")
            result.putString("stacktrace", error.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    // The nested display lab uses a separate observer on the same guest port.
    private fun openObserver(path: String) =
        HostTransport.open("127.0.0.1:47990", path, pin).apply {
            arguments.getString("observer_token")?.let {
                setRequestProperty("X-Omaremote-Test-Observer", it)
            }
        }

    private fun openFixtureObserver(path: String) =
        if (arguments.getString("mode") in setOf("session-media", "adaptive-layout", "private-adaptive-layout")) {
            openObserver(path)
        } else {
            HostTransport.open("127.0.0.1:47991", path, pin)
        }

    private fun events(): JSONArray {
        val connection = openFixtureObserver("/events").apply { connectTimeout = 2000; readTimeout = 2000 }
        return try { JSONArray(connection.inputStream.bufferedReader().use { it.readText() }) } finally { connection.disconnect() }
    }
    private fun fixtureClipboardFailure(failed: Boolean) {
        val connection = openFixtureObserver("/test/clipboard-failure").apply {
            connectTimeout = 2000; readTimeout = 2000; requestMethod = "POST"; doOutput = true
            setRequestProperty("Authorization", "Bearer " + "a".repeat(48))
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            connection.outputStream.use { it.write("{\"failed\":$failed}".toByteArray()) }
            check(connection.responseCode == 204)
        } finally { connection.disconnect() }
    }
    private fun keyboardView(view: View): RemoteKeyboardView? {
        if (view is RemoteKeyboardView) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) keyboardView(view.getChildAt(index))?.let { return it }
        return null
    }
    private fun runRealtime(result: Bundle) {
        phase = "native WebRTC H264 decoding and encrypted data channel"
        val realHost = arguments.getString("mode") == "webrtc-host"
        var lease: String? = null
        fun connection(path: String) = HostTransport.open("127.0.0.1:47991", path, pin).apply {
            connectTimeout=2000;readTimeout=6000
            if(realHost) {
                setRequestProperty("Authorization", "Bearer " + "a".repeat(48))
                lease?.let { setRequestProperty("X-Omaremote-Session", it) }
            }
        }
        if(realHost) {
            val start = connection("/media/start").apply { requestMethod="POST";doOutput=true }
            try {
                start.outputStream.use { it.write("{}".toByteArray()) }
                check(start.responseCode == 200) { "Authenticated media session failed: ${start.responseCode}" }
                val body = org.json.JSONObject(start.inputStream.use(::readRegistrationBody))
                lease = validatedSessionId(body.getString("session"))
            } finally { start.disconnect() }
        }
        val frames = java.util.concurrent.atomic.AtomicInteger()
        val echoes = java.util.concurrent.atomic.AtomicInteger()
        val failed = java.util.concurrent.atomic.AtomicBoolean()
        val closed = java.util.concurrent.CountDownLatch(1)
        val outbound = java.util.concurrent.LinkedBlockingQueue<org.json.JSONObject>(256)
        val started = SystemClock.elapsedRealtime()
        val firstFrame = java.util.concurrent.atomic.AtomicLong()
        val receiver = RealtimeVideoReceiver(targetContext, org.webrtc.VideoSink {
            firstFrame.compareAndSet(0, SystemClock.elapsedRealtime())
            frames.incrementAndGet()
        }, signal = { signal ->
            val json = when(signal) {
                is RtcSignal.Answer -> org.json.JSONObject().put("type", "answer").put("sdp", signal.sdp)
                is RtcSignal.Candidate -> org.json.JSONObject().put("type", "candidate").put("line", signal.line).put("candidate", signal.candidate)
            }
            check(outbound.offer(json)) { "Synthetic signal queue exceeded bound" }
        }, state = {
            if(it == RealtimeState.FAILED) failed.set(true)
            if(it == RealtimeState.CLOSED) closed.countDown()
        }, controlMessage = {
            if(realHost) {
                val response = org.json.JSONObject(it.toString(Charsets.UTF_8))
                if(response.optString("type") == "control-result" && response.optInt("status") == 204)echoes.incrementAndGet()
                else failed.set(true)
            } else if(it.contentEquals("synthetic-control-ping".toByteArray())) echoes.incrementAndGet()
        })
        try {
            result.putString("native_video_capabilities", receiver.supportedVideoCodecs.sorted().joinToString(","))
            val deadline = SystemClock.elapsedRealtime() + 25000
            var requestId = 0L
            var heartbeat = SystemClock.elapsedRealtime()
            while(SystemClock.elapsedRealtime() < deadline && (frames.get() < 120 || echoes.get() < 5)) {
                check(!failed.get()) { "Native WebRTC peer failed: ${receiver.lastFailure}" }
                while(true) {
                    val next = outbound.poll() ?: break
                    val connection = connection(if(realHost)"/media/signal" else "/signal").apply {
                        connectTimeout=2000;readTimeout=2000;requestMethod="POST";doOutput=true
                    }
                    try {
                        connection.outputStream.use { it.write(next.toString().toByteArray()) }
                        check(connection.responseCode == 204) { "Synthetic signaling rejected" }
                    } finally { connection.disconnect() }
                }
                val connection = connection(if(realHost)"/media/events" else "/signals")
                val batch = try {
                    check(connection.responseCode == 200)
                    val bytes = connection.inputStream.use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(4096)
                        while(true) {
                            val count = input.read(chunk)
                            if(count < 0)break
                            check(output.size()+count <= 131072)
                            output.write(chunk,0,count)
                        }
                        output.toByteArray()
                    }
                    org.json.JSONArray(bytes.toString(Charsets.UTF_8))
                } finally { connection.disconnect() }
                for(index in 0 until batch.length()) {
                    val message = batch.getJSONObject(index)
                    when(message.getString("type")) {
                        "offer" -> receiver.acceptOffer(message.getString("sdp"))
                        "candidate" -> receiver.addCandidate(null, message.getInt("line"), message.getString("candidate"))
                        "state" -> check(message.optString("state") != "failed") { "Host media pipeline failed" }
                        else -> error("Synthetic host media error")
                    }
                }
                val control = if(realHost)org.json.JSONObject().put("id", ++requestId).put("path", "/input")
                    .put("body", org.json.JSONObject().put("type", "pointer").put("x", 10).put("y", 20).put("buttons", 0)).toString().toByteArray()
                    else "synthetic-control-ping".toByteArray()
                receiver.sendControl(control, claim = { true }) { }
                if(realHost && SystemClock.elapsedRealtime()-heartbeat >= 3000) {
                    val keepalive = connection("/session/heartbeat").apply { requestMethod="POST";doOutput=true }
                    try { keepalive.outputStream.use { it.write("{}".toByteArray()) }; check(keepalive.responseCode == 204) } finally { keepalive.disconnect() }
                    heartbeat = SystemClock.elapsedRealtime()
                }
                Thread.sleep(75)
            }
            check(frames.get() >= 120) { "Native H264 decoder received only ${frames.get()} frames" }
            check(echoes.get() >= 5) { "Encrypted data channel did not round-trip" }
            result.putString("native_webrtc_decoding", "PASS frames=${frames.get()}")
            result.putString("native_webrtc_control", "PASS echoes=${echoes.get()}")
            result.putString("first_decoded_frame_ms", (firstFrame.get()-started).toString())
            // This is transport/decoder acceptance, not a rendered-phone or
            // input-to-display latency assertion.
        } finally {
            try {
                if(realHost && lease != null) {
                    val close = connection("/session/close").apply { requestMethod="POST";doOutput=true }
                    try { close.outputStream.use { it.write("{}".toByteArray()) }; check(close.responseCode == 204) } finally { close.disconnect() }
                }
            } finally {
                receiver.close()
                check(closed.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "Native media cleanup did not finish" }
            }
        }
        result.putString("native_webrtc_cleanup", "PASS")
    }

    private fun inputBodies(offset: Int): List<org.json.JSONObject> {
        val data = events()
        return (offset until data.length()).map { data.getJSONObject(it) }
            .filter { it.optString("path") == "/input" }.map { it.getJSONObject("body") }
    }
    private fun desktopZoomPercent(): Int {
        val node=awaitNode {it.contentDescription?.toString()=="Remote desktop session"}
        val state=androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(node).stateDescription?.toString().orEmpty()
        return Regex("\\d+").find(state)?.value?.toInt() ?: error("Remote zoom state is not accessible: $state")
    }

    private fun pinchGesture(cx:Float,cy:Float,startSpan:Float,endSpan:Float,panX:Float=0f,panY:Float=0f) {
        val down=SystemClock.uptimeMillis()
        fun inject(action:Int,count:Int,span:Float,dx:Float=0f,dy:Float=0f) {
            val properties=Array(count) {index -> MotionEvent.PointerProperties().apply {id=index;toolType=MotionEvent.TOOL_TYPE_FINGER}}
            val coordinates=Array(count) {index -> MotionEvent.PointerCoords().apply {
                x=cx+dx+if(index==0)-span/2 else span/2;y=cy+dy;pressure=1f;size=.1f
            }}
            val event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,count,properties,coordinates,0,0,1f,1f,0,0,InputDevice.SOURCE_TOUCHSCREEN,0)
            try {check(uiAutomation.injectInputEvent(event,true))} finally {event.recycle()}
        }
        inject(MotionEvent.ACTION_DOWN,1,startSpan)
        inject(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),2,startSpan)
        for(step in 1..12) {
            // Begin centroid movement after scale recognition; exercise simultaneous
            // scale and pan before finishing with a pure pan.
            val progress=((step-4).coerceAtLeast(0))/16f
            inject(MotionEvent.ACTION_MOVE,2,startSpan+(endSpan-startSpan)*step/12f,panX*progress,panY*progress)
            SystemClock.sleep(20)
        }
        if(panX!=0f || panY!=0f)for(step in 1..8) {
            inject(MotionEvent.ACTION_MOVE,2,endSpan,panX*(.5f+step/16f),panY*(.5f+step/16f))
            SystemClock.sleep(20)
        }
        inject(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),2,endSpan,panX,panY)
        inject(MotionEvent.ACTION_UP,1,endSpan,panX,panY)
    }

    // Read retained viewport state without adding production-only test controls.
    private fun currentZoomTransform(): ZoomTransform {
        var value = ZoomTransform.reset()
        runOnMainSync {
            val activity = checkNotNull(resumedActivity)
            val model = MainActivity::class.java.getDeclaredField("model").apply { isAccessible=true }.get(activity)
            val owner = model.javaClass.getDeclaredMethod("getViewportSession").apply { isAccessible=true }.invoke(model) as DesktopViewportSession
            value = owner.zoomState.value
        }
        return value
    }

    private fun currentCursorPosition(): Pair<Int, Int> {
        var position:Pair<Int,Int>?=null
        runOnMainSync {
            val activity=checkNotNull(resumedActivity)
            val model=MainActivity::class.java.getDeclaredField("model").apply {isAccessible=true}.get(activity)
            val video=model.javaClass.getDeclaredMethod("getRealtime").apply {isAccessible=true}.invoke(model) as RealtimeDesktop
            position=checkNotNull(video.frameCursor).position()
        }
        return checkNotNull(position)
    }

    private fun verifyDesktopSwipes(result: Bundle, bounds: Rect) {
        val density=targetContext.resources.displayMetrics.density
        val points=listOf(bounds.exactCenterX()-40f to bounds.height()*.4f,
            bounds.exactCenterX() to bounds.height()*.4f,bounds.exactCenterX()+40f to bounds.height()*.4f)
        for(mode in listOf("Direct touch","Trackpad")) {
            openSessionControls()
            click(awaitScrollableNode {it.text?.toString()==mode})
            closeSessionPanel()
            for ((dx,chord) in listOf(-80f*density to "meta+tab",80f*density to "meta+shift+tab")) {
                phase="three-finger desktop swipe mode=$mode chord=$chord"
                val offset=events().length()
                fingerGesture(points,dx=dx,beforeRelease={check(inputBodies(offset).isEmpty()) {"Swipe sent input before lift"}})
                waitUntil {inputBodies(offset).any {it.optString("key")==chord}}
                check(inputBodies(offset).size==1) {"Swipe sent repeated/unrelated input"}
                check(!keyboardShowing()) {"Swipe opened keyboard"}
            }
            for(cancel in listOf(false,true)) {
                val offset=events().length()
                fingerGesture(points,dx=if(cancel)80f*density else 0f,dy=if(cancel)0f else 80f*density,cancel=cancel)
                SystemClock.sleep(200)
                check(inputBodies(offset).isEmpty()) {"Vertical/canceled three-finger gesture sent input"}
                check(!keyboardShowing())
            }
        }
        result.putString("three_finger_desktop_swipe_both_modes_once_cancel_vertical", "PASS")
    }

    private fun verifyMouseModeIndicator(result: Bundle, activity: Activity) {
        phase = "mouse mode visible with collapsed and expanded dock"
        val offset = events().length()
        fun mode() = awaitNode {it.contentDescription?.toString()?.startsWith("Mouse mode:")==true}
        fun state() = mode().contentDescription.toString().substringAfter("Mouse mode: ").substringBefore(". Tap")
        check(state()=="Trackpad")
        click(mode()); waitUntil {state()=="Direct touch"}
        SystemClock.sleep(4000) // Capture the cue after the transient gesture reminder.
        saveScreenshot("input-smoke-mouse-mode-collapsed.png", activity)
        click(awaitNode {it.contentDescription?.toString()=="Show shortcut dock"})
        check(state()=="Direct touch")
        click(mode()); waitUntil {state()=="Trackpad"}
        SystemClock.sleep(4000)
        saveScreenshot("input-smoke-mouse-mode-expanded.png", activity)
        click(awaitNode {it.contentDescription?.toString()=="Hide shortcut dock"})
        check(state()=="Trackpad")
        check(inputBodies(offset).none {it.optString("type")!="release-buttons"}) {"Mode controls leaked remote input"}
        openSessionControls()
        click(awaitScrollableNode {it.text?.toString()?.endsWith("Direct touch")==true})
        closeSessionPanel(); check(state()=="Direct touch")
        click(mode()); waitUntil {state()=="Trackpad"}
        check(inputBodies(offset).none {it.optString("type")!="release-buttons"}) {"Settings mode change leaked remote input"}
        result.putString("mode_indicator_collapsed_expanded_settings_sync_no_input_leak", "PASS")
    }

    /** Layout geometry, not the accessibility provider's peer-occluded region.
     * The existing Compose test root exposes the actual semantics layout; no
     * production test hooks or extra test dependencies are needed.
     */
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    private fun composeLayoutBounds(description: String): Rect {
        fun findNode(node: androidx.compose.ui.semantics.SemanticsNode): androidx.compose.ui.semantics.SemanticsNode? {
            val key = androidx.compose.ui.semantics.SemanticsProperties.ContentDescription
            if (node.config.contains(key) && description in node.config[key]) return node
            return node.children.firstNotNullOfOrNull(::findNode)
        }

        fun findBounds(view: View): Rect? {
            if (view is androidx.compose.ui.platform.ViewRootForTest) {
                val measured = findNode(view.semanticsOwner.unmergedRootSemanticsNode)?.boundsInWindow
                if (measured != null) {
                    val screen = IntArray(2).also { view.getLocationOnScreen(it) }
                    val window = IntArray(2).also { view.getLocationInWindow(it) }
                    val left = screen[0] - window[0]
                    val top = screen[1] - window[1]
                    val bounds = Rect((measured.left + left).roundToInt(), (measured.top + top).roundToInt(),
                        (measured.right + left).roundToInt(), (measured.bottom + top).roundToInt())
                    if (!bounds.isEmpty) return bounds
                }
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) {
                    findBounds(view.getChildAt(index))?.let { return it }
                }
            }
            return null
        }

        var bounds: Rect? = null
        waitUntil(failureMessage = "Compose layout bounds unavailable for ${description}") {
            runOnMainSync { bounds = resumedActivity?.window?.decorView?.let(::findBounds) }
            bounds != null
        }
        return checkNotNull(bounds)
    }

    private fun desktopViewportBounds():Rect = composeLayoutBounds("Remote desktop session")

    private fun nativeVideoBounds():Rect {
        val videoBounds=Rect()
        runOnMainSync {
            fun renderer(view:View):NativeDesktopView? {
                if(view is NativeDesktopView)return view
                if(view is ViewGroup)for(index in 0 until view.childCount)
                    renderer(view.getChildAt(index))?.let {return it}
                return null
            }
            val view=checkNotNull(renderer(checkNotNull(resumedActivity).window.decorView))
            val location=IntArray(2).also {view.getLocationOnScreen(it)}
            videoBounds.set(location[0],location[1],location[0]+view.width,location[1]+view.height)
        }
        check(!videoBounds.isEmpty)
        return videoBounds
    }

    private fun verifyDirectTouch(result: Bundle) {
        phase = "direct touch tap and fitted coordinates"
        openSessionControls()
        check(findNode {it.text?.toString()=="Desktop scaling" || it.text?.toString() in setOf("Fit","Fill","Zoom in","Zoom out","Reset zoom")}==null) {"Retired scaling controls remain visible"}
        click(awaitScrollableNode {it.text?.toString()?.endsWith("Direct touch")==true})
        closeSessionPanel()
        val bounds = Rect().also {awaitNode {it.contentDescription?.toString()=="Remote desktop session"}.getBoundsInScreen(it)}
        // API36 accessibility bounds exclude areas occluded by the dock.
        // Read the actual native renderer, whose fitted rectangle is what the
        // user sees, instead of treating the accessible region as a viewport.
        val videoBounds=nativeVideoBounds()
        check(!videoBounds.isEmpty)
        val fit=videoBounds.width()/960f
        check(kotlin.math.abs(videoBounds.height()-540*fit)<=2) {"Video not fitted: $videoBounds"}
        val point=videoBounds.left+videoBounds.width()*.25f to videoBounds.exactCenterY()
        val hold=android.view.ViewConfiguration.getLongPressTimeout().toLong()+150
        val tapOffset=events().length()
        val touchDiagnostics=java.util.concurrent.CopyOnWriteArrayList<String>()
        val activity=checkNotNull(resumedActivity)
        val callback=activity.window.callback
        runOnMainSync {
            activity.window.callback=object:android.view.Window.Callback by callback {
                override fun dispatchTouchEvent(event:MotionEvent):Boolean {
                    val visible=Rect().also {activity.window.decorView.getWindowVisibleDisplayFrame(it)}
                    val location=IntArray(2).also {activity.window.decorView.getLocationOnScreen(it)}
                    touchDiagnostics.add("action=${event.actionMasked} local=${event.x},${event.y} raw=${event.rawX},${event.rawY} decor=${activity.window.decorView.width}x${activity.window.decorView.height} origin=${location.toList()} visible=$visible")
                    return callback.dispatchTouchEvent(event)
                }
            }
        }
        try { touch(point.first,point.second) }
        finally {runOnMainSync {activity.window.callback=callback}}
        waitUntil {inputBodies(tapOffset).any {it.optString("type")=="tap"}}
        val tap=inputBodies(tapOffset).first {it.optString("type")=="tap"}
        result.putString("direct_touch_geometry", "accessible=$bounds renderer=$videoBounds injected=$point delivered=$tap events=$touchDiagnostics")
        check(kotlin.math.abs(tap.getInt("x")-240)<=2 && kotlin.math.abs(tap.getInt("y")-270)<=2) {
            "Direct touch mismatch: ${result.getString("direct_touch_geometry")}"
        }
        if(kotlin.math.abs(bounds.width()/bounds.height().toFloat()-960f/540f)>.02f) {
            val offset=events().length()
            if(bounds.width()/bounds.height().toFloat()<960f/540f)touch(bounds.exactCenterX(),bounds.top+4f)
            else touch(bounds.left+4f,bounds.exactCenterY())
            SystemClock.sleep(250)
            check(inputBodies(offset).isEmpty()) {"Letterbox margin clicked desktop"}
        }
        for(paused in listOf(false,true)) {
            phase = "direct touch swipe manipulates content paused=$paused"
            val offset=events().length()
            fingerGesture(listOf(point),dx=100f,pauseAfterFirstMoveMs=if(paused)hold else 0)
            // Wait for the final position, not merely the first queued move,
            // before taking the next gesture's event offset.
            waitUntil {inputBodies(offset).lastOrNull()?.let {
                it.optString("type")=="release-buttons"
            }==true}
            val inputs=inputBodies(offset)
            check(inputs.none {it.optString("type") in setOf("tap","button")})
            val pointers=inputs.filter {it.optString("type")=="pointer"}
            check(pointers.size >= 2 && pointers.all {it.optInt("buttons")==1}) {"Direct drag did not hold left button"}
            check(kotlin.math.abs(pointers.last().optInt("x")-(240+100f/fit).roundToInt())<=2)
            result.putString(if(paused)"direct_drag_pause_keeps_hold" else "direct_drag_manipulates_content","PASS")
        }
        phase = "direct touch stationary hold right-click"
        val rightOffset=events().length()
        fingerGesture(listOf(point),holdMs=hold)
        waitUntil {
            val buttons=inputBodies(rightOffset).filter {it.optString("type")=="pointer"}.map {it.optInt("buttons")}
            buttons.filter {it!=0}==listOf(2) && buttons.lastOrNull()==0
        }
        result.putString("direct_hold_right_click","PASS")
        for(cancel in listOf(false,true)) {
            phase = "direct touch hold before drag cancel=$cancel"
            val offset=events().length()
            fingerGesture(listOf(point),dx=70f,holdMs=hold,cancel=cancel,beforeRelease={
                waitUntil {inputBodies(offset).any {it.optString("type")=="pointer" && it.optInt("buttons")==1}}
                check(inputBodies(offset).none {it.optString("type") in setOf("tap","button")})
            })
            waitUntil {
                val inputs=inputBodies(offset)
                inputs.count {it.optString("type")=="pointer" && it.optInt("buttons")==1}>=2 &&
                    inputs.lastOrNull()?.optString("type")=="release-buttons"
            }
            result.putString(if(cancel)"direct_hold_drag_cancel_releases" else "direct_hold_drag_releases","PASS")
        }
        phase = "direct touch two-finger scroll"
        val scrollOffset=events().length()
        fingerGesture(listOf(point,point.first+32f to point.second),dy=90f)
        waitUntil {inputBodies(scrollOffset).any {it.optString("type")=="scroll" && it.optInt("amount")>0}}
        check(inputBodies(scrollOffset).none {it.optString("type")=="pointer" && it.optInt("buttons",0)!=0})
        result.putString("direct_scroll_preserved","PASS")
    }

    private fun verifyTapDrag(result: Bundle, bounds: Rect) {
        val point = bounds.exactCenterX() to bounds.height() * .4f
        phase = "trackpad double-tap keeps ordinary double-click"
        SystemClock.sleep(350)
        val clicks = events().length()
        touch(point.first, point.second)
        SystemClock.sleep(60)
        touch(point.first, point.second)
        waitUntil { inputBodies(clicks).count {it.optString("type")=="pointer"} >= 4 }
        check(inputBodies(clicks).filter {it.optString("type")=="pointer"}.map {it.optInt("buttons")} == listOf(1,0,1,0))
        for (kind in listOf("move", "stationary", "cancel")) {
            phase = "trackpad tap-and-hold $kind"
            SystemClock.sleep(350)
            val offset = events().length()
            var beforeLiftOffset = -1
            touch(point.first, point.second)
            SystemClock.sleep(60)
            fingerGesture(listOf(point), dx = if(kind=="stationary")0f else 40f,
                holdMs = if(kind=="stationary")650 else 0, cancel = kind=="cancel", beforeRelease = {
                    waitUntil {
                        val points=inputBodies(offset).filter {it.optString("type")=="pointer"}
                        val second=points.indexOfFirst {it.optInt("buttons")==0}+1
                        points.count {it.optInt("buttons")==1} >= 2 &&
                            (kind=="stationary" || (second in points.indices && points.last().optInt("x")>points[second].optInt("x")))
                    }
                    val pointers=inputBodies(offset).filter {it.optString("type")=="pointer"}
                    val secondPress=pointers.indexOfFirst {it.optInt("buttons")==0}+1
                    check(pointers.drop(secondPress).isNotEmpty())
                    check(pointers.drop(secondPress).all {it.optInt("buttons")==1}) {"Held drag released before lift"}
                    if(kind!="stationary") check(pointers.last().optInt("x")>pointers[secondPress].optInt("x"))
                    val inputs=inputBodies(offset)
                    val firstUp=inputs.indexOfFirst {it.optString("type")=="pointer" && it.optInt("buttons")==0}
                    check(firstUp>=0) {"First tap was not released"}
                    val heldDown=inputs.withIndex().firstOrNull { (index,event) ->
                        index>firstUp && event.optString("type")=="pointer" && event.optInt("buttons")==1
                    }?.index ?: error("Second press was not recorded")
                    check(inputs.drop(heldDown).none {it.optString("type")=="release-buttons"}) {"Drag released before lift/cancel"}
                    beforeLiftOffset=events().length()
                })
            check(beforeLiftOffset>=0)
            waitUntil { inputBodies(beforeLiftOffset).any {it.optString("type")=="release-buttons"} }
        }
        phase = "trackpad stationary one-finger hold right-click"
        SystemClock.sleep(350)
        val right = events().length()
        fingerGesture(listOf(point), holdMs = 650)
        waitUntil {inputBodies(right).filter {it.optString("type")=="pointer"}.map {it.optInt("buttons")}==listOf(2,0)}
        val pair=listOf(point, point.first+40f to point.second)
        for (kind in listOf("move", "stationary", "cancel")) {
            phase = "trackpad two-finger right drag $kind"
            SystemClock.sleep(350)
            val offset=events().length()
            fingerGesture(pair)
            SystemClock.sleep(60)
            fingerGesture(pair, dx=if(kind=="stationary")0f else 40f,
                holdMs=if(kind=="stationary")650 else 0, cancel=kind=="cancel", beforeRelease={
                    waitUntil {
                        val points=inputBodies(offset).filter {it.optString("type")=="pointer"}
                        val second=points.indexOfFirst {it.optInt("buttons")==0}+1
                        points.count {it.optInt("buttons")==2}>=2 &&
                            (kind=="stationary" || (second in points.indices && points.last().optInt("x")>points[second].optInt("x")))
                    }
                    val points=inputBodies(offset).filter {it.optString("type")=="pointer"}
                    val second=points.indexOfFirst {it.optInt("buttons")==0}+1
                    check(points.drop(second).isNotEmpty() && points.drop(second).all {it.optInt("buttons")==2})
                    if(kind!="stationary") check(points.last().optInt("x")>points[second].optInt("x"))
                })
            waitUntil {inputBodies(offset).lastOrNull()?.optString("type")=="release-buttons"}
        }
        phase="lifting one finger cancels a pending two-finger hold"
        SystemClock.sleep(350)
        val seedTap=events().length()
        fingerGesture(pair)
        waitUntil {
            val points=inputBodies(seedTap).filter {it.optString("type")=="pointer"}
            points.any {it.optInt("buttons")==2} && points.lastOrNull()?.optInt("buttons")==0
        }
        SystemClock.sleep(60)
        val partialLift=events().length()
        fingerGesture(pair,afterFirstLift={
            SystemClock.sleep(650)
            check(inputBodies(partialLift).none {it.optString("type")=="pointer" && it.optInt("buttons")!=0}) {"A hold started after one finger lifted: ${inputBodies(partialLift)}"}
        })
        result.putString("partial_two_finger_lift_never_starts_hold","PASS")
        result.putString("trackpad_single_hold_right_click_two_finger_right_drag_release_cancel", "PASS")
        phase = "second-touch extra finger preserves scrolling"
        SystemClock.sleep(350)
        val scroll = events().length()
        touch(point.first, point.second)
        SystemClock.sleep(60)
        fingerGesture(listOf(point,point.first+40f to point.second),dy=100f)
        waitUntil {inputBodies(scroll).any {it.optString("type")=="scroll"}}
        check(inputBodies(scroll).count {it.optString("type")=="pointer" && it.optInt("buttons")==1}==1) {"Two-finger gesture introduced an extra left press"}
        phase = "pinch after a tap does not start a held drag"
        SystemClock.sleep(350)
        val pinch = events().length()
        touch(point.first-30f, point.second)
        SystemClock.sleep(60)
        pinchGesture(point.first, point.second, 60f, 200f)
        waitUntil {desktopZoomPercent()>100}
        val pinchInput=inputBodies(pinch)
        check(pinchInput.filter {it.optString("type")=="pointer"}.map {it.optInt("buttons")}==listOf(1,0)) {
            "Pinch introduced a held-button press"
        }
        check(pinchInput.none {it.optString("type") in setOf("scroll","release-buttons")})
        repeat(2) {pinchGesture(point.first,point.second,240f,40f)}
        waitUntil {desktopZoomPercent()==100}
        result.putString("double_tap_hold_drag_release_cancel_and_multitouch", "PASS")
    }

    private fun keyboardShowing() = uiAutomation.windows.any {
        it.type==AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root!=null
    }

    private fun awaitDockAction(description: String): AccessibilityNodeInfo {
        // A clipped action can be exposed by accessibility while its center is
        // behind the fixed gear controls. Scroll until the physical tap point
        // is inside the action viewport, never the neighboring pinned buttons.
        val density=targetContext.resources.displayMetrics.density
        repeat(16) { step ->
            val row=when {
                (description.startsWith("Send ") && description.endsWith(" arrow")) || description=="Send Return (Enter)" ->
                    findNode {it.contentDescription?.toString()=="Arrow keys"}
                description=="Move window" || description.startsWith("Focus desktop ") ->
                    findNode {it.contentDescription?.toString()=="Desktop shortcuts"}
                else -> null
            } ?: awaitNode {it.contentDescription?.toString()=="Omarchy actions"}
            val bounds=Rect().also {row.getBoundsInScreen(it)}
            if(row.contentDescription?.toString()=="Omarchy actions") {
                for(label in listOf("Show arrow keys","Show desktop shortcuts","Custom shortcuts")) {
                    findNode {it.contentDescription?.toString()==label}?.let {fixed ->
                        val fixedBounds=Rect().also {fixed.getBoundsInScreen(it)}
                        if(fixedBounds.centerY() in bounds.top until bounds.bottom)
                            bounds.right=minOf(bounds.right,(fixedBounds.left-4*density).toInt())
                    }
                }
            }
            val node=findNode {it.contentDescription?.toString()==description && it.isEnabled}
            val target=Rect().also {node?.getBoundsInScreen(it)}
            if(node!=null && !target.isEmpty && bounds.contains(target.centerX(),target.centerY())) return node
            val forward=if(!target.isEmpty)target.centerX()>=bounds.right else step<8
            val decor=checkNotNull(resumedActivity).window.decorView
            val gestures=androidx.core.view.ViewCompat.getRootWindowInsets(decor)
                ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemGestures())
            val left=maxOf(bounds.left+32*density,(gestures?.left ?: 0)+8*density)
            val right=minOf(bounds.right-16*density,decor.width-(gestures?.right ?: 0)-8*density)
            check(left<right) {"Dock has no safe scroll viewport: $bounds / $gestures"}
            touchDrag(if(forward)right else left,bounds.exactCenterY(),if(forward)left else right,bounds.exactCenterY())
        }
        error("Dock action did not become tappable: $description")
    }

    private fun closeSessionPanel() {
        // Done/Back dismiss native help/custom windows asynchronously. Wait
        // until their parent activity owns focus before looking for its Close.
        waitUntil {resumedActivity?.hasWindowFocus()==true}
        findNode {it.contentDescription?.toString()=="Close session controls"}?.let {
            click(it)
            waitUntil {findNode {node -> node.contentDescription?.toString()=="Close session controls"}==null}
        }
    }

    private fun openTextTools() {
        closeSessionPanel()
        findNode {it.contentDescription?.toString()=="Show shortcut dock"}?.let {click(it)}
        click(awaitDockAction("Text & clipboard"))
        awaitNode {it.text?.toString()=="Text to send"}
    }

    private fun openSessionControls() {
        closeSessionPanel()
        findNode {it.contentDescription?.toString()=="Show shortcut dock"}?.let {click(it)}
        click(awaitNode {it.contentDescription?.toString()=="Session controls"})
    }

    private fun verifyMoveWindow(result: Bundle) {
        phase = "move window picker cancellation and input isolation"
        fun open() {
            findNode {it.contentDescription?.toString()=="Show shortcut dock"}?.let {click(it)}
            click(awaitDockAction("Move window"))
            awaitNode {it.contentDescription?.toString()=="Cancel move window"}
        }
        fun follow() = awaitNode {it.contentDescription?.toString()=="Follow window" && it.isCheckable}
        val cancelOffset=events().length()
        open()
        check(follow().isChecked) {"Follow window was not enabled by default"}
        hardwareKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))
        hardwareKey(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A))
        click(follow())
        click(awaitNode {it.contentDescription?.toString()=="Cancel move window"})
        SystemClock.sleep(150)
        check(inputBodies(cancelOffset).isEmpty()) {"Move picker leaked keyboard or cancellation input"}
        open()
        check(follow().isChecked)
        uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        waitUntil {findNode {it.contentDescription?.toString()=="Cancel move window"}==null}
        check(inputBodies(cancelOffset).isEmpty())
        for ((workspace, shouldFollow) in (1..10).map {it to true}+listOf(1 to false,10 to false)) {
            phase = "move focused window workspace=$workspace follow=$shouldFollow"
            val offset=events().length()
            open()
            check(follow().isChecked)
            if(!shouldFollow) click(follow())
            if(workspace==1 && shouldFollow) saveScreenshot("input-smoke-settings.png")
            click(awaitScrollableNode {it.contentDescription?.toString()=="Move window to workspace $workspace"})
            val chord=workspaceMoveChord(workspace,shouldFollow)
            waitUntil {inputBodies(offset).any {it.optString("type")=="key" && it.optString("key")==chord}}
            check(inputBodies(offset).size==1) {"Move target sent duplicate or unrelated input"}
            waitUntil {findNode {it.contentDescription?.toString()=="Cancel move window"}==null}
            check(!keyboardShowing()) {"Move window opened the virtual keyboard"}
        }
        phase = "move picker recreation cancels stale target"
        val offset=events().length()
        open()
        val before=checkNotNull(resumedActivity)
        runOnMainSync {before.recreate()}
        waitUntil {resumedActivity!==before && resumedActivity?.hasWindowFocus()==true}
        awaitNode {it.contentDescription?.toString()=="Remote desktop session"}
        check(findNode {it.contentDescription?.toString()=="Cancel move window"}==null)
        check(inputBodies(offset).isEmpty()) {"Recreation sent a stale move command"}
        result.putString("move_window_targets_follow_silent_cancel_input_isolation", "PASS")
    }

    private fun verifyShortcutTray(result:Bundle) {
        phase="bottom dock shortcuts and desktop navigation"
        fun dockNode()=findNode {it.contentDescription?.toString()=="Omarchy shortcut dock" && findNode {n -> n.contentDescription?.toString()=="Hide shortcut dock"}!=null}
        fun enable() {
            openSessionControls()
            val visibility=awaitScrollableNode {it.contentDescription?.toString()=="Show shortcut dock" && it.isCheckable}
            if(!visibility.isChecked) click(visibility)
            click(awaitNode {it.contentDescription?.toString()=="Close session controls"})
            waitUntil {dockNode()!=null}
        }
        fun rect(node:AccessibilityNodeInfo)=Rect().also {node.getBoundsInScreen(it)}
        fun contained() {
            var desktop=Rect()
            var dock=Rect()
            var previous:Pair<Rect,Rect>?=null
            var stableSince=SystemClock.uptimeMillis()
            // Configuration and IME visibility callbacks can arrive a frame
            // before Compose measures the new viewport. Require settled bounds,
            // while still failing any persistent off-screen dock.
            waitUntil {
                val view=findNode {it.contentDescription?.toString()=="Remote desktop session"}
                val controls=dockNode()
                if(view==null || controls==null)false else {
                    desktop=desktopViewportBounds()
                    dock=rect(controls)
                    val sample=Rect(desktop) to Rect(dock)
                    if(sample!=previous) {previous=sample;stableSince=SystemClock.uptimeMillis()}
                    !desktop.isEmpty && !dock.isEmpty && desktop.contains(dock) &&
                        SystemClock.uptimeMillis()-stableSince>=200
                }
            }
            check(desktop.contains(dock)) {"Dock outside usable viewport: $dock / $desktop"}
            val density=targetContext.resources.displayMetrics.density
            var navigationInset=0
            runOnMainSync {
                navigationInset=androidx.core.view.ViewCompat.getRootWindowInsets(checkNotNull(resumedActivity).window.decorView)
                    ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
            }
            check(kotlin.math.abs(dock.bottom-desktop.bottom)<=navigationInset+32*density) {
                "Dock is not snapped above navigation inset: $dock / $desktop / $navigationInset"
            }
            check(dock.height()<=132*density) {"Dock occupies more than two rows"}
        }
        fun scrollToDescription(description:String) {
            awaitDockAction(description)
        }
        val initial=events()
        val starts=(0 until initial.length()).count {initial.getJSONObject(it).optString("path")=="/media/start"}
        enable();contained()
        fun arrowPresses() {
            for((label,key) in listOf("Left arrow" to "left","Up arrow" to "up","Down arrow" to "down","Right arrow" to "right","Return (Enter)" to "enter")) {
                val offset=events().length()
                if(phase=="landscape keyboard dock arrow delivery" && key=="left") {
                    runOnMainSync {
                        val current=checkNotNull(resumedActivity)
                        val keyboard=keyboardView(current.window.decorView)
                        result.putString("landscape_arrow_before_click","windowFocus=${current.hasWindowFocus()} keyboardEnabled=${keyboard?.isEnabled} keyboardFocus=${keyboard?.hasFocus()}")
                    }
                    saveScreenshot("input-smoke-landscape-arrow-before.png")
                }
                click(awaitDockAction("Send $label"))
                waitUntil {inputBodies(offset).any {it.optString("key")==key}}
                val inputs=inputBodies(offset)
                check(inputs.size==1 && inputs.single().optString("type")=="key" && inputs.single().optString("key")==key) {
                    "Arrow sent a modifier, duplicate, or unrelated input"
                }
            }
        }
        val toggleOffset=events().length()
        click(awaitNode {it.contentDescription?.toString()=="Show arrow keys"})
        contained()
        check(inputBodies(toggleOffset).isEmpty()) {"Navigation toggle sent remote input"}
        arrowPresses()
        check(!keyboardShowing()) {"Arrow opened the keyboard"}
        saveScreenshot("input-smoke-arrow-keys.png",checkNotNull(resumedActivity))
        click(awaitNode {it.contentDescription?.toString()=="Hide shortcut dock"})
        click(awaitNode {it.contentDescription?.toString()=="Show shortcut dock"})
        awaitNode {it.contentDescription?.toString()=="Send Left arrow"}
        click(awaitNode {it.contentDescription?.toString()=="Show desktop shortcuts"})
        verifyMoveWindow(result)
        val keyboardOffset=events().length()
        click(awaitNode {it.contentDescription?.toString()=="Show keyboard"})
        waitUntil {keyboardShowing()}
        contained()
        click(awaitNode {it.contentDescription?.toString()=="Show arrow keys"})
        arrowPresses()
        check(keyboardShowing()) {"Arrow dismissed the keyboard"}
        val compositionOffset=events().length()
        runOnMainSync {
            val view=checkNotNull(keyboardView(checkNotNull(resumedActivity).window.decorView))
            check(view.hasFocus())
            val ime=checkNotNull(view.onCreateInputConnection(EditorInfo()))
            check(ime.setComposingText("pending-arrows",1))
        }
        check(inputBodies(compositionOffset).isEmpty()) {"Composing text was sent before commit"}
        click(awaitDockAction("Send Return (Enter)"))
        waitUntil {inputBodies(compositionOffset).size>=2}
        val composition=inputBodies(compositionOffset)
        check(composition.map {it.optString("type")}==listOf("text","key"))
        check(composition[0].optString("text")=="pending-arrows" && composition[1].optString("key")=="enter") {"Return overtook pending IME text"}
        check(keyboardShowing())
        result.putString("arrow_commits_composing_text_before_navigation","PASS")
        saveScreenshot("input-smoke-arrow-keys-ime.png",checkNotNull(resumedActivity))
        click(awaitNode {it.contentDescription?.toString()=="Show desktop shortcuts"})
        click(awaitNode {it.contentDescription?.toString()=="Hide keyboard"})
        waitUntil {!keyboardShowing()}
        check(inputBodies(keyboardOffset).map {it.optString("type")}==listOf("key","key","key","key","key","text","key")) {"Keyboard/navigation toggle sent unrelated input"}
        check(inputBodies(keyboardOffset).filter {it.optString("type")=="key"}.map {it.optString("key")}==listOf("left","up","down","right","enter","enter")) {"Arrow key sequence changed"}

        for((description,chord) in listOf(
            "Open terminal (Super plus Enter)" to "meta+enter",
            "Open a new browser window" to "open-browser",
            "Cycle workspace layout (Super plus L)" to "meta+l",
            "Close the focused window (Super plus W)" to "meta+w")) {
            scrollToDescription(description)
            val offset=events().length()
            click(awaitDockAction(description))
            fun delivered(body: JSONObject) = if (chord == "open-browser") body.optString("type") == "open-browser"
                else body.optString("key") == chord
            waitUntil {inputBodies(offset).any(::delivered)}
            check(inputBodies(offset).count(::delivered)==1)
            if (chord == "open-browser") check(inputBodies(offset).none { it.optString("type") == "key" }) {
                "Browser action injected a keyboard shortcut"
            }
        }
        check(!keyboardShowing())
        val strip=rect(awaitNode {it.contentDescription?.toString()=="Desktop shortcuts"})
        val scrollOffset=events().length()
        touchDrag(strip.right-24f,strip.exactCenterY(),strip.left+24f,strip.exactCenterY())
        SystemClock.sleep(200)
        check(inputBodies(scrollOffset).isEmpty()) {"Scrolling desktop buttons leaked input"}
        val desktopOffset=events().length()
        click(awaitScrollableNode {it.contentDescription?.toString()=="Focus desktop 10 (Super plus 0)"})
        waitUntil {inputBodies(desktopOffset).any {it.optString("key")=="meta+0"}}
        val prefs=targetContext.getSharedPreferences("omaremote",0)
        click(awaitNode {it.contentDescription?.toString()=="Show arrow keys"})
        // The previous workspace strip is scrolled to desktop10. Switching
        // must reveal every navigation key immediately, not reuse its scroll offset.
        for(label in listOf("Left arrow","Up arrow","Down arrow","Right arrow","Return (Enter)")) {
            val arrow=rect(awaitNode {it.contentDescription?.toString()=="Send $label" && it.isVisibleToUser})
            check(rect(checkNotNull(dockNode())).contains(arrow)) {"Arrow inherited desktop scroll position"}
        }
        val prior=checkNotNull(resumedActivity)
        runOnMainSync {prior.recreate()}
        waitUntil {resumedActivity!==prior && resumedActivity?.hasWindowFocus()==true && dockNode()!=null}
        awaitNode {it.contentDescription?.toString()=="Send Left arrow"}
        click(awaitNode {it.contentDescription?.toString()=="Show desktop shortcuts"})
        check(prefs.getBoolean("shortcut_tray_visible",false));contained()
        saveScreenshot("input-smoke-shortcut-tray.png",checkNotNull(resumedActivity))
        // Theme opens its picker without requesting the Android keyboard.
        val themeDescription="Open theme menu (Super plus Ctrl plus Shift plus Space)"
        scrollToDescription(themeDescription)
        val themeOffset=events().length()
        click(awaitScrollableNode {it.contentDescription?.toString()==themeDescription})
        waitUntil {inputBodies(themeOffset).any {it.optString("key")=="meta+ctrl+shift+space"}}
        SystemClock.sleep(700);contained()
        check(!keyboardShowing()) {"Theme shortcut opened the Android keyboard"}
        phase="landscape keyboard dock arrow delivery"
        val rotateDock=checkNotNull(resumedActivity).resources.configuration.orientation!=android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val previousDockWidth=desktopViewportBounds().width()
        runOnMainSync {checkNotNull(resumedActivity).requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
        waitUntil {resumedActivity?.resources?.configuration?.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE && dockNode()!=null &&
            (!rotateDock || desktopViewportBounds().width()!=previousDockWidth)}
        contained()
        val menuDescription="Open Omarchy menu (Super plus Space)"
        // Recreation resets the action strip to its first item.
        val menuOffset=events().length()
        click(awaitScrollableNode {it.contentDescription?.toString()==menuDescription})
        waitUntil {inputBodies(menuOffset).any {it.optString("key")=="meta+space"} && keyboardShowing()}
        contained()
        click(awaitNode {it.contentDescription?.toString()=="Show arrow keys"})
        awaitNode {it.contentDescription?.toString()=="Show desktop shortcuts"}
        contained()
        arrowPresses()
        check(keyboardShowing())
        saveScreenshot("input-smoke-arrow-keys-landscape.png",checkNotNull(resumedActivity))
        click(awaitNode {it.contentDescription?.toString()=="Show desktop shortcuts"})
        saveScreenshot("input-smoke-shortcut-tray-ime.png",checkNotNull(resumedActivity))
        uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        waitUntil {!keyboardShowing()}
        runOnMainSync {checkNotNull(resumedActivity).requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
        waitUntil {resumedActivity?.resources?.configuration?.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT && dockNode()!=null}
        contained()
        click(awaitNode {it.contentDescription?.toString()=="Hide shortcut dock"})
        waitUntil {dockNode()==null && !prefs.getBoolean("shortcut_tray_visible",true)}
        awaitNode {it.contentDescription?.toString()=="Show shortcut dock"}
        val handleBounds=composeLayoutBounds("Show shortcut dock")
        check(handleBounds.width()<=80*targetContext.resources.displayMetrics.density) {"Collapsed dock still occupies a full row"}
        check(findNode {it.contentDescription?.toString()=="Session controls"}==null) {"Controls row remained visible after collapse"}
        saveScreenshot("input-smoke-dock-collapsed.png",checkNotNull(resumedActivity))
        val restoreOffset=events().length()
        click(awaitNode {it.contentDescription?.toString()=="Show shortcut dock"})
        waitUntil {dockNode()!=null && prefs.getBoolean("shortcut_tray_visible",false)}
        check(inputBodies(restoreOffset).isEmpty()) {"Handle tap leaked remote input"}
        click(awaitNode {it.contentDescription?.toString()=="Hide shortcut dock"})
        waitUntil {dockNode()==null}
        enable()
        click(awaitNode {it.contentDescription?.toString()=="Hide shortcut dock"})
        waitUntil {dockNode()==null}
        val final=events()
        check((0 until final.length()).count {final.getJSONObject(it).optString("path")=="/media/start"}==starts) {"Dock rotation restarted media"}
        result.putString("arrow_keys_exact_dispatch_ime_rotation_recreation_hide_restore","PASS")
        result.putString("bottom_dock_shortcuts_theme_keyboard_rotation","PASS")
    }

    private fun awaitCustomShortcutsDismissed() {
        waitUntil {resumedActivity?.hasWindowFocus()==true &&
            findNode {it.contentDescription?.toString()=="Close custom shortcuts"}==null}
    }

    private fun closeCustomShortcuts() {
        click(awaitNode {it.contentDescription?.toString()=="Close custom shortcuts"})
        awaitCustomShortcutsDismissed()
    }

    private fun openCustomShortcuts() {
        if(resumedActivity?.hasWindowFocus()==false &&
            findNode {it.contentDescription?.toString()=="Close custom shortcuts"}!=null) return
        closeSessionPanel()
        findNode {it.contentDescription?.toString()=="Show shortcut dock"}?.let {click(it)}
        click(awaitNode {it.contentDescription?.toString()=="Custom shortcuts"})
        waitUntil {resumedActivity?.hasWindowFocus()==false &&
            findNode {it.contentDescription?.toString()=="Close custom shortcuts"}!=null}
    }

    private fun verifyCustomShortcuts(result: Bundle) {
        phase="custom shortcut create edit persist and delete"
        fun saveShortcut() {
            var save:AccessibilityNodeInfo?=null
            var geometry="Save not resolved"
            try {
                waitUntil {
                    val label=findNode {it.text?.toString()=="Save shortcut" && it.isVisibleToUser} ?: return@waitUntil false
                    var button:AccessibilityNodeInfo?=label
                    while(button!=null && button.actionList.none {it.id==AccessibilityNodeInfo.ACTION_CLICK})button=button.parent
                    val target=button ?: return@waitUntil false
                    if(!target.refresh() || !target.isVisibleToUser || !target.isEnabled)return@waitUntil false
                    val bounds=Rect().also {target.getBoundsInScreen(it)}
                    if(bounds.isEmpty)return@waitUntil false
                    geometry="Save target=$bounds"
                    val covered=uiAutomation.windows.filter {it.type==AccessibilityWindowInfo.TYPE_INPUT_METHOD}.any {window ->
                        val keyboard=Rect().also {window.getBoundsInScreen(it)}
                        geometry+=" keyboard=$keyboard"
                        Rect.intersects(bounds,keyboard)
                    }
                    if(covered)return@waitUntil false
                    if(!label.refresh() || label.text?.toString()!="Save shortcut" || !label.isVisibleToUser)return@waitUntil false
                    save=label
                    true
                }
            } catch(error:Throwable) {
                // Dialog and IME are separate windows; Activity PixelCopy omits them.
                runCatching {saveScreenshot("input-smoke-shortcut-editor-unreachable.png")}
                throw IllegalStateException("Shortcut Save unreachable: $geometry",error)
            }
            saveScreenshot("input-smoke-shortcut-editor-before-save.png")
            click(checkNotNull(save))
        }
        fun field(description: String, value: String) {
            val tag=if(description=="Custom shortcut name") "custom-shortcut-name" else "custom-shortcut-keys"
            val node=awaitScrollableNode {it.isEditable && it.viewIdResourceName?.endsWith(tag)==true}
            check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value)
            }))
        }
        val defaultOffset=events().length()
        openCustomShortcuts()
        click(awaitScrollableNode {it.contentDescription?.toString()=="Send custom shortcut Keybindings"})
        waitUntil {inputBodies(defaultOffset).any {it.optString("key")=="meta+k"}}
        awaitCustomShortcutsDismissed()
        check(!keyboardShowing())
        openCustomShortcuts()
        click(awaitScrollableNode {it.contentDescription?.toString()=="Edit custom shortcut Keybindings"})
        click(awaitScrollableNode {it.text?.toString()=="Delete shortcut"})
        closeCustomShortcuts()
        openCustomShortcuts()
        check(findNode {it.contentDescription?.toString()=="Send custom shortcut Keybindings"}==null) {"Deleted default was recreated"}
        closeCustomShortcuts()
        result.putString("fresh_keybindings_default_send_delete_no_reseed","PASS")
        val pickerOffset=events().length()
        openCustomShortcuts()
        hardwareKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))
        hardwareKey(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A))
        SystemClock.sleep(150)
        check(inputBodies(pickerOffset).isEmpty()) {"Custom picker leaked remote input"}
        click(awaitScrollableNode {it.text?.toString()=="Add custom shortcut"})
        saveShortcut()
        awaitScrollableNode {it.text?.toString()=="Use a name of 1–40 characters."}
        field("Custom shortcut name","Activity test")
        field("Custom shortcut keys","Super + Ctrl + T")
        saveShortcut()
        awaitScrollableNode {it.contentDescription?.toString()=="Send custom shortcut Activity test"}
        repeat(3) {
            val activity=checkNotNull(resumedActivity)
            runOnMainSync {activity.recreate()}
            waitUntil {resumedActivity!==activity && resumedActivity?.hasWindowFocus()==true}
            openCustomShortcuts()
            awaitScrollableNode {it.contentDescription?.toString()=="Send custom shortcut Activity test"}
        }
        result.putString("custom_shortcut_recreation_focus_cycles","3 PASS")
        val offset=events().length()
        click(awaitScrollableNode {it.contentDescription?.toString()=="Send custom shortcut Activity test"})
        waitUntil {inputBodies(offset).any {it.optString("key")=="meta+ctrl+t"}}
        check(inputBodies(offset).count {it.optString("key")=="meta+ctrl+t"}==1)
        awaitCustomShortcutsDismissed()
        openCustomShortcuts()
        click(awaitScrollableNode {it.contentDescription?.toString()=="Edit custom shortcut Activity test"})
        field("Custom shortcut name","Terminal test")
        field("Custom shortcut keys","Super + Enter")
        saveShortcut()
        awaitScrollableNode {it.contentDescription?.toString()=="Send custom shortcut Terminal test"}
        saveScreenshot("input-smoke-custom-shortcuts.png")
        val editedOffset=events().length()
        click(awaitScrollableNode {it.contentDescription?.toString()=="Send custom shortcut Terminal test"})
        waitUntil {inputBodies(editedOffset).any {it.optString("key")=="meta+enter"}}
        check(!keyboardShowing()) {"Custom shortcut opened Android keyboard"}
        awaitCustomShortcutsDismissed()
        openCustomShortcuts()
        click(awaitScrollableNode {it.contentDescription?.toString()=="Edit custom shortcut Terminal test"})
        click(awaitScrollableNode {it.text?.toString()=="Delete shortcut"})
        val preferences=targetContext.getSharedPreferences("omaremote",0)
        waitUntil {JSONObject(preferences.getString("custom_shortcuts_v1","{}")!!).getJSONArray("items").length()==0}
        check(findNode {it.contentDescription?.toString()=="Send custom shortcut Terminal test"}==null)
        closeCustomShortcuts()
        result.putString("custom_shortcuts_create_edit_persist_delete","PASS")
    }

    private fun verifyTerminalCleanupFailure(result: Bundle, activity: Activity) {
        phase="terminal close failure is retained before Retry"
        val model=MainActivity::class.java.getDeclaredField("model").apply {isAccessible=true}.get(activity)
        fun refusal(enabled:Boolean) {
            val request=openObserver("/test/lock-refusal").apply {
                requestMethod="POST";doOutput=true;connectTimeout=2000;readTimeout=2000
            }
            try {
                request.outputStream.use {it.write("{\"enabled\":$enabled}".toByteArray())}
                check(request.responseCode==204)
            } finally {request.disconnect()}
        }
        fun lockAttempts():Int {
            val request=openObserver("/test/lock-attempts").apply {connectTimeout=2000;readTimeout=2000}
            return try {check(request.responseCode==200);JSONObject(request.inputStream.bufferedReader().use {it.readText()}).getInt("attempts")}
                finally {request.disconnect()}
        }
        val before=fixtureRequestCount("login-requests")
        val attempts=lockAttempts()
        val offset=events().length()
        val type=Class.forName("io.omaremote.android.DesktopStream")
        val stream=type.getDeclaredField("INSTANCE").apply {isAccessible=true}.get(null)
        val closing=type.getDeclaredMethod("isClosing").apply {isAccessible=true}
        val generation=type.getDeclaredMethod("currentGeneration").apply {isAccessible=true}
        refusal(true)
        try {
            runOnMainSync {
                val video=model.javaClass.getDeclaredMethod("getRealtime").apply {isAccessible=true}.invoke(model) as RealtimeDesktop
                // Inject a non-retryable transport failure at the existing boundary;
                // run the actual terminal handler and real host lock/close request.
                RealtimeDesktop::class.java.getDeclaredMethod("fail",Exception::class.java).apply {isAccessible=true}
                    .invoke(video,HostIdentityChanged())
            }
            awaitNode {it.contentDescription?.toString()=="Retry"}
            waitUntil {lockAttempts()>attempts}
            waitUntil {closing.invoke(stream)==false && generation.invoke(stream)==null}
            click(awaitNode {it.contentDescription?.toString()=="Retry"})
            awaitNode {it.text?.toString()=="Your desktops"}
            check(fixtureRequestCount("login-requests")==before) {"Retry started authentication without confirmed cleanup"}
            awaitNode {it.text?.toString()?.startsWith("Disconnect unconfirmed.")==true}
            click(awaitScrollableNode {it.text?.toString()=="Connect"})
            awaitNode {it.text?.toString()?.startsWith("Disconnect unconfirmed.")==true}
            check(fixtureRequestCount("login-requests")==before) {"Connect submitted credentials before host recovery"}
            result.putString("connect_and_retry_block_authentication_until_cleanup_confirmed","PASS")
            result.putString("terminal_cleanup_failure_blocks_automatic_authentication","PASS")
            phase="Settings and Back remain usable after an unconfirmed Retry"
            click(awaitNode {it.text?.toString()=="Settings"})
            awaitNode {it.text?.toString()=="Appearance"}
            click(awaitNode {it.text?.toString()=="Back"})
            awaitNode {it.text?.toString()=="Your desktops"}
            check(fixtureRequestCount("login-requests")==before) {"Settings navigation unexpectedly started authentication"}
            result.putString("settings_back_after_failed_retry_preserves_safe_recovery","PASS")
        } finally {refusal(false)}
        waitUntil {
            val observed=events()
            (offset until observed.length()).any {observed.getJSONObject(it).optString("path")=="/session/close"}
        }
        // A separate explicit Connect remains available after host recovery.
        click(awaitScrollableNode {it.text?.toString()=="Connect"})
        awaitNode {it.contentDescription?.toString()=="Remote desktop session"}
        openSessionControls()
        awaitNode {it.text?.toString()=="Live desktop"}
        click(awaitScrollableNode {it.text?.toString()=="Disconnect & lock"})
        awaitNode {it.text?.toString()=="Your desktops"}
        awaitNode {it.text?.toString()=="Disconnected"}
        result.putString("explicit_connect_after_host_recovery","PASS")
    }

    private fun verifyBackgroundFailure(result:Bundle,activity:Activity) {
        phase="failed background media never starts a replacement"
        val field=MainActivity::class.java.getDeclaredField("model").apply {isAccessible=true}
        val model=field.get(activity)
        val video=model.javaClass.getDeclaredMethod("getRealtime").apply {isAccessible=true}.invoke(model) as RealtimeDesktop
        val startsBefore=fixtureRequestCount("media-start-requests")
        val authBefore=fixtureRequestCount("login-requests")
        uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        waitUntil {(activity as androidx.lifecycle.LifecycleOwner).lifecycle.currentState==androidx.lifecycle.Lifecycle.State.CREATED}
        runOnMainSync {
            RealtimeDesktop::class.java.getDeclaredMethod("fail",Exception::class.java).apply {isAccessible=true}
                .invoke(video,java.net.SocketTimeoutException("synthetic background failure"))
        }
        waitUntil {var status="";runOnMainSync {status=model.javaClass.getDeclaredMethod("getStatus").apply {isAccessible=true}.invoke(model) as String};status=="Disconnected in background"}
        SystemClock.sleep(2200)
        check(fixtureRequestCount("media-start-requests")==startsBefore) {"Replacement media started while hidden"}
        check(fixtureRequestCount("login-requests")==authBefore) {"Background failure started authentication"}
        runOnMainSync {targetContext.startActivity(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))}
        awaitNode {it.text?.toString()=="Your desktops"}
        check(fixtureRequestCount("login-requests")==authBefore)
        click(awaitScrollableNode {it.text?.toString()=="Connect"})
        awaitNode {it.contentDescription?.toString()=="Remote desktop session"}
        openSessionControls();awaitNode {it.text?.toString()=="Live desktop"}
        // A recovery callback can be pending while the app is still visible.
        // Exercise the actual model disconnect, not just a separate gate copy.
        lateinit var gate:ConnectionAttemptGate
        var pendingRecovery=0L
        runOnMainSync {
            gate=model.javaClass.getDeclaredMethod("getConnectionAttempts").apply {isAccessible=true}.invoke(model) as ConnectionAttemptGate
            pendingRecovery=gate.begin()
            model.javaClass.getDeclaredMethod("setRegistering",Boolean::class.javaPrimitiveType).apply {isAccessible=true}.invoke(model,true)
        }
        click(awaitScrollableNode {it.text?.toString()=="Disconnect & lock"})
        awaitNode {it.text?.toString()=="Disconnected"}
        check(!gate.accepts(pendingRecovery)) {"Explicit disconnect left recovery eligible to authenticate"}
        runOnMainSync {check(model.javaClass.getDeclaredMethod("getRegistering").apply {isAccessible=true}.invoke(model)==false)}
        result.putString("explicit_disconnect_invalidates_pending_recovery","PASS")
        result.putString("background_failure_no_replacement_or_authentication_manual_recovery","PASS")
    }
    private fun verifyNativeRejections(result:Bundle) {
        val type=Class.forName("io.omaremote.android.DesktopStream")
        val stream=type.getDeclaredField("INSTANCE").apply {isAccessible=true}.get(null)
        fun method(name:String,vararg types:Class<*>)=type.getDeclaredMethod(name,*types).apply {isAccessible=true}
        val current=method("currentGeneration")
        val needs=method("needsCleanup",String::class.java,String::class.java)
        val launch=Class.forName("io.omaremote.android.MainActivityKt").declaredMethods.single {it.name=="startDesktopSession"}.apply {isAccessible=true}
        val address="127.0.0.1:47991"
        data class Case(val name:String,val replies:List<Pair<Int,String>>,val fenced:Boolean=false)
        for(case in listOf(
            Case("earlier unknown then locked",listOf(503 to "unknown",423 to "linux_login_required"),true),
            Case("initial auth rejection",listOf(401 to "unauthorized")),
            Case("initial forbidden rejection",listOf(403 to "forbidden")),
            Case("initial locked rejection",listOf(423 to "linux_login_required")),
        )) {
            phase="native rejection: ${case.name}"
            val connection=HostTransport.open(address,"/test/media-rejections",pin).apply {
                connectTimeout=2000;readTimeout=2000;requestMethod="POST";doOutput=true
                setRequestProperty("Authorization","Bearer "+"a".repeat(48))
            }
            try {
                val body=JSONObject().put("responses",JSONArray().also {rows->case.replies.forEach {(status,code)->rows.put(JSONObject().put("status",status).put("code",code))}})
                connection.outputStream.use {it.write(body.toString().toByteArray())}
                check(connection.responseCode==204)
            } finally {connection.disconnect()}
            val signIns=java.util.concurrent.atomic.AtomicInteger()
            val signInCompleted=CountDownLatch(1)
            val budget=SignInRefreshBudget()
            runOnMainSync {
                val signIn:()->Unit={signIns.incrementAndGet();signInCompleted.countDown();Unit}
                val video:(RealtimeDesktop?)->Unit={}
                val visible:()->Boolean={true}
                val hidden:()->Unit={error("Unexpected hidden callback")}
                val ready:(RealtimeDesktop)->Unit={error("Rejected media became live")}
                val changed:(String,Bitmap?)->Unit={_,image->image?.recycle();Unit}
                launch.invoke(null,targetContext,address,"a".repeat(48),pin,budget,signIn,video,VideoQuality.AUTOMATIC,visible,hidden,ready,changed)
            }
            waitUntil {current.invoke(stream)==null}
            if(!case.fenced)check(signInCompleted.await(15,java.util.concurrent.TimeUnit.SECONDS)) {"Expected native sign-in callback did not complete"}
            runOnMainSync {} // Drain the closing callback before asserting no sign-in.
            check(signIns.get()==if(case.fenced)0 else 1) {"Wrong native sign-in refresh count for ${case.name}"}
            check(needs.invoke(stream,address,pin)==case.fenced) {"Wrong native cleanup fence for ${case.name}"}
            if(case.fenced) {
                click(awaitScrollableNode {it.text?.toString()=="Connect"})
                awaitNode {it.text?.toString()?.startsWith("Disconnect unconfirmed.")==true}
                runOnMainSync {
                    @Suppress("UNCHECKED_CAST")
                    val fence=type.getDeclaredField("failedCleanup").apply {isAccessible=true}.get(stream) as FailedSessionCleanup<Any,Any>
                    val key=method("hostKey",String::class.java,String::class.java).invoke(stream,address,pin)
                    fence.confirm(key,checkNotNull(fence.target(key))) // Synthetic uncertainty only.
                }
            }
        }
        result.putString("native_rejection_refresh_and_prior_uncertainty","4 PASS")
    }

    private fun verifyLegacyRejections(result:Bundle) {
        val type=Class.forName("io.omaremote.android.DesktopStream")
        val stream=type.getDeclaredField("INSTANCE").apply {isAccessible=true}.get(null)
        fun method(name:String,vararg types:Class<*>)=type.getDeclaredMethod(name,*types).apply {isAccessible=true}
        val current=method("currentGeneration")
        val needs=method("needsCleanup",String::class.java,String::class.java)
        val address="127.0.0.1:47991"
        val begin=method("begin",String::class.java,String::class.java,String::class.java,String::class.java,Boolean::class.javaPrimitiveType!!)
        val launch=Class.forName("io.omaremote.android.MainActivityKt").declaredMethods.single {it.name=="startFrameLoop"}.apply {isAccessible=true}
        fun configure(responses:List<Pair<Int,String>>) {
            val value=JSONObject().put("responses",JSONArray().also { rows ->
                responses.forEach {(status,code)->rows.put(JSONObject().put("status",status).put("code",code))}
            })
            val connection=HostTransport.open(address,"/test/stream-rejections",pin).apply {
                connectTimeout=2000;readTimeout=2000;requestMethod="POST";doOutput=true
                setRequestProperty("Authorization","Bearer "+"a".repeat(48))
            }
            try {connection.outputStream.use {it.write(value.toString().toByteArray())};check(connection.responseCode==204)}
            finally {connection.disconnect()}
        }
        data class Case(val name:String,val replies:List<Pair<Int,String>>,val uncertain:Boolean=false,
                        val accepted:Boolean=false,val refresh:Boolean=false,val background:Boolean=false,val fenced:Boolean=false)
        val cases=listOf(
            Case("not current",listOf(409 to "session_not_current")),
            Case("recovering retries",List(3) {409 to "session_recovering"}),
            Case("missing desktop",listOf(503 to "desktop_no_active_session")),
            Case("state unavailable",listOf(503 to "desktop_state_unavailable")),
            Case("exhausted sign-in budget",listOf(423 to "linux_login_required")),
            Case("available sign-in refresh",listOf(423 to "linux_login_required"),refresh=true),
            Case("background rejection",listOf(409 to "session_not_current"),background=true),
            Case("earlier ambiguous media",listOf(409 to "session_not_current"),uncertain=true,fenced=true),
            Case("earlier ambiguous legacy reply",listOf(503 to "unknown",409 to "session_not_current"),fenced=true),
            Case("missing lease acknowledgement",listOf(200 to "synthetic_missing_lease"),fenced=true),
            Case("accepted lease retained",listOf(409 to "session_not_current"),accepted=true,fenced=true),
        )
        for(case in cases) {
            phase="legacy rejection: ${case.name}"
            configure(case.replies)
            val budget=SignInRefreshBudget()
            if(!case.refresh)check(budget.tryRefresh(401,""))
            val signIns=java.util.concurrent.atomic.AtomicInteger()
            val signInCompleted=CountDownLatch(1)
            val background=java.util.concurrent.atomic.AtomicInteger()
            runOnMainSync {
                val epoch=begin.invoke(stream,address,"a".repeat(48),pin,null,true) as Long
                if(case.accepted) {
                    check(method("setLease",Long::class.javaPrimitiveType!!,String::class.java).invoke(stream,epoch,"b".repeat(48))==true)
                    budget.acceptedLease("b".repeat(48))
                }
                val signIn:()->Unit={signIns.incrementAndGet();signInCompleted.countDown();Unit}
                val visible:()->Boolean={!case.background}
                val hidden:()->Unit={
                    background.incrementAndGet()
                    val done:(Result<Unit>)->Unit={}
                    method("disconnect",Boolean::class.javaPrimitiveType!!,Function1::class.java).invoke(stream,true,done)
                    Unit
                }
                val changed:(String,Bitmap?)->Unit={_,image->image?.recycle();Unit}
                val args=mutableListOf<Any?>(address,"a".repeat(48),pin,budget,signIn,epoch,visible,hidden,changed)
                // The retained pre-fix APK lacks the final proof argument. Run
                // the same first rejection assertion there as a negative control.
                if(launch.parameterCount==10)args.add(case.uncertain) else check(launch.parameterCount==9)
                launch.invoke(null,*args.toTypedArray())
            }
            waitUntil {current.invoke(stream)==null}
            check(needs.invoke(stream,address,pin)==case.fenced) {"Wrong cleanup fence for ${case.name}"}
            if(case.refresh)check(signInCompleted.await(15,java.util.concurrent.TimeUnit.SECONDS)) {"Expected legacy sign-in callback did not complete"}
            runOnMainSync {} // Generation clearing can precede the callback.
            check(signIns.get()==if(case.refresh)1 else 0) {"Wrong sign-in refresh count for ${case.name}"}
            check(background.get()==if(case.background)1 else 0)
            if(case.fenced)runOnMainSync {
                @Suppress("UNCHECKED_CAST")
                val fence=type.getDeclaredField("failedCleanup").apply {isAccessible=true}.get(stream) as FailedSessionCleanup<Any,Any>
                val key=method("hostKey",String::class.java,String::class.java).invoke(stream,address,pin)
                fence.confirm(key,checkNotNull(fence.target(key))) // Only synthetic injected uncertainty.
            }
        }
        result.putString("legacy_rejection_policy_actual_http_and_production_teardown","11 PASS")
        phase="legacy UI Retry recovers without process restart"
        configure(listOf(409 to "session_not_current"))
        click(awaitScrollableNode {it.text?.toString()=="Connect"})
        awaitNode {it.contentDescription?.toString()=="Retry"}
        waitUntil {current.invoke(stream)==null}
        check(needs.invoke(stream,address,pin)==false)
        configure(emptyList())
        click(awaitNode {it.contentDescription?.toString()=="Retry"})
        openSessionControls();awaitNode {it.text?.toString()=="Live desktop"}
        click(awaitScrollableNode {it.text?.toString()=="Disconnect & lock"})
        awaitNode {it.text?.toString()=="Disconnected"}
        result.putString("legacy_retry_after_prelease_rejection_without_restart","PASS")
    }

    private fun verifyUnknownStartupFence(result:Bundle) {
        // Inject the lost-start-reply boundary without submitting a media start:
        // exercise the production cancellation/terminal teardown and actual UI
        // recovery gate. All credentials/endpoints belong to this fixture.
        val type=Class.forName("io.omaremote.android.DesktopStream")
        val stream=type.getDeclaredField("INSTANCE").apply {isAccessible=true}.get(null)
        fun method(name:String,vararg types:Class<*>)=type.getDeclaredMethod(name,*types).apply {isAccessible=true}
        val address="127.0.0.1:47991"
        val begin=method("begin",String::class.java,String::class.java,String::class.java,String::class.java,Boolean::class.javaPrimitiveType!!)
        val attach=method("attachRealtime",Long::class.javaPrimitiveType!!,RealtimeDesktop::class.java)
        val current=method("currentGeneration")
        val needs=method("needsCleanup",String::class.java,String::class.java)
        val authBefore=fixtureRequestCount("login-requests")
        val startsBefore=fixtureRequestCount("media-start-requests")
        for(terminal in listOf(false,true)) {
            phase=if(terminal)"unknown startup terminal teardown remains fenced" else "unknown startup cancellation remains fenced"
            runOnMainSync {
                val epoch=begin.invoke(stream,address,"a".repeat(48),pin,null,true) as Long
                val pending=RealtimeDesktop(targetContext,address,"a".repeat(48),pin,
                    isCurrent={true},onLease={false},onSurface={},onReady={},onInterrupted={},onFailure={})
                val cancellation=RealtimeDesktop::class.java.getDeclaredField("cancellation").apply {isAccessible=true}.get(pending) as PendingSessionClose
                cancellation.requestStarted()
                cancellation.finish(null) // The start may exist; its reply was lost.
                check(attach.invoke(stream,epoch,pending)==true)
                if(terminal)method("stopWithExitPolicy").invoke(stream)
                else {
                    val done:(Result<Unit>)->Unit={check(it.isFailure)}
                    method("disconnect",Boolean::class.javaPrimitiveType!!,Function1::class.java).invoke(stream,true,done)
                }
            }
            waitUntil {current.invoke(stream)==null}
            check(needs.invoke(stream,address,pin)==true) {"Unknown startup cleanup disappeared during teardown"}
            click(awaitScrollableNode {it.text?.toString()=="Connect"})
            awaitNode {it.text?.toString()?.startsWith("Disconnect unconfirmed.")==true}
            check(fixtureRequestCount("login-requests")==authBefore) {"Unknown startup fence allowed new authentication"}
            check(fixtureRequestCount("media-start-requests")==startsBefore) {"Unknown startup fence allowed replacement media"}
            // Remove only the injected synthetic uncertainty so the next case
            // starts clean. This is test teardown, never a recovery assertion.
            runOnMainSync {
                @Suppress("UNCHECKED_CAST")
                val fence=type.getDeclaredField("failedCleanup").apply {isAccessible=true}.get(stream) as FailedSessionCleanup<Any,Any>
                val key=method("hostKey",String::class.java,String::class.java).invoke(stream,address,pin)
                fence.confirm(key,checkNotNull(fence.target(key)))
            }
        }
        result.putString("unknown_startup_cancel_and_terminal_fence_block_new_authentication","PASS")
    }

    private fun fixtureRequestCount(name:String):Int {
        val connection=openObserver("/test/$name").apply {connectTimeout=2000;readTimeout=2000}
        return try {check(connection.responseCode==200);JSONObject(connection.inputStream.bufferedReader().use {it.readText()}).getInt("requests")}
        finally {connection.disconnect()}
    }

    private fun closeRequestCount()=fixtureRequestCount("close-requests")

    private fun verifyJoiningDisconnect(result: Bundle, activity: Activity) {
        phase="Back joins a pending authenticated close"
        val offset=events().length()
        val requestsBefore=closeRequestCount()
        val completed=java.util.concurrent.atomic.AtomicInteger()
        val outcome=java.util.concurrent.atomic.AtomicReference<Result<Unit>?>(null)
        val callback:(Result<Unit>)->Unit={ value -> outcome.set(value);completed.incrementAndGet() }
        val type=Class.forName("io.omaremote.android.DesktopStream")
        val stream=type.getDeclaredField("INSTANCE").apply {isAccessible=true}.get(null)
        val disconnect=type.getDeclaredMethod("disconnect",Boolean::class.javaPrimitiveType,Function1::class.java).apply {isAccessible=true}
        val closing=type.getDeclaredMethod("isClosing").apply {isAccessible=true}
        runOnMainSync {
            // Exercise the real production close, then the real Back handler in
            // the same main-loop turn, before its asynchronous ACK can deliver.
            disconnect.invoke(stream,true,callback)
            check(closing.invoke(stream)==true) {"Close completed before a caller could join"}
            (activity as MainActivity).onBackPressedDispatcher.onBackPressed()
        }
        waitUntil {completed.get()==1}
        check(outcome.get()?.isSuccess==true) {"Host close was not confirmed"}
        awaitNode {it.text?.toString()=="Your desktops"}
        awaitNode {it.text?.toString()=="Disconnected"}
        check(closeRequestCount()-requestsBefore==1) {
            "Joining Back must not duplicate host close/lock"
        }
        check(inputBodies(offset).none {it.optString("type")!="release-buttons"}) {"Disconnect injected remote input"}
        result.putString("pending_disconnect_back_completion_once","PASS")
    }

    private fun verifyLocalZoom(result:Bundle,layouts:()->List<JSONObject>,bounds:()->Rect,
                                openMenu:()->Unit,closeMenu:()->Unit) {
        phase="client-only pinch zoom and transformed direct input"
        check(desktopZoomPercent()==100)
        val frame=bounds();val cx=frame.exactCenterX();val cy=frame.exactCenterY()
        val layoutCount=layouts().size
        saveScreenshot("input-smoke-zoom-fit.png",checkNotNull(resumedActivity))
        val offset=events().length()
        pinchGesture(cx,cy,80f,220f)
        waitUntil {desktopZoomPercent()>=150}
        val percent=desktopZoomPercent()
        check(percent in 150..1600)
        SystemClock.sleep(400)
        check(inputBodies(offset).isEmpty()) {"Pinch leaked remote input: ${inputBodies(offset)}"}
        check(layouts().size==layoutCount) {"Local zoom resized the host"}
        saveScreenshot("input-smoke-zoom-magnified.png",checkNotNull(resumedActivity))
        openMenu();click(awaitScrollableNode {it.text?.toString()=="Direct touch"});closeMenu()
        val directOffset=events().length()
        val tapX=cx+frame.width()*.18f
        touch(tapX,cy)
        waitUntil {inputBodies(directOffset).any {it.optString("type")=="tap"}}
        val actual=inputBodies(directOffset).first {it.optString("type")=="tap"}
        val observed=events()
        val stream=(0 until observed.length()).map {observed.getJSONObject(it)}.last {it.optString("path")=="/media/start"}.getJSONObject("body")
        val baseScale=minOf(frame.width().toFloat()/stream.getInt("width"),frame.height().toFloat()/stream.getInt("height"))
        val expectedX=stream.getInt("width")/2f+(tapX-cx)/(baseScale*percent/100f)
        check(kotlin.math.abs(actual.getInt("x")-expectedX)<9) {"Zoomed touch mapped to ${actual.getInt("x")}, expected $expectedX"}
        val mouseOffset=events().length();val mouseDown=SystemClock.uptimeMillis()
        mouse(MotionEvent.ACTION_HOVER_MOVE,tapX,cy,0,mouseDown)
        mouse(MotionEvent.ACTION_DOWN,tapX,cy,1,mouseDown)
        mouse(MotionEvent.ACTION_UP,tapX,cy,0,mouseDown)
        waitUntil {inputBodies(mouseOffset).any {it.optString("type")=="pointer" && it.optInt("buttons")==1}}
        val mousePoint=inputBodies(mouseOffset).first {it.optString("type")=="pointer" && it.optInt("buttons")==1}
        check(kotlin.math.abs(mousePoint.getInt("x")-expectedX)<9) {"Zoomed hardware pointer mapped incorrectly"}
        val previous=checkNotNull(resumedActivity)
        runOnMainSync {previous.recreate()}
        waitUntil {resumedActivity!==previous && resumedActivity?.isDestroyed==false}
        waitUntil {desktopZoomPercent()==percent}
        check(layouts().size==layoutCount) {"Recreating zoomed activity resized host"}
        phase="client pinch pan, scrolling and accessible reset"
        val fresh=bounds();val panOffset=events().length()
        pinchGesture(fresh.exactCenterX(),fresh.exactCenterY(),80f,120f,panX=70f,panY=60f)
        SystemClock.sleep(300)
        check(inputBodies(panOffset).isEmpty()) {"Pinch/pan leaked remote input"}
        check(desktopZoomPercent()<=1600 && layouts().size==layoutCount)
        saveScreenshot("input-smoke-zoom-panned.png",checkNotNull(resumedActivity))
        openMenu();click(awaitScrollableNode {it.text?.toString()=="Trackpad"});closeMenu()
        val beforeScroll=events().length();val beforePercent=desktopZoomPercent()
        fingerGesture(listOf(cx-20f to cy,cx+20f to cy),dy=110f)
        waitUntil {inputBodies(beforeScroll).any {it.optString("type")=="scroll"}}
        check(desktopZoomPercent()==beforePercent) {"Two-finger scroll changed zoom"}
        val rightOffset=events().length()
        fingerGesture(listOf(cx-20f to cy,cx+20f to cy))
        waitUntil {inputBodies(rightOffset).any {it.optString("type")=="pointer" && it.optInt("buttons")==2}}
        check(desktopZoomPercent()==beforePercent) {"Two-finger right-click changed zoom"}
        phase="zoomed viewport follows trackpad and hardware pointer"
        val beforeFollow=currentZoomTransform()
        repeat(4) { fingerGesture(listOf(cx-100f to cy-100f),dx=240f,dy=200f) }
        waitUntil {currentZoomTransform().translation != beforeFollow.translation}
        val followed=currentZoomTransform()
        check(followed.scale==beforeFollow.scale) {"Pointer following changed magnification"}
        saveScreenshot("input-smoke-zoom-follow-trackpad.png",checkNotNull(resumedActivity))
        val hardwareAt=SystemClock.uptimeMillis()
        mouse(MotionEvent.ACTION_HOVER_MOVE,cx,cy,0,hardwareAt)
        SystemClock.sleep(100)
        val hardwareBefore=currentZoomTransform()
        val edgeX=fresh.right-fresh.width()*.06f
        val edgeY=fresh.top+fresh.height()*.06f
        val followOffset=events().length()
        mouse(MotionEvent.ACTION_HOVER_MOVE,edgeX,edgeY,0,hardwareAt)
        waitUntil {currentZoomTransform().translation != hardwareBefore.translation}
        waitUntil {inputBodies(followOffset).any {it.optString("type")=="pointer"}}
        val stationary=currentZoomTransform()
        val moved=inputBodies(followOffset).last {it.optString("type")=="pointer"}
        val clickOffset=events().length()
        mouse(MotionEvent.ACTION_DOWN,edgeX,edgeY,1,hardwareAt)
        mouse(MotionEvent.ACTION_UP,edgeX,edgeY,0,hardwareAt)
        waitUntil {inputBodies(clickOffset).any {it.optString("type")=="pointer" && it.optInt("buttons")==1}}
        val clicked=inputBodies(clickOffset).first {it.optString("type")=="pointer" && it.optInt("buttons")==1}
        check(clicked.getInt("x")==moved.getInt("x") && clicked.getInt("y")==moved.getInt("y")) {"Stationary click jumped after edge following"}
        check(currentZoomTransform()==stationary) {"Stationary click panned view"}
        check(layouts().size==layoutCount) {"Pointer following resized host"}
        mouse(MotionEvent.ACTION_HOVER_MOVE,edgeX+1f,edgeY,0,hardwareAt)
        val smallStep=currentZoomTransform()
        check(kotlin.math.abs(smallStep.translation.x-stationary.translation.x)<=stationary.scale-1f+.1f) {"Small mouse movement jumped viewport"}
        check(smallStep.translation.y==stationary.translation.y)
        mouse(MotionEvent.ACTION_HOVER_MOVE,edgeX,edgeY,0,hardwareAt)
        check(currentZoomTransform()==smallStep) {"Inward mouse motion panned viewport"}
        saveScreenshot("input-smoke-zoom-follow-mouse.png",checkNotNull(resumedActivity))
        if(arguments.getString("shared_zoom")=="true") {
            phase="physical cursor telemetry follows without injecting input"
            SystemClock.sleep(750)
            val beforeExternal=currentZoomTransform()
            val inputOffset=events().length()
            val request=openObserver("/test/cursor").apply {
                requestMethod="POST";doOutput=true;connectTimeout=2000;readTimeout=2000
            }
            try {
                request.outputStream.use {it.write("{\"x\":0,\"y\":0}".toByteArray())}
                check(request.responseCode==204)
            } finally {request.disconnect()}
            waitUntil {currentZoomTransform().translation!=beforeExternal.translation}
            val settled=currentZoomTransform()
            SystemClock.sleep(600)
            check(currentZoomTransform()==settled) {"Stationary host cursor continued panning"}
            check(inputBodies(inputOffset).isEmpty()) {"Host cursor tracking injected remote input"}
            result.putString("physical_cursor_follow_read_only_stationary_stability","PASS")
            phase="cursor following resumes after settings close without a new cursor event"
            openMenu()
            val covered=currentZoomTransform()
            val previousCursor=currentCursorPosition()
            // This endpoint takes host logical coordinates; currentCursorPosition
            // reports encoded-frame coordinates. Require ingestion, not equality
            // across these two coordinate spaces.
            val hostPoint=stream.getInt("width")-1 to stream.getInt("height")-1
            val coveredRequest=openObserver("/test/cursor").apply {
                requestMethod="POST";doOutput=true;connectTimeout=2000;readTimeout=2000
            }
            try {
                coveredRequest.outputStream.use {it.write("{\"x\":${hostPoint.first},\"y\":${hostPoint.second}}".toByteArray())}
                check(coveredRequest.responseCode==204)
            } finally {coveredRequest.disconnect()}
            waitUntil {currentCursorPosition()!=previousCursor}
            check(currentZoomTransform()==covered) {"Host cursor moved the view under settings"}
            closeMenu()
            waitUntil {currentZoomTransform().translation!=covered.translation}
            check(inputBodies(inputOffset).isEmpty()) {"Resuming cursor following injected remote input"}
            result.putString("physical_cursor_follow_resumes_after_settings","PASS")
        }
        result.putString("client_zoom_pointer_follow_trackpad_mouse_click","PASS")
        val resetOffset=events().length()
        repeat(2) {pinchGesture(fresh.exactCenterX(),fresh.exactCenterY(),220f,40f)}
        check(inputBodies(resetOffset).isEmpty()) {"Pinching out leaked remote input"}
        waitUntil {desktopZoomPercent()==100}
        saveScreenshot("input-smoke-zoom-reset.png",checkNotNull(resumedActivity))
        check(layouts().size==layoutCount)
        openMenu()
        awaitNode {it.contentDescription?.toString()=="Help & gestures"}
        saveScreenshot("input-smoke-pinch-controls.png",checkNotNull(resumedActivity))
        check(findNode {it.text?.toString()=="Desktop scaling" || it.text?.toString() in setOf("Fit","Fill","Zoom in","Zoom out","Reset zoom")}==null)
        closeMenu()
        findNode {it.contentDescription?.toString()=="Show shortcut dock"}?.let(::click)
        val closeWindow=awaitDockAction("Close the focused window (Super plus W)")
        saveScreenshot("input-smoke-close-shortcut.png",checkNotNull(resumedActivity))
        val closeOffset=events().length()
        click(closeWindow)
        waitUntil {inputBodies(closeOffset).any {it.optString("type")=="key" && it.optString("key")=="meta+w"}}
        check(inputBodies(closeOffset).count {it.optString("type")=="key" && it.optString("key")=="meta+w"}==1)
        check(layouts().size==layoutCount)
        result.putString("close_window_super_w_shortcut","PASS")
        result.putString("client_pinch_pan_reset_coordinates_recreation","PASS")
        openMenu() // Caller owns final panel dismissal.
    }

    /** Real decoder/UI against synthetic outputs; physical Hyprland is tested separately. */
    private fun verifyAdaptiveLayout(result: Bundle) {
        fun layouts(): List<JSONObject> {
            val data=events()
            return (0 until data.length()).map { data.getJSONObject(it) }
                .filter { it.optString("path")=="/test/layout" }.map {it.getJSONObject("body")}
        }
        fun bounds()=desktopViewportBounds()
        fun openMenu() {
            openSessionControls()
            awaitNode {it.text?.toString()=="Live desktop"}
        }
        fun closeMenu() {
            click(awaitNode {it.contentDescription?.toString()=="Close session controls"})
            waitUntil {findNode {it.contentDescription?.toString()=="Close session controls"}==null}
        }
        val renderDiagnostics=JSONArray()
        fun liveVideo() {
            var activity=checkNotNull(resumedActivity)
            waitUntil {
                activity=checkNotNull(resumedActivity)
                var ready=false
                runOnMainSync {
                    fun available(view:View):Boolean=when(view) {
                        is NativeDesktopView -> view.isAvailable && view.renderSnapshot().let { it.renderedFrames > 0 && it.drawnWidth > 0 && it.drawnHeight > 0 }
                        is ViewGroup -> (0 until view.childCount).any {available(view.getChildAt(it))}
                        else -> false
                    }
                    ready=activity.hasWindowFocus() && available(activity.window.decorView)
                }
                ready
            }
            var lastSample:Bitmap?=null
            fun signature(retain:Boolean=false):Long {
                val bitmap=checkNotNull(captureWindow(activity))
                try {
                    val crc=java.util.zip.CRC32()
                    for(y in bitmap.height/3 until bitmap.height*2/3 step 7)
                        for(x in bitmap.width/3 until bitmap.width*2/3 step 7) {
                            val pixel=bitmap.getPixel(x,y)
                            crc.update(pixel and 255);crc.update(pixel shr 8 and 255);crc.update(pixel shr 16 and 255)
                        }
                    return crc.value
                } finally {if(retain) {lastSample?.recycle();lastSample=bitmap} else bitmap.recycle()}
            }
            fun snapshot(label:String) {
                runOnMainSync {
                    fun renderer(view:View):NativeDesktopView? {
                        if(view is NativeDesktopView)return view
                        if(view is ViewGroup)for(index in 0 until view.childCount) {
                            renderer(view.getChildAt(index))?.let {return it}
                        }
                        return null
                    }
                    val view=renderer(activity.window.decorView)
                    val data=JSONObject().put("phase",phase).put("sample",label).put("at_ms",SystemClock.elapsedRealtime())
                        .put("window_width",activity.window.decorView.width).put("window_height",activity.window.decorView.height)
                    view?.let {
                        val size=it.renderSnapshot()
                        val location=IntArray(2);it.getLocationInWindow(location)
                        data.put("view_width",size.viewWidth).put("view_height",size.viewHeight)
                            .put("buffer_width",size.bufferWidth).put("buffer_height",size.bufferHeight)
                            .put("decoded_width",size.decodedWidth).put("decoded_height",size.decodedHeight)
                            .put("received_frames",size.receivedFrames).put("texture_updates",size.textureUpdates)
                            .put("drawn_width",size.drawnWidth).put("drawn_height",size.drawnHeight).put("rendered_frames",size.renderedFrames)
                            .put("inbound",JSONObject(size.inbound))
                            .put("x",location[0]).put("y",location[1])
                    }
                    renderDiagnostics.put(data)
                    result.putString("adaptive_render_diagnostics",renderDiagnostics.toString())
                }
            }
            snapshot("before")
            val first=signature()
            var next=first
            val motionDeadline=SystemClock.uptimeMillis()+10000
            // Functional rendering acceptance must wait for real pixels,
            // not assume a software emulator decodes within one fixed interval.
            do {
                SystemClock.sleep(200)
                next=signature(retain=true)
            } while(first==next && SystemClock.uptimeMillis()<motionDeadline)
            try {
                snapshot("after")
                if(first==next) {
                    checkNotNull(lastSample).let {bitmap ->
                        targetContext.cacheDir.resolve("input-smoke-video-sample.png").outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
                    }
                    SystemClock.sleep(400)
                    snapshot("failed_later")
                }
                check(first!=next) {"Decoded desktop did not change"}
            } finally {lastSample?.recycle()}
        }
        fun settleMenu() {openMenu();awaitScrollableNode {it.text?.toString()?.startsWith("Device-sized ·")==true};closeMenu();liveVideo()}
        phase="adaptive desktop initial decoded stream"
        click(awaitScrollableNode {it.text?.toString()=="Connect"})
        if(arguments.getString("resize_fault")=="initial-cancel") {
            phase="cancel initial negotiation before session ID"
            fun secured():Boolean {
                val values=events()
                return (0 until values.length()).any {values.getJSONObject(it).optString("path")=="/test/secured"}
            }
            waitUntil {
                val values=events()
                (0 until values.length()).any {values.getJSONObject(it).optString("path")=="/test/resize-started"}
            }
            sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            awaitNode {it.text?.toString()=="Your desktops"}
            waitUntil {
                val protected=secured()
                check(protected || findNode {it.text?.toString()=="Disconnected"}==null) {"Initial cancellation falsely confirmed disconnect before late session cleanup"}
                protected
            }
            SystemClock.sleep(500)
            check(findNode {it.text?.toString()=="Your desktops"}!=null) {"Cancelled session reopened after late acknowledgement"}
            result.putString("private_handoff_initial-cancel","PASS")
            return
        }
        settleMenu()
        check(layouts().size==1) {"Initial viewport was configured more than once"}
        saveScreenshot("input-smoke-session.png",checkNotNull(resumedActivity))
        if(arguments.getString("pinch_zoom")=="true")verifyLocalZoom(result,::layouts,::bounds,::openMenu,::closeMenu)
        fun assertWindowLayout(layout:JSONObject) {
            var expected:DesktopLayoutRequest?=null
            runOnMainSync {
                val root=checkNotNull(resumedActivity).window.decorView
                expected=DesktopLayoutRequest.forWindow(root.width,root.height)?.let { DesktopLayoutPolicy.quantize(it,layout.getInt("scale")) }
            }
            check(layout.getInt("width")==expected?.width && layout.getInt("height")==expected?.height) {
                "Confirmed desktop does not match the full device window: $layout vs $expected"
            }
        }
        val initial=layouts().single()
        assertWindowLayout(initial)
        val frame=bounds()
        val offset=events().length()
        val x=frame.exactCenterX();val y=frame.exactCenterY()
        fingerGesture(listOf(x to y),dx=80f)
        waitUntil {inputBodies(offset).any {it.optString("type")=="pointer"}}
        check(inputBodies(offset).none {it.optString("type")=="move"}) {"Managed trackpad used legacy relative input"}
        var cursorBefore=inputBodies(offset).last {it.optString("type")=="pointer"}.getInt("x")
        phase="keyboard and drawer must not resize host"
        openMenu();saveScreenshot("input-smoke-menu.png",checkNotNull(resumedActivity));closeMenu()
        fingerGesture(listOf(x to y,x+35f to y,x+70f to y))
        waitUntil {uiAutomation.windows.any {it.type==AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root!=null}}
        SystemClock.sleep(800)
        saveScreenshot("input-smoke-keyboard.png",checkNotNull(resumedActivity))
        val keyboardBounds=bounds()
        val keyboardY=keyboardBounds.exactCenterY()
        fingerGesture(listOf(x to keyboardY,x+35f to keyboardY,x+70f to keyboardY))
        waitUntil {uiAutomation.windows.none {it.type==AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root!=null}}
        SystemClock.sleep(800)
        check(layouts().size==1) {"IME or drawer changed host resolution"}
        phase="Activity recreation retains stream and trackpad position"
        // The first received pointer event can be an intermediate point of
        // the earlier gesture. Snapshot actual current state at the boundary.
        val cursorAtRecreation=currentCursorPosition()
        cursorBefore=cursorAtRecreation.first
        val previous=checkNotNull(resumedActivity)
        runOnMainSync {previous.recreate()}
        waitUntil {resumedActivity!==previous && resumedActivity?.isDestroyed==false}
        liveVideo();SystemClock.sleep(500)
        check(currentCursorPosition()==cursorAtRecreation) {"Recreation changed retained pointer state"}
        check(layouts().size==1) {"Recreation restarted the managed desktop"}
        val recreatedOffset=events().length()
        // Prior follow tests can leave the pointer at the right edge. Move
        // inward so desktop clamping cannot masquerade as a reset.
        val direction=if(cursorBefore>=32)-1 else 1
        fingerGesture(listOf(x to y),dx=20f*direction)
        waitUntil {inputBodies(recreatedOffset).any {it.optString("type")=="pointer"}}
        val cursorAfter=inputBodies(recreatedOffset).last {it.optString("type")=="pointer"}.getInt("x")
        check((cursorAfter-cursorBefore)*direction in 1..30) {"Recreation reset trackpad position: $cursorBefore -> $cursorAfter"}
        val resizeFault=arguments.getString("resize_fault").orEmpty()
        if(resizeFault.isNotEmpty()) {
            phase="private handoff $resizeFault"
            runOnMainSync {checkNotNull(resumedActivity).requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE}
            fun observed(path:String):Boolean {
                val values=events()
                return (0 until values.length()).any {values.getJSONObject(it).optString("path")==path}
            }
            waitUntil {observed("/test/resize-started")}
            if(resizeFault=="cancel") {
                sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                awaitNode {it.text?.toString()=="Your desktops"}
                waitUntil {
                    val secure=observed("/test/secured")
                    check(secure || findNode {it.text?.toString()=="Disconnected"}==null) {"Disconnect reported success before host protection was confirmed"}
                    secure
                }
            } else {
                waitUntil(25000) {observed("/test/secured")}
            }
            runOnMainSync {checkNotNull(resumedActivity).requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT}
            result.putString("private_handoff_$resizeFault","PASS")
            return
        }
        if(arguments.getString("pinch_zoom")=="true") {
            val frame=bounds();pinchGesture(frame.exactCenterX(),frame.exactCenterY(),80f,180f)
            waitUntil {desktopZoomPercent()>100}
        }
        phase="actual landscape and portrait window changes"
        val rotationCycles=(arguments.getString("rotation_cycles")?:"1").toInt().also {check(it in 1..5)}
        val resizeTimings=JSONArray()
        repeat(rotationCycles) {cycle ->
            phase="actual landscape and portrait window changes cycle ${cycle+1}"
            for((orientation,landscape) in listOf(
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to true,
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to false)) {
                val count=layouts().size
                val changeAt=SystemClock.elapsedRealtime()
                runOnMainSync {checkNotNull(resumedActivity).requestedOrientation=orientation}
                waitUntil {layouts().size>count}
                waitUntil {bounds().let {(it.width()>it.height())==landscape}}
                var timing:Map<String,Number>?=null
                waitUntil {
                    runOnMainSync {
                        fun read(view:View):Map<String,Number>?=when(view) {
                            is NativeDesktopView -> view.renderSnapshot().inbound.takeIf {
                                (it["renderReadyAtMs"]?.toLong()?:0)>changeAt && (it["mediaRequestAtMs"]?.toLong()?:0)>=changeAt
                            }
                            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { read(view.getChildAt(it)) }
                            else -> null
                        }
                        timing=read(checkNotNull(resumedActivity).window.decorView)
                    }
                    timing!=null
                }
                val stamps=checkNotNull(timing)
                val requestAt=checkNotNull(stamps["mediaRequestAtMs"]).toLong()
                val ackAt=checkNotNull(stamps["mediaAckAtMs"]).toLong()
                val readyAt=checkNotNull(stamps["renderReadyAtMs"]).toLong()
                check(requestAt>=changeAt && ackAt>=requestAt && readyAt>=ackAt)
                resizeTimings.put(JSONObject().put("landscape",landscape)
                    .put("orientation_to_request_ms",requestAt-changeAt)
                    .put("request_to_media_ack_ms",ackAt-requestAt)
                    .put("ack_to_render_ready_ms",readyAt-ackAt)
                    .put("orientation_to_render_ready_ms",readyAt-changeAt)
                    .put("ack_to_first_frame_ms",checkNotNull(stamps["firstDecodedAtMs"]).toLong()-ackAt)
                    .put("ack_to_first_render_ms",checkNotNull(stamps["firstRenderedAtMs"]).toLong()-ackAt)
                    .put("ack_to_control_ready_ms",checkNotNull(stamps["controlReadyAtMs"]).toLong()-ackAt))
                settleMenu()
                if(arguments.getString("pinch_zoom")=="true")check(desktopZoomPercent()>100) {"Rotation discarded local zoom"}
                val last=layouts().last()
                assertWindowLayout(last)
                check((last.getInt("width")>last.getInt("height"))==landscape)
                SystemClock.sleep(700)
                check(layouts().size==count+1) {"Stable window caused repeated resize"}
                if(cycle==0)saveScreenshot("input-smoke-adaptive-${if(landscape)"landscape" else "portrait"}.png",checkNotNull(resumedActivity))
            }
        }
        check(layouts().last()==initial || layouts().last().toString()==initial.toString())
        targetContext.cacheDir.resolve("resize-timings.json").writeText(resizeTimings.toString(2))
        result.putString("resize_stage_timings",resizeTimings.toString())
        result.putString("adaptive_decode_pointer_keyboard_recreation_rotation","PASS")
        if(arguments.getString("mode")=="private-adaptive-layout") {
            phase="private disconnect secures and restores console"
            SystemClock.sleep(2200) // Retain enough final-stream frames for independent encoder evidence.
            liveVideo()
            openMenu();click(awaitScrollableNode {it.text?.toString()=="Disconnect"})
            awaitNode {it.text?.toString()=="Your desktops"}
            saveScreenshot("input-smoke-manager.png",checkNotNull(resumedActivity))
            result.putString("private_adaptive_disconnect","PASS")
            return
        }
        phase="saved opt-out uses original host size"
        openMenu();click(awaitScrollableNode {it.text?.toString()=="Disconnect"})
        awaitNode {it.text?.toString()=="Your desktops"}
        click(awaitNode {it.text?.toString()=="Settings"})
        click(awaitScrollableNode {it.contentDescription?.toString()=="Match desktop to device" && it.isChecked})
        click(awaitScrollableNode {it.contentDescription?.toString()=="Lock on exit" && !it.isChecked})
        click(awaitNode {it.text?.toString()=="Back"})
        val configured=layouts().size
        click(awaitScrollableNode {it.text?.toString()=="Connect"})
        openMenu();awaitScrollableNode {it.text?.toString()=="Host size"};closeMenu();liveVideo()
        if(arguments.getString("pinch_zoom")=="true")check(desktopZoomPercent()==100) {"New host session inherited old zoom"}
        check(layouts().size==configured) {"Opt-out still configured host size"}
        val finalBounds=bounds()
        fingerGesture(listOf(finalBounds.exactCenterX() to finalBounds.exactCenterY()),dx=30f)
        openMenu();click(awaitScrollableNode {it.text?.toString()=="Disconnect & lock"})
        awaitNode {it.text?.toString()=="Your desktops"}
        saveScreenshot("input-smoke-manager.png",checkNotNull(resumedActivity))
        result.putString("adaptive_saved_opt_out_and_disconnect_lock","PASS")
    }

    private fun verifyImmediateReconnect(result: Bundle, cycles: Int) {
        check(cycles in 1..5)
        val lock = arguments.getString("leave_unlocked") != "true"
        val preferences = targetContext.getSharedPreferences("omaremote", 0)
        val credential = savedCredential(0)
        val deviceToken = SecureTokenStore.decrypt(targetContext, preferences.getString("server_0_device_token", null)!!)
        fun eventCount(path: String): Int {
            val values = events()
            return (0 until values.length()).count { values.getJSONObject(it).optString("path") == path }
        }
        val logins = eventCount("/login")
        val closes = eventCount("/session/close")
        val disconnectMs=mutableListOf<Long>();val connectMs=mutableListOf<Long>()
        repeat(cycles) { index ->
            phase = "immediate saved-credential disconnect/reconnect ${index + 1} of $cycles, lock=$lock"
            openSessionControls()
            awaitNode { it.text?.toString() == "Live desktop" }
            val disconnectAt=SystemClock.elapsedRealtime()
            click(awaitScrollableNode { it.text?.toString() == if(lock) "Disconnect & lock" else "Disconnect" })
            awaitNode { it.text?.toString() == "Your desktops" }
            awaitNode { it.text?.toString() == "Disconnected" }
            disconnectMs.add(SystemClock.elapsedRealtime()-disconnectAt)
            // The synthetic observer's historical /session/close events are
            // successful native lock actions, not an HTTP request counter.
            // "Disconnected" above already requires the close acknowledgement.
            if(lock) waitUntil { eventCount("/session/close") == closes + index + 1 }
            else check(eventCount("/session/close") == closes) { "Unlocked close triggered a native lock" }
            val connectAt=SystemClock.elapsedRealtime()
            click(awaitScrollableNode { it.text?.toString() == "Connect" })
            awaitNode { it.contentDescription?.toString() == "Remote desktop session" }
            openSessionControls()
            awaitNode { it.text?.toString() == "Live desktop" }
            connectMs.add(SystemClock.elapsedRealtime()-connectAt)
            click(awaitNode { it.contentDescription?.toString() == "Close session controls" })
            waitUntil { findNode { it.text?.toString() == "Mouse" } == null }
            // Full-screen Settings intentionally hides the remote surface from
            // accessibility. Check the restored desktop after closing the panel.
            val current = Rect().also { bounds ->
                awaitNode { it.contentDescription?.toString() == "Remote desktop session" }.getBoundsInScreen(bounds)
            }
            check(!current.isEmpty) { "Reconnected desktop has no visible bounds" }
            check(eventCount("/login") == logins + index + 1) { "Reconnect did not use exactly one saved Linux sign-in" }
            check(savedCredential(0) == credential)
            check(preferences.getInt("server_count", 0) == 1 && preferences.getInt("credential_count", 0) == 1)
            check(SecureTokenStore.decrypt(targetContext, preferences.getString("server_0_device_token", null)!!) == deviceToken)
        }
        result.putString("synthetic_reconnect_ui_ms",connectMs.joinToString(","))
        result.putString("synthetic_disconnect_ui_ms",disconnectMs.joinToString(","))
        result.putString(if(lock) "immediate_linux_disconnect_lock_reconnect_cycles" else "immediate_linux_disconnect_unlocked_reconnect_cycles", "$cycles PASS")
    }

    private fun verifySessionRecreation(result: Bundle): Activity {
        var activity = checkNotNull(resumedActivity)
        fun eventCount(path: String): Int {
            val values = events()
            return (0 until values.length()).count { values.getJSONObject(it).optString("path") == path }
        }
        val starts = eventCount("/media/start")
        val logins = eventCount("/login")
        val closes = eventCount("/session/close")
        check(starts > 0)
        fun desktopBounds(): Rect = desktopViewportBounds()
        fun videoSignature(): Long {
            val bounds = desktopBounds()
            val fit = minOf(bounds.width() / 960f, bounds.height() / 540f)
            val left = bounds.left + (bounds.width() - 960 * fit) / 2
            val top = bounds.top + (bounds.height() - 540 * fit) / 2
            val image = checkNotNull(captureWindow(activity))
            try {
                val crc = java.util.zip.CRC32()
                // Sample only the video interior, excluding bars and the edge handle.
                for (row in (top + 20 * fit).toInt() until (top + 520 * fit).toInt() step 8)
                    for (column in (left + 20 * fit).toInt() until (left + 940 * fit).toInt() step 8) {
                        val pixel = image.getPixel(column, row)
                        crc.update(pixel and 255); crc.update((pixel shr 8) and 255); crc.update((pixel shr 16) and 255)
                    }
                return crc.value
            } finally { image.recycle() }
        }
        fun liveSurface() {
            waitUntil {
                var available = false
                runOnMainSync {
                    fun views(view: View): List<NativeDesktopView> =
                        if (view is NativeDesktopView) listOf(view)
                        else if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) }
                        else emptyList()
                    val active = views(activity.window.decorView)
                    available = active.size == 1 && active.single().isAvailable && activity.hasWindowFocus()
                }
                available
            }
            val first = videoSignature()
            SystemClock.sleep(500)
            val second = videoSignature()
            SystemClock.sleep(250)
            check(first != second && second != videoSignature()) { "Video froze after Activity/surface change" }
            check(eventCount("/media/start") == starts) { "Configuration change restarted the remote worker" }
            check(eventCount("/login") == logins && eventCount("/session/close") == closes) { "Configuration change signed in again or locked the host" }
        }
        val orientation = activity.requestedOrientation
        val originalBounds=desktopBounds()
        try {
            repeat(3) { index ->
                phase = "preserving live session through Activity recreation ${index + 1}"
                val previous = activity
                runOnMainSync { previous.recreate() }
                waitUntil { resumedActivity != null && resumedActivity !== previous && resumedActivity?.isDestroyed == false }
                activity = checkNotNull(resumedActivity)
                liveSurface()
            }
            for ((requested, landscape) in listOf(
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to true,
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to false,
            )) {
                phase = if (landscape) "rotating live desktop to landscape" else "rotating live desktop back to portrait"
                runOnMainSync { activity.requestedOrientation = requested }
                waitUntil { val current = desktopBounds(); (current.width() > current.height()) == landscape }
                liveSurface()
            }
            result.putString("live_activity_recreation_and_orientation", "PASS")
        } finally { runOnMainSync { activity.requestedOrientation = orientation } }
        phase="restored orientation and live surface settled"
        waitUntil {desktopBounds()==originalBounds}
        liveSurface()
        return activity
    }

    private fun verifyNetworkOutage(result: Bundle, activity: Activity) {
        phase = "temporary app-only network loss"
        val preferences = targetContext.getSharedPreferences("omaremote", 0)
        val credential = savedCredential(0)
        val grant = preferences.getString("server_0_device_token", null)
        val applied = java.io.File(targetContext.cacheDir, "input-smoke-outage-applied")
        val restored = java.io.File(targetContext.cacheDir, "input-smoke-outage-restored")
        java.io.File(targetContext.cacheDir, "input-smoke-outage-ready").writeText("ready")
        waitUntil { applied.exists() }
        val prolonged = arguments.getString("outage_seconds") == "30"
        // A long outage tests terminal recovery, not a missable retry label.
        if (!prolonged) awaitNode { showsConnectionStatus(it,"Reconnecting…") }
        fun returnToConnections(node: AccessibilityNodeInfo): Boolean =
            node.text?.toString() == "Return to connections" ||
                node.contentDescription?.toString() == "Return to connections"
        val disconnectDuringRetry = arguments.getString("disconnect_on_outage") == "true"
        if (disconnectDuringRetry) {
            phase = "explicit disconnect while a retry is pending"
            val starts = events().let { observed ->
                (0 until observed.length()).count { observed.getJSONObject(it).optString("path") == "/media/start" }
            }
            sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            awaitNode { it.text?.toString() == "Your desktops" }
            waitUntil(40000) { restored.exists() }
            // The synthetic native-lock event proves the host relinquished its
            // lease; offline close may be honestly unconfirmed until watchdog.
            waitUntil(22000) {
                val observed = events()
                (0 until observed.length()).any { observed.getJSONObject(it).optString("path") == "/session/close" }
            }
            SystemClock.sleep(2500)
            check(findNode { it.text?.toString() == "Your desktops" } != null) { "Retry reopened the desktop after disconnect" }
            check(findNode { it.contentDescription?.toString() == "Remote desktop session" } == null)
            val connect = awaitScrollableNode { it.text?.toString() == "Connect" }
            val after = events()
            check((0 until after.length()).count { after.getJSONObject(it).optString("path") == "/media/start" } == starts) {
                "Media restarted after disconnected cleanup settled"
            }
            click(connect)
            result.putString("disconnect_during_retry_no_resurrection", "PASS")
        } else if (prolonged) {
            phase = "clear terminal error after prolonged network loss"
            waitUntil(40000) { findNode { returnToConnections(it) } != null }
            check(findNode { it.text?.toString()?.startsWith("Desktop connection timed out.") == true } != null)
            check(savedCredential(0) == credential && preferences.getInt("server_count", 0) == 1)
            waitUntil(40000) { restored.exists() }
            click(awaitNode { returnToConnections(it) })
            awaitNode { it.text?.toString() == "Your desktops" }
            click(awaitScrollableNode { it.text?.toString() == "Connect" })
        } else waitUntil { restored.exists() }
        phase = if (prolonged) "saved-credential retry after prolonged network loss" else "automatic live desktop after network restoration"
        waitUntil {
            findNode { it.contentDescription?.toString() == "Remote desktop session" } != null &&
                findNode { showsConnectionStatus(it,"Connecting…","Reconnecting…") } == null
        }
        openSessionControls()
        awaitNode { it.text?.toString() == "Live desktop" }
        click(awaitNode { it.contentDescription?.toString() == "Close session controls" })
        waitUntil { findNode { it.text?.toString() == "Mouse" } == null }
        val bounds = Rect().also { awaitNode { it.contentDescription?.toString() == "Remote desktop session" }.getBoundsInScreen(it) }
        // Exclude controls/cursor; sample the interior of the fitted video.
        fun signature(): Long? {
            val bitmap = captureWindow(activity) ?: return null
            return try {
                val crc = java.util.zip.CRC32()
                // The synthetic SMPTE center is a static color bar for much
                // of its animation. Include the moving lower-right patch and
                // diagonal rather than treating an unchanged center as a stall.
                for (y in (bounds.top+bounds.height()/8)..(bounds.bottom-bounds.height()/8) step 12)
                    for (x in (bounds.left+bounds.width()/8)..(bounds.right-bounds.width()/8) step 12) {
                        val pixel = bitmap.getPixel(x, y)
                        crc.update(pixel and 255); crc.update((pixel shr 8) and 255); crc.update((pixel shr 16) and 255)
                    }
                crc.value
            } finally { bitmap.recycle() }
        }
        var first:Long?=null
        waitUntil(3000) {
            val sample=signature()
            if(sample==null)false
            else if(first==null) {first=sample;false}
            else first!=sample
        }
        check(savedCredential(0) == credential)
        check(preferences.getString("server_0_device_token", null) == grant)
        check(preferences.getInt("server_count", 0) == 1 && preferences.getInt("credential_count", 0) == 1)
        result.putString(if (prolonged) "prolonged_network_error_and_saved_login_retry" else "app_uid_network_loss_and_automatic_live_recovery", "PASS")
    }

    /** Capture automation performs each action once; ambiguous results stop the flow. */
    private fun captureClick(node: AccessibilityNodeInfo) {
        val text=node.text?.toString()
        val description=node.contentDescription?.toString()
        var target: AccessibilityNodeInfo?=null
        waitUntil {
            if(Build.VERSION.SDK_INT>=34)uiAutomation.clearCache()
            target=findNode {current ->
                if(!description.isNullOrEmpty())current.contentDescription?.toString()==description
                else !text.isNullOrEmpty() && current.text?.toString()==text
            }
            while(target!=null && !target!!.actionList.any {it.id==AccessibilityNodeInfo.ACTION_CLICK}) target=target!!.parent
            target?.refresh()==true && target?.isEnabled==true
        }
        check(target!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            "Capture action was not confirmed; inspect before retrying"
        }
    }

    private fun createCaptureProfile() {
        phase="create demo profile through production onboarding"
        awaitNode {it.text?.toString()=="Make your first connection"}
        captureClick(awaitNode {it.text?.toString()=="Add server"})
        awaitSecureWindow(true)
        for((tag,value) in listOf("host-name" to "Omarchy desktop", "host-address" to "127.0.0.1",
            "login-username" to checkNotNull(arguments.getString("login_username")), "login-password" to "synthetic fixture password")) {
            val field=awaitScrollableNode {it.isEditable && it.viewIdResourceName?.endsWith(tag)==true}
            check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value)
            }))
            waitUntil {
                val current=findNode {it.isEditable && it.viewIdResourceName?.endsWith(tag)==true}?.text?.toString().orEmpty()
                if(tag=="login-password")current.length>=value.length else current.contains(value)
            }
        }
        captureClick(awaitNode {it.text?.toString()=="Save" && it.isEnabled})
        awaitNode {it.text?.toString()=="Your desktops"}
        awaitSecureWindow(false)
        assertHomeAddressesHidden()
        captureClick(awaitNode {it.text?.toString()=="Credentials"})
        awaitNode {it.text?.toString()=="Saved credentials"}
        val username=checkNotNull(arguments.getString("login_username"))
        captureClick(awaitScrollableNode {it.contentDescription?.toString()=="Edit $username"})
        awaitSecureWindow(true)
        val name=awaitScrollableNode {it.isEditable && it.viewIdResourceName?.endsWith("login-username")!=true && it.viewIdResourceName?.endsWith("login-password")!=true}
        check(name.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,"Desktop sign-in")
        }))
        captureClick(awaitNode {it.text?.toString()=="Save" && it.isEnabled})
        awaitNode {it.text?.toString()=="Saved credentials"}
        awaitNode {it.text?.toString()=="Desktop sign-in"}
        awaitSecureWindow(true)
        captureClick(awaitNode {it.text?.toString()=="Back"})
        awaitNode {it.text?.toString()=="Your desktops"}
        awaitSecureWindow(false)
    }

    private fun assertHomeAddressesHidden() {
        val preferences=targetContext.getSharedPreferences("omaremote",0)
        val hidden=(0 until preferences.getInt("server_count",0)).mapNotNull {
            preferences.getString("server_${it}_address",null)?.removeSuffix(":47991")
        }.filter {it.isNotBlank()}
        check(findNode {node -> hidden.any {address ->
            node.text?.toString()?.contains(address)==true || node.contentDescription?.toString()?.contains(address)==true
        }}==null) {"Home screen exposed a saved server address"}
    }

    private fun verifyFirstConnection(result: Bundle) {
        val preferences = targetContext.getSharedPreferences("omaremote", 0)
        phase = "first-run host and Linux credential creation"
        awaitNode { it.text?.toString() == "Make your first connection" }
        click(awaitNode { it.text?.toString() == "Add server" })
        awaitSecureWindow(true)
        for ((tag, value) in listOf("host-name" to "First synthetic laptop", "host-address" to "127.0.0.1",
            "login-username" to "fixture", "login-password" to "synthetic fixture password")) {
            val field = awaitScrollableNode { it.isEditable && it.viewIdResourceName?.endsWith(tag) == true }
            check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }))
            waitUntil {
                val text = findNode { it.isEditable && it.viewIdResourceName?.endsWith(tag) == true }?.text?.toString().orEmpty()
                if (tag == "login-password") text.length >= value.length else text.contains(value)
            }
        }
        click(awaitNode { it.text?.toString() == "Save" && it.isEnabled })
        awaitNode { it.text?.toString() == "Your desktops" }
        awaitSecureWindow(false)
        check(preferences.getInt("server_count", 0) == 1 && preferences.getInt("credential_count", 0) == 1)
        check(preferences.getString("server_0_address", null) == "127.0.0.1:47991")
        assertHomeAddressesHidden()
        result.putString("first_saved_host_address_hidden_but_retained", "PASS")
        val credential = savedCredential(0)
        check(credential.username == "fixture" && credential.secret == "synthetic fixture password")
        check(preferences.getInt("credential_storage_version", 0) == 2)
        fun assertNoLogin() {
            val data = events()
            check((0 until data.length()).none { data.getJSONObject(it).optString("path") in setOf("/login", "/register") })
            val health = (0 until data.length()).map { data.getJSONObject(it) }.filter { it.optString("path") == "/health" }
            check(health.isNotEmpty() && health.all { !it.optBoolean("authorized") && !it.optBoolean("has_body") })
            check(preferences.getString("server_0_fingerprint", "").isNullOrEmpty())
        }
        phase = "cancelled trust sends no credentials"
        click(awaitScrollableNode { it.text?.toString() == "Connect" })
        awaitNode { it.text?.toString() == "Trust this computer?" }
        assertNoLogin()
        click(awaitNode { it.text?.toString() == "Cancel" })
        awaitNode { it.text?.toString() == "Connection cancelled" }
        assertNoLogin()
        check(savedCredential(0) == credential && preferences.getInt("server_count", 0) == 1)
        phase = "explicit trust then one saved-credential sign-in"
        click(awaitScrollableNode { it.text?.toString() == "Connect" })
        awaitNode { it.text?.toString() == "Trust this computer?" }
        assertNoLogin()
        click(awaitNode { it.text?.toString() == "Trust & connect" })
        waitUntil { preferences.getString("server_0_device_token", null) != null }
        check(preferences.getString("server_0_fingerprint", null) == pin)
        check(SecureTokenStore.decrypt(targetContext, preferences.getString("server_0_device_token", null)!!) == "c".repeat(48))
        awaitNode { it.text?.toString()?.startsWith("No active desktop session.") == true }
        click(awaitNode { it.contentDescription?.toString() == "Return to connections" || it.text?.toString() == "Return to connections" })
        awaitNode { it.text?.toString() == "Your desktops" }
        val data = events()
        check((0 until data.length()).count { data.getJSONObject(it).optString("path") == "/login" } == 1)
        check((0 until data.length()).none { data.getJSONObject(it).optString("path") == "/register" })
        check(savedCredential(0) == credential && preferences.getInt("server_count", 0) == 1)
        result.putString("first_run_host_trust_cancel_and_saved_login", "PASS")
    }

    private fun savedCredential(index: Int): CredentialProfile {
        val preferences=targetContext.getSharedPreferences("omaremote",0)
        val bytes=checkNotNull(SecureTokenStore.decryptBytes(preferences.getString("credential_${index}_payload",null)!!))
        return try { CredentialRecordCodec.decode(bytes,preferences.getString("credential_${index}_id",null)!!) }
        finally {bytes.fill(0)}
    }

    private fun verifyHostGroups(result: Bundle, activity: Activity) {
        val preferences = targetContext.getSharedPreferences("omaremote", 0)
        fun open() {
            click(awaitScrollableNode { it.contentDescription?.toString() == "Options for Synthetic input test" })
            click(awaitNode { it.text?.toString() == "Change group" })
            awaitNode { it.text?.toString() == "Group for Synthetic input test" }
        }
        fun edit(value: String) {
            val field = awaitNode { it.isEditable }
            check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }))
        }
        phase = "create host group without changing credentials or device grants"
        open(); edit("Work")
        // Dialogs use a separate window. A native-display run provides an
        // accurate compositor screenshot including the dialog and backdrop.
        saveScreenshot("input-smoke-menu.png")
        click(awaitNode { it.text?.toString() == "Save group" })
        waitUntil { preferences.getString("server_0_group", "") == "Work" }
        phase = "cancel group changes and reuse existing group"
        open(); edit("Cancelled group")
        click(awaitNode { it.text?.toString() == "Cancel" })
        check(preferences.getString("server_0_group", "") == "Work")
        open()
        click(awaitNode { it.text?.toString() == "Personal" })
        click(awaitNode { it.text?.toString() == "Save group" })
        waitUntil { preferences.getString("server_0_group", "") == "Personal" }
        phase = "remove host group and search remaining group"
        open(); edit("")
        click(awaitNode { it.text?.toString() == "Save group" })
        waitUntil { preferences.getString("server_0_group", "not-empty") == "" }
        click(awaitNode { it.contentDescription?.toString() == "Search and filter servers" })
        edit("Personal")
        awaitNode { it.text?.toString() == "Second synthetic host" }
        waitUntil { findNode { it.text?.toString() == "Synthetic input test" } == null }
        click(awaitNode { it.contentDescription?.toString() == "Clear search" })
        awaitNode { it.text?.toString() == "Synthetic input test" }
        check(preferences.getString("server_1_group", "") == "Personal")
        check(preferences.getString("server_0_credential", "") == "fixture-credential")
        check(preferences.getString("server_0_fingerprint", "") == pin)
        check(SecureTokenStore.decrypt(targetContext, preferences.getString("server_0_device_token", null)!!) == "b".repeat(48))
        check(SecureTokenStore.decrypt(targetContext, preferences.getString("server_1_device_token", null)!!) == "c".repeat(48))
        check(savedCredential(0).secret == "synthetic group password")
        result.putString("host_group_create_reuse_cancel_remove_search", "PASS")
        phase="favorite toggle, filter and empty-state recovery"
        click(awaitScrollableNode {it.contentDescription?.toString()=="Favorite Synthetic input test"})
        waitUntil {preferences.getBoolean("server_0_favorite",false)}
        click(awaitScrollableNode {it.text?.toString()=="Favorites"})
        awaitNode {it.text?.toString()=="Synthetic input test"}
        check(findNode {it.text?.toString()=="Second synthetic host"}==null)
        click(awaitScrollableNode {it.contentDescription?.toString()=="Remove Synthetic input test from favorites"})
        waitUntil {!preferences.getBoolean("server_0_favorite",true)}
        awaitNode {it.text?.toString()=="No matching servers"}
        click(awaitScrollableNode {it.text?.toString()=="All servers"})
        awaitScrollableNode {it.text?.toString()=="Synthetic input test"}
        assertHomeAddressesHidden()
        result.putString("favorites_filter_toggle_and_empty_recovery", "PASS")
        phase="light dark appearance persistence and recreation"
        val original=preferences.getBoolean("dark_theme",false)
        click(awaitNode {it.text?.toString()=="Settings"})
        click(awaitScrollableNode {it.text?.toString()==if(original)"Light" else "Dark"})
        waitUntil {preferences.getBoolean("dark_theme",original)!=original}
        val previous=checkNotNull(resumedActivity)
        runOnMainSync {previous.recreate()}
        waitUntil {resumedActivity!=null && resumedActivity!==previous && resumedActivity?.hasWindowFocus()==true}
        awaitNode {it.text?.toString()==if(original)"Light" else "Dark"}
        check(preferences.getBoolean("dark_theme",original)!=original)
        click(awaitScrollableNode {it.text?.toString()==if(original)"Dark" else "Light"})
        waitUntil {preferences.getBoolean("dark_theme",!original)==original}
        click(awaitNode {it.text?.toString()=="Back"})
        awaitNode {it.text?.toString()=="Your desktops"}
        assertHomeAddressesHidden()
        saveScreenshot("input-smoke-home-privacy.png",checkNotNull(resumedActivity))
        result.putString("appearance_persists_across_recreation", "PASS")
    }

    private fun verifyArchiveMigration(stage:String,result:Bundle) {
        check(stage in setOf("export","import"))
        val filename=checkNotNull(arguments.getString("archive_filename"))
        check(filename.matches(Regex("omaremote-migration-[A-Za-z0-9_-]+\\.orb")))
        val preferences=targetContext.getSharedPreferences("omaremote",0)
        if(stage=="export") {
            check(preferences.edit().clear().putInt("server_count",1).putInt("credential_count",1)
                .putString("credential_0_id","migration-fixture").putString("credential_0_name","Migration access")
                .putString("credential_0_username","fixture")
                .putString("credential_0_secret",SecureTokenStore.encrypt(targetContext,"synthetic migration password"))
                .putString("server_0_id","migration-fixture").putString("server_0_name","Migration fixture desktop")
                .putString("server_0_address","127.0.0.1:47991").putString("server_0_credential","migration-fixture")
                .putString("server_0_fingerprint",pin).putString("server_0_group","Migration")
                .putBoolean("server_0_favorite",true)
                .putString("server_0_device_token",SecureTokenStore.encrypt(targetContext,"a".repeat(48))).commit())
        } else {
            check(preferences.getInt("server_count",0)==0 && preferences.getInt("credential_count",0)==0) {
                "Import must begin with an empty installation after signer change"
            }
        }
        startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        awaitNode {it.text?.toString()=="Your desktops"}
        if(stage=="export") {
            waitUntil {preferences.getInt("credential_storage_version",0)==2}
            check(savedCredential(0).secret=="synthetic migration password")
        }
        click(awaitNode {it.text?.toString()=="Settings"})
        val password=awaitScrollableNode {it.isEditable && it.isPassword}
        check(password.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,"synthetic migration archive password")
        }))
        phase="cross-signer encrypted archive $stage through document picker"
        click(awaitScrollableNode {it.text?.toString()==if(stage=="export")"Backup" else "Restore"})
        waitUntil {uiAutomation.rootInActiveWindow?.packageName?.toString()?.endsWith("documentsui")==true}
        val downloads:(AccessibilityNodeInfo)->Boolean={it.text?.toString()=="Downloads" && it.viewIdResourceName=="android:id/title" && it.isVisibleToUser}
        if(findNode(downloads)==null)click(awaitNode {it.contentDescription?.toString()=="Show roots"})
        click(awaitNode(downloads))
        if(stage=="export") {
            check(awaitNode {it.isEditable}.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,filename)
            }))
            click(awaitNode {it.text?.toString()?.equals("Save",ignoreCase=true)==true})
            awaitScrollableNode {it.text?.toString()=="Encrypted backup created"}
            // Synthetic ciphertext only, retained privately so the next signer
            // can prove that the former Keystore key is no longer usable.
            result.putString("archive_old_ciphertext",preferences.getString("credential_0_payload",null))
            result.putString("archive_migration_export","PASS")
        } else {
            click(awaitNode {it.text?.toString()==filename})
            awaitNode {it.text?.toString()=="Restore connections?"}
            click(awaitNode {it.text?.toString()=="Replace and restore"})
            awaitScrollableNode {it.text?.toString()=="Backup restored"}
            check(preferences.getInt("server_count",0)==1 && preferences.getInt("credential_count",0)==1)
            val credential=savedCredential(0)
            check(credential.username=="fixture" && credential.secret=="synthetic migration password")
            check(preferences.getString("server_0_fingerprint",null)==pin)
            check(preferences.getString("server_0_group",null)=="Migration" && preferences.getBoolean("server_0_favorite",false))
            check(SecureTokenStore.decrypt(targetContext,checkNotNull(preferences.getString("server_0_device_token",null)))=="a".repeat(48))
            val old=checkNotNull(arguments.getString("archive_old_ciphertext"))
            val obsolete=SecureTokenStore.decryptBytes(old)
            try {check(obsolete==null) {"Old installation Keystore ciphertext still usable"}}
            finally {obsolete?.fill(0)}
            click(awaitNode {it.text?.toString()=="Back"})
            awaitNode {it.text?.toString()=="Migration fixture desktop"}
            result.putString("cross_signer_archive_restores_library_with_new_keystore","PASS")
        }
    }

    private fun verifyBackupPicker(result: Bundle) {
        val preferences = targetContext.getSharedPreferences("omaremote", 0)
        val filename = "omaremote-synthetic-${SystemClock.uptimeMillis()}.orb"
        fun setPassword() {
            val field = awaitScrollableNode { it.isEditable && it.isPassword }
            check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "synthetic picker password")
            }))
        }
        fun downloads() {
            waitUntil { uiAutomation.rootInActiveWindow?.packageName?.toString()?.endsWith("documentsui") == true }
            val rootRow: (AccessibilityNodeInfo) -> Boolean = {
                it.text?.toString() == "Downloads" && it.viewIdResourceName == "android:id/title" && it.isVisibleToUser
            }
            if (findNode(rootRow) == null) {
                click(awaitNode { it.contentDescription?.toString() == "Show roots" })
            }
            click(awaitNode(rootRow))
        }
        fun openBackup() {
            click(awaitScrollableNode { it.text?.toString() == "Restore" })
            downloads()
            click(awaitNode { it.text?.toString() == filename })
            awaitNode { it.text?.toString() == "Restore connections?" }
        }
        phase = "exporting encrypted backup through Android document picker"
        click(awaitNode { it.text?.toString() == "Settings" })
        setPassword()
        click(awaitScrollableNode { it.text?.toString() == "Backup" })
        downloads()
        val name = awaitNode { it.isEditable }
        check(name.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, filename)
        }))
        click(awaitNode { it.text?.toString()?.equals("Save", ignoreCase = true) == true })
        awaitScrollableNode { it.text?.toString() == "Encrypted backup created" }
        click(awaitNode { it.text?.toString() == "Back" })
        click(awaitNode { it.contentDescription?.toString() == "Favorite Synthetic input test" })
        waitUntil { preferences.getBoolean("server_0_favorite", false) }
        click(awaitNode { it.text?.toString() == "Settings" })
        setPassword()
        phase = "cancelled restore preview keeps current library"
        openBackup()
        click(awaitNode { it.text?.toString() == "Cancel" })
        awaitScrollableNode { it.text?.toString() == "Restore cancelled. Saved connections were kept." }
        check(preferences.getBoolean("server_0_favorite", false))
        phase = "confirmed document restore replaces library and keeps secrets encrypted"
        openBackup()
        click(awaitNode { it.text?.toString() == "Replace and restore" })
        awaitScrollableNode { it.text?.toString() == "Backup restored" }
        waitUntil { !preferences.getBoolean("server_0_favorite", true) }
        check(preferences.getInt("server_count", 0) == 1 && preferences.getInt("credential_count", 0) == 1)
        check(preferences.getString("server_0_fingerprint", null) == pin)
        val encrypted = preferences.getString("credential_0_payload", null)!!
        check(encrypted != "a".repeat(48) && savedCredential(0).secret == "a".repeat(48))
        click(awaitNode { it.text?.toString() == "Back" })
        awaitNode { it.text?.toString() == "Synthetic input test" }
        result.putString("backup_document_picker_export_cancel_restore", "PASS")
    }

    private fun verifyBackupStorage(result: Bundle) {
        phase = "encrypted backup storage roundtrip and failed-restore preservation"
        val file = java.io.File.createTempFile("synthetic-backup-", ".orb", targetContext.cacheDir)
        val uri = android.net.Uri.fromFile(file)
        val password = "synthetic backup passphrase"
        val secret = "synthetic Linux password for storage test"
        val expected: BackupLibrary = listOf(
            ServerProfile("first", "Laptop", "127.0.0.1:47991", "shared", true, "Personal", "a".repeat(64), "b".repeat(48)),
            ServerProfile("second", "Second laptop", "127.0.0.2:47991", "shared", group = "Personal"),
        ) to listOf(CredentialProfile("shared", "Reusable Linux login", secret, "fixture"))
        lateinit var transfers: BackupTransfers
        runOnMainSync { transfers = BackupTransfers() }
        fun idle() = waitUntil {
            var done = false
            runOnMainSync { done = !transfers.busy }
            done
        }
        try {
            runOnMainSync {
                check(transfers.prepareExport(expected.first, expected.second, password))
                transfers.export(targetContext, uri)
            }
            idle()
            runOnMainSync { check(transfers.status == "Encrypted backup created") }
            val bytes = file.readBytes()
            check(BackupArchive.supports(bytes))
            check(!bytes.toString(Charsets.ISO_8859_1).contains(secret))
            check(BackupArchive.decode(bytes, password) == expected)
            bytes.fill(0)
            runOnMainSync {
                check(transfers.prepareImport("incorrect synthetic passphrase"))
                transfers.import(targetContext, uri)
            }
            idle()
            runOnMainSync {
                check(transfers.preview == null && transfers.available)
                check(transfers.status.contains("Saved connections were kept", ignoreCase = true))
                check(transfers.prepareImport(password))
                transfers.import(targetContext, uri)
            }
            idle()
            var committed: BackupLibrary? = null
            var failed = false
            runOnMainSync {
                check(transfers.preview == expected)
                transfers.apply({ _, _ -> false }, { error("Failed write was accepted") }, { failed = true })
            }
            idle()
            runOnMainSync {
                check(failed && transfers.preview == expected && !transfers.applying)
                transfers.apply({ value, _ -> committed = value; true }, { check(it == expected) }, { error("Restore failed") })
            }
            idle()
            runOnMainSync {
                check(committed == expected && transfers.preview == null && transfers.available)
                check(transfers.status == "Backup restored")
                check(transfers.prepareExport(expected.first, expected.second, password))
                transfers.export(targetContext, null)
                check(transfers.available && transfers.status == "Backup cancelled")
                check(transfers.prepareImport(password))
                transfers.import(targetContext, null)
                check(transfers.available && transfers.status == "Restore cancelled")
            }
            result.putString("backup_android_storage_and_restore_failure", "PASS")
        } finally {
            runOnMainSync { transfers.close() }
            file.delete()
        }
    }

    private fun awaitSecureWindow(expected: Boolean) {
        waitUntil {
            var secure = false
            runOnMainSync { secure = checkNotNull(resumedActivity).window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0 }
            secure == expected
        }
    }

    private fun showsConnectionStatus(node: AccessibilityNodeInfo, vararg expected: String): Boolean =
        expected.any {node.text?.toString()==it || node.contentDescription?.toString()==it}

    private fun waitUntil(timeoutMs: Long = 15000, failureMessage: String = "Acceptance condition timed out", predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (!predicate()) { check(SystemClock.uptimeMillis() < deadline) { failureMessage }; SystemClock.sleep(100) }
    }
    private fun findNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            // API28 may retain pre-scroll virtual Compose nodes even while
            // the rendered menu and its scroll state have moved. Refresh each
            // visited node before using visibility, bounds or child IDs.
            if (!node.refresh()) return null
            if (predicate(node)) return node
            for (index in 0 until node.childCount) node.getChild(index)?.let { visit(it)?.let { found -> return found } }
            return null
        }
        return uiAutomation.rootInActiveWindow?.let(::visit)
    }
    private fun awaitNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        var node: AccessibilityNodeInfo? = null
        waitUntil { node = findNode(predicate); node != null }
        return node!!
    }
    private fun awaitScrollableNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        fun scroll(action: Int) {
            val panel = findNode { it.viewIdResourceName == "session-controls-scroll" }
            if (panel == null) {
                findNode { node -> node.actionList.any { it.id == action } }?.performAction(action)
                return
            }
            // Exercise a swipe in the panel on short viewports.
            val bounds = Rect().also { panel.getBoundsInScreen(it) }
            if (bounds.isEmpty) return
            val x = bounds.exactCenterX()
            val upper = bounds.top + bounds.height() * .2f
            val lower = bounds.bottom - bounds.height() * .2f
            if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) touchDrag(x, lower, x, upper)
            else touchDrag(x, upper, x, lower)
        }
        // The result of background crypto/storage can appear after the first
        // scan. Keep searching the scrollable content while waiting instead
        // of ending at the top and polling only the currently visible nodes.
        val deadline = SystemClock.uptimeMillis() + 20000
        var steps = 0
        while (SystemClock.uptimeMillis() < deadline) {
            findNode { predicate(it) && it.isVisibleToUser }?.let { candidate ->
                val panel=findNode {it.viewIdResourceName=="session-controls-scroll"}
                var parent=candidate.parent
                var inPanel=false
                while(parent!=null) {
                    if(parent.viewIdResourceName=="session-controls-scroll") {inPanel=true;break}
                    parent=parent.parent
                }
                val targetBounds=Rect().also {candidate.getBoundsInScreen(it)}
                val panelBounds=Rect().also {panel?.getBoundsInScreen(it)}
                // API28 can report an offscreen Compose node as visible. Scroll
                // until the entire target is inside the actual content viewport,
                // rather than clicking a stale node behind the fixed footer.
                if(!inPanel || panel==null || (!targetBounds.isEmpty && panelBounds.contains(targetBounds)))return candidate
            }
            scroll(if ((steps / 8) % 2 == 0) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            steps++
            SystemClock.sleep(250)
        }
        error("Scrollable acceptance condition timed out")
    }
    private fun click(node: AccessibilityNodeInfo) {
        val text = node.text?.toString()
        val description = node.contentDescription?.toString()
        val id = node.viewIdResourceName
        check(!text.isNullOrEmpty() || !description.isNullOrEmpty() || !id.isNullOrEmpty()) { "Control identity missing" }
        // Continuous frames and scrolling can replace a semantics snapshot
        // between finding a label and walking its parents. Re-resolve the
        // same control, never an arbitrary coordinate or unrelated button.
        val traceLabel=if(node.isEditable || node.isPassword) "[editable]" else description?:text?:id
        fun matches(candidate:AccessibilityNodeInfo):Boolean =
            candidate.isVisibleToUser && when {
                !id.isNullOrEmpty() -> candidate.viewIdResourceName==id &&
                    (text.isNullOrEmpty() || candidate.text?.toString()==text) &&
                    (description.isNullOrEmpty() || candidate.contentDescription?.toString()==description)
                !description.isNullOrEmpty() -> candidate.contentDescription?.toString()==description
                else -> candidate.text?.toString()==text
            }
        fun ownsLabel(candidate:AccessibilityNodeInfo,depth:Int=0):Boolean {
            if(!candidate.refresh())return false
            if(matches(candidate))return true
            if(depth>=8)return false
            return (0 until candidate.childCount).any {index ->
                candidate.getChild(index)?.let {ownsLabel(it,depth+1)}==true
            }
        }
        var diagnostic="not inspected"
        try { waitUntil {
            // Rotation and dynamic rows can leave UiAutomation's node cache
            // referring to the previous layout. Re-resolve from the service,
            // keeping the same label, enabled-state and host delivery checks.
            if(Build.VERSION.SDK_INT>=34)uiAutomation.clearCache()
            var target = findNode {
                it.isVisibleToUser && when {
                    !id.isNullOrEmpty() -> it.viewIdResourceName == id &&
                        (text.isNullOrEmpty() || it.text?.toString() == text) &&
                        (description.isNullOrEmpty() || it.contentDescription?.toString() == description)
                    !description.isNullOrEmpty() -> it.contentDescription?.toString() == description
                    else -> it.text?.toString() == text
                }
            }
            diagnostic=if(target==null) "matching visible control not found" else "matched"
            // Virtual IDs may be recycled by a layout change after discovery.
            // Never act if refreshing changed the selected control's identity.
            if(target!=null && (!target.refresh() || !matches(target)))return@waitUntil false
            var clicked = false
            val chain=mutableListOf<String>()
            while (target != null && !clicked) {
                if(!target.refresh()) {chain.add("stale ancestor");break}
                val rect=Rect().also {target.getBoundsInScreen(it)}
                chain.add("enabled=${target.isEnabled} visible=${target.isVisibleToUser} class=${target.className} id=${target.viewIdResourceName} actions=${target.actionList.map {it.id}} bounds=$rect")
                diagnostic=chain.joinToString(" -> ")
                if (target.isEnabled && target.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) {
                    if(!ownsLabel(target)) {diagnostic+=" label changed before action";break}
                    fun label(value:AccessibilityNodeInfo)=if(value.isEditable || value.isPassword) "[editable]" else
                        (value.contentDescription?:value.text?:value.className).toString().take(100)
                    actionTrace.addLast("$phase intended=$traceLabel actual=${label(target)}")
                    while(actionTrace.size>24)actionTrace.removeFirst()
                    clicked = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    diagnostic+=" actionAccepted=$clicked"
                    break
                }
                target = target.parent
            }
            clicked
        }} catch(error:Throwable) {
            throw IllegalStateException("Control click failed during $phase; $diagnostic",error)
        }
    }
    private fun hardwareKey(event: KeyEvent) {
        // Use the emulator-only UiAutomation channel for hardware events, just
        // as for mouse input; Instrumentation.sendKeySync cannot inject across
        // the separate test/application UIDs on every Android version.
        val now = SystemClock.uptimeMillis()
        val hardware = KeyEvent(if (event.downTime > 0) event.downTime else now, now,
            event.action, event.keyCode, event.repeatCount, event.metaState,
            android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        check(uiAutomation.injectInputEvent(hardware, true)) { "Hardware key ${event.keyCode}/${event.action} was not delivered" }
    }

    private fun mouse(action: Int, x: Float, y: Float, buttons: Int, down: Long, wheel: Float = 0f) {
        val properties = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val coordinates = MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = if (buttons == 0) 0f else 1f; setAxisValue(MotionEvent.AXIS_VSCROLL, wheel) }
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 1, arrayOf(properties), arrayOf(coordinates), 0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        try { check(uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
        SystemClock.sleep(80)
    }
    private fun touch(x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { check(uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
    }
    private fun touchDrag(x:Float,y:Float,endX:Float,endY:Float) {
        // Use a real finger tool with pressure/size, just as the desktop
        // gesture tests do; setting only the event source leaves tool unknown.
        fingerGesture(listOf(x to y), dx=endX-x, dy=endY-y, moveIntervalMs=30)
    }
    private fun fingerGesture(points: List<Pair<Float, Float>>, dx: Float = 0f, dy: Float = 0f, holdMs: Long = 0,
                              cancel: Boolean = false, pauseBeforeReleaseMs: Long = 0, fixedTiming: Boolean = false,
                              moveIntervalMs: Long = 24, pauseAfterFirstMoveMs: Long = 0,
                              afterFirstLift: () -> Unit = {}, beforeRelease: () -> Unit = {}) {
        // Keep velocity samples deterministic even when synchronous injection
        // stalls on a loaded emulator. Every event still arrives in order.
        val down = SystemClock.uptimeMillis() - if (fixedTiming) 1000 else 0
        var eventTime = down
        fun inject(action: Int, count: Int, fraction: Float) {
            val properties = Array(count) { index ->
                MotionEvent.PointerProperties().apply { id = index; toolType = MotionEvent.TOOL_TYPE_FINGER }
            }
            val coordinates = Array(count) { index ->
                MotionEvent.PointerCoords().apply {
                    x = points[index].first + dx * fraction
                    y = points[index].second + dy * fraction
                    pressure = 1f
                    size = .1f
                }
            }
            val event = MotionEvent.obtain(down, if (fixedTiming) eventTime else SystemClock.uptimeMillis(), action, count, properties,
                coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { check(uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        inject(MotionEvent.ACTION_DOWN, 1, 0f)
        for (index in 1 until points.size) {
            inject(MotionEvent.ACTION_POINTER_DOWN or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), index + 1, 0f)
        }
        if (holdMs > 0) SystemClock.sleep(holdMs)
        eventTime += holdMs
        if (dx != 0f || dy != 0f) for (step in 1..6) {
            eventTime += moveIntervalMs
            inject(MotionEvent.ACTION_MOVE, points.size, step / 6f)
            if(step==1 && pauseAfterFirstMoveMs>0) {
                SystemClock.sleep(pauseAfterFirstMoveMs)
                eventTime+=pauseAfterFirstMoveMs
            }
            SystemClock.sleep(moveIntervalMs)
        }
        if (pauseBeforeReleaseMs > 0) SystemClock.sleep(pauseBeforeReleaseMs)
        try { beforeRelease() }
        catch (error: Throwable) {
            // A failed assertion must not leave injected fingers down and
            // contaminate later checks or suppress the app's release path.
            eventTime += moveIntervalMs
            runCatching { inject(MotionEvent.ACTION_CANCEL, points.size, 1f) }
            throw error
        }
        eventTime += pauseBeforeReleaseMs + moveIntervalMs
        if (cancel) inject(MotionEvent.ACTION_CANCEL, points.size, 1f)
        else {
            for (index in points.lastIndex downTo 1) {
                inject(MotionEvent.ACTION_POINTER_UP or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), index + 1, 1f)
                if(index==points.lastIndex)try {afterFirstLift()} catch(error:Throwable) {
                    inject(MotionEvent.ACTION_CANCEL,index,1f);throw error
                }
            }
            inject(MotionEvent.ACTION_UP, 1, 1f)
        }
    }
    private fun captureWindow(activity: Activity): Bitmap? {
        val finished = CountDownLatch(1)
        var image: Bitmap? = null
        var status = PixelCopy.ERROR_UNKNOWN
        runOnMainSync {
            val decor = activity.window.decorView
            if (decor.width <= 0 || decor.height <= 0) {
                finished.countDown()
                return@runOnMainSync
            }
            val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            image = bitmap
            try {
                PixelCopy.request(activity.window, bitmap, { result ->
                    status = result
                    finished.countDown()
                }, Handler(Looper.getMainLooper()))
            } catch (_: IllegalArgumentException) {
                // Rotation can detach the Window surface between layout/focus
                // and capture. Treat it as a retryable missing test frame.
                finished.countDown()
            }
        }
        check(finished.await(3, TimeUnit.SECONDS)) { "Window capture did not complete" }
        if (status == PixelCopy.SUCCESS) return image
        image?.recycle()
        return null
    }
    private fun saveScreenshot(name: String, activity: Activity? = null) {
        var image: Bitmap? = null
        waitUntil {
            val current = resumedActivity?.takeIf { !it.isDestroyed && it.hasWindowFocus() } ?: activity
            image = if (activity == null) uiAutomation.takeScreenshot() else current?.let(::captureWindow)
            image != null
        }
        val bitmap=checkNotNull(image)
        try { targetContext.cacheDir.resolve(name).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
    }
}
