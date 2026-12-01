@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.omaremote.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.view.KeyEvent as AndroidKeyEvent
import android.util.Base64
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.key
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.focusable
import androidx.compose.foundation.clickable
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.stateDescription
import kotlin.math.roundToInt
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.net.HttpURLConnection
import java.net.URL
import java.io.BufferedInputStream
import java.util.UUID
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import java.security.KeyStore

private enum class Screen { SERVERS, CREDENTIALS, ADD_SERVER, ADD_CREDENTIAL, SESSION, SETTINGS }
private data class HostTrustRequest(val host:ServerProfile,val fingerprint:String)

internal data class ServerProfile(
    val id: String,
    val name: String,
    val address: String,
    val credentialId: String,
    val favorite: Boolean = false,
    val group: String = "",
    val fingerprint: String = "",
    val deviceToken: String = "",
) {
    override fun toString() = "ServerProfile(id=$id, name=$name, address=$address, credentialId=$credentialId, deviceToken=[redacted])"
}

internal data class CredentialProfile(
    val id: String,
    val name: String,
    val secret: String,
    val username: String = "",
) {
    val isLinuxLogin: Boolean get() = username.isNotEmpty()
    override fun toString() = "CredentialProfile(id=$id, name=[redacted], username=[redacted], secret=[redacted])"
}

private val OmaremoteGreen = Color(0xFF9BE34B)
private val OmaremoteBlue = Color(0xFF2D9CDB)
private val OmaremoteInk = Color(0xFF0B1012)
private val OmaremoteMist = Color(0xFFF2F5EF)
private val LibraryStorageLock = Any()
private var libraryModelGeneration = 0L
@Volatile private var libraryStorageUncertain = false

class MainActivity : ComponentActivity() {
    private lateinit var model: OmaremoteState
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HostTransport.configure(getSharedPreferences("omaremote", Context.MODE_PRIVATE))
        migrateLegacyProfiles(applicationContext, getSharedPreferences("omaremote", Context.MODE_PRIVATE))
        model = ViewModelProvider(this, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = OmaremoteState() as T
        })[OmaremoteState::class.java]
        model.initialize(applicationContext)
        MainActivityHolder.activity = this
        setContent { OmaremoteApp(applicationContext, model) }
    }

    override fun onStart() {
        super.onStart()
        model.enterVisibleSession()
    }

    override fun onStop() {
        android.util.Log.i("OmaremoteSession", "event=activity_stopped configuration=$isChangingConfigurations")
        if (!isChangingConfigurations && ::model.isInitialized) model.leaveVisibleSession()
        super.onStop()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            DesktopStream.stopWithExitPolicy()
        }
        if (MainActivityHolder.activity === this) MainActivityHolder.activity = null
        super.onDestroy()
    }
}

/** In-memory only: credentials are never serialized into Android saved state. */
private class OmaremoteState : ViewModel() {
    val connectionAttempts = ConnectionAttemptGate()
    var sessionVisible by mutableStateOf(false); private set
    private val backgroundHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val backgroundGrace = BackgroundSessionGracePeriod(
        nowMillis = { android.os.SystemClock.elapsedRealtime() },
        schedule = { delay, action ->
            val task = Runnable { action() }
            backgroundHandler.postDelayed(task, delay)
            val cancel: () -> Unit = { backgroundHandler.removeCallbacks(task) }
            cancel
        },
        onExpired = { disconnectSession(background = true) },
    )
    private var initialized = false
    var cleared = false; private set
    var screen by mutableStateOf(Screen.SERVERS)
    var recoveryRequired by mutableStateOf(false)
    var servers by mutableStateOf<List<ServerProfile>>(emptyList())
    var credentials by mutableStateOf<List<CredentialProfile>>(emptyList())
    var editingServer by mutableStateOf<ServerProfile?>(null)
    var editingCredential by mutableStateOf<CredentialProfile?>(null)
    var activeServer by mutableStateOf<ServerProfile?>(null)
    var activeSessionToken by mutableStateOf("")
    var frame by mutableStateOf<Bitmap?>(null)
    var realtime by mutableStateOf<RealtimeDesktop?>(null)
    var viewportSession by mutableStateOf<DesktopViewportSession?>(null)
    var status by mutableStateOf("Ready")
    var statusServerId by mutableStateOf<String?>(null)
    var darkTheme by mutableStateOf(false)
    var lockOnExit by mutableStateOf(true)
    var videoQuality by mutableStateOf(VideoQuality.AUTOMATIC)
    var hostDetails by mutableStateOf<Map<HostDetailsKey, HostDetails>>(emptyMap())
    var trackpadPreferences by mutableStateOf(TrackpadPreferences())
    var registering by mutableStateOf(false)
    var pendingTrust by mutableStateOf<HostTrustRequest?>(null)
    var needsLinuxSignIn by mutableStateOf(false)
    val backups = BackupTransfers()

    private var libraryGeneration = 0L

    fun initialize(context: Context) {
        if (initialized) return
        val preferences = context.getSharedPreferences("omaremote", Context.MODE_PRIVATE)
        synchronized(LibraryStorageLock) {
            ++libraryModelGeneration
            reloadLibrary(context, preferences)
        }
        darkTheme = preferences.getBoolean("dark_theme", false)
        lockOnExit = preferences.getBoolean("lock_on_exit", true)
        videoQuality = VideoQuality.fromSaved(preferences.getString("video_quality", null))
        trackpadPreferences = TrackpadPreferences(
            TrackpadSpeed.fromSaved(preferences.getString("trackpad_speed", null)),
            preferences.getBoolean("trackpad_momentum", false),
            normalizedPointerSpeed(preferences.getFloat("trackpad_sensitivity",
                TrackpadSpeed.fromSaved(preferences.getString("trackpad_speed", null)).multiplier)),
        )
        initialized = true
    }

    fun enterVisibleSession() {
        backgroundGrace.enter()
        sessionVisible = true
        connectionAttempts.enter()
        activeServer?.let { server ->
            DesktopStream.bindingFor(server.address, activeSessionToken)?.let { binding ->
                publishVisibility(server, binding, background = false)
            }
        }
    }

    private fun publishVisibility(server: ServerProfile, binding: ControlBinding, background: Boolean) {
        val body = DesktopStream.recordVisibility(server.address, activeSessionToken, binding, background) ?: return
        // The heartbeat carries the same state if this immediate update is lost.
        postJson(server.address, activeSessionToken, "/session/visibility", body, binding) {}
    }

    fun leaveVisibleSession() {
        sessionVisible = false
        connectionAttempts.leave()
        val wasConnecting = registering
        registering = false
        pendingTrust = null
        val server = activeServer
        val binding = server?.let { DesktopStream.bindingFor(it.address, activeSessionToken) }
        if (screen == Screen.SESSION && status == "Live desktop connected" && binding != null) {
            // Release a drag immediately; only the connection gets a grace period.
            releasePointerButtons(server.address, activeSessionToken, binding)
            publishVisibility(server, binding, background = true)
            backgroundGrace.leave()
            android.util.Log.i("OmaremoteSession", "event=background_grace_started timeout_ms=${BackgroundSessionGracePeriod.TIMEOUT_MILLIS}")
            return
        }
        if (screen == Screen.SESSION) { disconnectSession(background = true); return }
        if (DesktopStream.currentGeneration() == null) {
            if(wasConnecting)status="Connection cancelled"
            return
        }
        disconnectSession(background = true)
    }

    private fun reloadLibrary(context: Context, preferences: android.content.SharedPreferences) {
        libraryGeneration = libraryModelGeneration
        val library = runCatching {
            check(!libraryStorageUncertain && !libraryJournal(context).pending())
            val hosts = loadServers(context, preferences)
            val secrets = loadCredentials(context, preferences)
            BackupArchive.validate(hosts, secrets)
            hosts to secrets
        }.getOrNull()
        recoveryRequired = library == null
        servers = library?.first.orEmpty()
        credentials = library?.second.orEmpty()
    }

    fun refreshLibraryIfStale(context: Context, preferences: android.content.SharedPreferences): Boolean =
        synchronized(LibraryStorageLock) {
            if (libraryGeneration == libraryModelGeneration) return@synchronized false
            reloadLibrary(context, preferences)
            true
        }

    fun saveCurrentLibrary(
        context: Context,
        preferences: android.content.SharedPreferences,
        hosts: List<ServerProfile>,
        secrets: List<CredentialProfile>,
        allowRecovery: Boolean = false,
    ): Boolean = synchronized(LibraryStorageLock) {
        if (libraryGeneration != libraryModelGeneration) return@synchronized false
        if (!allowRecovery && (libraryStorageUncertain || libraryJournal(context).pending())) {
            recoveryRequired = true
            return@synchronized false
        }
        saveLibrary(context, preferences, hosts, secrets).also { saved ->
            if (saved) libraryGeneration = libraryModelGeneration
        }
    }

    fun saveRestoredLibrary(
        context: Context,
        preferences: android.content.SharedPreferences,
        restored: BackupLibrary,
        cancellation: SerialWork.Cancellation,
    ): Boolean = synchronized(LibraryStorageLock) {
        cancellation.check()
        if (libraryGeneration != libraryModelGeneration) return@synchronized false
        saveLibrary(context, preferences, restored.first, restored.second).also { saved ->
            if (saved) libraryGeneration = libraryModelGeneration
        }
    }

    fun disconnectSession(background: Boolean = false) {
        // Explicit disconnect revokes late recovery/login callbacks even while
        // the Activity remains visible. Old-lease cleanup must still complete.
        connectionAttempts.cancel()
        registering = false
        pendingTrust = null
        backgroundGrace.cancel()
        viewportSession?.close(); viewportSession = null
        status = "Disconnecting…"
        val reason = if (background) "background" else "user"
        android.util.Log.i("OmaremoteSession", "event=session_disconnect_requested reason=$reason")
        DesktopStream.disconnect(lockOnExit) { result ->
            if (result.isSuccess) android.util.Log.i("OmaremoteSession", "event=session_disconnected reason=$reason outcome=confirmed")
            else {
                val error = result.exceptionOrNull()
                android.util.Log.w("OmaremoteSession", "event=session_disconnect_unconfirmed reason=$reason cause=${error?.javaClass?.simpleName ?: "none"} socket_error=${error?.let(::socketFailureCategory) ?: "not_socket"}")
            }
            if (status == "Disconnecting…") {
                status = if (result.isSuccess) {
                    if (background) "Disconnected in background" else "Disconnected"
                } else "Disconnect unconfirmed. Check the host lock state."
            }
        }
        frame = null
        realtime = null
        activeSessionToken = ""
        screen = Screen.SERVERS
    }

    override fun onCleared() { backgroundGrace.cancel(); cleared = true; activeSessionToken=""; viewportSession?.close(); backups.close(); DesktopStream.stopWithExitPolicy() }
}

