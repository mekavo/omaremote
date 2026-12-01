package io.omaremote.android

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File

/** Production menu in synthetic state; no network, physical host or real keys. */
class ShortcutUiInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    private fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!node.refresh()) return null
            if (predicate(node)) return node
            for (index in 0 until node.childCount) node.getChild(index)?.let { visit(it)?.let { found -> return found } }
            return null
        }
        return uiAutomation.rootInActiveWindow?.let(::visit)
    }
    private fun await(description: String, enabled: Boolean? = null): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 12000
        var steps = 0
        while (SystemClock.uptimeMillis() < deadline) {
            find { it.contentDescription?.toString() == description && it.isVisibleToUser }?.let { label ->
                if(enabled==null)return label
                // A semantics label can be a child of the disabled button.
                // Disabled buttons need not expose a clickable node.
                var target:AccessibilityNodeInfo?=label
                while(target!=null) {
                    target.refresh()
                    if(target.isEnabled==enabled)return target
                    target=target.parent
                }
            }
            val direction = if ((steps++ / 8) % 2 == 0) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            find { it.isScrollable }?.performAction(direction)
            SystemClock.sleep(150)
        }
        error("Menu item unavailable: $description")
    }
    private fun click(description: String) {
        var node: AccessibilityNodeInfo? = await(description)
        while (node != null && !node.isClickable) node = node.parent
        check(node?.isEnabled == true && node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitForIdleSync()
    }
    private fun captureWindow(activity: Activity): Bitmap? {
        val finished=java.util.concurrent.CountDownLatch(1)
        var image:Bitmap?=null
        var status=android.view.PixelCopy.ERROR_UNKNOWN
        runOnMainSync {
            val decor=activity.window.decorView
            val bitmap=Bitmap.createBitmap(decor.width,decor.height,Bitmap.Config.ARGB_8888)
            image=bitmap
            android.view.PixelCopy.request(activity.window,bitmap,{ value ->
                status=value;finished.countDown()
            },android.os.Handler(android.os.Looper.getMainLooper()))
        }
        check(finished.await(3,java.util.concurrent.TimeUnit.SECONDS))
        if(status==android.view.PixelCopy.SUCCESS)return image
        image?.recycle();return null
    }
    override fun onStart() {
        val result = Bundle()
        try {
            check(android.os.Build.HARDWARE in setOf("ranchu", "goldfish")) { "Emulator-only UI proof" }
            uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
                flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            val enabled = mutableStateOf(true)
            val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
            runOnMainSync {
                activity.setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        Surface(Modifier.fillMaxSize()) {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
                                OmarchyShortcutMenu(enabled.value) { sent.add(it) }
                            }
                        }
                    }
                }
            }
            waitForIdleSync()
            await("Send Omarchy menu (Super + Space)")
            captureWindow(activity).let { image ->
                checkNotNull(image)
                File(targetContext.cacheDir, "shortcuts.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            click("Send Close window (Super + W)")
            check(sent.toList() == listOf("meta+w")) { "Wrong close-window command" }
            click("Send Cycle workspace layout (Super + L)")
            check(sent.toList() == listOf("meta+w", "meta+l")) { "Wrong workspace-layout command" }
            captureWindow(activity).let { image ->
                checkNotNull(image)
                File(targetContext.cacheDir, "shortcuts-layout.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            click("Navigation shortcuts")
            click("Send Focus right (Super + Right)")
            click("Tools shortcuts")
            click("Send Clipboard history (Super + Ctrl + V)")
            check(sent.toList() == listOf("meta+w", "meta+l", "meta+right", "meta+ctrl+v"))
            click("Tools shortcuts")
            runOnMainSync { enabled.value = false }
            waitForIdleSync()
            var disabled = await("Send Close window (Super + W)", enabled = false)
            check(!disabled.isEnabled) { "Disconnected command stayed enabled" }
            disabled.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            waitForIdleSync()
            check(sent.size == 4) { "Disabled shortcut sent input" }
            disabled = await("Send Cycle workspace layout (Super + L)", enabled = false)
            check(!disabled.isEnabled) { "Disconnected layout command stayed enabled" }
            disabled.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            waitForIdleSync()
            check(sent.size == 4) { "Disabled layout shortcut sent input" }
            fun describe(node: AccessibilityNodeInfo?, depth: Int = 0): String {
                if (node == null) return ""
                val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                return "${" ".repeat(depth)}text=${node.text} description=${node.contentDescription} enabled=${node.isEnabled} clickable=${node.isClickable} bounds=$bounds\n" +
                    (0 until node.childCount).joinToString("") { describe(node.getChild(it), depth + 1) }
            }
            File(targetContext.cacheDir, "shortcuts-semantics.txt").writeText(
                "Synthetic state: Close window, Cycle workspace layout, Focus right and Clipboard history callbacks verified; disabled input sent no command.\n" +
                    describe(uiAutomation.rootInActiveWindow))
            // Exercise the production dock at the reported 220dp boundary in
            // both one-row and two-row layouts, not just width arithmetic.
            for (height in listOf(300, 160)) {
                val dockCommands=java.util.concurrent.CopyOnWriteArrayList<String>()
                runOnMainSync {
                    activity.setContent {
                        MaterialTheme(colorScheme=darkColorScheme()) {
                            Box(Modifier.width(220.dp).height(height.dp)) {
                                ShortcutDock(true,true,{dockCommands.add("custom")},
                                    {dockCommands.add("controls")},{},true,{dockCommands.add("hide")},
                                    "Trackpad",{}, {dockCommands.add(it)},false,{})
                            }
                        }
                    }
                }
                waitForIdleSync()
                // Replacing content at the same composition position can keep
                // the previous row's scroll offset; start each size at origin.
                val outerScroll=await("Omarchy dock controls")
                repeat(8) {outerScroll.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);SystemClock.sleep(60)}
                val clipWidth=220*activity.resources.displayMetrics.density
                fun awaitNarrow(description:String):AccessibilityNodeInfo {
                    repeat(12) {
                        find {node ->
                            val rect=android.graphics.Rect().also {node.getBoundsInScreen(it)}
                            node.contentDescription?.toString()==description && node.isVisibleToUser &&
                                rect.width()>0 && rect.left>=0 && rect.right<=clipWidth
                        }?.let {return it}
                        val scroll=await("Omarchy dock controls")
                        scroll.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                        SystemClock.sleep(150)
                    }
                    error("Narrow dock target remains clipped at height=$height: $description")
                }
                val first=awaitNarrow("Open terminal (Super plus Enter)")
                val bounds=android.graphics.Rect().also {first.getBoundsInScreen(it)}
                check(bounds.width()>0 && bounds.height()>0) {"Narrow dock action has no viewport"}
                click("Open terminal (Super plus Enter)")
                check(dockCommands.contains("meta+enter"))
                awaitNarrow("Custom shortcuts")
                click("Custom shortcuts")
                check(dockCommands.contains("custom")) {"Narrow dock utility is unreachable"}
                SystemClock.sleep(300) // PixelCopy must observe the scrolled frame.
                captureWindow(activity).let {image ->
                    checkNotNull(image)
                    File(targetContext.cacheDir,"dock-narrow-$height.png").outputStream().use {image.compress(Bitmap.CompressFormat.PNG,100,it)}
                    image.recycle()
                }
            }
            result.putString("shortcut_menu", "PASS: render, category disclosure, exact command callbacks and disconnected input")
            finish(Activity.RESULT_OK, result)
        } catch (error: Exception) {
            result.putString("failure", error.stackTraceToString()); finish(Activity.RESULT_CANCELED, result)
        }
    }
}
