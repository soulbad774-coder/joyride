package inc.`fun`.joyride

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class ChatLoginTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun geminiKeyIsEncryptedAndCanBeReadBack() {
        val login = ChatLogin(context)
        val value = "AIzaSyJarvisTestKey1234567890"
        login.saveGeminiKey(value)
        assertTrue(login.signedIn)
        assertEquals(value, login.access())
        login.signOut()
        assertFalse(login.signedIn)
    }

    @Test fun invalidGeminiKeyIsRejected() {
        val login = ChatLogin(context)
        try {
            login.saveGeminiKey("short")
            fail("Short API keys must be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected validation failure.
        } finally {
            login.signOut()
        }
    }
}
