package io.omaremote.android

/** One short-lived client preflight, bound to the exact retiring session.
 * The host still checks current policy and game activity before any mutation. */
internal class LayoutPolicyHint(
    private val address: String,
    private val fingerprint: String,
    private val session: String,
    val capability: DesktopLayoutPolicy.Capability,
    private val observedAtMillis: Long,
) {
    fun usableFor(address: String, fingerprint: String, session: String?, nowMillis: Long): Boolean =
        this.address == address && this.fingerprint == fingerprint && this.session == session &&
            capability.supported && capability.scalePercent?.let { it in 100..200 } == true &&
            nowMillis >= observedAtMillis && nowMillis - observedAtMillis <= 1000
}