@Composable
private fun OmaremoteApp(context: Context, model: OmaremoteState) = with(model) {
    val storageContext = context.applicationContext
    val preferences = remember { context.getSharedPreferences("omaremote", Context.MODE_PRIVATE) }
    fun persist(hosts: List<ServerProfile>, secrets: List<CredentialProfile>): Boolean {
        if (libraryStorageUncertain || recoveryRequired) {
            recoveryRequired = true
            return false
        }
        if (backups.restoring) {
            android.widget.Toast.makeText(context, "Finish or cancel the pending restore first.", android.widget.Toast.LENGTH_SHORT).show()
            return false
        }
        val result = runCatching { saveCurrentLibrary(context, preferences, hosts, secrets) }
        val saved = result.getOrDefault(false)
        if (libraryStorageUncertain) recoveryRequired = true
        if (saved) {
            servers = hosts
            credentials = secrets
        } else {
            val message = if (refreshLibraryIfStale(context, preferences)) {
                "Saved connections changed. Review the updated list and try again."
            } else {
                (result.exceptionOrNull() as? BackupSizeException)?.message
                    ?: "Changes could not be saved. Check storage access and retry."
            }
            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
        }
        return saved
    }
    fun showSession(host:ServerProfile,token:String,signInBudget:SignInRefreshBudget,onSignInRequired:()->Unit) {
        val retainedZoom = viewportSession?.takeIf {screen == Screen.SESSION && activeServer?.id == host.id}?.zoomState?.value
        viewportSession?.close()
        activeServer=host;activeSessionToken=token;frame=null;realtime=null;status="Connecting…";screen=Screen.SESSION
        var detailsRequested = false
        val qualityForSession = videoQuality
        val coordinator = DesktopViewportSession()
        retainedZoom?.let {coordinator.zoomState.value=it}
        viewportSession = coordinator
        startDesktopSession(context,host.address,token,host.fingerprint,signInBudget,
            { if(viewportSession === coordinator)onSignInRequired() },
            { if(screen == Screen.SESSION && viewportSession === coordinator)realtime=it },
            requestedQuality=qualityForSession,
            isVisible={sessionVisible}, onBackgroundFailure={disconnectSession(background=true)},
            onReconnectAfterCleanup={
                if (viewportSession === coordinator && screen == Screen.SESSION && sessionVisible) {
                    coordinator.close(); viewportSession = null
                    frame = null; realtime = null; activeSessionToken = ""
                    screen = Screen.SERVERS
                    onSignInRequired()
                }
            },
            onReady={ video ->
                if(viewportSession === coordinator && !detailsRequested) {
                    detailsRequested=true
                    hostDetails=hostDetails + (HostDetailsKey(host.id,host.address,host.fingerprint) to video.hostDetails)
                    video.readHostDetails { details ->
                        if(!cleared && servers.any {it.id==host.id && it.address==host.address && it.fingerprint==host.fingerprint})
                            hostDetails=hostDetails + (HostDetailsKey(host.id,host.address,host.fingerprint) to details)
                    }
                }
            }) { result,image ->
                if(screen == Screen.SESSION && viewportSession === coordinator) {
                    status=result
                    if(image!=null || result!="Reconnecting…")frame=image
                } else image?.recycle()
            }
    }

    fun authenticateAndConnect(host:ServerProfile,signInBudget:SignInRefreshBudget=SignInRefreshBudget(),freshSignInAfterTimeout:Boolean=false) {
        if(cleared || !sessionVisible)return
        if(!freshSignInAfterTimeout && DesktopStream.needsCleanup(host.address,host.fingerprint)) {
            registering=true;status="Checking previous session…"
            val recoveryAttempt=connectionAttempts.begin()
            DesktopStream.recoverCleanup(host.address,host.fingerprint) { result ->
                if(!cleared && connectionAttempts.accepts(recoveryAttempt)) {
                    registering=false
                    if (!sessionVisible || servers.none { it == host }) return@recoverCleanup
                    val remaining = DesktopStream.cleanupTimeRemaining(host.address, host.fingerprint)
                    val canReconnect = screen == Screen.SERVERS &&
                        credentials.any { it.id == host.credentialId && it.isLinuxLogin }
                    when {
                        result.isSuccess -> authenticateAndConnect(host, signInBudget)
                        canReconnect && remaining == 0L ->
                            // Keep the unresolved close. The host still enforces recovery and admission.
                            authenticateAndConnect(host, signInBudget, freshSignInAfterTimeout = true)
                        canReconnect && remaining != null -> {
                            val delay = minOf(5_000L, remaining)
                            status = "Reconnecting in ${(delay + 999) / 1_000}s…"
                            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                if (!cleared && sessionVisible && screen == Screen.SERVERS && !registering &&
                                    connectionAttempts.accepts(recoveryAttempt) && servers.any { it == host }) {
                                    authenticateAndConnect(host, signInBudget)
                                }
                            }, delay)
                        }
                        else -> status = "Couldn’t confirm the previous session ended. Check the connection and tap Connect to retry."
                    }
                }
            }
            return
        }
        val login=credentials.firstOrNull { it.id==host.credentialId }
        if(login==null) {registering=false;editingServer=host;screen=Screen.ADD_SERVER;status="Choose credentials for this host";return}
        val signInRequired = {
            val currentHost=servers.firstOrNull { it.id==host.id }?:host
            if(credentials.firstOrNull { it.id==currentHost.credentialId }?.isLinuxLogin==true)authenticateAndConnect(currentHost,signInBudget)
            else {
                registering=false;frame=null;editingServer=currentHost;needsLinuxSignIn=true;screen=Screen.ADD_SERVER
                status="Save your Linux sign-in once to enable unlocking and automatic reconnect."
            }
        }
        if(!login.isLinuxLogin) {
            if (freshSignInAfterTimeout) return
            registering=false
            val token=deviceAuthorization(host,login)
            if(token!=null)showSession(host,token,signInBudget,signInRequired) else {editingServer=host;screen=Screen.ADD_SERVER;status="Enter your Linux credentials"}
            return
        }
        registering=true;status="Signing in to ${host.name}…"
        val attempt=connectionAttempts.begin()
        loginHost(host.address,login.username,login.secret,host.fingerprint,host.deviceToken,stillAccepted={connectionAttempts.accepts(attempt)}) { token,error ->
            if(!cleared && connectionAttempts.accepts(attempt)) {
                registering=false
                if(servers.none { it==host } || credentials.firstOrNull { it.id==login.id }!=login)status="Host or credentials changed. Connect again."
                else if(token==null)status=error?:"Sign-in failed"
                else {
                    val updated=host.copy(deviceToken=token)
                    if(updated==host || persist(servers.map { if(it.id==host.id)updated else it },credentials))showSession(updated,token,signInBudget,signInRequired)
                }
            }
        }
    }
    fun retrySession() {
        val host = activeServer ?: return
        if (registering || recoveryRequired || backups.restoring) return
        // A manual retry must not abandon an accepted lease or race its close.
        viewportSession?.close(); viewportSession = null
        frame = null; realtime = null; activeSessionToken = ""
        screen = Screen.SERVERS
        status = "Disconnecting…"
        val retryAttempt=connectionAttempts.begin()
        DesktopStream.disconnect(lockOnExit) { result ->
            if (!cleared && activeServer == host && status == "Disconnecting…") {
                // Completion clears the busy state even if Settings is open.
                // Reconnect only while the user is still viewing the server list.
                status = if (result.isSuccess) "Disconnected"
                    else "Disconnect unconfirmed. Open Omaremote Host to check recovery before reconnecting."
                if (screen == Screen.SERVERS && connectionAttempts.accepts(retryAttempt)) {
                    // Retry was explicit. Let the connection flow reconcile an
                    // unconfirmed close instead of requiring a second tap.
                    authenticateAndConnect(host)
                }
            }
        }
    }
    fun connect(host:ServerProfile) {
        if(registering || backups.restoring || recoveryRequired || DesktopStream.isClosing())return
        statusServerId = host.id
        if(host.credentialId.isEmpty()) {editingServer=host;screen=Screen.ADD_SERVER;status="Choose credentials for this host";return}
        if(host.fingerprint.isNotEmpty())authenticateAndConnect(host)
        else {
            registering=true;status="Checking ${host.name}…"
            val attempt=connectionAttempts.begin()
            Thread {
                val result=runCatching { HostTransport.inspectIdentity(normalizeAddress(host.address)) }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if(!cleared && connectionAttempts.accepts(attempt))result.onSuccess { pendingTrust=HostTrustRequest(host,it) }.onFailure {registering=false;status=connectionProblem(it,ConnectionStage.IDENTITY).message}
                }
            }.start()
        }
    }
    BackHandler(enabled = screen != Screen.SERVERS && screen != Screen.SESSION) { needsLinuxSignIn=false;screen = Screen.SERVERS }

    OmaremoteTheme(darkTheme) {
        val colors = MaterialTheme.colorScheme
        SensitiveWindow(MainActivityHolder.activity?.window,
            screen in setOf(Screen.ADD_SERVER, Screen.ADD_CREDENTIAL, Screen.CREDENTIALS, Screen.SETTINGS))
        SideEffect {
            MainActivityHolder.activity?.window?.let { window ->
                window.statusBarColor = colors.surface.toArgb()
                window.navigationBarColor = colors.surfaceVariant.toArgb()
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
        }
        pendingTrust?.let { request ->
            var details by remember(request.fingerprint) { mutableStateOf(false) }
            AlertDialog(onDismissRequest={pendingTrust=null;registering=false;status="Connection cancelled"},
                title={Text("Trust this computer?")},
                text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Text("First connection to ${request.host.name} (${request.host.address}). Continue only if this is your computer. Omaremote will remember its identity and block unexpected identity changes.")
                    TextButton(shape = OmaremoteButtonShape, onClick={details=!details}){Text("Connection identity details")}
                    if(details)Text(request.fingerprint,style=MaterialTheme.typography.bodySmall)
                }},
                confirmButton={TextButton(shape = OmaremoteButtonShape, onClick={
                    pendingTrust=null
                    if(servers.none { it==request.host }){registering=false;status="Host changed. Connect again."}
                    else {
                        val verified=request.host.copy(fingerprint=request.fingerprint,deviceToken="")
                        if(persist(servers.map { if(it.id==verified.id)verified else it },credentials))authenticateAndConnect(verified) else registering=false
                    }
                }){Text("Trust & connect")}},
                dismissButton={TextButton(shape = OmaremoteButtonShape, onClick={pendingTrust=null;registering=false;status="Connection cancelled"}){Text("Cancel")}})
        }
        if (recoveryRequired && screen != Screen.SETTINGS) {
            LibraryRecoveryScreen(onRestore = { screen = Screen.SETTINGS }, onReset = {
                val saved = !backups.restoring && !registering && runCatching { saveCurrentLibrary(context, preferences, emptyList(), emptyList(), allowRecovery = true) }.getOrDefault(false)
                if (saved) { servers = emptyList(); credentials = emptyList(); recoveryRequired = false }
                else refreshLibraryIfStale(context, preferences)
                saved
            })
        } else when (screen) {
            Screen.SERVERS -> ServerHome(
                servers = servers,
                details = hostDetails,
                status = status,
                statusServerId = statusServerId,
                connectBusy = registering || status == "Disconnecting…",
                onAdd = { editingServer = null; screen = Screen.ADD_SERVER },
                onEdit = { editingServer = it; screen = Screen.ADD_SERVER },
                onDelete = { deleted ->
                    if (persist(servers.filterNot { it.id == deleted.id }, credentials)) {
                        statusServerId = null
                        status = "Server removed from this device"
                    }
                },
                onFavorite = { selected ->
                    persist(servers.map { if (it.id == selected.id) it.copy(favorite = !it.favorite) else it }, credentials)
                },
                onGroup = { selected, group ->
                    persist(servers.map { if (it.id == selected.id) it.copy(group = group) else it }, credentials)
                },
                onConnect = { selected -> selected?.let { connect(it) } },
                onSettings = { screen = Screen.SETTINGS },
                onCredentials = { screen = Screen.CREDENTIALS },
            )
            Screen.CREDENTIALS -> CredentialHome(
                credentials = credentials,
                servers = servers,
                onAdd = { editingCredential = null; screen = Screen.ADD_CREDENTIAL },
                onEdit = { editingCredential = it; screen = Screen.ADD_CREDENTIAL },
                onManageServer = { editingServer = it; screen = Screen.ADD_SERVER },
                onDelete = { deleted ->
                    persist(servers.map { if(it.credentialId==deleted.id)it.copy(credentialId="",deviceToken="") else it }, credentials.filterNot { it.id == deleted.id })
                },
                onBack = { screen = Screen.SERVERS },
            )
            Screen.ADD_SERVER -> AddServerScreen(
                existing=editingServer,credentials=credentials,requireLinuxSignIn=needsLinuxSignIn,onBack={needsLinuxSignIn=false;screen=Screen.SERVERS},
                onSaved={ updated,login ->
                    val next=servers.filterNot { it.id==updated.id }+updated
                    val secrets=if(login==null)credentials else credentials+login
                    if(persist(next,secrets)){
                        val connectNow=needsLinuxSignIn
                        needsLinuxSignIn=false;statusServerId=updated.id;status="Host saved";screen=Screen.SERVERS
                        if(connectNow)connect(updated)
                        true
                    }else false
                },
            )
            Screen.ADD_CREDENTIAL -> CredentialEditorScreen(
                existing = editingCredential,
                onBack = { screen = Screen.CREDENTIALS },
                onSaved = { updated ->
                    val next = if (editingCredential == null) credentials + updated else credentials.map { if (it.id == updated.id) updated else it }
                    if (persist(servers.map { if(it.credentialId==updated.id)it.copy(deviceToken="") else it }, next)) screen = Screen.CREDENTIALS
                },
            )
            Screen.SESSION -> SessionScreen(
                sessionVisible = sessionVisible,
                server = activeServer,
                frame = frame,
                realtime = realtime,
                status = status,
                context = context,
                // Reuse the already-authenticated in-memory session token.
                // Keystore decryption must not run on each UI recomposition.
                token = activeSessionToken,
                lockOnExit = lockOnExit,
                videoQuality = videoQuality,
                onVideoQualityChange = { selected ->
                    videoQuality = selected
                    preferences.edit().putString("video_quality", selected.id).apply()
                },
                trackpadPreferences = trackpadPreferences,
                onTrackpadChange = { updated ->
                    trackpadPreferences = updated
                    preferences.edit().putString("trackpad_speed", updated.speed.name)
                        .putBoolean("trackpad_momentum", updated.momentum)
                        .putFloat("trackpad_sensitivity", updated.sensitivity).apply()
                },
                viewportSession = viewportSession,
                onBack = { disconnectSession() },
                onRetry = { retrySession() },
            )
            Screen.SETTINGS -> SettingsScreen(
                context = context,
                servers = servers,
                credentials = credentials,
                darkTheme = darkTheme,
                lockOnExit = lockOnExit,
                videoQuality = videoQuality,
                onVideoQualityChange = { selected ->
                    videoQuality=selected; preferences.edit().putString("video_quality",selected.id).apply()
                },
                trackpadPreferences = trackpadPreferences,
                onTrackpadChange = { updated ->
                    trackpadPreferences = updated
                    preferences.edit().putString("trackpad_speed", updated.speed.name)
                        .putBoolean("trackpad_momentum", updated.momentum)
                        .putFloat("trackpad_sensitivity", updated.sensitivity).apply()
                },
                onLockOnExitChange = { enabled ->
                    lockOnExit = enabled
                    preferences.edit().putBoolean("lock_on_exit", enabled).apply()
                },
                canExport = !recoveryRequired,
                canRestore = !registering,
                transfers = backups,
                onThemeChange = { enabled ->
                    darkTheme = enabled
                    preferences.edit().putBoolean("dark_theme", enabled).apply()
                },
                saveRestored = { restored, cancellation -> saveRestoredLibrary(storageContext, preferences, restored, cancellation) },
                onRestored = { restored ->
                    if (!refreshLibraryIfStale(storageContext, preferences)) {
                        servers = restored.first; credentials = restored.second; recoveryRequired = false
                    }
                },
                onRestoreFailed = {
                    refreshLibraryIfStale(storageContext, preferences)
                    if (libraryStorageUncertain) recoveryRequired = true
                },
                onBack = { screen = Screen.SERVERS },
            )
        }
    }
}

@Composable
private fun LibraryRecoveryScreen(onRestore: () -> Unit, onReset: () -> Boolean) {
    var confirmReset by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf(false) }
    if (confirmReset) AlertDialog(onDismissRequest = { confirmReset = false },
        title = { Text("Reset this device's library?") },
        text = { Text("Delete all locally saved connections and credentials? Host access is not revoked. You will need to restore a backup or pair your hosts again.") },
        confirmButton = { TextButton(shape = OmaremoteButtonShape, onClick = { failure = !onReset(); confirmReset = false }) { Text("Reset local library") } },
        dismissButton = { TextButton(shape = OmaremoteButtonShape, onClick = { confirmReset = false }) { Text("Cancel") } })
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(28.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Spacer(Modifier.height(32.dp))
            Icon(AppSymbol.Key.vector, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
            Text("Saved connections need attention", style = MaterialTheme.typography.headlineMedium)
            Text("Some saved data could not be opened. Your stored records have been kept to prevent accidental loss.")
            Text("Restore an encrypted .orb backup, or deliberately reset this device and pair your hosts again. A missing Android Keystore key cannot be recreated from encrypted records.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(shape = OmaremoteButtonShape, onClick = onRestore) { Text("Restore a backup") }
            OutlinedButton(shape = OmaremoteButtonShape, onClick = { confirmReset = true }) { Text("Reset local library…") }
            if (failure) Text("The reset could not be saved. Check available storage and retry.", color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun ServerHome(
    servers: List<ServerProfile>,
    details: Map<HostDetailsKey, HostDetails>,
    status: String,
    statusServerId: String?,
    connectBusy: Boolean,
    onAdd: () -> Unit,
    onEdit: (ServerProfile) -> Unit,
    onDelete: (ServerProfile) -> Unit,
    onFavorite: (ServerProfile) -> Unit,
    onGroup: (ServerProfile, String) -> Boolean,
    onConnect: (ServerProfile?) -> Unit,
    onSettings: () -> Unit,
    onCredentials: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val largeText = LocalDensity.current.fontScale >= 1.3f
    var showSearch by remember { mutableStateOf(false) }
    val serverGridState = rememberLazyGridState()
    LaunchedEffect(showSearch) {
        // Inserting search above scrolled cards preserves their visible item.
        // Bring the newly opened controls into view instead of leaving them hidden.
        if (showSearch) serverGridState.scrollToItem(0)
    }
    var deleting by remember { mutableStateOf<ServerProfile?>(null) }
    var grouping by remember { mutableStateOf<ServerProfile?>(null) }
    grouping?.let { server ->
        HostGroupDialog(server, servers.map { it.group }.filter { it.isNotBlank() }.distinct().sorted(),
            onDismiss = { grouping = null }, onSave = { group ->
                onGroup(server, group).also { if (it) grouping = null }
            })
    }
    deleting?.let { server ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Remove ${server.name}?") },
            text = { Text("Remove this saved connection from this device? Its credential profile remains available. Host access is not revoked.") },
            confirmButton = { TextButton(shape = OmaremoteButtonShape, onClick = { onDelete(server); deleting = null }) { Text("Remove server") } },
            dismissButton = { TextButton(shape = OmaremoteButtonShape, onClick = { deleting = null }) { Text("Cancel") } })
    }
    var favoritesOnly by remember { mutableStateOf(false) }
    val visibleServers = servers.filter { server ->
        (!favoritesOnly || server.favorite) && (query.isBlank() || "${server.name} ${server.address} ${server.group}".contains(query, ignoreCase = true))
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val expanded = maxWidth >= 840.dp
        val showRail = maxWidth >= 600.dp
        Row(Modifier.fillMaxSize()) {
            if (showRail) {
                NavigationRail(Modifier.fillMaxHeight(), containerColor = MaterialTheme.colorScheme.surface) {
                    Spacer(Modifier.height(12.dp))
                    Image(painterResource(R.drawable.omaremote_emblem), null, modifier = Modifier.size(36.dp))
                    Spacer(Modifier.height(12.dp))
                    NavigationRailItem(selected = true, onClick = {}, icon = { Icon(AppSymbol.Desktop.vector, null) }, label = { Text("Servers") })
                    NavigationRailItem(selected = false, onClick = onCredentials, icon = { Icon(AppSymbol.Key.vector, null) }, label = { Text("Credentials") })
                    NavigationRailItem(selected = false, onClick = onSettings, icon = { Icon(AppSymbol.Settings.vector, null) }, label = { Text("Settings") })
                }
            }
            Scaffold(
                modifier = Modifier.weight(1f),
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    TopAppBar(
                        title = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (!showRail) Image(painterResource(R.drawable.omaremote_emblem), null, Modifier.size(28.dp))
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    if (!largeText) Text("OMAREMOTE", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text("Your desktops", style = MaterialTheme.typography.titleLarge, maxLines = 1,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                }
                            }
                        },
                        actions = {
                            if (servers.isNotEmpty()) IconButton(onClick = {
                                showSearch = !showSearch
                                if (!showSearch) { query = ""; favoritesOnly = false }
                            }) { Icon(if (showSearch) AppSymbol.Close.vector else AppSymbol.Search.vector,
                                if (showSearch) "Close search and filters" else "Search and filter servers") }
                            IconButton(onClick = onAdd) { Icon(AppSymbol.Add.vector, "Add server") }
                        },
                    )
                },
                bottomBar = {
                    if (!showRail) NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                        NavigationBarItem(selected = true, onClick = {}, icon = { Icon(AppSymbol.Desktop.vector, null) }, label = { Text("Servers", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) })
                        NavigationBarItem(selected = false, onClick = onCredentials, icon = { Icon(AppSymbol.Key.vector, null) }, label = { Text("Credentials", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) })
                        NavigationBarItem(selected = false, onClick = onSettings, icon = { Icon(AppSymbol.Settings.vector, null) }, label = { Text("Settings", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) })
                    }
                },
            ) { padding ->
                BrandedScreenBackground(Modifier.fillMaxSize().padding(padding)) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                val columns = if (expanded) ((maxWidth - 56.dp + 16.dp) / 320.dp).toInt().coerceAtLeast(1) else 1
                LazyVerticalGrid(
                    state = serverGridState,
                    columns = GridCells.Fixed(columns),
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    contentPadding = PaddingValues(horizontal = if (expanded) 28.dp else 20.dp, vertical = 20.dp),
                ) {
                    if (servers.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("${servers.size} saved ${if (servers.size == 1) "computer" else "computers"}",
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (status != "Ready" && servers.none { it.id == statusServerId }) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Text(status, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (showSearch && servers.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            OutlinedTextField(query, { query = it }, label = { Text("Search servers") },
                                leadingIcon = { Icon(AppSymbol.Search.vector, null) },
                                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(AppSymbol.Close.vector, "Clear search") } },
                                modifier = Modifier.fillMaxWidth(), singleLine = true)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(shape = OmaremoteButtonShape, selected = !favoritesOnly, onClick = { favoritesOnly = false }, label = { Text("All servers") })
                                FilterChip(shape = OmaremoteButtonShape, selected = favoritesOnly, onClick = { favoritesOnly = true }, label = { Text("Favorites") })
                            }
                        }
                    }
                    if (servers.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surface) {
                                Column(Modifier.padding(28.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                    Image(painterResource(R.drawable.omaremote_wordmark), null, Modifier.widthIn(max = 240.dp).height(64.dp), contentScale = ContentScale.Fit)
                                    Text("Make your first connection", style = MaterialTheme.typography.titleLarge)
                                    Text("Add your Omarchy host and sign in with your Linux account.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Button(shape = OmaremoteButtonShape, onClick = onAdd) { Icon(AppSymbol.Add.vector, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Add server") }
                                }
                            }
                        }
                    } else {
                        if (visibleServers.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                            Column(Modifier.padding(vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("No matching servers", style = MaterialTheme.typography.titleLarge)
                                Text("Try another search or show all servers.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                TextButton(shape = OmaremoteButtonShape, onClick = { query = ""; favoritesOnly = false }) { Text("Clear filters") }
                            }
                        }
                        val featured = servers.size == 1
                        val rowSize = if (featured) 1 else columns
                        items(visibleServers.sortedByDescending { it.favorite }.chunked(rowSize),
                            key = { it.first().id }, span = { GridItemSpan(maxLineSpan) }) { profiles ->
                            Row(
                                Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                profiles.forEach { profile ->
                                    key(profile.id) {
                                        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                                            ServerCard(
                                                server = profile,
                                                featured = featured,
                                                details = details[HostDetailsKey(profile.id,profile.address,profile.fingerprint)],
                                                sessionStatus = status.takeIf { profile.id == statusServerId && it != "Ready" },
                                                connectBusy = connectBusy,
                                                onConnect = { onConnect(profile) },
                                                onEdit = { onEdit(profile) },
                                                onFavorite = { onFavorite(profile) },
                                                onGroup = { grouping = profile },
                                                onDelete = { deleting = profile },
                                                modifier = Modifier.fillMaxHeight(),
                                            )
                                        }
                                    }
                                }
                                repeat(rowSize - profiles.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
                }
                }
            }
        }
    }
}

@Composable
private fun ServerCard(
    server: ServerProfile,
    featured: Boolean,
    details: HostDetails?,
    sessionStatus: String?,
    connectBusy: Boolean,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onFavorite: () -> Unit,
    onGroup: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var hostStatus by remember(server.id, server.address, server.fingerprint) { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val largeText = LocalDensity.current.fontScale >= 1.3f
    Surface(modifier = modifier.widthIn(max = if(featured) 720.dp else 480.dp).fillMaxWidth(),
        shape = RoundedCornerShape(20.dp), color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = .65f))) {
        Column(Modifier.padding(if(featured) 24.dp else 20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(modifier = Modifier.padding(end = 14.dp).size(if(featured && !largeText) 60.dp else 44.dp),
                    color = colors.surfaceContainerHigh, shape = RoundedCornerShape(14.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(AppSymbol.Desktop.vector, null, Modifier.size(24.dp), tint = colors.secondary)
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    if (server.group.isNotBlank()) Text(server.group, style = MaterialTheme.typography.labelSmall, color = colors.secondary)
                    Text(server.name, style = if(featured) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium, maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                IconButton(onClick = onFavorite) {
                    Icon(if (server.favorite) AppSymbol.StarFilled.vector else AppSymbol.Star.vector,
                        if (server.favorite) "Remove ${server.name} from favorites" else "Favorite ${server.name}",
                        tint = if (server.favorite) colors.primary else colors.onSurfaceVariant)
                }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(AppSymbol.More.vector, "Options for ${server.name}") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        Text(if (server.fingerprint.isBlank()) "Identity checked on first connection" else "Host identity remembered",
                            Modifier.widthIn(max = 260.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        HorizontalDivider()
                        DropdownMenuItem(leadingIcon = { Icon(AppSymbol.Edit.vector,null) }, text = { Text("Edit host") }, onClick = { menu = false; onEdit() })
                        DropdownMenuItem(leadingIcon = { Icon(AppSymbol.Refresh.vector,null) }, text = { Text("Test connection") }, enabled = hostStatus != "Testing…", onClick = {
                            menu = false; hostStatus = "Testing…"
                            checkHost(server.address, server.fingerprint) { hostStatus = it }
                        })
                        DropdownMenuItem(text = { Text("Change group") }, onClick = { menu = false; onGroup() })
                        HorizontalDivider()
                        DropdownMenuItem(leadingIcon = { Icon(AppSymbol.Delete.vector,null,tint=colors.error) }, text = { Text("Remove server", color = colors.error) }, onClick = { menu = false; onDelete() })
                    }
                }
            }
            if (sessionStatus != null || hostStatus != null) {
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = .6f))
                sessionStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
                hostStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
            }
            Column(Modifier.weight(1f)) {
                HostDetailsSummary(details, server.fingerprint.isNotBlank())
            }
            if (largeText) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SharedConsoleSummary()
                    ConnectDesktopButton(onConnect, !connectBusy, Modifier.fillMaxWidth())
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    SharedConsoleSummary(Modifier.weight(1f))
                    ConnectDesktopButton(onConnect, !connectBusy)
                }
            }
        }
    }
}

