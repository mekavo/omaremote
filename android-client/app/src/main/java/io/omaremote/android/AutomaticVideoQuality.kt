package io.omaremote.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.URI

/** Chooses only at stream boundaries. Never restarts a healthy session.
 * Loss on an automatic LAN stream lowers subsequent retries for this connection.
 * A new user connection evaluates the current network again; manual stays exact.
 */
internal class AutomaticVideoQuality(private val selected: VideoQuality) {
    private var reduced = false
    fun profile(directLan: Boolean): VideoQuality = if(selected != VideoQuality.AUTOMATIC) selected
        else if(directLan && !reduced) VideoQuality.BALANCED else VideoQuality.SAVE_DATA
    fun videoFailed() { reduced = true }
}

/** Only positive evidence of a directly attached, non-VPN LAN permits Balanced.
 * VPN, cellular, hostnames, IPv6 or uncertain topology use the safe profile.
 * No DNS lookup, network request, address logging or routing change.
 */
internal fun isDirectVideoLan(context: Context, address: String): Boolean = runCatching {
    val host=URI("https://$address").host ?: return false
    val manager=context.getSystemService(ConnectivityManager::class.java) ?: return false
    val network=manager.activeNetwork ?: return false
    val capabilities=manager.getNetworkCapabilities(network) ?: return false
    if(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
        !(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return false
    manager.getLinkProperties(network)?.linkAddresses?.any {
        sameVideoSubnet(host,it.address.hostAddress.orEmpty(),it.prefixLength)
    } == true
}.getOrDefault(false)

internal fun sameVideoSubnet(host: String, local: String, prefix: Int): Boolean {
    if(prefix !in 1..30)return false
    fun number(value:String):Long? {
        val parts=value.split('.')
        if(parts.size!=4)return null
        var result=0L
        for(part in parts) {
            if(part.isEmpty() || part.length>3 || part.any {it !in '0'..'9'})return null
            val n=part.toIntOrNull()?.takeIf {it in 0..255} ?: return null
            result=(result shl 8) or n.toLong()
        }
        return result
    }
    val a=number(host) ?: return false
    val b=number(local) ?: return false
    val mask=(0xffffffffL shl (32-prefix)) and 0xffffffffL
    return (a and mask) == (b and mask)
}
