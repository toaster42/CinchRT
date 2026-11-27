package com.cinchrt.app.models

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HfTokenStoreTest {

    private lateinit var context: Context
    private lateinit var keyProvider: InMemoryAesGcmKeyProvider
    private lateinit var tokenStore: KeystoreHfTokenStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        keyProvider = InMemoryAesGcmKeyProvider()
        tokenStore = KeystoreHfTokenStore(
            context = context,
            keyAlias = "test_hf_pat_alias",
            prefsName = PREFS_NAME,
            keyProvider = keyProvider,
        )
    }

    @Test
    fun `save get and clear token encrypts at rest and omits plaintext from prefs`() {
        assertFalse(tokenStore.hasToken())
        assertNull(tokenStore.getToken())

        val secretPat = "hf_test_secret_token_987654321"
        tokenStore.saveToken(secretPat)

        assertTrue(tokenStore.hasToken())
        assertEquals(secretPat, tokenStore.getToken())

        val rawPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).all
        assertFalse(rawPrefs.isEmpty())
        val storedValue = rawPrefs.values.single() as String
        assertFalse(storedValue.contains(secretPat))
        assertFalse(storedValue.contains("hf_"))
        assertTrue(storedValue.contains(":"))

        // Re-saving must generate a fresh 12-byte IV and distinct ciphertext.
        tokenStore.saveToken(secretPat)
        val secondStoredValue = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .all.values.single() as String
        assertNotEquals(storedValue, secondStoredValue)
        assertEquals(secretPat, tokenStore.getToken())

        tokenStore.clearToken()
        assertFalse(tokenStore.hasToken())
        assertNull(tokenStore.getToken())
        assertTrue(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun `saveToken with blank input clears existing token`() {
        tokenStore.saveToken("hf_initial_secret_token")
        assertTrue(tokenStore.hasToken())

        tokenStore.saveToken("   ")
        assertFalse(tokenStore.hasToken())
        assertNull(tokenStore.getToken())
    }

    @Test
    fun `redactSecrets masks active token bearer headers and hf token patterns`() {
        val secretPat = "hf_abcXYZ1234567890"
        tokenStore.saveToken(secretPat)

        val rawLog = "Failed GET with Authorization: Bearer $secretPat and fallback hf_otherToken99999"
        val redacted = tokenStore.redactSecrets(rawLog)

        assertFalse(redacted.contains(secretPat))
        assertFalse(redacted.contains("hf_otherToken99999"))
        assertTrue(redacted.contains("[REDACTED]"))
        assertNotNull(tokenStore.getToken())
    }

    @Test
    fun `saveToken trims leading and trailing whitespace for valid tokens`() {
        tokenStore.saveToken("  hf_trimmed_valid_12345\n\t ")
        assertEquals("hf_trimmed_valid_12345", tokenStore.getToken())
    }

    @Test
    fun `saveToken rejects control characters and internal whitespace without leaking token`() {
        val existingToken = "hf_existing_valid_token_12345"
        tokenStore.saveToken(existingToken)

        val invalidTokens = listOf(
            "hf_bad\nnewline",
            "hf_bad\r\nX-Injected: 1",
            "hf_bad space",
            "hf_bad\ttab",
            "hf_bad\u0000null",
            "hf_bad\u007fdel",
            "hf_bad_nonascii_\u00e9",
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
                thrown!!.message.orEmpty().contains("hf_bad"),
            )
            assertEquals(existingToken, tokenStore.getToken())
        }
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
        const val PREFS_NAME = "test_hf_secrets_prefs"
    }
}