@Composable
private fun SharedConsoleSummary(modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("Shared console", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Local access remains available", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ConnectDesktopButton(onConnect: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    Button(onClick = onConnect, enabled = enabled, modifier = modifier, shape = OmaremoteButtonShape,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 13.dp)) {
        Text("Connect")
        Spacer(Modifier.width(12.dp))
        Icon(AppSymbol.Arrow.vector, null, Modifier.size(18.dp))
    }
}

@Composable
private fun HostGroupDialog(server: ServerProfile, groups: List<String>, onDismiss: () -> Unit, onSave: (String) -> Boolean) {
    var group by remember(server.id) { mutableStateOf(server.group) }
    var error by remember { mutableStateOf(false) }
    val tooLong = group.trim().length > 120
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Group for ${server.name}") },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(group, { group = it; error = false }, label = { Text("Group name") },
                    supportingText = { Text(if (tooLong) "Use 120 characters or fewer." else "Leave empty to remove this host from its group.") },
                    isError = tooLong, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (groups.isNotEmpty()) {
                    Text("Existing groups", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        groups.forEach { saved ->
                            FilterChip(shape = OmaremoteButtonShape, selected = group.trim() == saved, onClick = { group = saved; error = false }, label = { Text(saved) })
                        }
                    }
                }
                if (error) Text("Group could not be saved. Check storage and retry.", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(shape = OmaremoteButtonShape, onClick = { error = !onSave(group.trim()) }, enabled = !tooLong) { Text("Save group") } },
        dismissButton = { TextButton(shape = OmaremoteButtonShape, onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun AddServerScreen(existing: ServerProfile?, credentials: List<CredentialProfile>, requireLinuxSignIn:Boolean=false, onBack: () -> Unit, onSaved: (ServerProfile, CredentialProfile?) -> Boolean) {
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var address by remember { mutableStateOf(existing?.address?.removeSuffix(":47991").orEmpty()) }
    var credentialId by remember { mutableStateOf(existing?.credentialId.orEmpty()) }
    val selected=credentials.firstOrNull { it.id==credentialId }
    var newLogin by remember(existing?.id,requireLinuxSignIn) { mutableStateOf(requireLinuxSignIn || selected==null) }
    var credentialMenu by remember { mutableStateOf(false) }
    val selectableCredentials=credentials.filter { it.isLinuxLogin || !requireLinuxSignIn && it.id==existing?.credentialId }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val ready=name.isNotBlank() && address.isNotBlank() && if(newLogin)validLinuxLogin(username.trim(),password) else selected!=null
    fun save() {
        val reused=if(newLogin)credentials.firstOrNull { it.isLinuxLogin && it.username==username.trim() && it.secret==password } else null
        val login=if(newLogin && reused==null)CredentialProfile(UUID.randomUUID().toString(),username.trim(),password,username.trim()) else null
        val normalized = runCatching { validatedHostAuthority(normalizeAddress(address)) }.getOrElse {
            error = "Enter a valid IP address or host name."
            return
        }
        val unchanged = existing?.address?.let(::normalizeAddress) == normalized
        val chosen=login?.id?:reused?.id?:credentialId
        val host=ServerProfile(existing?.id?:UUID.randomUUID().toString(),name.trim(),normalized,chosen,existing?.favorite?:false,existing?.group.orEmpty(),if(unchanged)existing?.fingerprint.orEmpty() else "",if(unchanged && existing?.credentialId==chosen)existing?.deviceToken.orEmpty() else "")
        if(onSaved(host,login))password="" else error="Changes could not be saved. Check storage and retry."
    }
    Scaffold(topBar={TopAppBar(title={Text(if(existing==null)"Add host" else "Edit host")},navigationIcon={TextButton(shape = OmaremoteButtonShape, onClick=onBack){Text("Back")}},actions={TextButton(shape = OmaremoteButtonShape, onClick={save()},enabled=ready){Text(if(requireLinuxSignIn)"Save & connect" else "Save")}})}) { padding ->
        Column(Modifier.fillMaxSize().semantics {testTagsAsResourceId=true}.padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
            if(requireLinuxSignIn)Text("This saved connection uses older device access. Save your Linux username and password once to unlock the desktop and reconnect automatically.",style=MaterialTheme.typography.bodyMedium)
            OutlinedTextField(name,{name=it},label={Text("Computer name")},singleLine=true,modifier=Modifier.fillMaxWidth().testTag("host-name"))
            OutlinedTextField(address,{address=it},label={Text("IP address or hostname")},supportingText={Text("LAN or Tailscale. Port 47991 is automatic.")},singleLine=true,modifier=Modifier.fillMaxWidth().testTag("host-address"))
            Text("Credentials",style=MaterialTheme.typography.titleLarge)
            if(selectableCredentials.isNotEmpty()) {
                Box(Modifier.fillMaxWidth()) {
                    OutlinedButton(shape = OmaremoteButtonShape, onClick={credentialMenu=true},modifier=Modifier.fillMaxWidth()) {Text(if(newLogin)"New username and password" else if(selected?.isLinuxLogin==true)"${selected.name} · ${selected.username}" else "Existing saved access")}
                    DropdownMenu(expanded=credentialMenu,onDismissRequest={credentialMenu=false}) {
                        selectableCredentials.forEach { profile ->
                            DropdownMenuItem(text={Text(if(profile.isLinuxLogin)"${profile.name} · ${profile.username}" else "Existing saved access")},onClick={credentialId=profile.id;newLogin=false;credentialMenu=false})
                        }
                        DropdownMenuItem(text={Text("New username and password")},onClick={newLogin=true;credentialMenu=false})
                    }
                }
            }
            if(newLogin) {
                OutlinedTextField(username,{username=it},label={Text("Linux username")},singleLine=true,modifier=Modifier.fillMaxWidth().testTag("login-username"))
                OutlinedTextField(password,{password=it},label={Text("Linux password")},visualTransformation=PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,autoCorrectEnabled=false),singleLine=true,modifier=Modifier.fillMaxWidth().testTag("login-password"))
                Text("Saved encrypted on this device. You can edit, reuse or remove these credentials later.",style=MaterialTheme.typography.bodySmall)
            }
            if(error.isNotEmpty())Text(error,color=MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
internal fun DesktopTerminalErrorPanel(
    serverName: String,
    status: String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    var retryClicked by remember(status) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val narrow = maxWidth < 420.dp || LocalDensity.current.fontScale > 1.3f
        Column(Modifier.align(Alignment.Center).fillMaxWidth().widthIn(max = 480.dp)
            .heightIn(max = (maxHeight - 48.dp).coerceAtLeast(120.dp))
            .verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(serverName, color = Color.White, style = MaterialTheme.typography.titleLarge, maxLines = 1)
            FlowRow(maxItemsInEachRow = if (narrow) 1 else 2,
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(shape = OmaremoteButtonShape, onClick = { retryClicked = true; onRetry() }, enabled = !retryClicked,
                    modifier = Modifier.semantics { contentDescription = "Retry" }) { Text("Retry") }
                OutlinedButton(shape = OmaremoteButtonShape, onClick = onBack, modifier = Modifier.semantics { contentDescription = "Return to connections" }) { Text("Back") }
            }
            Text(status, color = Color.White, modifier = Modifier.fillMaxWidth())
            Text("If this repeats, check Omaremote Host and update both devices.",
                color = Color.White, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun SessionScreen(
    sessionVisible: Boolean,
    server: ServerProfile?,
    frame: Bitmap?,
    realtime: RealtimeDesktop?,
    status: String,
    context: Context,
    token: String,
    lockOnExit: Boolean,
    videoQuality: VideoQuality,
    onVideoQualityChange: (VideoQuality) -> Unit,
    trackpadPreferences: TrackpadPreferences,
    onTrackpadChange: (TrackpadPreferences) -> Unit,
    viewportSession: DesktopViewportSession?,
    onBack: () -> Unit,
    onRetry: () -> Unit,
) {
    val remoteWidth = realtime?.width ?: frame?.width ?: 0
    val remoteHeight = realtime?.height ?: frame?.height ?: 0
    val hasVideo = remoteWidth > 0 && remoteHeight > 0
    val transientWaiting = status == "Connecting…" || status == "Reconnecting…" || status == "Resizing desktop…"
    val reconnecting = status == "Connecting…" || status == "Reconnecting…"
    val terminalFailure = !transientWaiting && status != "Disconnected" && status != "Live desktop connected" && status != "Ready"
    var retryClicked by remember(status) { mutableStateOf(false) }
    val hostView = LocalView.current
    val immersiveFlags = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    DisposableEffect(hostView) {
        val previousFlags = hostView.systemUiVisibility
        hostView.systemUiVisibility = previousFlags or immersiveFlags
        onDispose { hostView.systemUiVisibility = previousFlags }
    }
    var frameSize by remember { mutableStateOf(IntSize.Zero) }
    var remoteText by remember { mutableStateOf("") }
    var textSubmission by remember { mutableStateOf<Any?>(null) }
    val sendingText = textSubmission != null
    var textDeliveryError by remember { mutableStateOf<String?>(null) }
    var clipboardBusy by remember { mutableStateOf(false) }
    var clipboardWrite by remember { mutableStateOf<Any?>(null) }
    var clipboardMessage by remember { mutableStateOf<String?>(null) }
    var showPanel by remember { mutableStateOf(false) }
    var showCustomShortcuts by remember { mutableStateOf(false) }
    var showMoveWindow by remember { mutableStateOf(false) }
    val showSessionModal = showCustomShortcuts || showMoveWindow
    var textTools by remember { mutableStateOf(false) }
    var softwareKeyboard by remember { mutableStateOf(false) }
    val keyboardIntent=remember {IntentGeneration()}
    fun setSoftwareKeyboard(visible:Boolean) {keyboardIntent.advance();softwareKeyboard=visible}
    var showGestureGuide by remember { mutableStateOf(false) }
    var nativeKeyboard by remember { mutableStateOf<RemoteKeyboardView?>(null) }
    var keyboardWasVisible by remember { mutableStateOf(false) }
    val imeBottom=WindowInsets.ime.getBottom(LocalDensity.current)
    var observedKeyboardBottom by remember {mutableStateOf(0)}
    DisposableEffect(hostView) {
        val listener=android.view.ViewTreeObserver.OnGlobalLayoutListener {
            val visible=android.graphics.Rect()
            hostView.getWindowVisibleDisplayFrame(visible)
            val hidden=(hostView.rootView.height-visible.bottom).coerceAtLeast(0)
            // Legacy fullscreen windows can report zero IME insets. Ignore
            // small system bars; use the actual obscured window area then.
            observedKeyboardBottom=if(hidden>hostView.rootView.height*.15f)hidden else 0
        }
        hostView.viewTreeObserver.addOnGlobalLayoutListener(listener)
        onDispose {if(hostView.viewTreeObserver.isAlive)hostView.viewTreeObserver.removeOnGlobalLayoutListener(listener)}
    }
    val keyboardIsVisible = imeBottom>0 || observedKeyboardBottom>0
    val fallbackKeyboardPadding=with(LocalDensity.current) {if(imeBottom==0)observedKeyboardBottom.toDp() else 0.dp}
    val sessionPreferences = remember { context.getSharedPreferences("omaremote", Context.MODE_PRIVATE) }
    var shortcutDockVisible by remember { mutableStateOf(sessionPreferences.getBoolean("shortcut_tray_visible", false)) }
    var inputMode by remember { mutableStateOf(sessionPreferences.getString("input_mode_${server?.id}","Trackpad").let {if(it=="Direct touch")"Direct touch" else "Trackpad"}) }
    val activeBinding = server?.let { DesktopStream.bindingFor(it.address, token) }
    val zoomState = remember(server?.id, viewportSession) { viewportSession?.zoomState ?: mutableStateOf(ZoomTransform.reset()) }
    var zoom by zoomState
    val desktopCursor = realtime?.frameCursor
    val relativeDrag = realtime?.relativeDragSupported == true ||
        server?.let { DesktopStream.supportsRelativeDrag(it.address, token) } == true
    val trackpadDrag = desktopCursor != null || relativeDrag
    val hostCursor = realtime?.cursorPosition
    val hostCursorRevision = realtime?.cursorRevision
    LaunchedEffect(activeBinding) {
        if (textSubmission != null) {
            textSubmission = null
            textDeliveryError = "Desktop changed before text delivery was confirmed. Check it before resending."
        }
        clipboardBusy=false
        clipboardWrite = null
        clipboardMessage = null
        showMoveWindow=false
    }
    val inputReady = sessionVisible && status == "Live desktop connected" && server != null && activeBinding != null
    LaunchedEffect(inputReady) { if (!inputReady) showMoveWindow = false }
    fun selectInputMode(mode: String) {
        if (mode == inputMode) return
        // Switching pointerInput cancels the recognizer. Also release explicitly
        // so an in-flight drag cannot survive a mode change.
        if (server != null && activeBinding != null) releasePointerButtons(server.address, token, activeBinding)
        inputMode = mode
        sessionPreferences.edit().putString("input_mode_${server?.id}", mode).apply()
    }
    DisposableEffect(inputReady, inputMode, trackpadDrag) {
        val reminder = if (inputReady) android.widget.Toast.makeText(context,
            if (inputMode == "Trackpad" && trackpadDrag) "Trackpad: slide to move · Double-tap and hold to drag"
            else if (inputMode == "Trackpad") "Trackpad: slide to move · Tap to click"
            else "Direct touch: tap to click · Drag to select or move",
            android.widget.Toast.LENGTH_LONG) else null
        reminder?.show()
        onDispose { reminder?.cancel() }
    }
    fun sendShortcut(key: String, requestKeyboard: Boolean = ShortcutCatalog.opensKeyboard(key)) {
        val selected = server
        val binding = activeBinding
        if (selected != null && inputReady && binding != null) {
            showPanel = false
            showCustomShortcuts = false
            showMoveWindow = false
            if (key == "clipboard-tools") {
                setSoftwareKeyboard(false)
                textTools = true
                showPanel = true
                return
            }
            if (key == "move-window") {
                setSoftwareKeyboard(false)
                showMoveWindow = true
                return
            }
            if (key == "open-browser") {
                if (realtime?.browserWindowSupported != true) {
                    android.widget.Toast.makeText(context,
                        "Browser action unavailable. Check Omaremote Host and its default-browser setup.", android.widget.Toast.LENGTH_LONG).show()
                    return
                }
                postJson(selected.address, token, "/input", "{\"type\":\"open-browser\"}", binding) { result ->
                    if (DesktopStream.bindingFor(selected.address, token) == binding && result.isFailure &&
                        result.exceptionOrNull() !is java.util.concurrent.CancellationException) {
                        android.widget.Toast.makeText(context,
                            "Browser could not be opened. Check that a default browser is installed on the host.",
                            android.widget.Toast.LENGTH_LONG).show()
                    }
                }
                return
            }
            val keyboardRequest=keyboardIntent.current()
            sendKey(selected.address, token, key, binding = binding, onComplete = { result ->
                if (DesktopStream.bindingFor(selected.address, token) == binding) {
                    if (result.isSuccess && requestKeyboard && keyboardIntent.accepts(keyboardRequest)) setSoftwareKeyboard(true)
                    else if (result.isFailure && result.exceptionOrNull() !is java.util.concurrent.CancellationException) {
                        ControlRequests.reportFailure()
                    }
                }
            })
        }
    }
    val keyboardFocus = remember { FocusRequester() }
    LaunchedEffect(server?.id, showPanel, showSessionModal, hasVideo, inputReady, softwareKeyboard, nativeKeyboard) {
        if (showPanel || showSessionModal || !inputReady) { setSoftwareKeyboard(false); nativeKeyboard?.hideKeyboard() }
        else if (softwareKeyboard) nativeKeyboard?.showKeyboard()
        else nativeKeyboard?.hideKeyboard()
    }
    LaunchedEffect(keyboardIsVisible) {
        if (keyboardIsVisible) keyboardWasVisible = true
        else if (keyboardWasVisible) { keyboardWasVisible = false; setSoftwareKeyboard(false) }
    }
    LaunchedEffect(hostView, keyboardIsVisible, softwareKeyboard, showGestureGuide, showSessionModal) {
        if (!keyboardIsVisible && !softwareKeyboard && !showGestureGuide && !showSessionModal) {
            // The IME can expose navigation bars when it closes, especially
            // in landscape, where they would cover the edge control handle.
            androidx.compose.runtime.withFrameNanos { }
            hostView.systemUiVisibility = hostView.systemUiVisibility or immersiveFlags
        }
    }
    DisposableEffect(nativeKeyboard) {
        val view = nativeKeyboard
        onDispose { view?.hideKeyboard() }
    }
    val focusRemoteInput = { if (softwareKeyboard) nativeKeyboard?.requestFocus() else keyboardFocus.requestFocus(); Unit }
    BackHandler { if (showMoveWindow) showMoveWindow = false else if (showCustomShortcuts) showCustomShortcuts = false else if (showPanel) showPanel = false else if (softwareKeyboard) setSoftwareKeyboard(false) else onBack() }
    if (showGestureGuide) AlertDialog(
        onDismissRequest = { showGestureGuide = false },
        title = { Text("Help & gestures") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Three-finger tap · Toggle the keyboard")
                Text("Three-finger swipe left · Next desktop; swipe right · Previous desktop")
                Text("Two-finger drag · Scroll vertically")
                Text("While zoomed, moving the pointer near an edge pans the view to follow it.")
                Text("Pinch · Zoom in or out. Move both fingers together while pinching to pan the zoomed desktop.")
                Text("Trackpad", style = MaterialTheme.typography.titleSmall)
                Text("Drag one finger to move the pointer without clicking. Tap to click; hold and release one finger or tap two fingers to right-click. Tap, then tap and hold one finger to left-drag, or use two fingers for both taps to right-drag. Lift to release. Tap-and-hold dragging requires cursor tracking and is unavailable on compatibility streams. Two-finger drag scrolls; pinch zooms.")
                Text("Direct touch", style = MaterialTheme.typography.titleSmall)
                Text("Tap where you want to click. Drag to select text or move an item directly; lift to release. Hold and release without moving to right-click. Use Trackpad mode to move the pointer without dragging content.")
            }
        },
        confirmButton = { TextButton(shape = OmaremoteButtonShape, onClick = { showGestureGuide = false }) { Text("Done") } },
    )
    BoxWithConstraints(Modifier.fillMaxSize().imePadding().padding(bottom=fallbackKeyboardPadding).background(androidx.compose.ui.graphics.Color.Black)) {
        val density = LocalDensity.current
        val screenWidth = with(density) { maxWidth.toPx() }
        val screenHeight = with(density) { maxHeight.toPx() }
        fun renderedContentSize(width: Int, height: Int): IntSize {
            if (width <= 0 || height <= 0 || remoteWidth <= 0 || remoteHeight <= 0) return IntSize(width, height)
            val sx = width.toFloat() / remoteWidth
            val sy = height.toFloat() / remoteHeight
            val factor = minOf(sx, sy)
            return IntSize((remoteWidth * factor).roundToInt().coerceAtLeast(1), (remoteHeight * factor).roundToInt().coerceAtLeast(1))
        }
        LaunchedEffect(hostCursor, hostCursorRevision, status, showPanel, showSessionModal, frameSize, remoteWidth, remoteHeight) {
            if(status == "Live desktop connected" && !showPanel && !showSessionModal && hostCursor != null && frameSize.width>0 && frameSize.height>0) {
                val factor=minOf(frameSize.width.toFloat()/remoteWidth,frameSize.height.toFloat()/remoteHeight)
                val point=Offset(frameSize.width/2f+(hostCursor.first-remoteWidth/2f)*factor,
                    frameSize.height/2f+(hostCursor.second-remoteHeight/2f)*factor)
                zoom=zoomState.value.follow(point,frameSize,renderedContentSize(frameSize.width,frameSize.height))
            }
        }
        if (!hasVideo) {
            BrandedScreenBackground(Modifier.fillMaxSize()) {
                if (!transientWaiting && terminalFailure) DesktopTerminalErrorPanel(
                    serverName = server?.name ?: "Remote desktop", status = status,
                    onRetry = onRetry, onBack = onBack,
                ) else Column(Modifier.align(Alignment.Center).fillMaxWidth().widthIn(max = 480.dp).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (transientWaiting) DesktopConnectionFeedback(
                        visible = true, status = status, retainingVideo = false,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(server?.name ?: "Remote desktop", color = Color.White, style = MaterialTheme.typography.titleLarge)
                    if (!transientWaiting) OutlinedButton(shape = OmaremoteButtonShape, onClick = onBack) { Text("Return to connections") }
                    }
            }
        } else {
            Box(
                modifier = Modifier.fillMaxSize().clipToBounds().onSizeChanged { frameSize = it }
                .semantics {
                    contentDescription = "Remote desktop session"
                    stateDescription = "Zoom ${(zoom.scale * 100f).roundToInt()} percent"
                }
                .focusRequester(keyboardFocus)
                .onPreviewKeyEvent { event ->
                    if (showPanel || showSessionModal) return@onPreviewKeyEvent false
                    val native = event.nativeKeyEvent
                    val action = remoteKeyAction(AndroidKeyEvent.keyCodeToString(native.keyCode).removePrefix("KEYCODE_"),
                        native.unicodeChar, native.isCtrlPressed, native.isAltPressed, native.isShiftPressed, native.isMetaPressed,
                        altGr = native.metaState and AndroidKeyEvent.META_ALT_RIGHT_ON != 0)
                    if (action == null || server == null) false else {
                        if (inputReady && native.action == AndroidKeyEvent.ACTION_DOWN) when (action) {
                            is RemoteKeyAction.Text -> sendText(server.address, token, action.value)
                            is RemoteKeyAction.Chord -> sendKey(server.address, token, action.value)
                        }
                        true
                    }
                }
                .focusable()
                .pointerInput(server?.id, activeBinding, remoteWidth, remoteHeight, desktopCursor, inputReady, showPanel, showSessionModal, softwareKeyboard) {
                    if (!inputReady || showPanel || showSessionModal || server == null || activeBinding == null) return@pointerInput
                    var previousButtons = 0
                    var lastMousePosition: Offset? = null
                    val wheel = WheelMotion()
                    try {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.firstOrNull { it.type == PointerType.Mouse } ?: continue
                                // A handler restarted after a menu/modal still gets
                                // the event's prior position. A stationary first hover
                                // must not become input merely because our local cache reset.
                                val previousPosition = lastMousePosition ?: change.previousPosition
                                val moved = previousPosition != change.position
                                lastMousePosition = change.position.takeUnless { event.type == PointerEventType.Exit }
                                val buttons = mouseButtonMask(event.buttons.isPrimaryPressed, event.buttons.isSecondaryPressed, event.buttons.isTertiaryPressed)
                                // Compose can re-dispatch a stationary hover after the view
                                // pans. It is not user input and must not warp the host cursor.
                                if(!moved && buttons==previousButtons &&
                                    event.type!=PointerEventType.Scroll && event.type!=PointerEventType.Press &&
                                    event.type!=PointerEventType.Release && event.type!=PointerEventType.Exit) {
                                    event.changes.forEach {it.consume()}
                                    continue
                                }
                                val point = if (event.type == PointerEventType.Exit) null else {
                                    val content = renderedContentSize(size.width, size.height)
                                    val before = zoomState.value
                                    // Pan only on motion, then remap so the desktop cursor stays
                                    // under the physical mouse and a stationary click cannot jump.
                                    val pointerMotion = moved && event.type != PointerEventType.Scroll &&
                                        event.type != PointerEventType.Press && event.type != PointerEventType.Release
                                    val current = if (pointerMotion)
                                        before.followMouse(previousPosition, change.position, size, content) else before
                                    zoom = current
                                    val p = current.inverse(change.position, size, content)
                                    desktopPoint(p.x, p.y, size.width, size.height, remoteWidth, remoteHeight, false)
                                }
                                if (point == null) {
                                    if (previousButtons != 0) releasePointerButtons(server.address, token, activeBinding)
                                    previousButtons = 0
                                } else {
                                    realtime?.noteLocalCursor(point.first,point.second)
                                    if (buttons != 0) focusRemoteInput()
                                    sendPointer(server.address, token, PointerPacket(point.first, point.second, buttons, buttons == previousButtons), activeBinding)
                                    previousButtons = buttons
                                    if (event.type == PointerEventType.Scroll) {
                                        val amount = wheel.add(change.scrollDelta.y)
                                        if (amount != 0) sendScroll(server.address, token, amount, activeBinding)
                                    }
                                }
                                event.changes.forEach { it.consume() }
                            }
                        }
                    } finally {
                        if (previousButtons != 0) releasePointerButtons(server.address, token, activeBinding)
                    }
                }
                .pointerInput(server?.id, activeBinding, inputMode, remoteWidth, remoteHeight, frameSize, desktopCursor, relativeDrag, inputReady, showPanel, showSessionModal, softwareKeyboard, trackpadPreferences) {
                    if (!inputReady || showPanel || showSessionModal || server == null || activeBinding == null) return@pointerInput
                    val trackpad = inputMode == "Trackpad"
                    val viewport = size
                    fun map(position: androidx.compose.ui.geometry.Offset) =
                        zoomState.value.inverse(position, viewport, renderedContentSize(viewport.width, viewport.height)).let { p ->
                            desktopPoint(p.x, p.y, viewport.width, viewport.height, remoteWidth, remoteHeight, false)
                        }
                    detectRemoteTouch(trackpad, trackpadPreferences, insideDesktop = { map(it) != null },
                        tapDragEnabled = trackpad && trackpadDrag) { action ->
                        when (action) {
                            RemoteTouch.Keyboard -> setSoftwareKeyboard(!softwareKeyboard)
                            is RemoteTouch.DesktopSwipe -> sendShortcut(action.direction.chord, requestKeyboard = false)
                            is RemoteTouch.Hold -> {
                                focusRemoteInput()
                                val position = desktopCursor?.position()
                                if (relativeDrag || position == null) {
                                    postJson(server.address, token, "/input",
                                        "{\"type\":\"pointer-buttons\",\"buttons\":${action.buttons}}", activeBinding,
                                        onComplete = { recoverFailedPointerTransition(server.address, token, activeBinding, it) })
                                } else {
                                    sendPointer(server.address, token, PointerPacket(position.first, position.second, action.buttons, false), activeBinding)
                                }
                            }
                            RemoteTouch.Release -> releasePointerButtons(server.address, token, activeBinding)
                            is RemoteTouch.Click -> {
                                focusRemoteInput()
                                if (trackpad && desktopCursor!=null) {
                                    val (x,y)=desktopCursor.position()
                                    sendPointer(server.address,token,PointerPacket(x,y,if(action.right)2 else 1,false),activeBinding)
                                    sendPointer(server.address,token,PointerPacket(x,y,0,false),activeBinding)
                                }
                                else if (trackpad) sendButton(server.address, token, if (action.right) "right" else "left")
                                else map(action.position)?.let { (x, y) ->
                                    realtime?.noteLocalCursor(x,y)
                                    if (action.right) {
                                        sendPointer(server.address, token, PointerPacket(x, y, 2, false), activeBinding)
                                        sendPointer(server.address, token, PointerPacket(x, y, 0, false), activeBinding)
                                    } else sendTap(server.address, token, x, y)
                                }
                            }
                            is RemoteTouch.Move -> if (desktopCursor != null && !(relativeDrag && action.buttons != 0)) {
                                val factor=minOf(viewport.width.toFloat()/remoteWidth,viewport.height.toFloat()/remoteHeight)
                                val current = zoomState.value.clamped(viewport, renderedContentSize(viewport.width, viewport.height))
                                val (x,y)=desktopCursor.move(action.dx,action.dy,factor * current.scale)
                                realtime?.noteLocalCursor(x,y)
                                val local = Offset(viewport.width / 2f + (x - remoteWidth / 2f) * factor,
                                    viewport.height / 2f + (y - remoteHeight / 2f) * factor)
                                zoom = current.follow(local, viewport, renderedContentSize(viewport.width, viewport.height))
                                sendPointer(server.address,token,PointerPacket(x,y,action.buttons,true),activeBinding)
                            } else sendMove(server.address, token, action.dx, action.dy, activeBinding)
                            is RemoteTouch.Drag -> map(action.position)?.let { (x, y) ->
                                realtime?.noteLocalCursor(x,y)
                                if (action.first) focusRemoteInput()
                                sendPointer(server.address, token, PointerPacket(x, y, 1, !action.first), activeBinding)
                            }
                            is RemoteTouch.Scroll -> {
                                action.origin?.let(::map)?.let { (x, y) ->
                                    realtime?.noteLocalCursor(x,y)
                                    sendPointer(server.address, token, PointerPacket(x, y, 0, false), activeBinding)
                                }
                                sendScroll(server.address, token, action.steps, activeBinding)
                            }
                            is RemoteTouch.Pinch -> {
                                realtime?.noteLocalViewInteraction()
                                val content = renderedContentSize(viewport.width, viewport.height)
                                zoom = zoom.pinch(action.factor, action.centroid - action.pan, viewport, content).pan(action.pan, viewport, content)
                            }
                            RemoteTouch.PinchEnd -> Unit
                        }
                    }
                },
            ) {
                // BoxWithConstraints subcomposes during measurement. An outer
                // effect can run before this focus target exists on recreation.
                // Keep the request in the target's own composition/lifetime.
                LaunchedEffect(server?.id, inputReady, showPanel, showSessionModal, softwareKeyboard) {
                    if (inputReady && !showPanel && !showSessionModal && !softwareKeyboard)
                        keyboardFocus.requestFocus()
                }
                Box(Modifier.fillMaxSize().graphicsLayer {
                    val current = zoom.clamped(frameSize, renderedContentSize(frameSize.width, frameSize.height))
                    scaleX = current.scale
                    scaleY = current.scale
                    translationX = current.translation.x
                    translationY = current.translation.y
                }) {
                if(realtime != null) androidx.compose.runtime.key(realtime) {
                    // Keep native rendering and pointer mapping on the same centered
                    // fitted rectangle; magnification is handled by pinch zoom.
                    val factor=minOf(screenWidth/remoteWidth,screenHeight/remoteHeight)
                    val videoWidth=with(density) {(remoteWidth*factor).toDp()}
                    val videoHeight=with(density) {(remoteHeight*factor).toDp()}
                    AndroidView(
                        factory={ realtime.createRenderer(it) },
                        modifier=Modifier.requiredSize(videoWidth,videoHeight).align(Alignment.Center),
                        onReset=null,
                        onRelease={ realtime.releaseRenderer(it) },
                    )
                } else if(frame != null) Image(
                    bitmap=frame.asImageBitmap(),contentDescription=null,
                    contentScale=ContentScale.Fit,
                    modifier=Modifier.fillMaxSize(),
                )
                }
            }
        }
        if (status in setOf("Connecting…", "Reconnecting…", "Resizing desktop…")) {
            OutlinedButton(shape = OmaremoteButtonShape, onClick = onBack,
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)) {
                Text("Disconnect")
            }
        }
        DesktopResizeFeedback(
            resizing = status == "Resizing desktop…",
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 24.dp, start = 20.dp, end = 20.dp),
        )
        if (hasVideo) DesktopConnectionFeedback(
            visible = reconnecting,
            status = status,
            retainingVideo = true,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 24.dp, start = 20.dp, end = 20.dp),
        )
        AndroidView(
            factory = { RemoteKeyboardView(it).also { view -> nativeKeyboard = view } },
            modifier = Modifier.size(1.dp).align(Alignment.TopStart),
            update = { view ->
                view.isEnabled = inputReady && softwareKeyboard && !showPanel && !showSessionModal
                view.dismissed = { setSoftwareKeyboard(false) }
                view.deliver = { action ->
                    if (!view.isEnabled || server == null || activeBinding == null || DesktopStream.bindingFor(server.address, token) != activeBinding) false
                    else {
                        val body = when (action) {
                            is RemoteKeyAction.Text -> org.json.JSONObject().put("type", "text").put("text", action.value)
                            is RemoteKeyAction.Chord -> org.json.JSONObject().put("type", "key").put("key", action.value)
                        }
                        postJson(server.address, token, "/input", body.toString(), activeBinding, onComplete = { result ->
                            if (result.isFailure && DesktopStream.bindingFor(server.address, token) == activeBinding) {
                                setSoftwareKeyboard(false)
                                android.widget.Toast.makeText(context, "Keyboard delivery was not confirmed. Check the desktop before typing again.", android.widget.Toast.LENGTH_LONG).show()
                            }
                        })
                        true
                    }
                }
            },
        )
        ShortcutDock(
            visible = !showPanel && !showSessionModal,
            onCustomShortcuts = { setSoftwareKeyboard(false); showCustomShortcuts = true },
            expanded = shortcutDockVisible,
            onControls = { textTools = false; showPanel = true },
            onExpand = {
                shortcutDockVisible = true
                sessionPreferences.edit().putBoolean("shortcut_tray_visible", true).apply()
            },
            inputReady = inputReady,
            modifier = Modifier.align(Alignment.BottomCenter),
            onHide = {
                shortcutDockVisible = false
                sessionPreferences.edit().putBoolean("shortcut_tray_visible", false).apply()
            },
            onShortcut = { key ->
                if(softwareKeyboard && ShortcutCatalog.navigationKeys.any {it.key==key}) {
                    if(nativeKeyboard?.sendNavigationKey(key)!=true)ControlRequests.reportFailure()
                } else sendShortcut(key)
            },
            inputMode = inputMode,
            onInputMode = { selectInputMode(if (inputMode == "Trackpad") "Direct touch" else "Trackpad") },
            keyboardVisible = softwareKeyboard,
            onKeyboard = { setSoftwareKeyboard(!softwareKeyboard) },
        )
        if (showMoveWindow) MoveWindowPicker(enabled = inputReady,
            onDismiss = { showMoveWindow = false },
            onMove = { workspace, follow ->
                showMoveWindow = false
                sendShortcut(workspaceMoveChord(workspace, follow), requestKeyboard = false)
            })
        if (showCustomShortcuts) AlertDialog(
            onDismissRequest = { showCustomShortcuts = false },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    CustomShortcutMenu(context, enabled = inputReady,
                        onShortcut = { sendShortcut(it, requestKeyboard = false) })
                    HorizontalDivider()
                    OmarchyShortcutMenu(enabled = inputReady, groups = ShortcutCatalog.additionalGroups) { sendShortcut(it) }
                }
            },
            confirmButton = {
                TextButton(shape = OmaremoteButtonShape, onClick = { showCustomShortcuts = false },
                    modifier = Modifier.semantics { contentDescription = "Close custom shortcuts" }) { Text("Done") }
            },
        )
        if (hasVideo && !transientWaiting && status != "Live desktop connected") Surface(
            modifier = Modifier.align(Alignment.TopStart).padding(16.dp),
            color = Color.Black.copy(alpha = .75f), shape = RoundedCornerShape(8.dp),
        ) { Text(status, color = Color.White, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium) }
        AnimatedVisibility(
            visible = showPanel,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = if (textTools) Modifier.align(Alignment.BottomCenter).widthIn(max = 640.dp)
                .fillMaxWidth().fillMaxHeight(.72f) else Modifier.fillMaxSize(),
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                shape = if (textTools) RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp) else RectangleShape,
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                val controlsScroll = rememberScrollState()
                val textScroll = rememberScrollState()
                LaunchedEffect(showPanel) {
                    if (showPanel) {
                        controlsScroll.scrollTo(0)
                        textScroll.scrollTo(0)
                    }
                }
                Column(Modifier.fillMaxSize().systemBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                    run {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                Text(
                                    "${if (textTools) "Text & clipboard" else "Session settings"} · ${server?.name ?: "Remote session"}",
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                )
                                if (inputReady) Text("Live desktop", style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            LabeledIconButton(AppSymbol.Info, "Help & gestures", { showGestureGuide = true })
                            IconButton(onClick = { setSoftwareKeyboard(true); showPanel = false }, enabled = inputReady) {
                                Icon(AppSymbol.Keyboard.vector, "Show keyboard")
                            }
                            IconButton(onClick = { showPanel = false }) {
                                Icon(AppSymbol.Close.vector, "Close session controls")
                            }
                        }

                    }
                    Column(
                        Modifier.weight(1f)
                            .semantics { testTagsAsResourceId = true }
                            .testTag("session-controls-scroll")
                            .fillMaxWidth()
                            .clipToBounds()
                            .verticalScroll(if (textTools) textScroll else controlsScroll)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (textTools) {
                            val validDraft = validRemoteText(remoteText)
                            val draftError = if (validDraft) textDeliveryError else "Use up to 4 KB of text without control characters."
                            OutlinedTextField(
                                value = remoteText,
                                onValueChange = { remoteText = it; textDeliveryError = null; clipboardMessage = null },
                                label = { Text("Text to send") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                                modifier = Modifier.fillMaxWidth().testTag("session-text-draft"),
                                maxLines = 4,
                                enabled = !sendingText,
                                isError = draftError != null,
                                supportingText = draftError?.let { message -> { Text(message) } },
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                val available = remoteText.isNotEmpty() && inputReady && clipboardWrite == null && !sendingText
                                fun copyDraft(pasteKey: String? = null) {
                                    val selected = server ?: return
                                    val binding = activeBinding ?: return
                                    val operation = Any()
                                    clipboardWrite = operation
                                    clipboardMessage = null
                                    fun current() = clipboardWrite === operation &&
                                        DesktopStream.bindingFor(selected.address, token) == binding
                                    sendClipboard(selected.address, token, remoteText, binding) { result ->
                                        if (!current()) return@sendClipboard
                                        if (result.isFailure || pasteKey == null) {
                                            clipboardWrite = null
                                            clipboardMessage = if (result.isSuccess) "Copied to desktop clipboard."
                                                else "Copy failed. Your draft is still here."
                                        } else {
                                            // Reveal the focused desktop before injecting the paste chord.
                                            showPanel = false
                                            sendKey(selected.address, token, pasteKey, binding) { pasted ->
                                                if (!current()) return@sendKey
                                                clipboardWrite = null
                                                if (pasted.isFailure) {
                                                    clipboardMessage = "Paste was unconfirmed. Check the desktop before retrying."
                                                    android.widget.Toast.makeText(context, clipboardMessage, android.widget.Toast.LENGTH_LONG).show()
                                                }
                                            }
                                        }
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(shape = OmaremoteButtonShape, modifier = Modifier.weight(1f),
                                        onClick = { copyDraft("ctrl+v") }, enabled = available) { Text("Paste") }
                                    OutlinedButton(shape = OmaremoteButtonShape, modifier = Modifier.weight(1f),
                                        onClick = { copyDraft("ctrl+shift+v") }, enabled = available) { Text("Paste in terminal") }
                                }
                                var moreTextActions by remember { mutableStateOf(false) }
                                TextButton(onClick = { moreTextActions = !moreTextActions }) {
                                    Text(if (moreTextActions) "Fewer text actions" else "More text actions")
                                }
                                if (moreTextActions) {
                                    Button(shape = OmaremoteButtonShape,
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = {
                                            server?.let { selected ->
                                                val binding = activeBinding ?: return@let
                                                val submitted = remoteText
                                                val submission = Any()
                                                textSubmission = submission
                                                textDeliveryError = null
                                                sendText(selected.address, token, submitted, binding) { result ->
                                                    if (textSubmission !== submission ||
                                                        DesktopStream.bindingFor(selected.address, token) != binding
                                                    ) return@sendText
                                                    textSubmission = null
                                                    if (result.isSuccess) {
                                                        if (remoteText == submitted) remoteText = ""
                                                    } else {
                                                        textDeliveryError = "Delivery was unconfirmed. Check the desktop before resending."
                                                    }
                                                }
                                            }
                                        },
                                        enabled = remoteText.isNotEmpty() && validDraft && inputReady && !sendingText && clipboardWrite == null,
                                    ) { Text(if (sendingText) "Sending…" else "Type text") }
                                    OutlinedButton(shape = OmaremoteButtonShape, modifier = Modifier.fillMaxWidth(),
                                        onClick = { copyDraft() }, enabled = available) { Text("Copy text to desktop") }
                                }
                                if (clipboardWrite != null) Text("Sending to desktop…")
                                clipboardMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            }
                            OutlinedButton(shape = OmaremoteButtonShape, onClick = {
                                server?.let { selected ->
                                    clipboardBusy = true
                                    fetchClipboard(selected.address, token) { result ->
                                        clipboardBusy = false
                                        result.onSuccess { text ->
                                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            val clip = ClipData.newPlainText("Omaremote desktop", text)
                                            clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                                            val copied = runCatching { clipboard.setPrimaryClip(clip) }.isSuccess
                                            android.widget.Toast.makeText(context, if (copied) "Desktop text copied" else "Android clipboard could not be updated.", android.widget.Toast.LENGTH_SHORT).show()
                                        }.onFailure {
                                            android.widget.Toast.makeText(context, "Desktop clipboard could not be read. Your clipboard was kept.", android.widget.Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                            }, enabled = inputReady && !clipboardBusy, modifier = Modifier.fillMaxWidth()) { Text(if (clipboardBusy) "Reading…" else "Copy from desktop") }
                            Text("Editing", style = MaterialTheme.typography.titleMedium)
                            SessionActionGrid(listOf("Right click") + ShortcutCatalog.editing, inputReady) { key ->
                                if (key == "Right click") server?.let { sendButton(it.address, token, "right") }
                                else sendShortcut(key)
                            }

                        } else {
                            if (hasVideo && realtime == null) {
                                Text("Compatibility video · update the host for lower latency", style = MaterialTheme.typography.bodySmall)
                            }
                            Text("Mouse", style = MaterialTheme.typography.titleMedium)
                            PointerSpeedControl(trackpadPreferences, onTrackpadChange)
                            PointerMomentumControl(trackpadPreferences, onTrackpadChange)
                            HorizontalDivider()
                            Text("Controls", style = MaterialTheme.typography.titleMedium)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Show shortcut dock", style = MaterialTheme.typography.bodyLarge)
                                    Text("Bottom shortcuts and desktop navigation", style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(
                                    modifier = Modifier.semantics { contentDescription = "Show shortcut dock" },
                                    checked = shortcutDockVisible,
                                    onCheckedChange = { enabled ->
                                        shortcutDockVisible = enabled
                                        sessionPreferences.edit().putBoolean("shortcut_tray_visible", enabled).apply()
                                    },
                                )
                            }
                            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("Trackpad", "Direct touch").forEach { mode ->
                                    FilterChip(shape = OmaremoteButtonShape, selected = inputMode == mode, onClick = {
                                        selectInputMode(mode)
                                    }, modifier = Modifier.weight(1f).fillMaxHeight(), label = { Text(mode) })
                                }
                            }
                            if(realtime?.cursorTrackingSupported == false) Text("Update Omaremote Host for trackpad and laptop-cursor following.",style=MaterialTheme.typography.bodySmall)
                            HorizontalDivider()
                            VideoQualitySettings(videoQuality, onVideoQualityChange)
                            HorizontalDivider()
                            ConnectionDetails(realtime, inputReady && showPanel)

                        }
                    }
                    if (!textTools) {
                        HorizontalDivider()
                        OutlinedButton(shape = OmaremoteButtonShape,
                            onClick = onBack,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        ) { Text(if (lockOnExit) "Disconnect & lock" else "Disconnect") }
                    }
                }
            }
        }
    }
}

@Composable
private fun CredentialHome(
    credentials: List<CredentialProfile>,
    servers: List<ServerProfile>,
    onAdd: () -> Unit,
    onEdit: (CredentialProfile) -> Unit,
    onManageServer: (ServerProfile) -> Unit,
    onDelete: (CredentialProfile) -> Unit,
    onBack: () -> Unit,
) {
    var deleting by remember { mutableStateOf<CredentialProfile?>(null) }
    deleting?.let { credential ->
        val users = servers.filter { it.credentialId == credential.id }
        AlertDialog(onDismissRequest = { deleting = null },
            title = { Text("Remove ${credential.name}?") },
            text = { Text("Remove the saved username/password and device access from this phone. ${users.size} host(s) will need credentials assigned again. Hosts remain saved. Existing access on the laptop must be revoked separately.") },
            confirmButton = { TextButton(shape = OmaremoteButtonShape, onClick = { onDelete(credential); deleting = null }) { Text("Remove credentials") } },
            dismissButton = { TextButton(shape = OmaremoteButtonShape, onClick = { deleting = null }) { Text("Cancel") } })
    }
    Scaffold(topBar = { TopAppBar(title = { Text("Credentials") }, navigationIcon = { TextButton(shape = OmaremoteButtonShape, onClick = onBack) { Text("Back") } }) }) { padding ->
        BrandedScreenBackground(Modifier.fillMaxSize().padding(padding)) {
        LazyColumn(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text("Saved credentials", style = MaterialTheme.typography.headlineSmall) }
            item { Text("Linux usernames and passwords are encrypted on this device. Reuse a credential profile for multiple hosts.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (credentials.isEmpty()) item { Text("No credentials yet.") }
            items(credentials, key = { it.id }) { credential ->
                Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f))) {
                    Column(Modifier.padding(vertical = 4.dp)) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(12.dp)) {
                            Icon(AppSymbol.Key.vector, null, Modifier.padding(10.dp).size(22.dp), tint = MaterialTheme.colorScheme.secondary)
                        }
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(credential.name, style = MaterialTheme.typography.titleMedium)
                            Text("${servers.count { it.credentialId == credential.id }} linked computers",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        LabeledIconButton(AppSymbol.Edit,"Edit ${credential.name}",{onEdit(credential)})
                        LabeledIconButton(AppSymbol.Delete,"Delete ${credential.name}",{deleting=credential},MaterialTheme.colorScheme.error)
                    }
                    servers.filter { it.credentialId == credential.id }.forEach { host ->
                        OutlinedButton(shape = OmaremoteButtonShape, onClick={onManageServer(host)},modifier=Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=4.dp)) { Text("Change sign-in: ${host.name}") }
                    }
                    }
                }
            }
            item { Button(shape = OmaremoteButtonShape, onClick = onAdd, modifier = Modifier.fillMaxWidth()) { Text("Add credentials") } }
        }
        }
    }
}

