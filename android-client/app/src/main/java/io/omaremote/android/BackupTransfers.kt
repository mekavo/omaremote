package io.omaremote.android

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.InputStream
import java.util.concurrent.CancellationException

internal typealias BackupLibrary = Pair<List<ServerProfile>, List<CredentialProfile>>

internal fun readBackupDescriptor(
    descriptor: ParcelFileDescriptor,
    checkCancelled: () -> Unit,
): ByteArray = descriptor.use {
    val descriptorFd = it.fileDescriptor
    val mode = Os.fstat(descriptorFd).st_mode
    if (!OsConstants.S_ISFIFO(mode) && !OsConstants.S_ISSOCK(mode)) {
        return@use ParcelFileDescriptor.AutoCloseInputStream(it).use { input ->
            readBoundedBackup(input, checkCancelled)
        }
    }

    // Providers can return pipes with writers that never close. Bounded polling
    // allows cancellation even when interrupting the worker cannot wake a read.
    // On Android 9–10 the public API has poll/read only. The restore
    // worker is the sole reader of the returned endpoint.
    if (Build.VERSION.SDK_INT >= 30) {
        val flags = Os.fcntlInt(descriptorFd, OsConstants.F_GETFL, 0)
        Os.fcntlInt(descriptorFd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
    }
    val poll = StructPollfd().apply {
        fd = descriptorFd
        events = OsConstants.POLLIN.toShort()
    }
    val input = object : InputStream() {
        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte, 0, 1) == -1) -1 else byte[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            while (true) {
                checkCancelled()
                try {
                    if (Os.poll(arrayOf(poll), 100) == 0) continue
                    checkCancelled()
                    val count = Os.read(descriptorFd, buffer, offset, length)
                    if (count == 0) {
                        descriptor.checkError()
                        return -1
                    }
                    return count
                } catch (error: ErrnoException) {
                    if (error.errno != OsConstants.EINTR && error.errno != OsConstants.EAGAIN) throw error
                }
            }
        }
    }
    readBoundedBackup(input, checkCancelled)
}


