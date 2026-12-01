package io.omaremote.android

import kotlin.math.abs

/** Versioned host policy for a managed desktop output. */
internal object DesktopLayoutPolicy {
    const val VERSION = 2

    // Protocol categories, not user-provided diagnostic text.
    private val unsupportedReasons = setOf(
        "mixed_scale_displays",
        "display_scale_unsupported",
        "disabled",
        "gaming_active",
        "resizing_inhibited",
        "resize_detection_unavailable",
        "unsupported_display_topology",
    )

    data class Capability(val supported: Boolean, val scalePercent: Int? = null, val reason: String? = null)

    fun explanation(reason: String?): String = when (reason) {
        "host_resize_inhibited" -> "The host paused resizing for game activity or a local restriction. The desktop size is being kept."
        "gaming_active" -> "Resizing paused while Gaming Mode or a detected game is running. Reconnect to retry."
        "resizing_inhibited" -> "Resizing is prevented on the host. Reconnect after removing that restriction."
        "resize_detection_unavailable" -> "Game activity could not be checked. The desktop size is being kept."
        "unsupported_display_topology", "mixed_scale_displays", "display_scale_unsupported" ->
            "This display setup does not support resizing. The desktop size is being kept."
        else -> "This host has not enabled compatible device sizing. The desktop is fitted to your screen."
    }

    fun parseCapability(fields: Map<String, Any?>): Capability {
        val supported = fields["supported"]
        if (supported !is Boolean) throw InvalidRegistrationResponse()
        return if (supported) {
            if (fields.size != 2 || !fields.containsKey("scale")) throw InvalidRegistrationResponse()
            val scale = fields["scale"]
            if (scale !is Int || scale !in 100..200) throw InvalidRegistrationResponse()
            Capability(true, scale)
        } else {
            if (fields.size != 2 || !fields.containsKey("reason")) throw InvalidRegistrationResponse()
            val reason = fields["reason"]
            if (reason !is String || reason !in unsupportedReasons) throw InvalidRegistrationResponse()
            Capability(false, reason = reason)
        }
    }

    /** Convert a stable size-100 window request to the negotiated host scale. */
    fun quantize(window: DesktopLayoutRequest, scalePercent: Int): DesktopLayoutRequest? {
        require(window.scalePercent == 100)
        require(scalePercent in 100..200)
        val quantum = 2 * scalePercent / gcd(scalePercent, 200)
        val width = window.width / quantum * quantum
        val height = window.height / quantum * quantum
        if (width < 200 || height < 200) return null
        return DesktopLayoutRequest(width, height, scalePercent)
    }

    private fun gcd(left: Int, right: Int): Int {
        var a = abs(left)
        var b = abs(right)
        while (b != 0) {
            val remainder = a % b
            a = b
            b = remainder
        }
        return a
    }
}