@Composable
private fun CredentialEditorScreen(existing: CredentialProfile?, onBack: () -> Unit, onSaved: (CredentialProfile) -> Unit) {
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var username by remember { mutableStateOf(existing?.username.orEmpty()) }
    var password by remember { mutableStateOf(if(existing?.isLinuxLogin==true)existing.secret else "") }
    val ready=validLinuxLogin(username.trim(),password)
    fun save() { onSaved(CredentialProfile(existing?.id?:UUID.randomUUID().toString(),name.trim().ifBlank { username.trim() },password,username.trim())) }
    Scaffold(topBar={TopAppBar(title={Text(if(existing==null)"Add credentials" else "Edit credentials")},navigationIcon={TextButton(shape = OmaremoteButtonShape, onClick=onBack){Text("Back")}},actions={TextButton(shape = OmaremoteButtonShape, onClick={save()},enabled=ready){Text("Save")}})}) { padding ->
        Column(Modifier.fillMaxSize().semantics {testTagsAsResourceId=true}.padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
            OutlinedTextField(name,{name=it},label={Text("Profile name (optional)")},modifier=Modifier.fillMaxWidth(),singleLine=true)
            OutlinedTextField(username,{username=it},label={Text("Linux username")},modifier=Modifier.fillMaxWidth().testTag("login-username"),singleLine=true)
            OutlinedTextField(password,{password=it},label={Text("Linux password")},visualTransformation=PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,autoCorrectEnabled=false),modifier=Modifier.fillMaxWidth().testTag("login-password"),singleLine=true)
            Text("Saved encrypted using Android Keystore. Changes apply to hosts using this profile on their next connection.")
        }
    }
}

