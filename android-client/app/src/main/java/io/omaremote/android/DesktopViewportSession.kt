package io.omaremote.android

import androidx.compose.runtime.mutableStateOf
import java.io.Closeable

/** Retained local viewport. Rotation never changes the host or restarts media. */
internal class DesktopViewportSession : Closeable {
    val zoomState = mutableStateOf(ZoomTransform.reset())
    override fun close() { zoomState.value = ZoomTransform.reset() }
}
