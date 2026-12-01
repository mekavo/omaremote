package io.omaremote.android

import android.content.res.Resources
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A single sampled bitmap shared by both library screens. Decode off-main;
 * the decorative layer is static and takes neither focus nor pointer input. */
private object WatermarkImage {
    @Volatile private var cached: ImageBitmap? = null
    fun load(resources: Resources): ImageBitmap = cached ?: synchronized(this) {
        cached ?: checkNotNull(BitmapFactory.decodeResource(resources, R.drawable.omaremote_emblem,
            BitmapFactory.Options().apply { inScaled = false; inSampleSize = 2 }))
            .asImageBitmap().also { cached = it }
    }
}

@Composable
internal fun BrandedScreenBackground(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val resources = LocalContext.current.applicationContext.resources
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(resources) {
        image = withContext(Dispatchers.IO) { WatermarkImage.load(resources) }
    }
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    BoxWithConstraints(modifier.clipToBounds()) {
        image?.let { bitmap ->
            Image(bitmap, contentDescription = null,
                modifier = Modifier.align(Alignment.Center).size(minOf(maxWidth * .78f, maxHeight * .65f, 400.dp)),
                alpha = if (dark) .08f else .055f)
        }
        content()
    }
}