@Composable
private fun SettingsScreen(
    context: Context,
    servers: List<ServerProfile>,
    credentials: List<CredentialProfile>,
    darkTheme: Boolean,
    lockOnExit: Boolean,
    videoQuality: VideoQuality,
    onVideoQualityChange: (VideoQuality) -> Unit,
    trackpadPreferences: TrackpadPreferences,
    onTrackpadChange: (TrackpadPreferences) -> Unit,
    onLockOnExitChange: (Boolean) -> Unit,
    canExport: Boolean = true,
    canRestore: Boolean = true,
    transfers: BackupTransfers,
    onThemeChange: (Boolean) -> Unit,
    saveRestored: (BackupLibrary, SerialWork.Cancellation) -> Boolean,
    onRestored: (BackupLibrary) -> Unit,
    onRestoreFailed: () -> Unit,
    onBack: () -> Unit,
) {
    var password by remember { mutableStateOf("") }
    val createBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        transfers.export(context, uri)
    }
    val restoreBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        transfers.import(context, uri)
    }

    transfers.preview?.let { restored ->
        AlertDialog(
            onDismissRequest = transfers::dismissPreview,
            title = { Text("Restore connections?") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Replace saved connections with ${restored.first.size} servers and ${restored.second.size} credential profiles from this backup?")
                if (transfers.applying || transfers.status.startsWith("Restore could not")) Text(transfers.status)
            } },
            confirmButton = { TextButton(shape = OmaremoteButtonShape, onClick = { transfers.apply(saveRestored, onRestored, onRestoreFailed) }, enabled = !transfers.busy) { Text(if (transfers.applying) "Saving…" else "Replace and restore") } },
            dismissButton = { TextButton(shape = OmaremoteButtonShape, onClick = transfers::dismissPreview, enabled = !transfers.busy) { Text("Cancel") } },
        )
    }
    Scaffold(topBar = { TopAppBar(title = { Text("Settings") }, navigationIcon = { TextButton(shape = OmaremoteButtonShape, onClick = onBack) { Text("Back") } }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Appearance", style = MaterialTheme.typography.titleLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(shape = OmaremoteButtonShape, onClick = { onThemeChange(false) }, enabled = darkTheme) { Text("Light") }
                Button(shape = OmaremoteButtonShape, onClick = { onThemeChange(true) }, enabled = !darkTheme) { Text("Dark") }
            }
            Divider()
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Trackpad", style = MaterialTheme.typography.titleLarge)
                PointerSpeedControl(trackpadPreferences, onTrackpadChange)
                PointerMomentumControl(trackpadPreferences, onTrackpadChange)
            }
            Divider()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 16.dp)) {
                    Text("Lock on exit", style = MaterialTheme.typography.titleMedium)
                    Text("Lock after leaving or losing the session. Requires a compatible host.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = lockOnExit, onCheckedChange = onLockOnExitChange,
                    modifier = Modifier.semantics { contentDescription = "Lock on exit" })
            }
            Divider()
            CustomShortcutMenu(context, enabled = false, onShortcut = {})
            Divider()
            Text("Desktop view",style=MaterialTheme.typography.titleMedium)
            Text("Your desktop stays at its normal size. Pinch to zoom, then move the pointer to pan naturally. Rotation changes only your view.",style=MaterialTheme.typography.bodySmall)
            Divider()
            VideoQualitySettings(videoQuality,onVideoQualityChange)
            Divider()
            Text("Encrypted backup", style = MaterialTheme.typography.titleLarge)
            if (!canExport) Text("Export is unavailable while saved credentials cannot be opened. Restore a known backup to recover this library.", color = MaterialTheme.colorScheme.error)
            Text("Export your saved servers and credentials as an encrypted .orb file. Keep the backup password safe; it cannot be recovered.")
            if (!canRestore) Text("Wait for host registration to finish before restoring a backup.")
            OutlinedTextField(password, { password = it }, label = { Text("Backup password") }, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = transfers.available)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(shape = OmaremoteButtonShape, onClick = {
                    if (transfers.prepareExport(servers, credentials, password)) runCatching { createBackup.launch("omaremote-backup.orb") }.onFailure { transfers.pickerFailed() }
                }, enabled = canExport && password.length >= 8 && transfers.available) { Text("Backup") }
                OutlinedButton(shape = OmaremoteButtonShape, onClick = {
                    if (transfers.prepareImport(password)) runCatching { restoreBackup.launch(arrayOf("application/octet-stream", "application/zip")) }.onFailure { transfers.pickerFailed() }
                }, enabled = canRestore && password.length >= 8 && transfers.available) { Text("Restore") }
            }
            if (transfers.busy) {
                CircularProgressIndicator(Modifier.size(24.dp))
                if (!transfers.applying) OutlinedButton(shape = OmaremoteButtonShape, onClick = transfers::cancel) { Text("Cancel operation") }
            }
            Text(transfers.status, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal fun importBackup(bytes: ByteArray, password: String): Pair<List<ServerProfile>, List<CredentialProfile>>? {
    if (BackupArchive.supports(bytes)) return try { BackupArchive.decode(bytes, password) } catch (_: Exception) { null }
    val marker = "OMAREMOTE-BACKUP-1\n".toByteArray()
    if (bytes.size <= marker.size + 28 || !bytes.copyOfRange(0, marker.size).contentEquals(marker)) return null
    val saltStart = marker.size
    val salt = bytes.copyOfRange(saltStart, saltStart + 16)
    val iv = bytes.copyOfRange(saltStart + 16, saltStart + 28)
    return try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveBackupKey(password, salt), GCMParameterSpec(128, iv))
        val lines = String(cipher.doFinal(bytes.copyOfRange(saltStart + 28, bytes.size))).lines()
        val credentialLines = lines.dropWhile { it != "CREDENTIALS" }.drop(1).takeWhile { it != "SERVERS" }
        val serverLines = lines.dropWhile { it != "SERVERS" }.drop(1)
        val restoredCredentials = credentialLines.mapNotNull { line -> line.split('\t').takeIf { it.size >= 3 }?.let { CredentialProfile(it[0], it[1], it[2]) } }
        val restoredServers = serverLines.mapNotNull { line -> line.split('\t').takeIf { it.size >= 4 }?.let { ServerProfile(it[0], it[1], it[2], it[3], it.getOrNull(4)?.toBoolean() ?: false, it.getOrNull(5).orEmpty()) } }
        BackupArchive.validate(restoredServers, restoredCredentials)
        restoredServers to restoredCredentials
    } catch (_: Exception) { null }
}

