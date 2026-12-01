package io.omaremote.android

import android.content.SharedPreferences
import java.net.URL
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

internal fun normalizedFingerprint(value: String): String {
    val pin = value.replace(":", "").filterNot(Char::isWhitespace).lowercase()
    require(pin.length == 64 && pin.all { it in "0123456789abcdef" }) { "Enter the SHA-256 fingerprint shown on the host" }
    return pin
}

internal fun certificateFingerprint(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

internal fun normalizeAddress(address: String): String {
    val value = address.trim().removePrefix("http://").removePrefix("https://").removeSuffix("/")
    val host = when {
        value.startsWith("[") -> {
            val end = value.indexOf(']')
            if (end >= 0 && value.substring(end + 1).matches(Regex("(?::[0-9]+)?"))) {
                value.substring(0, end + 1)
            } else value
        }
        value.count { it == ':' } > 1 && !value.startsWith("[") -> "[$value]"
        else -> {
            val host = if (value.substringAfter(":", "").all(Char::isDigit)) value.substringBefore(":") else value
            host.lowercase()
        }
    }
    return "$host:47991"
}

internal fun validatedHostAuthority(address: String): String {
    require(address.isNotEmpty() && address.none { it.isWhitespace() || it.code < 32 || it.code == 127 })
    val uri = URI("https://$address")
    require(uri.host != null && uri.userInfo == null && uri.rawPath.isNullOrEmpty() && uri.query == null && uri.fragment == null)
    require(uri.port == -1 || uri.port in 1..65535)
    return address
}

internal class PinnedHostTrust(private val pin: String) : X509TrustManager {
    init { normalizedFingerprint(pin) }
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) { throw CertificateException("Client authentication unsupported") }
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("Missing host certificate")
        if (!MessageDigest.isEqual(certificateFingerprint(leaf.encoded).toByteArray(), normalizedFingerprint(pin).toByteArray())) {
            throw HostIdentityChanged()
        }
        leaf.checkValidity()
    }
}

internal object HostTransport {
    private lateinit var preferences: SharedPreferences
    fun configure(storage: SharedPreferences) { preferences = storage }
    fun pin(address: String): String = preferences.getString("host_pin_$address", "").orEmpty()
    // Identity inspection never sends credentials. Only an explicit UI trust
    // confirmation promotes this leaf fingerprint into a profile's pin.
    fun inspectIdentity(address: String): String {
        validatedHostAuthority(address)
        val observed=java.util.concurrent.atomic.AtomicReference<String>()
        val trust=object:X509TrustManager {
            override fun getAcceptedIssuers():Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain:Array<out X509Certificate>?,authType:String?) { throw CertificateException("Unsupported client authentication") }
            override fun checkServerTrusted(chain:Array<out X509Certificate>?,authType:String?) {
                val leaf=chain?.firstOrNull()?:throw CertificateException("Missing certificate")
                leaf.checkValidity(); observed.set(certificateFingerprint(leaf.encoded))
            }
        }
        val context=SSLContext.getInstance("TLS").apply { init(null,arrayOf(trust),SecureRandom()) }
        val connection=(URL("https://$address/health").openConnection() as HttpsURLConnection).apply {
            sslSocketFactory=context.socketFactory; connectTimeout=3000;readTimeout=3000;instanceFollowRedirects=false
            hostnameVerifier=javax.net.ssl.HostnameVerifier { _,session -> observed.get()!=null && certificateFingerprint(session.peerCertificates.first().encoded)==observed.get() }
        }
        return try {
            if(connection.responseCode!=200)throw HostResponseFailure(connection.responseCode,ConnectionStage.IDENTITY)
            checkNotNull(observed.get())
        }
        finally { connection.disconnect() }
    }
    // Address cache is only for legacy migration. Requests carry the selected
    // profile/session pin so another profile cannot change their identity.
    fun open(address: String, path: String, expected: String): HttpsURLConnection {
        validatedHostAuthority(address)
        require(path.startsWith('/') && !path.startsWith("//") && path.none { it.code < 32 || it.code == 127 })
        val pin = normalizedFingerprint(expected)
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(PinnedHostTrust(pin)), SecureRandom())
        return (URL("https://$address$path").openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = context.socketFactory
            // The explicitly verified leaf pin is the host identity, including
            // connections addressed by LAN/Tailscale IP rather than DNS SAN.
            hostnameVerifier = javax.net.ssl.HostnameVerifier { _, session ->
                try { certificateFingerprint(session.peerCertificates.first().encoded) == pin } catch (_: Exception) { false }
            }
            instanceFollowRedirects = false
        }
    }
}
