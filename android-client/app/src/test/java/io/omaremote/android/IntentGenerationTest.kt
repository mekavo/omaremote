package io.omaremote.android
import org.junit.Assert.*
import org.junit.Test
class IntentGenerationTest {
    @Test fun newerKeyboardDismissalInvalidatesShortcutAcknowledgement() {
        val intent=IntentGeneration();val request=intent.current()
        assertTrue(intent.accepts(request));intent.advance();intent.advance()
        assertFalse(intent.accepts(request))
    }
}
