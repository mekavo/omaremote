package io.omaremote.android

import java.io.File
import java.io.FileOutputStream

/** A non-secret, durable guard around preference commits and their rollback. */
internal class LibraryJournal(directory: File, private val syncDirectory: () -> Unit) {
    private val marker = File(directory, "library-write-pending")
    fun pending(): Boolean = marker.exists()
    fun begin() {
        FileOutputStream(marker).use { output -> output.write(1); output.fd.sync() }
        syncDirectory()
    }
    fun complete() {
        check(marker.delete()) { "Library recovery marker could not be removed" }
        syncDirectory()
    }
}
