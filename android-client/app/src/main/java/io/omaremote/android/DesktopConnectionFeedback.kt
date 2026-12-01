package io.omaremote.android

import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Immediate, truthful connection feedback; it never owns retry or session state. */
@Composable
internal fun DesktopConnectionFeedback(
    visible: Boolean,
    status: String,
    retainingVideo: Boolean,
    modifier: Modifier = Modifier,
) {
    val detail = if (retainingVideo) {
        "Controls paused"
    } else {
        "Connecting to desktop."
    }
    AnimatedVisibility(
        visible = visible,
        enter = if (ValueAnimator.areAnimatorsEnabled()) fadeIn(tween(160)) else EnterTransition.None,
        exit = ExitTransition.None,
    ) {
    Surface(
        modifier.widthIn(max = 380.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(16.dp),
        // Opaque so retained video or the desktop cannot ghost through the
        // status card while the short entry fade settles.
        color = Color(0xff1a2225),
        contentColor = Color(0xfff0f4ec),
    ) {
        BoxWithConstraints {
            val stacked = maxWidth < 300.dp || LocalDensity.current.fontScale > 1.3f
            if (stacked) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        ConnectionMark()
                    }
                    ConnectionText(status, detail, Modifier.fillMaxWidth())
                }
            } else {
                Row(
                    Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ConnectionMark()
                    ConnectionText(status, detail, Modifier.weight(1f))
                }
            }
        }
    }
    }
}

@Composable
private fun ConnectionMark() {
    Image(
        painter = painterResource(R.drawable.omaremote_emblem),
        contentDescription = null,
        modifier = Modifier.size(24.dp),
        alpha = .78f,
    )
    if (ValueAnimator.areAnimatorsEnabled()) {
        CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            color = Color(0xffa6df58),
            strokeWidth = 2.dp,
        )
    } else {
        Text("·", color = Color(0xffa6df58), style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun ConnectionText(status: String, detail: String, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(status.ifBlank { "Connecting" }.removeSuffix("…"), modifier = Modifier.semantics { contentDescription = status }, style = MaterialTheme.typography.titleSmall,
            maxLines = 2)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = Color(0xffbcc9c1),
            maxLines = 2)
    }
}
