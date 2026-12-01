package io.omaremote.android

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import java.io.File

/** Synthetic resizing state only, on the owned disposable emulator. */
class ResizeUiInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    private fun labels(node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        return listOf(node.text?.toString().orEmpty(), node.contentDescription?.toString().orEmpty(),
            (0 until node.childCount).joinToString(" ") { labels(node.getChild(it)) }).joinToString(" ")
    }
    private fun findText(node: AccessibilityNodeInfo?, value: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.text?.toString() == value || node.contentDescription?.toString() == value) return node
        for (index in 0 until node.childCount) findText(node.getChild(index), value)?.let { return it }
        return null
    }
    private fun clickText(value: String): Boolean {
        var node = findText(uiAutomation.rootInActiveWindow, value)
        repeat(6) {
            if (node == null) return false
            if (node.isClickable) return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            node = node.parent
        }
        return false
    }
    private fun clickBottomButton(skip: Int): Boolean {
        val found = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            if (node.isClickable && bounds.top > 300) found += node to bounds.left
            for (index in 0 until node.childCount) walk(node.getChild(index))
        }
        walk(uiAutomation.rootInActiveWindow)
        return found.sortedBy { it.second }.drop(skip).firstOrNull()?.first?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }
    private fun tapTerminalButton(activity: Activity, index: Int) {
        val decor = activity.window.decorView
        val x = decor.width * if (index == 0) .40f else .60f
        val y = decor.height * .535f
        val down = android.view.MotionEvent.obtain(SystemClock.uptimeMillis(), SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_DOWN, x, y, 0)
        val up = android.view.MotionEvent.obtain(SystemClock.uptimeMillis(), SystemClock.uptimeMillis() + 40, android.view.MotionEvent.ACTION_UP, x, y, 0)
        sendPointerSync(down); sendPointerSync(up); down.recycle(); up.recycle()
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
            val automation=uiAutomation
            automation.serviceInfo=automation.serviceInfo.apply {
                flags=flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            val resizing = mutableStateOf(false)
            val reconnecting = mutableStateOf(false)
            runOnMainSync {
                activity.setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        Box(Modifier.fillMaxSize().background(Color(0xff14232b))) {
                            Text("Synthetic desktop · resizing preview", color = Color(0xffb8cbc3),
                                modifier = Modifier.align(Alignment.Center).padding(24.dp))
                            DesktopResizeFeedback(resizing.value,
                                Modifier.align(Alignment.TopCenter).padding(top = 32.dp, start = 20.dp, end = 20.dp))
                            DesktopConnectionFeedback(reconnecting.value, "Reconnecting…", retainingVideo = true,
                                Modifier.align(Alignment.TopCenter).padding(top = 112.dp, start = 20.dp, end = 20.dp))
                        }
                    }
                }
            }
            waitForIdleSync()
            runOnMainSync { resizing.value = true }
            val deadline=SystemClock.uptimeMillis()+12000
            while(!labels(uiAutomation.rootInActiveWindow).contains("Adjusting desktop") && SystemClock.uptimeMillis()<deadline)SystemClock.sleep(100)
            check(labels(uiAutomation.rootInActiveWindow).contains("Adjusting desktop")) { "Resizing state not accessible" }
            // Capture after the 160ms entry fade has settled; this is proof
            // timing only and does not impose a production minimum wait.
            SystemClock.sleep(220)
            captureWindow(activity).let { image ->
                checkNotNull(image)
                File(targetContext.cacheDir, "resize-feedback.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            File(targetContext.cacheDir, "resize-semantics.txt").writeText(labels(uiAutomation.rootInActiveWindow))
            runOnMainSync { resizing.value = false }
            waitForIdleSync(); SystemClock.sleep(100)
            check(!labels(uiAutomation.rootInActiveWindow).contains("Adjusting desktop")) { "Badge survived completion" }
            runOnMainSync { resizing.value = true }
            SystemClock.sleep(60)
            runOnMainSync { resizing.value = false }
            SystemClock.sleep(300)
            check(!labels(uiAutomation.rootInActiveWindow).contains("Adjusting desktop")) { "Cancelled resize showed stale badge" }
            runOnMainSync { reconnecting.value = true }
            val reconnectDeadline=SystemClock.uptimeMillis()+3000
            while(!labels(uiAutomation.rootInActiveWindow).contains("Reconnecting…") && SystemClock.uptimeMillis()<reconnectDeadline)SystemClock.sleep(100)
            check(labels(uiAutomation.rootInActiveWindow).contains("Reconnecting…")) { "Reconnect state not accessible" }
            SystemClock.sleep(220)
            captureWindow(activity).let { image ->
                checkNotNull(image)
                File(targetContext.cacheDir, "connection-feedback.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            File(targetContext.cacheDir, "connection-semantics.txt").writeText(labels(uiAutomation.rootInActiveWindow))
            runOnMainSync { reconnecting.value = false }
            val goneDeadline=SystemClock.uptimeMillis()+3000
            while(labels(uiAutomation.rootInActiveWindow).contains("Reconnecting…") && SystemClock.uptimeMillis()<goneDeadline)SystemClock.sleep(100)
            check(!labels(uiAutomation.rootInActiveWindow).contains("Reconnecting…")) { "Reconnect badge survived completion" }
            var retryCalled = false
            var backCalled = false
            runOnMainSync {
                activity.setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        Box(Modifier.fillMaxSize().background(Color(0xff14232b))) {
                            DesktopTerminalErrorPanel("Synthetic host", "Host is temporarily busy",
                                onRetry = { retryCalled = true }, onBack = { backCalled = true })
                        }
                    }
                }
            }
            waitForIdleSync(); SystemClock.sleep(220)
            val largeTextCase = targetContext.resources.configuration.fontScale > 1.3f
            check(labels(uiAutomation.rootInActiveWindow).contains("Host is temporarily busy")) { "Terminal error not accessible: ${labels(uiAutomation.rootInActiveWindow)}" }
            if (!largeTextCase) {
                check(labels(uiAutomation.rootInActiveWindow).contains("Retry")) { "Retry action not accessible: ${labels(uiAutomation.rootInActiveWindow)}" }
                check(labels(uiAutomation.rootInActiveWindow).contains("Return to connections")) { "Return action not accessible: ${labels(uiAutomation.rootInActiveWindow)}" }
            }
            captureWindow(activity).let { image ->
                checkNotNull(image)
                File(targetContext.cacheDir, "terminal-error.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            if (!largeTextCase) {
                if (!(clickText("Retry") || clickBottomButton(0))) tapTerminalButton(activity, 0)
                waitForIdleSync(); check(retryCalled) { "Retry callback was not delivered" }
                if (!(clickText("Return to connections") || clickBottomButton(1))) tapTerminalButton(activity, 1)
                waitForIdleSync(); check(backCalled) { "Return callback was not delivered" }
            }
            result.putString("resize_feedback", "PASS: synthetic render, semantics, immediate completion and cancellation")
            finish(Activity.RESULT_OK, result)
        } catch (error: Exception) {
            result.putString("failure", error.toString()); finish(Activity.RESULT_CANCELED, result)
        }
    }
}
