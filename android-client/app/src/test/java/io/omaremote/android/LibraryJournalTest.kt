package io.omaremote.android

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import org.junit.Assert.*
import org.junit.Test

class LibraryJournalTest {
    @Test fun interruptedCommitRemainsVisibleToANewOwnerUntilCompleted() {
        val directory = Files.createTempDirectory("omaremote-library-journal").toFile()
        fun journal() = LibraryJournal(directory) {
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        }
        try {
            assertFalse(journal().pending())
            journal().begin()
            assertTrue(journal().pending()) // New process/owner cannot trust an unfinished commit.
            journal().begin() // Explicit recovery may replace the uncertain library.
            journal().complete()
            assertFalse(journal().pending())
        } finally { directory.deleteRecursively() }
    }
    @Test fun failedDurabilityStepLeavesRecoveryMarker() {
        val directory = Files.createTempDirectory("omaremote-library-journal").toFile()
        val journal = LibraryJournal(directory) { throw java.io.IOException("Synthetic sync failure") }
        try {
            try { journal.begin(); fail("Expected durability failure") } catch (_: java.io.IOException) { }
            assertTrue(journal.pending())
        } finally { directory.deleteRecursively() }
    }
}
