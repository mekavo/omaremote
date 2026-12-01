package io.omaremote.android

import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Informative only: never delays the stream or owns network/session state. */
@Composable
internal fun DesktopResizeFeedback(resizing: Boolean, modifier: Modifier = Modifier) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(resizing) {
        show = false
        if (resizing) {
            delay(180) // Avoid flashing a badge for an already-completed resize.
            show = true
        }
    }
    AnimatedVisibility(
        visible = resizing && show,
        enter = if (ValueAnimator.areAnimatorsEnabled()) fadeIn(tween(160)) else EnterTransition.None,
        exit = ExitTransition.None,
    ) {
    Surface(
        modifier.widthIn(max = 360.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(16.dp),
        color = Color(0xff1a2225), contentColor = Color(0xfff0f4ec),
        tonalElevation = 0.dp,
    ) {
        BoxWithConstraints {
            // Narrow split windows and large text need the full line width.
            if (maxWidth < 280.dp || LocalDensity.current.fontScale > 1.3f) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        ResizeBrandMark()
                        ResizeOutline(Modifier.size(28.dp))
                    }
                    ResizeCaption()
                }
            } else {
                Row(Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    ResizeBrandMark()
                    ResizeOutline(Modifier.size(42.dp))
                    ResizeCaption(Modifier.weight(1f))
                }
            }
        }
    }
    }
}

@Composable
private fun ResizeBrandMark() {
    androidx.compose.foundation.Image(
        painter = painterResource(R.drawable.omaremote_emblem),
        contentDescription = null,
        modifier = Modifier.size(20.dp),
        alpha = .72f,
    )
}

@Composable
private fun ResizeCaption(modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text("Adjusting desktop…", style = MaterialTheme.typography.titleSmall)
        Text("Matching your screen", style = MaterialTheme.typography.bodySmall, color = Color(0xffbcc9c1))
    }
}

@Composable
private fun ResizeOutline(modifier: Modifier) {
    // Draw-only animation: no bitmap allocation, desktop recomposition,
    // progress percentage, or minimum animation completion interval.
    val phase = if (ValueAnimator.areAnimatorsEnabled()) {
        rememberInfiniteTransition(label = "Desktop size").animateFloat(
            initialValue = 0f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
            label = "Screen outline")
    } else null
    Canvas(modifier) {
        val accent = Color(0xffa6df58)
        val fraction = phase?.value ?: .5f
        val w = size.width * (.62f + fraction * .32f)
        val h = size.height * (.78f - fraction * .25f)
        drawRoundRect(accent, Offset((size.width - w) / 2, (size.height - h) / 2),
            Size(w, h), CornerRadius(4.dp.toPx()), style = Stroke(2.dp.toPx()))
        drawLine(accent.copy(alpha = .6f), Offset(size.width * .35f, size.height * .94f),
            Offset(size.width * .65f, size.height * .94f), strokeWidth = 2.dp.toPx())
    }
}
