package com.cinchrt.app.workspace

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.cinchrt.app.models.AesGcmKeyProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.io.encoding.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeystoreGitTokenStoreTest {

    private lateinit var context: Context
    private lateinit var keyProvider: InMemoryAesGcmKeyProvider
    private lateinit var tokenStore: KeystoreGitTokenStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        keyProvider = InMemoryAesGcmKeyProvider()
        tokenStore = KeystoreGitTokenStore(
            context = context,
            keyAlias = "test_git_pat_alias",
            prefsName = PREFS_NAME,
            keyProvider = keyProvider,
        )
    }

    @Test
    fun `save get and clear token encrypts with fresh IV and omits plaintext from prefs`() {
        assertFalse(tokenStore.hasToken())
        assertNull(tokenStore.getToken())

        val secretPat = "ghp_test_secret_token_987654321"
        tokenStore.saveToken(secretPat)

        assertTrue(tokenStore.hasToken())
        assertEquals(secretPat, tokenStore.getToken())

        val rawPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).all
        assertFalse(rawPrefs.isEmpty())
        val firstStoredValue = rawPrefs.values.single() as String
        assertFalse(firstStoredValue.contains(secretPat))
        assertFalse(firstStoredValue.contains("ghp_"))
        assertTrue(firstStoredValue.contains(":"))

        // Re-saving must generate a fresh 12-byte IV and distinct ciphertext.
        tokenStore.saveToken(secretPat)
        val secondStoredValue = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .all.values.single() as String
        assertNotEquals(firstStoredValue, secondStoredValue)
        assertEquals(secretPat, tokenStore.getToken())

        tokenStore.clearToken()
        assertFalse(tokenStore.hasToken())
        assertNull(tokenStore.getToken())
        assertTrue(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun `saveToken with blank input clears existing token and trims valid tokens`() {
        tokenStore.saveToken("  ghp_trimmed_valid_12345\n\t ")
        assertTrue(tokenStore.hasToken())
        assertEquals("ghp_trimmed_valid_12345", tokenStore.getToken())

        tokenStore.saveToken("   \n\t ")
        assertFalse(tokenStore.hasToken())
        assertNull(tokenStore.getToken())
    }

    @Test
    fun `saveToken rejects whitespace control chars and non-ASCII without echoing token`() {
        val existingToken = "ghp_existing_valid_token_12345"
        tokenStore.saveToken(existingToken)

        val invalidTokens = listOf(
            "ghp_bad\nnewline",
            "ghp_bad\r\nX-Injected: 1",
            "ghp_bad space",
            "ghp_bad\ttab",
            "ghp_bad\u0000null",
            "ghp_bad\u007fdel",
            "ghp_bad_nonascii_\u00e9",
        )

        for (invalid in invalidTokens) {
            val thrown = try {
                tokenStore.saveToken(invalid)
                null
            } catch (e: IllegalArgumentException) {
                e
            }
            assertNotNull("Expected IllegalArgumentException for invalid token", thrown)
            assertFalse(
                "Exception message leaked secret fragment",
                thrown!!.message.orEmpty().contains("ghp_bad"),
            )
            assertEquals(existingToken, tokenStore.getToken())
        }
    }

    @Test
    fun `redactSecrets masks plaintext PAT base64 x-access-token Authorization headers and common PAT formats`() {
        val customPat = "customSecretPatValue12345"
        tokenStore.saveToken(customPat)
        val encodedCreds = Base64.Default.encode("x-access-token:$customPat".encodeToByteArray())

        val rawLog = buildString {
            appendLine("plain=$customPat")
            appendLine("b64=$encodedCreds")
            appendLine("Authorization: Basic dXNlcjpzZWNyZXQ=")
            appendLine("authorization: bearer someBearerSecret999")
            appendLine("gh=ghp_abcXYZ1234567890")
            appendLine("fg=github_pat_11ABCDEF_9876543210")
            appendLine("gl=glpat-abc123_XYZ-999")
        }

        val redacted = tokenStore.redactSecrets(rawLog)

        assertFalse(redacted.contains(customPat))
        assertFalse(redacted.contains(encodedCreds))
        assertFalse(redacted.contains("dXNlcjpzZWNyZXQ="))
        assertFalse(redacted.contains("someBearerSecret999"))
        assertFalse(redacted.contains("ghp_abcXYZ1234567890"))
        assertFalse(redacted.contains("github_pat_11ABCDEF_9876543210"))
        assertFalse(redacted.contains("glpat-abc123_XYZ-999"))
        assertTrue(redacted.contains("Authorization: Basic [REDACTED]"))
        assertTrue(redacted.contains("authorization: bearer [REDACTED]"))
        assertEquals(customPat, tokenStore.getToken())
    }

    private class InMemoryAesGcmKeyProvider : AesGcmKeyProvider {
        private val keys = mutableMapOf<String, SecretKey>()

        override fun getOrCreateKey(alias: String): SecretKey =
            keys.getOrPut(alias) {
                val generator = KeyGenerator.getInstance("AES")
                generator.init(256)
                generator.generateKey()
            }

        override fun getKeyOrNull(alias: String): SecretKey? = keys[alias]

        override fun deleteKey(alias: String) {
            keys.remove(alias)
        }
    }

    private companion object {
        const val PREFS_NAME = "test_git_secrets_prefs"
    }
}
