package io.omaremote.android

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import kotlin.math.max

/** Pure client-side viewport transform. It never changes the host display. */
internal data class ZoomTransform(val scale: Float = 1f, val translation: Offset = Offset.Zero) {
    companion object {
        const val MAX_SCALE = 8f
        fun reset() = ZoomTransform()

    }

    private fun maximumScale(viewport:IntSize,content:IntSize):Float {
        if(viewport.width<=0 || viewport.height<=0 || content.width<=0 || content.height<=0)return MAX_SCALE
        val cover=maxOf(viewport.width.toFloat()/content.width,viewport.height.toFloat()/content.height)
        return maxOf(MAX_SCALE,cover.coerceAtMost(16f))
    }

    fun clamped(viewport: IntSize, content: IntSize = viewport): ZoomTransform {
        val s = scale.takeIf { it.isFinite() }?.coerceIn(1f, maximumScale(viewport,content)) ?: 1f
        val maxX = max(0f, (content.width * s - viewport.width) / 2f)
        val maxY = max(0f, (content.height * s - viewport.height) / 2f)
        return copy(scale = s, translation = Offset(
            translation.x.takeIf { it.isFinite() }?.coerceIn(-maxX, maxX) ?: 0f,
            translation.y.takeIf { it.isFinite() }?.coerceIn(-maxY, maxY) ?: 0f,
        ))
    }

    fun inverse(point: Offset, viewport: IntSize, content: IntSize = viewport): Offset {
        val safe = clamped(viewport, content)
        val center = Offset(viewport.width / 2f, viewport.height / 2f)
        return (point - center - safe.translation) / safe.scale + center
    }

    fun pinch(factor: Float, centroid: Offset, viewport: IntSize, content: IntSize = viewport): ZoomTransform {
        if (!factor.isFinite() || factor <= 0f || !centroid.x.isFinite() || !centroid.y.isFinite()) return this
        val base = clamped(viewport, content)
        val effectiveScale = base.scale
        val nextScale = (effectiveScale * factor).coerceIn(1f, maximumScale(viewport,content))
        val center = Offset(viewport.width / 2f, viewport.height / 2f)
        // Keep the content point under the fingers fixed while changing scale.
        val nextTranslation = centroid - center - (centroid - center - base.translation) * (nextScale / effectiveScale)
        return copy(scale = nextScale, translation = nextTranslation).clamped(viewport, content)
    }

    /** Reveal a cursor in unzoomed viewport coordinates with a quiet central area.
     * No animation/job: updates only on actual pointer motion, never on clicks.
     */
    fun follow(point: Offset, viewport: IntSize, content: IntSize = viewport): ZoomTransform {
        val base = clamped(viewport, content)
        if (viewport.width <= 0 || viewport.height <= 0 ||
            content.width*base.scale<=viewport.width && content.height*base.scale<=viewport.height ||
            !point.x.isFinite() || !point.y.isFinite()) return base
        val center = Offset(viewport.width / 2f, viewport.height / 2f)
        val screen = center + (point - center) * base.scale + base.translation
        val marginX = viewport.width * .15f
        val marginY = viewport.height * .15f
        val target = Offset(screen.x.coerceIn(marginX, viewport.width - marginX),
            screen.y.coerceIn(marginY, viewport.height - marginY))
        return base.pan(target - screen, viewport, content)
    }

    /** Absolute mice keep their screen position after a pan. Bound compensation
     * to outward movement so tiny edge events cannot repeatedly jump a margin.
     */
    fun followMouse(previous: Offset, position: Offset, viewport: IntSize, content: IntSize = viewport): ZoomTransform {
        val base = clamped(viewport, content)
        if (!previous.x.isFinite() || !previous.y.isFinite() ||
            !position.x.isFinite() || !position.y.isFinite()) return base
        val desired = base.follow(base.inverse(position, viewport, content), viewport, content)
        val motion = position - previous
        val correction = desired.translation - base.translation
        fun bounded(request: Float, delta: Float): Float {
            if (request * delta >= 0f) return 0f
            val coverage=maxOf(base.scale,
                content.width.toFloat()/viewport.width.coerceAtLeast(1),
                content.height.toFloat()/viewport.height.coerceAtLeast(1))
            val limit = kotlin.math.abs(delta) * (coverage - 1f)
            return request.coerceIn(-limit, limit)
        }
        return base.pan(Offset(bounded(correction.x, motion.x), bounded(correction.y, motion.y)), viewport, content)
    }

    fun pan(delta: Offset, viewport: IntSize, content: IntSize = viewport): ZoomTransform =
        if (delta.x.isFinite() && delta.y.isFinite()) copy(translation = translation + delta).clamped(viewport, content) else this
}
