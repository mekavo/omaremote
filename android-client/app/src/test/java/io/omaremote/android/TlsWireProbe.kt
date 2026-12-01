package io.omaremote.android

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Test-only TCP forwarder. Captures encrypted bytes, never TLS keys or real credentials. */
internal class TlsWireProbe(private val backendPort: Int) : Closeable {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val threads = Executors.newCachedThreadPool { task -> Thread(task, "synthetic-tls-wire").apply { isDaemon = true } }
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val bytes = ByteArrayOutputStream()
    @Volatile private var closed = false
    val address get() = "127.0.0.1:${server.localPort}"
    init {
        threads.execute {
            try {
                while (!closed) {
                    val client = server.accept()
                    val backend = Socket("127.0.0.1", backendPort)
                    sockets.add(client); sockets.add(backend)
                    threads.execute { forward(client, backend) }
                    threads.execute { forward(backend, client) }
                }
            } catch (_: IOException) { if (!closed) throw IllegalStateException("Synthetic TLS forwarder failed") }
        }
    }
    private fun forward(source: Socket, destination: Socket) {
        try {
            val buffer = ByteArray(8192)
            while (!closed) {
                val count = source.getInputStream().read(buffer)
                if (count < 0) break
                synchronized(bytes) {
                    check(bytes.size() + count < 1024 * 1024)
                    bytes.write(buffer, 0, count)
                }
                destination.getOutputStream().write(buffer, 0, count)
                destination.getOutputStream().flush()
            }
        } catch (_: IOException) { /* Peer closes after its response or failed TLS handshake. */ }
        finally {
            runCatching { source.close() }; runCatching { destination.close() }
            sockets.remove(source); sockets.remove(destination)
        }
    }
    fun captured(): ByteArray = synchronized(bytes) { bytes.toByteArray() }
    override fun close() {
        closed = true
        server.close()
        sockets.forEach { runCatching { it.close() } }
        threads.shutdownNow(); check(threads.awaitTermination(3, TimeUnit.SECONDS))
    }
}
