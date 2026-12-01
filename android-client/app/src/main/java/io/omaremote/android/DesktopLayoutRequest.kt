package io.omaremote.android

import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/** A desktop size, not a video stretch/crop. Host acceptance is mandatory.
 * Callers use stable window bounds excluding IME; keyboard animation must not
 * repeatedly change the remote desktop. Never assumes a particular Fold ratio.
 */
internal data class DesktopLayoutRequest(val width: Int, val height: Int, val scalePercent: Int = 100) {
    init {
        require(width in 200..2560 && height in 200..2560 && width % 2 == 0 && height % 2 == 0)
        require(width.toLong() * height <= 4_096_000L && scalePercent in 100..200)
    }

    companion object {
        fun forWindow(widthPx: Int, heightPx: Int): DesktopLayoutRequest? {
            if (widthPx < 200 || heightPx < 200) return null
            val width = widthPx.toDouble(); val height = heightPx.toDouble()
            val factor = min(1.0, min(2560.0 / maxOf(width, height), sqrt(4_096_000.0 / (width * height))))
            fun even(value: Double) = floor(value * factor / 2).toInt() * 2
            val targetWidth = even(width); val targetHeight = even(height)
            if (targetWidth < 200 || targetHeight < 200) return null
            return DesktopLayoutRequest(targetWidth, targetHeight)
        }
    }
}

/** A stale/duplicate resize is ignored; coalescing doesn't authorize a change.
 * Transport must bind the accepted layout to the current authenticated lease.
 */
internal class DesktopLayoutCoalescer(private val settleMillis: Long = 300) {
    private var candidate: DesktopLayoutRequest? = null
    private var changedAt = 0L
    private var acknowledged: DesktopLayoutRequest? = null
    init { require(settleMillis in 100..2000) }

    fun observe(layout: DesktopLayoutRequest, nowMillis: Long) {
        require(nowMillis >= 0)
        if (layout != candidate) { candidate = layout; changedAt = nowMillis }
    }

    fun ready(nowMillis: Long): DesktopLayoutRequest? {
        require(nowMillis >= 0)
        return candidate?.takeIf { it != acknowledged && nowMillis >= changedAt && nowMillis - changedAt >= settleMillis }
    }

    fun acknowledge(layout: DesktopLayoutRequest) { acknowledged = layout }
    fun reset() { candidate = null; acknowledged = null; changedAt = 0 }
}
