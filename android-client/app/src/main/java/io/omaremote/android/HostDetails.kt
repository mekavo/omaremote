package io.omaremote.android

import java.util.Locale

/** In-memory facts bound to a saved profile AND its pinned endpoint. Never a live-status claim. */
internal data class HostDetailsKey(val profileId: String, val address: String, val fingerprint: String)
internal data class HostDetails(val os: String, val version: String?, val cpu: String? = null, val memoryMiB: Long? = null) {
    val memoryLabel: String? get() = memoryMiB?.let { String.format(Locale.ROOT, "%.1f GB RAM", it / 1024.0) }
    companion object {
        fun text(value: Any?): String? = (value as? String)?.trim()?.takeIf {
            it.isNotEmpty() && it.length <= 160 && it.none { c -> c.isISOControl() }
        }
        fun from(os: Any?, version: Any?, cpu: Any? = null, memory: Any? = null): HostDetails = HostDetails(
            text(os) ?: "Unknown OS", text(version), text(cpu),
            (memory as? Number)?.toLong()?.takeIf { it in 1..16_777_216 && memory.toDouble() == it.toDouble() },
        )
    }
}
