package io.omaremote.android

import android.os.Build
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** Current window, not maximum display: fold, rotation and split-screen are
 * respected. Keyboard/drawer obscuring the content is not a desktop resize.
 */
@Composable
internal fun ObserveDesktopWindow(owner: Any, keyboardVisible: Boolean, onSettled: (DesktopLayoutRequest?) -> Unit) {
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current.density
    val view = LocalView.current
    val widthDp = configuration.screenWidthDp
    val heightDp = configuration.screenHeightDp
    val callback by rememberUpdatedState(onSettled)
    LaunchedEffect(owner, view, widthDp, heightDp, configuration.orientation, density, keyboardVisible) {
        // API28/29 lack currentWindowMetrics; keep transient IME/system-bar
        // changes out of their configuration-based fallback dimensions.
        if(Build.VERSION.SDK_INT<30 && keyboardVisible)return@LaunchedEffect
        delay(160) // coalesce transient bounds; latest in-flight request still wins
        val bounds = if (Build.VERSION.SDK_INT >= 30) {
            view.context.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
        } else null
        // Configuration dp excludes system bars on older Android, even after
        // immersive mode hides them. Use the settled, unobscured window root
        // to avoid requesting a shorter desktop and adding black borders.
        val width = bounds?.width() ?: view.rootView.width.takeIf { it > 0 } ?: (widthDp * density).roundToInt()
        val height = bounds?.height() ?: view.rootView.height.takeIf { it > 0 } ?: (heightDp * density).roundToInt()
        callback(DesktopLayoutRequest.forWindow(width, height))
    }
}