internal fun writeBackupDescriptor(
    descriptor: ParcelFileDescriptor,
    bytes: ByteArray,
    checkCancelled: () -> Unit,
) = descriptor.use {
    val fd = descriptor.fileDescriptor
    val mode = Os.fstat(fd).st_mode
    val pollable = OsConstants.S_ISFIFO(mode) || OsConstants.S_ISSOCK(mode)
    if (pollable && Build.VERSION.SDK_INT >= 30) {
        val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
        Os.fcntlInt(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
    }
    val poll = StructPollfd().apply {
        this.fd = fd
        events = OsConstants.POLLOUT.toShort()
    }
    var offset = 0
    while (offset < bytes.size) {
        checkCancelled()
        try {
            if (pollable && Os.poll(arrayOf(poll), 100) == 0) continue
            checkCancelled()
            // Keep each Linux pipe write within PIPE_BUF for API 28–29,
            // where public Android APIs cannot set the nonblocking flag.
            val count = Os.write(fd, bytes, offset, minOf(4096, bytes.size - offset))
            if (count <= 0) throw java.io.IOException("Backup write made no progress")
            offset += count
        } catch (error: ErrnoException) {
            if (error.errno != OsConstants.EINTR && !(pollable && error.errno == OsConstants.EAGAIN)) throw error
        }
    }
    checkCancelled()
    descriptor.checkError()
}

/** Retained by the app model; no Activity, saved-state secret, or UI-thread I/O. */
internal class BackupTransfers : AutoCloseable {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = SerialWork { action -> handler.post { action() }; Unit }
    private data class ExportRequest(val library: BackupLibrary, val password: String)
    private var exportRequest: ExportRequest? = null
    private var importPassword: String? = null
    var picking by mutableStateOf(false); private set
    var busy by mutableStateOf(false); private set
    var applying by mutableStateOf(false); private set
    var restoring by mutableStateOf(false); private set
    var status by mutableStateOf("Backups are encrypted on this device."); private set
    var preview by mutableStateOf<BackupLibrary?>(null); private set
    val available get() = !picking && !busy && !restoring && preview == null

    fun prepareExport(servers: List<ServerProfile>, credentials: List<CredentialProfile>, password: String): Boolean {
        if (!available || password.length < 8) return false
        exportRequest = ExportRequest(servers.toList() to credentials.toList(), password)
        picking = true; status = "Choose where to save the encrypted backup"
        return true
    }
    fun prepareImport(password: String): Boolean {
        if (!available || password.length < 8) return false
        importPassword = password; picking = true; restoring = true; status = "Choose an encrypted backup"
        return true
    }
    fun pickerFailed() {
        picking = false; restoring = false; exportRequest = null; importPassword = null
        status = "The file picker could not be opened. Saved connections were kept."
    }
    fun export(context: Context, uri: Uri?) {
        val request = exportRequest; exportRequest = null; picking = false
        if (uri == null) { status = "Backup cancelled"; return }
        if (request == null) { status = "Backup request expired. Choose the file again."; return }
        val resolver = context.applicationContext.contentResolver
        status = "Creating encrypted backup…"
        busy = worker.start({ cancellation ->
            val signal = CancellationSignal(); cancellation.onCancel { signal.cancel() }
            val bytes = BackupArchive.encode(request.library.first, request.library.second, request.password)
            try {
                cancellation.check()
                val descriptor = checkNotNull(resolver.openFileDescriptor(uri, "wt", signal))
                writeBackupDescriptor(descriptor, bytes, cancellation::check)
            } finally { bytes.fill(0) }
        }) { result ->
            busy = false
            status = when {
                result.isSuccess -> "Encrypted backup created"
                result.exceptionOrNull() is BackupSizeException -> result.exceptionOrNull()?.message ?: "Backup exceeds the size limit."
                result.exceptionOrNull() is CancellationException -> "Backup cancelled. A partial file may remain; delete it before retrying."
                else -> "Backup could not be written. Saved connections were kept; a partial file may remain."
            }
        }
        if (!busy) status = "Another backup operation is still finishing"
    }
    fun import(context: Context, uri: Uri?) {
        val password = importPassword; importPassword = null; picking = false
        if (uri == null) { restoring = false; status = "Restore cancelled"; return }
        if (password == null) { restoring = false; status = "Restore request expired. Choose the file again."; return }
        val resolver = context.applicationContext.contentResolver
        status = "Opening encrypted backup…"
        busy = worker.start({ cancellation ->
            val signal = CancellationSignal(); cancellation.onCancel { signal.cancel() }
            val descriptor = checkNotNull(resolver.openFileDescriptor(uri, "r", signal))
            val bytes = readBackupDescriptor(descriptor, cancellation::check)
            try { cancellation.check(); checkNotNull(importBackup(bytes, password)).also { cancellation.check() } }
            finally { bytes.fill(0) }
        }) { result ->
            busy = false
            result.onSuccess { preview = it; status = "Backup opened. Review before replacing saved connections." }
                .onFailure { restoring = false; status = if (it is CancellationException) "Restore cancelled. Saved connections were kept." else "Backup could not be opened. Check the password and file; saved connections were kept." }
        }
        if (!busy) { restoring = false; status = "Another backup operation is still finishing" }
    }
    fun dismissPreview() { if (!busy) { preview = null; restoring = false; status = "Restore cancelled. Saved connections were kept." } }
    fun apply(save: (BackupLibrary, SerialWork.Cancellation) -> Boolean, applied: (BackupLibrary) -> Unit, failed: () -> Unit) {
        val restored = preview ?: return
        if (busy || picking) return
        applying = true; status = "Saving restored connections…"
        busy = worker.start({ cancellation -> check(save(restored, cancellation)) { "Library commit failed" } }) { result ->
            busy = false; applying = false
            if (result.isSuccess) { preview = null; restoring = false; applied(restored); status = "Backup restored" }
            else { failed(); status = "Restore could not be saved. Retry, or cancel and return to connections to check storage recovery." }
        }
        if (!busy) { applying = false; status = "Another backup operation is still finishing" }
    }
    fun cancel() { if (busy && !applying) { status = "Cancelling; waiting for the storage provider…"; worker.cancel() } }
    override fun close() { exportRequest = null; importPassword = null; preview = null; worker.close() }
}