private fun deriveBackupKey(password: String, salt: ByteArray): SecretKeySpec {
    val spec = PBEKeySpec(password.toCharArray(), salt, 120_000, 256)
    return try { SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES") }
    finally { spec.clearPassword() }
}

private fun loadServers(context: Context, preferences: android.content.SharedPreferences): List<ServerProfile> {
    val count = preferences.getInt("server_count", 0)
    require(count in 0..1000) { "Invalid server record count" }
    if (count == 0) {
        if (preferences.contains("server_count")) return emptyList()
        val legacy = preferences.getString("server_address", "").orEmpty()
        val encrypted = preferences.getString("server_token_cipher", null)
        val token = encrypted?.let { SecureTokenStore.decrypt(context, it) }
            ?: preferences.getString("server_token", "").orEmpty()
        return if (legacy.isBlank() || token.isBlank()) emptyList() else listOf(
            ServerProfile(UUID.randomUUID().toString(), preferences.getString("server_name", "Omarchy laptop") ?: "Omarchy laptop", legacy, "legacy-credential"),
        )
    }
    return (0 until count).mapNotNull { index ->
        val address = preferences.getString("server_${index}_address", "").orEmpty()
        val token = preferences.getString("server_${index}_token", null)?.let { SecureTokenStore.decrypt(context, it) }.orEmpty()
        val credentialId = preferences.getString("server_${index}_credential", null)
        check(address.isNotBlank() && (credentialId!=null || token.isNotBlank())) { "Saved server record is incomplete" }
        ServerProfile(
            preferences.getString("server_${index}_id", UUID.randomUUID().toString()) ?: UUID.randomUUID().toString(),
            preferences.getString("server_${index}_name", "Omarchy laptop") ?: "Omarchy laptop",
            address,
            preferences.getString("server_${index}_credential", "server-credential-$index") ?: "server-credential-$index",
            preferences.getBoolean("server_${index}_favorite", false),
            preferences.getString("server_${index}_group", "").orEmpty(),
            preferences.getString("server_${index}_fingerprint", HostTransport.pin(address)).orEmpty(),
            preferences.getString("server_${index}_device_token",null)?.let { checkNotNull(SecureTokenStore.decrypt(context,it)) { "Saved device access could not be opened" } }.orEmpty(),
        )
    }
}

private fun stageServers(context: Context, preferences: android.content.SharedPreferences, editor: android.content.SharedPreferences.Editor, servers: List<ServerProfile>) {
    preferences.all.keys.filter { it.startsWith("server_") }.forEach { editor.remove(it) }
    preferences.all.keys.filter { it.startsWith("host_pin_") }.forEach { editor.remove(it) }
    editor.putInt("server_count", servers.size)
    servers.forEachIndexed { index, server ->
        if (server.fingerprint.isNotBlank()) editor.putString("host_pin_${server.address}", normalizedFingerprint(server.fingerprint))
        editor.putString("server_${index}_id", server.id)
            .putString("server_${index}_name", server.name)
            .putString("server_${index}_address", server.address)
            .putString("server_${index}_credential", server.credentialId)
            .putBoolean("server_${index}_favorite", server.favorite)
            .putString("server_${index}_group", server.group)
            .putString("server_${index}_fingerprint", server.fingerprint)
        if(server.deviceToken.isNotEmpty())editor.putString("server_${index}_device_token",SecureTokenStore.encrypt(context,server.deviceToken))
    }
}

private fun loadCredentials(context: Context, preferences: android.content.SharedPreferences): List<CredentialProfile> {
    val version = preferences.getInt("credential_storage_version", 1)
    require(version in 1..2) { "Unsupported credential storage version" }
    val count = preferences.getInt("credential_count", 0)
    require(count in 0..1000) { "Invalid credential record count" }
    if (count == 0 && preferences.contains("credential_count")) return emptyList()
    if (count > 0) return (0 until count).map { index ->
        val id = preferences.getString("credential_${index}_id", "credential-$index") ?: "credential-$index"
        val payload = preferences.getString("credential_${index}_payload", null)
        if (payload != null) {
            val bytes = checkNotNull(SecureTokenStore.decryptBytes(payload)) { "Saved credential could not be opened" }
            try { return@map CredentialRecordCodec.decode(bytes, id) } finally { bytes.fill(0) }
        }
        check(version == 1) { "Saved encrypted credential is missing" }
        val secret = preferences.getString("credential_${index}_secret", null)?.let { SecureTokenStore.decrypt(context, it) }.orEmpty()
        check(secret.isNotEmpty()) { "Saved credential could not be opened" }
        CredentialProfile(
            id,
            preferences.getString("credential_${index}_name", "Host credential") ?: "Host credential",
            secret,
            preferences.getString("credential_${index}_username","").orEmpty(),
        )
    }
    val legacySecret = preferences.getString("server_token_cipher", null)?.let { checkNotNull(SecureTokenStore.decrypt(context, it)) { "Legacy credential could not be opened" } }
        ?: preferences.getString("server_token", "").orEmpty()
    if (legacySecret.isNotBlank()) return listOf(CredentialProfile("legacy-credential", "Omarchy host credential", legacySecret))
    val serverCount = preferences.getInt("server_count", 0)
    require(serverCount in 0..1000) { "Invalid server record count" }
    return (0 until serverCount).mapNotNull { index ->
        val secret = preferences.getString("server_${index}_token", null)?.let { checkNotNull(SecureTokenStore.decrypt(context, it)) { "Legacy credential could not be opened" } }.orEmpty()
        if (secret.isBlank()) null else CredentialProfile("server-credential-$index", "Host credential ${index + 1}", secret)
    }
}

private fun stageCredentials(context: Context, preferences: android.content.SharedPreferences, editor: android.content.SharedPreferences.Editor, credentials: List<CredentialProfile>) {
    preferences.all.keys.filter { it.startsWith("credential_") }.forEach { editor.remove(it) }
    editor.putInt("credential_count", credentials.size)
    editor.putInt("credential_storage_version", 2)
    credentials.forEachIndexed { index, credential ->
        val bytes = CredentialRecordCodec.encode(credential)
        try {
            editor.putString("credential_${index}_id", credential.id)
                .putString("credential_${index}_payload", SecureTokenStore.encryptBytes(bytes))
        } finally { bytes.fill(0) }
    }
}

private fun libraryJournal(context: Context) = LibraryJournal(context.filesDir) {
    val descriptor = android.system.Os.open(context.filesDir.absolutePath, android.system.OsConstants.O_RDONLY, 0)
    try { android.system.Os.fsync(descriptor) } finally { android.system.Os.close(descriptor) }
}

private fun saveLibrary(context: Context, preferences: android.content.SharedPreferences, servers: List<ServerProfile>, credentials: List<CredentialProfile>): Boolean = synchronized(LibraryStorageLock) {
    BackupArchive.validate(servers, credentials)
    BackupArchive.validateExportSize(servers, credentials)
    fun libraryKey(key: String) = key.startsWith("server_") || key.startsWith("credential_") || key.startsWith("host_pin_")
    val previous = preferences.all.filterKeys(::libraryKey)
    val editor = preferences.edit()
    stageCredentials(context, preferences, editor, credentials)
    stageServers(context, preferences, editor, servers)
    val journal = libraryJournal(context)
    val recoveryWasPending = libraryStorageUncertain || journal.pending()
    libraryStorageUncertain = true
    if (!journal.pending()) journal.begin()
    if (editor.commit()) {
        journal.complete()
        libraryStorageUncertain = false
        ++libraryModelGeneration
        return@synchronized true
    }
    // SharedPreferences changes its memory map before a disk commit finishes.
    // Restore it on failure so transport pins cannot switch after a failed import.
    val rollback = preferences.edit()
    preferences.all.keys.filter(::libraryKey).forEach { rollback.remove(it) }
    previous.forEach { (key, value) ->
        when (value) {
            is String -> rollback.putString(key, value)
            is Int -> rollback.putInt(key, value)
            is Boolean -> rollback.putBoolean(key, value)
            is Long -> rollback.putLong(key, value)
            is Float -> rollback.putFloat(key, value)
            is Set<*> -> rollback.putStringSet(key, value.filterIsInstance<String>().toSet())
        }
    }
    if (rollback.commit() && !recoveryWasPending) {
        journal.complete()
        libraryStorageUncertain = false
    }
    false
}

private fun migrateLegacyProfiles(context: Context, preferences: android.content.SharedPreferences) {
    synchronized(LibraryStorageLock) {
        // Recovery must precede all ordinary writes, including startup migration.
        if (libraryStorageUncertain || libraryJournal(context).pending()) return
        val migrated = runCatching {
            if (preferences.contains("credential_count")) {
                val version = preferences.getInt("credential_storage_version", 1)
                val count = preferences.getInt("credential_count", 0)
                if (version >= 2 || count == 0) return
            }
            val credentials = loadCredentials(context, preferences)
            if (credentials.isEmpty()) return // Do not replace unreadable legacy data.
            val servers = loadServers(context, preferences)
            saveLibrary(context, preferences, servers, credentials)
        }.getOrDefault(false)
        if (!migrated) android.widget.Toast.makeText(context, "Legacy profiles could not be migrated. Restore a backup or register the host again.", android.widget.Toast.LENGTH_LONG).show()
    }
}

private fun checkHost(address: String, fingerprint: String, onResult: (String) -> Unit) {
    Thread {
        val result=if(fingerprint.isEmpty())runCatching {HostTransport.inspectIdentity(normalizeAddress(address));"Host reachable. Connect to confirm its identity."}.getOrElse {loginExceptionMessage(it as? Exception?:Exception())} else checkHealth(address,fingerprint)
        onResultOnMain(result,onResult)
    }.start()
}

private fun loginHost(address: String, username: String, password: String, fingerprint: String, previousToken:String="", stillAccepted:()->Boolean, onResult: (String?, String?) -> Unit) {
    // Registration belongs to the retained model, including the brief interval
    // with no Activity while a fold/configuration change recreates it.
    val handler = android.os.Handler(android.os.Looper.getMainLooper())
    fun deliver(token: String?, error: String?) { handler.post { onResult(token, error) } }
    Thread {
        try {
            for(attempt in 0..2) {
            if(attempt>0)Thread.sleep(attempt*500L)
            if(!stillAccepted())return@Thread
            val connection = HostTransport.open(normalizeAddress(address), "/login", fingerprint).apply {
                connectTimeout = 3000
                readTimeout = 30000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            try {
                if(!stillAccepted())return@Thread
                try {
                    connection.connect()
                } catch (error: java.io.IOException) {
                    if (attempt < 2 && connectionProblem(error, ConnectionStage.SIGN_IN).retryable) continue
                    throw error
                }
                if(!stillAccepted())return@Thread
                connection.outputStream.use { it.write(org.json.JSONObject().put("username", username).put("password",password).put("device_name", android.os.Build.MODEL.take(128)).put("device_token",previousToken).toString().toByteArray()) }
                val status = connection.responseCode
                if (status != HttpURLConnection.HTTP_OK) {
                    val code=responseErrorCode(connection)
                    if (status == 409 && code in setOf("session_recovering", "login_in_progress") && attempt < 2) continue
                    deliver(null, connectionHttpProblem(status,ConnectionStage.SIGN_IN,code).message)
                } else {
                    val response = connection.inputStream.use(::readRegistrationBody)
                    val payload = try {
                        val reader = org.json.JSONTokener(response)
                        val value = reader.nextValue()
                        if (value !is org.json.JSONObject || reader.nextClean() != 0.toChar()) throw InvalidRegistrationResponse()
                        value
                    } catch (_: org.json.JSONException) { throw InvalidRegistrationResponse() }
                    deliver(registrationToken(payload.opt("token"), payload.opt("device_id")), null)
                }
                return@Thread
            } finally {
                connection.disconnect()
            }
            }
        } catch (error: Exception) {
            deliver(null, loginExceptionMessage(error))
        }
    }.start()
}

private fun startDesktopSession(context:Context,address:String,token:String,fingerprint:String,signInBudget:SignInRefreshBudget,onSignInRequired:()->Unit,onVideo:(RealtimeDesktop?)->Unit,
    requestedQuality:VideoQuality=VideoQuality.AUTOMATIC,isVisible:()->Boolean,onBackgroundFailure:()->Unit,
    onReconnectAfterCleanup: (() -> Unit)? = null, onReady:(RealtimeDesktop)->Unit={},onResult:(String,Bitmap?)->Unit) {
    val lockOnDisconnect=context.getSharedPreferences("omaremote",Context.MODE_PRIVATE).getBoolean("lock_on_exit",true)
    val generation=DesktopStream.begin(address,token,fingerprint,null,
        lockOnExit=lockOnDisconnect)
    val handler=android.os.Handler(android.os.Looper.getMainLooper())
    var failures=0
    var liveReconnectDeadline: Long? = null
    var hasConnected = false
    var uncertainStartup=false
    val automaticQuality=AutomaticVideoQuality(requestedQuality)
    fun launch() {
        if(!DesktopStream.acceptsNewWork(generation))return
        if(!isVisible()) {onBackgroundFailure();return}
        var connectedAt=0L
        val candidate=RealtimeDesktop(context.applicationContext,normalizeAddress(address),token,fingerprint,
            isCurrent={DesktopStream.isCurrent(generation)},
            heartbeatBody={ lease -> DesktopStream.heartbeatBody(generation, lease) },
            onStartupTicket={ ticket -> DesktopStream.setStartupTicket(generation, ticket) },
            onLease={ id -> DesktopStream.setLease(generation,id).also { if(it)signInBudget.acceptedLease(id) } },
            onSurface={video -> if(DesktopStream.isCurrent(generation))onVideo(video)},
            onReady={ video -> if(DesktopStream.isCurrent(generation)) {signInBudget.connected();hasConnected=true;liveReconnectDeadline=null;if(connectedAt==0L)connectedAt=android.os.SystemClock.elapsedRealtime();onVideo(video);onResult("Live desktop connected",null);onReady(video)} },
            onInterrupted={if(DesktopStream.isCurrent(generation))onResult("Reconnecting…",null)},
            onFailure={error ->
                if(DesktopStream.isCurrent(generation) && !DesktopStream.isClosing()) {
                    val ticketPending = DesktopStream.startupTicketNeedsCleanup(generation)
                    if (!ticketPending && DesktopStream.pendingStartupUnconfirmed(generation)) {
                        uncertainStartup = true
                        DesktopStream.retainUnknownStartup(generation)
                    }
                    if (!isVisible()) { onBackgroundFailure(); return@RealtimeDesktop }
                    if (ticketPending) {
                        if (hasConnected && onReconnectAfterCleanup != null) {
                            onResult("Reconnecting…", null)
                            DesktopStream.disconnectWithExitPolicy {
                                if (isVisible()) onReconnectAfterCleanup()
                            }
                        } else {
                            onResult("Disconnect unconfirmed. Retry to check host cleanup.", null)
                            DesktopStream.stopWithExitPolicy()
                        }
                        return@RealtimeDesktop
                    }
                    onVideo(null)
                    if(error is VideoDeliveryFailure)automaticQuality.videoFailed()
                    val response=error as? HostResponseFailure
                    if(response?.status in setOf(404,405,426)) {
                        DesktopStream.attachRealtime(generation,null)
                        startFrameLoop(address,token,fingerprint,signInBudget,onSignInRequired,generation,isVisible,onBackgroundFailure,onResult,
                            initiallyUncertain=uncertainStartup || signInBudget.resumeLease()!=null)
                    } else if(response!=null && signInBudget.tryRefresh(response.status,response.code)) {
                        DesktopStream.disconnectWithExitPolicy { cleanup ->
                            if (canReauthenticateAfterCleanup(response.status,response.code,cleanup,uncertainStartup)) onSignInRequired()
                            else onResult("Disconnect unconfirmed. Open Omaremote Host to check recovery before signing in again.",null)
                        }
                    } else {
                        val problem=connectionProblem(error,ConnectionStage.DESKTOP)
                        if(connectedAt>0 && android.os.SystemClock.elapsedRealtime()-connectedAt>=10000)failures=0
                        failures++
                        val now = android.os.SystemClock.elapsedRealtime()
                        val deadline = liveReconnectDeadline ?: (now + 30_000L).also {
                            if (hasConnected) liveReconnectDeadline = it
                        }
                        val retry = if (hasConnected) now < deadline else failures < 3
                        if(problem.retryable && retry) {
                            DesktopStream.clearLease(generation)
                            onResult("Reconnecting…",null)
                            handler.postDelayed({launch()}, if (hasConnected) minOf(3_000L, deadline - now) else 1_000L)
                        } else {onResult(problem.message,null);DesktopStream.stopWithExitPolicy()}
                    }
                }
            }, resumeSession=signInBudget.resumeLease(),requestedQuality=automaticQuality.profile(isDirectVideoLan(context,normalizeAddress(address))),lockOnDisconnect=lockOnDisconnect)
        if(DesktopStream.attachRealtime(generation,candidate))candidate.start()
    }
    launch()
}

private fun startFrameLoop(address: String, token: String, fingerprint: String, signInBudget:SignInRefreshBudget, onSignInRequired:()->Unit, generation:Long=DesktopStream.begin(address,token,fingerprint), isVisible:()->Boolean, onBackgroundFailure:()->Unit, onResult: (String, Bitmap?) -> Unit, initiallyUncertain:Boolean=false) {
    val handler = android.os.Handler(android.os.Looper.getMainLooper())
    val admission = StreamAdmissionProof(initiallyUncertain)
    val frames = LatestDelivery<Bitmap>(
        schedule = { callback -> handler.post { callback() } },
        dispose = { it.recycle() },
        deliver = { image ->
            if (DesktopStream.isCurrent(generation)) { signInBudget.connected(); onResult("Live desktop connected", image) }
            else image.recycle()
        },
    )
    Thread {
        while (DesktopStream.isCurrent(generation)) {
            try { Thread.sleep(3000) } catch (_: InterruptedException) { return@Thread }
            if (DesktopStream.isCurrent(generation)) {
                DesktopStream.bindingFor(address, token)?.let { binding ->
                    postJson(address, token, "/session/heartbeat",
                        DesktopStream.heartbeatBody(generation, binding.sessionId), binding)
                }
            }
        }
    }.apply { isDaemon = true; name = "omaremote-heartbeat" }.start()
    Thread {
        var consecutiveFailures=0
        while (DesktopStream.isCurrent(generation)) {
            var definitiveRejection=false
            try {
                val connection = HostTransport.open(normalizeAddress(address), "/stream", fingerprint).apply {
                    connectTimeout = 3000
                    readTimeout = 10000
                    requestMethod = "GET"
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("X-Omaremote-Protocol", "2")
                    signInBudget.resumeLease()?.let { setRequestProperty("X-Omaremote-Session", it) }
                }
                if (!DesktopStream.attach(generation, connection)) return@Thread
                try {
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                        val status=connection.responseCode
                        val code=responseErrorCode(connection)
                        definitiveRejection=admission.rejection(status,code)
                        if(definitiveRejection)DesktopStream.markRejectedFrame(generation,connection)
                        if(signInBudget.tryRefresh(status,code)) {
                            handler.post {
                                if(DesktopStream.isCurrent(generation) && !DesktopStream.isClosing()) {
                                    // A pinned legacy endpoint explicitly rejected the first
                                    // frame request as locked. No lease was created; require
                                    // Linux sign-in without inventing an unconfirmed close.
                                    if (status == 423 && code == "linux_login_required" &&
                                        DesktopStream.finishRejectedFrame(generation, connection)) onSignInRequired()
                                    else DesktopStream.disconnectWithExitPolicy { cleanup ->
                                        if (canReauthenticateAfterCleanup(status,code,cleanup)) onSignInRequired()
                                        else onResult("Disconnect unconfirmed. Open Omaremote Host to check recovery before signing in again.",null)
                                    }
                                }
                            }
                            return@Thread
                        }
                        throw HostResponseFailure(status,ConnectionStage.DESKTOP,code)
                    }
                    val lease = validatedSessionId(connection.getHeaderField("X-Omaremote-Session"))
                    val relativeDrag = connection.getHeaderField("X-Omaremote-Relative-Drag") == "1"
                    if (!DesktopStream.setLease(generation, lease, relativeDrag)) return@Thread
                    signInBudget.acceptedLease(lease)
                    val reader = DesktopFrameReader(connection.inputStream)
                    while (DesktopStream.isCurrent(generation)) {
                        val bytes = reader.readFrame()
                        val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IllegalStateException("Invalid desktop frame")
                        consecutiveFailures=0
                        frames.offer(image)
                    }
                } finally {
                    frames.clear()
                    connection.disconnect()
                }
            } catch (error: Exception) {
                if (!DesktopStream.isCurrent(generation) || DesktopStream.isClosing()) return@Thread
                if(!definitiveRejection)admission.ambiguous()
                if(!isVisible()) {
                    handler.post {if(DesktopStream.isCurrent(generation))onBackgroundFailure()}
                    return@Thread
                }
                val problem=connectionProblem(error,ConnectionStage.DESKTOP)
                consecutiveFailures++
                if(!problem.retryable || consecutiveFailures>=3) {
                    handler.post {
                        if (DesktopStream.isCurrent(generation)) {
                            onResult(problem.message + if (consecutiveFailures >= 3) " Three connection attempts failed." else "", null)
                            DesktopStream.stopWithExitPolicy()
                        }
                    }
                    return@Thread
                }
                DesktopStream.clearLease(generation)
                onResultOnMain("Reconnecting…") { if (DesktopStream.isCurrent(generation)) onResult(it, null) }
                try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
            }
        }
    }.start()
}

private fun onResultOnMain(result: String, onResult: (String) -> Unit) {
    MainActivityHolder.activity?.runOnUiThread { onResult(result) }
}

private fun responseErrorCode(connection: HttpURLConnection): String = runCatching {
    connection.errorStream?.use { org.json.JSONObject(readRegistrationBody(it)).optString("error", "") }.orEmpty()
}.getOrDefault("")

private fun checkHealth(address: String, fingerprint: String): String = try {
    val connection = HostTransport.open(normalizeAddress(address), "/health", fingerprint).apply { connectTimeout = 3000; readTimeout = 3000 }
    try { if (connection.responseCode == HttpURLConnection.HTTP_OK) "Host online" else "Host returned HTTP ${connection.responseCode}" }
    finally { connection.disconnect() }
} catch (error: Exception) { connectionProblem(error,ConnectionStage.IDENTITY).message }

private fun sendTap(address: String, token: String, x: Int, y: Int) = postJson(address, token, "/input", "{\"type\":\"tap\",\"x\":$x,\"y\":$y}")

private fun sendMove(address: String, token: String, dx: Int, dy: Int, binding: ControlBinding) {
    if (DesktopStream.bindingFor(address, token) != binding) return
    ControlRequests.submit(ControlRequest(address, token, "/input", "", binding.fingerprint, binding.sessionId, dx, dy))
}

private fun sendButton(address: String, token: String, button: String) = postJson(address, token, "/input", "{\"type\":\"button\",\"button\":\"$button\"}")

private fun sendPointer(address: String, token: String, packet: PointerPacket, binding: ControlBinding) {
    val onComplete: ((Result<Unit>) -> Unit)? = if (packet.motionOnly) null else {
        { result -> recoverFailedPointerTransition(address, token, binding, result) }
    }
    ControlRequests.submit(ControlRequest(address, token, "/input", "", binding.fingerprint, binding.sessionId,
        onComplete = onComplete, pointer = packet))
}

private const val RELEASE_POINTER_BUTTONS = "{\"type\":\"release-buttons\"}"

private fun recoverFailedPointerTransition(address: String, token: String, binding: ControlBinding, result: Result<Unit>) {
    if (result.isFailure && DesktopStream.bindingFor(address, token) == binding) {
        DesktopStream.stopWithExitPolicy()
        ControlRequests.reportFailure()
    }
}

private fun releasePointerButtons(address: String, token: String, binding: ControlBinding) =
    postJson(address, token, "/input", RELEASE_POINTER_BUTTONS, binding, onComplete = { result ->
        recoverFailedPointerTransition(address, token, binding, result)
    })

private fun sendScroll(address: String, token: String, amount: Int, binding: ControlBinding) =
    postJson(address, token, "/input", "{\"type\":\"scroll\",\"amount\":$amount}", binding)

private fun sendText(
    address: String,
    token: String,
    text: String,
    binding: ControlBinding? = DesktopStream.bindingFor(address, token),
    onComplete: ((Result<Unit>) -> Unit)? = null,
) {
    if (!validRemoteText(text)) {
        if (onComplete != null) onComplete(Result.failure(IllegalArgumentException("Invalid remote text"))) else ControlRequests.reportFailure()
        return
    }
    postJson(address, token, "/input", org.json.JSONObject().put("type", "text").put("text", text).toString(), binding, onComplete)
}

private fun sendKey(
    address: String,
    token: String,
    key: String,
    binding: ControlBinding? = DesktopStream.bindingFor(address, token),
    onComplete: ((Result<Unit>) -> Unit)? = null,
) {
    postJson(address, token, "/input", org.json.JSONObject().put("type", "key").put("key", key).toString(), binding, onComplete)
}

private fun sendClipboard(address: String, token: String, text: String, binding: ControlBinding, onComplete: (Result<Unit>) -> Unit) {
    postJson(address, token, "/clipboard", org.json.JSONObject().put("text", text).toString(), binding, onComplete)
}

private fun postJson(address: String, token: String, path: String, body: String, binding: ControlBinding? = DesktopStream.bindingFor(address, token), onComplete: ((Result<Unit>) -> Unit)? = null) {
    if (binding == null) {
        if (onComplete != null) onComplete(Result.failure(IllegalStateException("Session inactive"))) else ControlRequests.reportFailure()
        return
    }
    ControlRequests.submit(ControlRequest(address, token, path, body, binding.fingerprint, binding.sessionId, onComplete = onComplete))
}

private data class ControlBinding(val fingerprint: String, val sessionId: String)
private data class ControlRequest(val address: String, val token: String, val path: String, val body: String, val fingerprint: String, val sessionId: String, val dx: Int? = null, val dy: Int? = null, val onComplete: ((Result<Unit>) -> Unit)? = null, val pointer: PointerPacket? = null)

private object ControlRequests {
    private val transport = ControlTransport()
    private val inputRoute = LeaseInputRoute<ControlBinding>()
    private val queue = OrderedInputQueue<ControlRequest>(merge = { first, second ->
        // Relative deltas must remain separate for compositor edge clamping and acceleration.
        if (first.pointer != null && second.pointer != null && first.address == second.address && first.token == second.token && first.fingerprint == second.fingerprint && first.sessionId == second.sessionId) {
            mergePointerMotion(first.pointer, second.pointer)?.let { first.copy(pointer = it) }
        } else null
    }, onDiscard = { request -> complete(request, Result.failure(java.util.concurrent.CancellationException("Input request discarded"))) },
        essential = { it.path == "/session/close" || it.body == RELEASE_POINTER_BUTTONS || it.body.startsWith("{\"type\":\"pointer-buttons\"") || it.pointer?.motionOnly == false },
    ) delivery@ { request ->
        val binding = ControlBinding(request.fingerprint, request.sessionId)
        if(request.path!="/session/close" && DesktopStream.bindingFor(request.address,request.token)!=binding) {
            complete(request,Result.failure(java.util.concurrent.CancellationException("Session changed")));return@delivery
        }
        val realtime=if(request.path == "/input")DesktopStream.realtimeFor(request.address,request.token,request.sessionId) else null
        if (request.path == "/input" && !inputRoute.accepts(binding, realtime?.inputRouteIdentity ?: transport)) {
            // In-flight input from the former channel may still reach the host.
            // Close the lease so host recovery can release any held buttons.
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (DesktopStream.bindingFor(request.address, request.token) == binding) {
                    DesktopStream.stopWithExitPolicy()
                    reportFailure()
                }
            }
            complete(request, Result.failure(java.util.concurrent.CancellationException("Input transport changed")))
            return@delivery
        }
        val body=if(request.pointer!=null) "{\"type\":\"pointer\",\"x\":${request.pointer.x},\"y\":${request.pointer.y},\"buttons\":${request.pointer.buttons}}"
            else if(request.dx!=null)"{\"type\":\"move\",\"dx\":${request.dx},\"dy\":${request.dy}}" else request.body
        if(realtime!=null) { realtime.input(body) { complete(request,it) };return@delivery }
        val result = runCatching {
            transport.post(normalizeAddress(request.address), request.fingerprint, request.token, request.sessionId, request.path, body)
        }
        if(request.path=="/session/close" && result.isFailure) {
            val error=result.exceptionOrNull()
            android.util.Log.w("OmaremoteSession", "event=session_close_transport_failed cause=${error?.javaClass?.simpleName ?: "none"} socket_error=${error?.let(::socketFailureCategory) ?: "not_socket"} http_phase=${transport.failurePhase} http_status=${(error as? HostResponseFailure)?.status ?: 0}")
        }
        complete(request, result)
    }
    private fun complete(request: ControlRequest, result: Result<Unit>) {
        val callback = request.onComplete
        if (callback != null) android.os.Handler(android.os.Looper.getMainLooper()).post { callback(result) }
        else if (result.isFailure && result.exceptionOrNull() !is java.util.concurrent.CancellationException &&
            DesktopStream.bindingFor(request.address,request.token)==ControlBinding(request.fingerprint,request.sessionId)) reportFailure()
    }
    fun submit(request: ControlRequest) { if (!queue.submit(request)) complete(request, Result.failure(IllegalStateException("Input queue full"))) }
    fun clear() { queue.clear { it.path == "/session/close" } }
    fun reportFailure() {
        onResultOnMain("Remote action failed. Check the connection and host authorization.") { message ->
            MainActivityHolder.activity?.let { android.widget.Toast.makeText(it, message, android.widget.Toast.LENGTH_SHORT).show() }
        }
    }
}

