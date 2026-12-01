package io.omaremote.android

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.CancellationException

internal typealias BackupLibrary = Pair<List<ServerProfile>, List<CredentialProfile>>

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
                ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                    cancellation.check(); output.write(bytes); output.flush(); cancellation.check()
                }
            } finally { bytes.fill(0) }
        }) { result ->
            busy = false
            status = when {
                result.isSuccess -> "Encrypted backup created"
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
            val bytes = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input -> readBoundedBackup(input, cancellation::check) }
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
    fun apply(save: (BackupLibrary) -> Boolean, applied: (BackupLibrary) -> Unit, failed: () -> Unit) {
        val restored = preview ?: return
        if (busy || picking) return
        applying = true; status = "Saving restored connections…"
        busy = worker.start({ check(save(restored)) { "Library commit failed" } }) { result ->
            busy = false; applying = false
            if (result.isSuccess) { preview = null; restoring = false; applied(restored); status = "Backup restored" }
            else { failed(); status = "Restore could not be saved. Retry, or cancel and return to connections to check storage recovery." }
        }
        if (!busy) { applying = false; status = "Another backup operation is still finishing" }
    }
    fun cancel() { if (busy && !applying) { status = "Cancelling; waiting for the storage provider…"; worker.cancel() } }
    override fun close() { exportRequest = null; importPassword = null; preview = null; worker.close() }
}
