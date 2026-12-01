package io.omaremote.android

import java.util.concurrent.Executors

/** EGL teardown waits for its render thread. Keep those waits off the main
 * thread and release shared receiver contexts only after their renderers. */
internal object DesktopResourceCleanup {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "omaremote-desktop-release").apply { isDaemon = true }
    }
    fun submit(action: () -> Unit) { worker.execute(action) }
}