private fun fetchClipboard(address: String, token: String, onResult: (Result<String>) -> Unit) {
    val generation = DesktopStream.currentGeneration()
    if (generation == null) { onResult(Result.failure(IllegalStateException("Session inactive"))); return }
    val binding = DesktopStream.bindingFor(address, token)
    if (binding == null) { onResult(Result.failure(IllegalStateException("Session inactive"))); return }
    Thread {
        val result = runCatching {
            val connection = HostTransport.open(normalizeAddress(address), "/clipboard", binding.fingerprint).apply {
                connectTimeout = 2000; readTimeout = 3000; setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-Omaremote-Session", binding.sessionId)
            }
            try {
                check(connection.responseCode == HttpURLConnection.HTTP_OK) { "Clipboard unavailable" }
                connection.inputStream.use(::readClipboardText)
            } finally { connection.disconnect() }
        }
        MainActivityHolder.activity?.runOnUiThread { if (DesktopStream.isCurrent(generation) && DesktopStream.bindingFor(address, token) == binding) onResult(result) }
    }.start()
}

// Own the active connection independently of recomposition. Generation checks
// reject queued frames and reconnect attempts from a previous session.
private object DesktopStream {
    private data class Target(val address: String, val token: String, val fingerprint: String, val sessionId: String? = null, val lockOnExit: Boolean = true, val attempt: Long, val startupTicket: String? = null, val relativeDrag: Boolean = false)
    private val lifecycle = DesktopConnectionLifecycle<Target>()
    private val closeCallbacks = SessionCloseCallbacks()
    private val generation: Long get() = lifecycle.generation()
    private var connection: HttpURLConnection? = null
    private var rejectedFrame: HttpURLConnection? = null
    private var target: Target? = null
    private var visibilitySequence = 0L
    private var background = false
    private var visibilityBody = "{}"
    private var realtime: RealtimeDesktop? = null
    private var retiringRealtime: RealtimeDesktop? = null
    private var retiringTarget: Target? = null
    private data class HostKey(val address:String,val fingerprint:String)
    private val failedCleanup = FailedSessionCleanup<HostKey,Target>(android.os.SystemClock::elapsedRealtime)
    private fun hostKey(address:String,fingerprint:String)=HostKey(normalizeAddress(address),normalizedFingerprint(fingerprint))
    @Synchronized fun needsCleanup(address:String,fingerprint:String)=failedCleanup.target(hostKey(address,fingerprint))!=null
    @Synchronized fun cleanupTimeRemaining(address: String, fingerprint: String) =
        failedCleanup.remainingMillis(hostKey(address, fingerprint))

