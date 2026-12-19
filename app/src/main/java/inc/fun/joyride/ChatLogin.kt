package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.*
import android.util.Base64
import java.security.Key
import java.security.KeyGenerator
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores the user's Gemini API key encrypted with an Android Keystore AES key.
 * The long-lived key is never compiled into the APK or written to source files.
 */
class ChatLogin(context: Context) {
    private val store = context.getSharedPreferences("account", Context.MODE_PRIVATE)
    private val alias = "jarvis.gemini.api"

    val signedIn: Boolean get() = store.contains("gemini_key")

    private fun key(): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.getKey(alias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                .setBlockModes(BLOCK_MODE_GCM)
                .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build())
            generateKey()
        }
    }

    fun saveGeminiKey(value: String) {
        val secret = value.trim()
        require(secret.length in 20..256 && secret.none { it.isWhitespace() }) {
            "Enter a valid Gemini API key."
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.iv + cipher.doFinal(secret.toByteArray(Charsets.UTF_8))
        check(store.edit().putString("gemini_key", Base64.encodeToString(encrypted, Base64.NO_WRAP)).remove("session").commit())
    }

    /** The Live session transport obtains the key only when it needs to connect. */
    fun access(refresh: Boolean = false): String {
        val encoded = store.getString("gemini_key", null) ?: error("Add a Gemini API key first.")
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        require(bytes.size > 28) { "Stored Gemini key is invalid." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }

    fun signOut() {
        store.edit().remove("gemini_key").remove("session").apply()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.also { keys ->
            keys.deleteEntry(alias)
            // Remove the old OpenAI OAuth key left by pre-Jarvis installations.
            keys.deleteEntry("joyride.login")
        }
    }
}
