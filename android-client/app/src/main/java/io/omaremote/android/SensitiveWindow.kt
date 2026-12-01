package io.omaremote.android

import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos

/** Protect credential/backup editors from screenshots and recent-app previews.
 * Delay removal until replacement content has had a frame. Rapid navigation
 * cancels that removal when another sensitive screen opens.
 */
@Composable
internal fun SensitiveWindow(window: Window?, sensitive: Boolean) {
    LaunchedEffect(window, sensitive) {
        if (window == null) return@LaunchedEffect
        if (sensitive) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else {
            withFrameNanos { }
            withFrameNanos { }
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}
