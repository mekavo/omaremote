package io.omaremote.android

import kotlin.math.roundToInt

/** One stream replacement at a time; a selection is never host confirmation.
 * Insets/drawer animation must not be supplied as new usable window bounds.
 */
internal class DesktopViewportPlan {
    data class Attempt(val layout: DesktopLayoutRequest?, val resizing: Boolean)
    private var measured = false
    private var pending: DesktopLayoutRequest? = null
    private var started = false
    private var inFlight = false
    private var supported: Boolean? = null
    private var requested: DesktopLayoutRequest? = null
    private var acknowledged: DesktopLayoutRequest? = null
    private var readyAt: Long? = null

    fun observe(layout: DesktopLayoutRequest?) { measured = true; pending = layout }
    /** Denied replacement leaves the acknowledged stream intact. Never retry
     * automatically when a game exits; a new connection creates a new plan. */
    fun inhibit() { supported = false; inFlight = false }
    /** The media peer verifies retained geometry for input/capture. A retained
     * output is not permission for the coordinator to schedule more resizes. */
    fun confirmedStream(adaptive: Boolean, windowRequest: DesktopLayoutRequest?, now: Long,
        appliedLayout: DesktopLayoutRequest?, appliedAt: Long = now) {
        confirmed(adaptive, windowRequest.takeIf { adaptive }, now, appliedLayout.takeIf { adaptive }, appliedAt)
    }
    fun next(now: Long): Attempt? {
        require(now >= 0)
        if (!measured || inFlight || started && (supported != true || pending == null || pendingEquivalentToAcknowledged())) return null
        if (delayMillis(now) > 0) return null
        val result = Attempt(pending, started)
        requested = pending; started = true; inFlight = true
        return result
    }
    fun confirmed(adaptive: Boolean, windowRequest: DesktopLayoutRequest?, now: Long,
        acceptedLayout: DesktopLayoutRequest? = null, appliedAt: Long = now) {
        require(now >= 0 && started && appliedAt in 0..now)
        val requestedWindow = requested
        if (adaptive) {
            check(requestedWindow == windowRequest) { "Original desktop window was not confirmed" }
            if (requestedWindow != null) {
                check(acceptedLayout != null) { "Applied desktop layout was not confirmed" }
                val applied = checkNotNull(acceptedLayout)
                check(DesktopLayoutPolicy.quantize(requestedWindow, applied.scalePercent) == applied) {
                    "Applied desktop scale was not confirmed"
                }
            } else {
                check(acceptedLayout == null) { "Unexpected applied desktop layout" }
            }
            acknowledged = acceptedLayout
        } else {
            check(windowRequest == null && acceptedLayout == null) { "Unexpected legacy desktop layout" }
            acknowledged = null
        }
        // The host's rate limit starts when layout is applied, not when a
        // decoder finally presents its first frame. Never add that time twice.
        supported = adaptive; inFlight = false; readyAt = appliedAt
    }
    fun delayMillis(now: Long): Long = readyAt?.let { (350 - (now - it).coerceAtLeast(0)).coerceAtLeast(0) } ?: 0
    fun matchesWindow(): Boolean = supported != true || pending == null || pendingEquivalentToAcknowledged()

    private fun pendingEquivalentToAcknowledged(): Boolean {
        if (inFlight || supported != true || pending == null) return false
        val accepted = acknowledged ?: return false
        return DesktopLayoutPolicy.quantize(pending!!, accepted.scalePercent) == accepted
    }
}

internal fun confirmedLayout(requested: DesktopLayoutRequest?, supported: Boolean,
    width: Any?, height: Any?, scale: Any?, epoch: Any?): DesktopLayoutRequest? {
    if (!supported) {
        if (width != null || height != null || scale != null) throw InvalidRegistrationResponse()
        return null
    }
    if (requested == null && width == null && height == null && scale == null) return null
    fun integer(value: Any?): Int = when (value) {
        is Int -> value
        is Long -> value.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE }?.toInt() ?: throw InvalidRegistrationResponse()
        else -> throw InvalidRegistrationResponse()
    }
    val result = try { DesktopLayoutRequest(integer(width), integer(height), integer(scale)) }
        catch (_: IllegalArgumentException) { throw InvalidRegistrationResponse() }
    val generation = when (epoch) { is Int -> epoch.toLong(); is Long -> epoch; else -> 0 }
    if (generation <= 0 || requested != null && requested != result) throw InvalidRegistrationResponse()
    return result
}

/** A blocked replacement may keep a previously acknowledged managed output.
 * It must match that exact layout; accepting it does not enable more resizes. */
internal fun confirmedStreamLayout(requested: DesktopLayoutRequest?, supported: Boolean,
    retained: DesktopLayoutRequest?, width: Any?, height: Any?, scale: Any?, epoch: Any?): DesktopLayoutRequest? =
    if (!supported && retained != null) confirmedLayout(retained, true, width, height, scale, epoch)
    else confirmedLayout(requested, supported, width, height, scale, epoch)

internal fun retryWithoutResize(requested: DesktopLayoutRequest?, status: Int, code: String): Boolean =
    requested != null && status == 409 && code == "desktop_resize_inhibited"

/** Bounded frame-space trackpad cursor for a managed output. The server's
 * acknowledged initial position avoids guessing where the first click lands.
 */
internal class DesktopCursor(private val width: Int, private val height: Int, initialX: Int, initialY: Int) {
    private var x = initialX.toDouble(); private var y = initialY.toDouble()
    init { require(width > 0 && height > 0 && initialX in 0 until width && initialY in 0 until height) }
    fun at(px: Int, py: Int): Pair<Int, Int> {
        x = px.toDouble().coerceIn(0.0, (width - 1).toDouble())
        y = py.toDouble().coerceIn(0.0, (height - 1).toDouble())
        return position()
    }
    fun move(dx: Int, dy: Int, videoScale: Float): Pair<Int, Int> {
        require(videoScale.isFinite() && videoScale > 0)
        x = (x + dx / videoScale.toDouble()).coerceIn(0.0, (width - 1).toDouble())
        y = (y + dy / videoScale.toDouble()).coerceIn(0.0, (height - 1).toDouble())
        return position()
    }
    fun position() = x.roundToInt().coerceIn(0, width-1) to y.roundToInt().coerceIn(0,height-1)
}
