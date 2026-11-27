package com.cinchrt.app.web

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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeystoreWebSearchTokenStoreTest {

    private lateinit var context: Context
    private lateinit var keyProvider: InMemoryAesGcmKeyProvider
    private lateinit var tokenStore: KeystoreWebSearchTokenStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        keyProvider = InMemoryAesGcmKeyProvider()
        tokenStore = KeystoreWebSearchTokenStore(
            context = context,
            keyAlias = "test_brave_key_alias",
            prefsName = PREFS_NAME,
            keyProvider = keyProvider,
        )
    }

    @Test
    fun `save get and clear token encrypts with fresh IV and omits plaintext from prefs`() {
        assertFalse(tokenStore.hasToken())
        assertNull(tokenStore.getToken())

        val secretKey = "BSA_test_brave_api_key_987654321"
        tokenStore.saveToken(secretKey)

        assertTrue(tokenStore.hasToken())
        assertEquals(secretKey, tokenStore.getToken())

        val rawPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).all
        assertFalse(rawPrefs.isEmpty())
        val firstStoredValue = rawPrefs.values.single() as String
        assertFalse(firstStoredValue.contains(secretKey))
        assertFalse(firstStoredValue.contains("BSA_"))
        assertTrue(firstStoredValue.contains(":"))

        tokenStore.saveToken(secretKey)
        val secondStoredValue = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .all.values.single() as String
        assertNotEquals(firstStoredValue, secondStoredValue)
        assertEquals(secretKey, tokenStore.getToken())

        tokenStore.clearToken()
        assertFalse(tokenStore.hasToken())
        assertNull(tokenStore.getToken())
        assertTrue(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun `saveToken with blank input clears existing token and trims outer whitespace`() {
        tokenStore.saveToken("  BSA_trimmed_valid_12345\n\t ")
        assertTrue(tokenStore.hasToken())
        assertEquals("BSA_trimmed_valid_12345", tokenStore.getToken())

        tokenStore.saveToken("   \n\t ")
        assertFalse(tokenStore.hasToken())
        assertNull(tokenStore.getToken())
    }

    @Test
    fun `saveToken rejects whitespace control chars and non-ASCII without echoing secret`() {
        val existingKey = "BSA_existing_valid_key_12345"
        tokenStore.saveToken(existingKey)

        val invalidKeys = listOf(
            "BSA_bad\nnewline",
            "BSA_bad\r\nX-Injected: 1",
            "BSA_bad space",
            "BSA_bad\ttab",
            "BSA_bad\u0000null",
            "BSA_bad\u007fdel",
            "BSA_bad_nonascii_\u00e9",
        )

        for (invalid in invalidKeys) {
            val thrown = try {
                tokenStore.saveToken(invalid)
                null
            } catch (e: IllegalArgumentException) {
                e
            }
            assertNotNull("Expected IllegalArgumentException for invalid token", thrown)
            assertFalse(
                "Exception message leaked secret fragment",
                thrown!!.message.orEmpty().contains("BSA_bad"),
            )
            assertEquals(existingKey, tokenStore.getToken())
        }
    }

    @Test
    fun `redactSecrets scrubs active stored key and X-Subscription-Token headers`() {
        val storedKey = "braveSecretKeyValue_123456"
        tokenStore.saveToken(storedKey)

        val rawLog = buildString {
            appendLine("active=$storedKey")
            appendLine("X-Subscription-Token: otherTransientKey999")
            appendLine("x-subscription-token:   anotherSecret888")
        }

        val redacted = tokenStore.redactSecrets(rawLog)

        assertFalse(redacted.contains(storedKey))
        assertFalse(redacted.contains("otherTransientKey999"))
        assertFalse(redacted.contains("anotherSecret888"))
        assertTrue(redacted.contains("active=[REDACTED]"))
        assertTrue(redacted.contains("X-Subscription-Token: [REDACTED]"))
        assertTrue(redacted.contains("x-subscription-token:   [REDACTED]"))
        assertEquals(storedKey, tokenStore.getToken())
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
        const val PREFS_NAME = "test_web_search_secrets"
    }
}
