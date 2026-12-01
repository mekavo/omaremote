package io.omaremote.android

internal data class PointerPacket(val x: Int, val y: Int, val buttons: Int, val motionOnly: Boolean) {
    init { require(x in 0..32768 && y in 0..32768 && buttons in 0..7) }
}

/** Only intermediate motion may disappear; press and release positions survive. */
internal fun mergePointerMotion(first: PointerPacket, second: PointerPacket): PointerPacket? =
    if (first.motionOnly && second.motionOnly && first.buttons == second.buttons) second else null

internal fun mouseButtonMask(left: Boolean, right: Boolean, middle: Boolean): Int =
    (if (left) 1 else 0) or (if (right) 2 else 0) or (if (middle) 4 else 0)

internal class WheelMotion {
    private var remainder = 0f
    fun add(composeVertical: Float): Int {
        if (!composeVertical.isFinite()) return 0
        // Compose reverses Android AXIS_VSCROLL; Linux wheel uses up-positive.
        remainder = (remainder - composeVertical).coerceIn(-120f, 120f)
        val whole = remainder.toInt()
        remainder -= whole
        return whole
    }
}
