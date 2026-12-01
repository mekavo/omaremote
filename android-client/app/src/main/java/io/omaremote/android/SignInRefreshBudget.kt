package io.omaremote.android

/** One automatic sign-in refresh per connection attempt. A proven live desktop
 * starts a new recovery episode; failed logins never replenish the budget.
 */
internal class SignInRefreshBudget {
    private var remaining = 1
    private var lease: String? = null

    @Synchronized fun tryRefresh(status: Int, code: String): Boolean {
        if (!shouldRefreshSignIn(status, code, remaining)) return false
        remaining--
        return true
    }

    @Synchronized fun connected() { remaining = 1 }
    @Synchronized fun acceptedLease(value: String) { lease = validatedSessionId(value) }
    @Synchronized fun resumeLease(): String? = lease
}
