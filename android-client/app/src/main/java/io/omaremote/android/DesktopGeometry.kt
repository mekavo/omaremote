package io.omaremote.android

internal enum class TrackpadSpeed(val label: String, val multiplier: Float) {
    Slow("Slow", .75f),
    Normal("Normal", 1f),
    Fast("Fast", 1.25f);

    companion object {
        fun fromSaved(value: String?) = entries.firstOrNull { it.name == value } ?: Normal
    }
}

internal data class TrackpadPreferences(
    val speed: TrackpadSpeed = TrackpadSpeed.Normal,
    val momentum: Boolean = false,
    val sensitivity: Float = speed.multiplier,
)

internal fun normalizedPointerSpeed(value: Float): Float =
    if (value.isFinite()) value.coerceIn(.25f, 3f) else 1f

internal class RelativeMotion(multiplier: Float = 1f) {
    constructor(speed: TrackpadSpeed) : this(speed.multiplier)
    private val multiplier = normalizedPointerSpeed(multiplier)
    private var x = 0f
    private var y = 0f
    fun add(dx: Float, dy: Float): Pair<Int, Int> {
        x += dx * multiplier
        y += dy * multiplier
        val wholeX = x.toInt(); val wholeY = y.toInt()
        x -= wholeX; y -= wholeY
        return wholeX to wholeY
    }
}

/** Maps the rendered image, excluding Fit bars and including Fill crop offsets. */
internal fun desktopPoint(
    x: Float, y: Float, viewportWidth: Int, viewportHeight: Int,
    imageWidth: Int, imageHeight: Int, fill: Boolean,
): Pair<Int, Int>? {
    if (!x.isFinite() || !y.isFinite() || viewportWidth <= 0 || viewportHeight <= 0 || imageWidth <= 0 || imageHeight <= 0) return null
    if (x < 0 || y < 0 || x >= viewportWidth || y >= viewportHeight) return null
    val sx = viewportWidth.toFloat() / imageWidth
    val sy = viewportHeight.toFloat() / imageHeight
    val scale = if (fill) maxOf(sx, sy) else minOf(sx, sy)
    val left = (viewportWidth - imageWidth * scale) / 2f
    val top = (viewportHeight - imageHeight * scale) / 2f
    val remoteX = (x - left) / scale
    val remoteY = (y - top) / scale
    if (remoteX < 0 || remoteY < 0 || remoteX >= imageWidth || remoteY >= imageHeight) return null
    return remoteX.toInt() to remoteY.toInt()
}