    fun recoverCleanup(address:String,fingerprint:String,onComplete:(Result<Unit>)->Unit) {
        val key=hostKey(address,fingerprint)
        val pending=synchronized(this) {failedCleanup.target(key)} ?: return onComplete(Result.success(Unit))
        fun finish(result: Result<Unit>) {
            synchronized(this) { if (result.isSuccess) failedCleanup.confirm(key, pending) }
            onComplete(result)
        }
        val id = pending.sessionId
        fun closeAcceptedLease() {
            if (id == null) {
                finish(Result.success(Unit))
                return
            }
            postJson(pending.address, pending.token, "/session/close",
                if (pending.lockOnExit) "{}" else "{\"lock\":false}", ControlBinding(pending.fingerprint, id)) {
                finish(explicitCleanupConfirmation(it))
            }
        }
        val ticket = pending.startupTicket?.takeUnless { it == id }
        when {
            ticket != null -> Thread({
                val result = runCatching {
                    cancelStartupTicket(normalizeAddress(pending.address), pending.fingerprint, pending.token, ticket)
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (canCloseAcceptedLeaseAfterCancellation(result, id)) closeAcceptedLease() else finish(result)
                }
            }, "omaremote-startup-cancel").apply { isDaemon = true; start() }
            id != null -> closeAcceptedLease()
            else -> finish(Result.failure(java.io.IOException("Host session cleanup was not confirmed")))
        }
    }
    private val closing: Boolean get() = lifecycle.isClosing()

    @Synchronized fun begin(address: String, token: String, fingerprint: String, previousLease:String?=null, lockOnExit:Boolean=true): Long {
        if (closing) return generation
        val pin=normalizedFingerprint(fingerprint)
        val retainedCleanup = lifecycle.cleanupTarget(generation)?.takeIf {
            previousLease != null && it.address == address && it.token == token &&
                it.fingerprint == pin && it.sessionId == previousLease
        }
        // Keep the old RTC peer alive until the host accepts the replacement.
        // Closing it first lets the host's watchdog lock a private session before
        // the authenticated resize request arrives. Its generation is still
        // invalidated immediately, so old callbacks and input cannot act.
        val retiring=if(previousLease!=null && target?.let {
            it.address==address && it.token==token && it.fingerprint==pin && it.sessionId==previousLease
        }==true)realtime else null
        val priorTarget=target.takeIf {retiring!=null}
        if(retiring!=null)realtime=null
        closeCallbacks.resetForNewSession()
        lifecycle.begin(retainedCleanup)
        releaseResources()
        retiringRealtime=retiring
        retiringTarget=priorTarget
        unknownStartup=false
        target = Target(address, token, pin, lockOnExit=lockOnExit, attempt=generation)
        return generation
    }
    @Synchronized fun isCurrent(value: Long) = lifecycle.isCurrent(value) && target != null
    @Synchronized fun acceptsNewWork(value: Long) = isCurrent(value) && lifecycle.acceptsNewWork(value)
    @Synchronized fun currentGeneration(): Long? = if (target != null) generation else null
    @Synchronized fun isClosing() = closing
    @Synchronized fun bindingFor(address: String, token: String): ControlBinding? {
        if (!lifecycle.inputAllowed(generation)) return null
        val current = target?.takeIf { it.address == address && it.token == token } ?: return null
        return current.sessionId?.let { ControlBinding(current.fingerprint, it) }
    }
    @Synchronized fun setStartupTicket(value: Long, ticket: String): Boolean {
        if (!acceptsNewWork(value)) return false
        target = target?.copy(startupTicket = ticket) ?: return false
        return true
    }

    @Synchronized fun startupTicketNeedsCleanup(value: Long): Boolean =
        isCurrent(value) && target?.sessionId == null &&
            target?.startupTicket?.let { it != lifecycle.cleanupTarget(value)?.sessionId } == true &&
            realtime?.startupMayNeedCleanup() == true

    @Synchronized fun supportsRelativeDrag(address: String, token: String): Boolean =
        target?.let { it.address == address && it.token == token && it.relativeDrag } == true

    @Synchronized fun setLease(value: Long, id: String, relativeDrag: Boolean = false): Boolean {
        if (!acceptsNewWork(value)) return false
        val accepted = target?.copy(sessionId = id, relativeDrag = relativeDrag) ?: return false
        if (!lifecycle.acceptedLease(value, accepted)) return false
        if (target?.sessionId != id) {
            visibilitySequence = 0
            background = false
            visibilityBody = "{}"
        }
        target = accepted
        retiringRealtime?.close();retiringRealtime=null;retiringTarget=null
        return true
    }
    @Synchronized fun recordVisibility(address: String, token: String, binding: ControlBinding, hidden: Boolean): String? {
        if (bindingFor(address, token) != binding || background == hidden) return null
        background = hidden
        visibilityBody = org.json.JSONObject().put("sequence", ++visibilitySequence).put("background", hidden).toString()
        return visibilityBody
    }
    @Synchronized fun heartbeatBody(value: Long, lease: String): String =
        if (isCurrent(value) && target?.sessionId == lease) visibilityBody else "{}"

    @Synchronized fun clearLease(value: Long) {
        if (isCurrent(value) && lifecycle.pauseForRetry(value)) {
            target = target?.copy(sessionId = null)
            ControlRequests.clear()
        }
    }
    @Synchronized fun realtimeFor(address:String,token:String,id:String):RealtimeDesktop? =
        if(target?.let { it.address==address && it.token==token && it.sessionId==id }==true)realtime else null
    @Synchronized fun pendingStartupUnconfirmed(value:Long):Boolean =
        isCurrent(value) && target?.sessionId==null && lifecycle.cleanupTarget(value)==null && realtime?.startupMayNeedCleanup()==true
    private var unknownStartup=false
    @Synchronized fun retainUnknownStartup(value:Long) {
        if(isCurrent(value))unknownStartup=true
    }
    @Synchronized fun attachRealtime(value:Long,candidate:RealtimeDesktop?):Boolean {
        if(!acceptsNewWork(value)) {candidate?.close();return false}
        realtime?.close();realtime=candidate;return true
    }
    @Synchronized fun attach(value: Long, candidate: HttpURLConnection): Boolean {
        if (!acceptsNewWork(value)) { disconnectAsync(candidate); return false }
        rejectedFrame = null
        connection = candidate
        return true
    }
    @Synchronized fun markRejectedFrame(value:Long,rejected:HttpURLConnection) {
        if(acceptsNewWork(value) && connection===rejected)rejectedFrame=rejected
    }
    @Synchronized fun finishRejectedFrame(value: Long, rejected: HttpURLConnection): Boolean {
        if (unknownStartup || rejectedFrame !== rejected || connection !== rejected || realtime != null || retiringRealtime != null || retiringTarget != null) return false
        if (!lifecycle.finishRejectedBeforeLease(value)) return false
        releaseResources()
        return true
    }
    @Synchronized fun stop() {
        lifecycle.stop()
        releaseResources()
    }
    private fun releaseResources() {
        realtime?.close();realtime=null
        retiringRealtime?.close();retiringRealtime=null;retiringTarget=null
        ControlRequests.clear()
        target = null
        connection?.let(::disconnectAsync)
        connection = null
        rejectedFrame = null
    }
    @Synchronized fun stopWithExitPolicy() {
        if (closing) return
        rejectedFrame?.let { if(finishRejectedFrame(generation,it))return }
        val cleanup = target?.takeIf { it.sessionId != null } ?: retiringTarget ?: lifecycle.cleanupTarget(generation) ?: target
        if (cleanup != null) {
            // Both an accepted lease and an unknown startup need cleanup.
            // Cancellation decides whether a request was definitively rejected;
            // terminal teardown must not discard an ambiguous media start.
            disconnect(cleanup.lockOnExit) { result ->
                android.util.Log.i("OmaremoteSession", "event=terminal_cleanup outcome=${if(result.isSuccess) "confirmed" else "unconfirmed"}")
            }
            return
        }
        lifecycle.finishForCleanup()
        releaseResources()
    }

    @Synchronized fun disconnectWithExitPolicy(onComplete: (Result<Unit>) -> Unit) {
        val active = target?.takeIf { it.sessionId != null } ?: retiringTarget ?: lifecycle.cleanupTarget(generation)
        disconnect(active?.lockOnExit ?: target?.lockOnExit ?: true, onComplete)
    }

    @Synchronized fun disconnect(lock: Boolean, onComplete: (Result<Unit>) -> Unit) {
        if (closing) {
            closeCallbacks.add(generation, onComplete)
            return
        }
        rejectedFrame?.let {
            if(finishRejectedFrame(generation,it)) {onComplete(Result.success(Unit));return}
        }
        val active = target?.takeIf {it.sessionId!=null} ?: retiringTarget ?: lifecycle.cleanupTarget(generation)
        val id = active?.sessionId
        if (active == null || id == null) {
            val pending=realtime
            if(pending!=null && target!=null) {
                if (!lifecycle.beginClose(generation)) return
                val closingGeneration=generation
                closeCallbacks.add(closingGeneration, onComplete)
                ControlRequests.clear()
                pending.cancelPending(lock) { result ->
                    finishDisconnect(closingGeneration, result)
                }
            } else {
                // The frame worker must attach under this same lock before it
                // can dispatch. If disconnect wins, attach will reject the old generation.
                val outcome = when {
                    target == null -> closeCallbacks.lastOutcome() ?: Result.success(Unit)
                    unknownStartup || connection != null ->
                        Result.failure(java.io.IOException("Host session cleanup was not confirmed"))
                    else -> Result.success(Unit)
                }
                target?.let { current ->
                    failedCleanup.complete(hostKey(current.address,current.fingerprint),current,outcome)
                }
                stop()
                onComplete(outcome)
            }
            return
        }
        // Keep the media connection alive until the host handles the close.
        // Otherwise media loss can trigger the watchdog before this request.
        if (!lifecycle.beginClose(generation)) return
        val closingGeneration = generation
        closeCallbacks.add(closingGeneration, onComplete)
        ControlRequests.clear()
        realtime?.requestClose(lock)
        retiringRealtime?.requestClose(lock)
        fun closeAcceptedLease() {
            val body = if (lock) "{}" else "{\"lock\":false}"
            postJson(active.address, active.token, "/session/close", body, ControlBinding(active.fingerprint, id)) { result ->
                finishDisconnect(closingGeneration, result)
            }
        }
        val pending = realtime
        if (pending != null && startupTicketNeedsCleanup(closingGeneration)) {
            pending.cancelPending(lock) { result ->
                if (canCloseAcceptedLeaseAfterCancellation(result, id)) closeAcceptedLease() else finishDisconnect(closingGeneration, result)
            }
        } else closeAcceptedLease()
    }

    private fun finishDisconnect(closingGeneration: Long, reported: Result<Unit>) {
        var result=reported
        val callbacks = synchronized(this) {
            if (generation != closingGeneration) return
            // A later rejected/closed request cannot cancel an earlier unknown
            // startup. Preserve a nameless fence even if this peer closed cleanly.
            if(unknownStartup)result=Result.failure(java.io.IOException("Earlier host startup cleanup was not confirmed"))
            val accepted = target?.takeIf { it.sessionId != null } ?: retiringTarget ?: lifecycle.cleanupTarget(closingGeneration)
            val active = when {
                unknownStartup -> target?.copy(sessionId = null, startupTicket = null)
                accepted != null -> accepted.copy(startupTicket = if (startupTicketNeedsCleanup(closingGeneration))
                    target?.startupTicket else accepted.startupTicket)
                else -> target
            }
            if(active!=null) {
                failedCleanup.complete(hostKey(active.address,active.fingerprint),active,result)
            }
            val pending = closeCallbacks.complete(closingGeneration, result)
            stop()
            pending
        }
        callbacks.forEach { it(result) }
    }

    private fun disconnectAsync(connection: HttpURLConnection) {
        // Generation invalidation is immediate. Closing a socket can wait on a
        // blocked reader, so it must not hold up the UI or the control queue.
        Thread({ connection.disconnect() }, "omaremote-stream-close").apply { isDaemon = true; start() }
    }
}

internal object SecureTokenStore {
    private const val ALIAS = "omaremote-host-token"

    private fun key(create: Boolean = true): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create) { "Saved credential key is unavailable" }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    fun encrypt(context: Context, value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        return try { encryptBytes(bytes) } finally { bytes.fill(0) }
    }

    fun encryptBytes(value: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encodedIv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val encodedValue = Base64.encodeToString(cipher.doFinal(value), Base64.NO_WRAP)
        return "$encodedIv.$encodedValue"
    }

    fun decrypt(context: Context, value: String): String? {
        val bytes = decryptBytes(value) ?: return null
        return try { String(bytes, Charsets.UTF_8) } finally { bytes.fill(0) }
    }

    fun decryptBytes(value: String): ByteArray? = try {
        val parts = value.split('.', limit = 2)
        if (parts.size != 2) null else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                key(create = false),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)),
            )
            cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP))
        }
    } catch (_: Exception) { null }
}

private object MainActivityHolder { var activity: MainActivity? = null }

/** Local draft avoids writing preferences for every animation frame of a slider drag. */
@Composable
private fun PointerSpeedControl(preferences: TrackpadPreferences, onChange: (TrackpadPreferences) -> Unit) {
    var value by remember(preferences.sensitivity) { mutableStateOf(preferences.sensitivity) }
    Text("Mouse speed · ${(value * 100).toInt()}%", style = MaterialTheme.typography.titleMedium)
    Text("Trackpad movement only. Touch targets and scrolling stay unchanged.", style = MaterialTheme.typography.bodySmall)
    androidx.compose.material3.Slider(
        value = value,
        onValueChange = { value = it },
        onValueChangeFinished = { onChange(preferences.copy(sensitivity = normalizedPointerSpeed(value))) },
        valueRange = .25f..3f,
        steps = 54,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Mouse speed" },
    )
    PointerSpeedPresets(preferences,onChange)
    TextButton(shape = OmaremoteButtonShape, modifier = Modifier.fillMaxWidth(),
        onClick = { onChange(preferences.copy(sensitivity = 1f)) }) {
        Text("Reset to 100%")
    }
}
