package com.cinchrt.app.tools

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
class KeystoreToolSecretStoreTest {

    private lateinit var context: Context
    private lateinit var keyProvider: InMemoryAesGcmKeyProvider
    private lateinit var secretStore: KeystoreToolSecretStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        keyProvider = InMemoryAesGcmKeyProvider()
        secretStore = KeystoreToolSecretStore(
            context = context,
            keyAlias = TEST_KEY_ALIAS,
            prefsName = PREFS_NAME,
            keyProvider = keyProvider,
        )
    }

    @Test
    fun `multi-entry save get and clear isolates entries and uses fresh IVs without plaintext`() {
        val mcpId = ToolSecretIds.mcpServer("github-mcp")
        val customId = ToolSecretIds.customTool("weather-webhook")
        assertEquals("mcp:github-mcp", mcpId)
        assertEquals("custom:weather-webhook", customId)

        assertFalse(secretStore.hasSecret(mcpId))
        assertNull(secretStore.getSecret(mcpId))

        val mcpSecret = "mcp_tok_alpha_987654321"
        val customSecret = "whk_secret_beta_123456789"
        secretStore.saveSecret(mcpId, mcpSecret)
        secretStore.saveSecret(customId, customSecret)

        assertTrue(secretStore.hasSecret(mcpId))
        assertTrue(secretStore.hasSecret(customId))
        assertEquals(mcpSecret, secretStore.getSecret(mcpId))
        assertEquals(customSecret, secretStore.getSecret(customId))

        val rawPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).all
        assertEquals(2, rawPrefs.size)
        for ((prefKey, prefVal) in rawPrefs) {
            assertTrue(prefKey.startsWith("secret_"))
            assertFalse(prefKey.contains("github-mcp"))
            assertFalse(prefKey.contains("weather-webhook"))
            val stored = prefVal as String
            assertTrue(stored.contains(":"))
            assertFalse(stored.contains(mcpSecret))
            assertFalse(stored.contains(customSecret))
        }

        val firstSnapshot = rawPrefs.mapValues { it.value as String }
        secretStore.saveSecret(mcpId, mcpSecret)
        val secondSnapshot = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .all
            .mapValues { it.value as String }
        assertNotEquals(firstSnapshot, secondSnapshot)
        assertEquals(mcpSecret, secretStore.getSecret(mcpId))
        assertEquals(customSecret, secretStore.getSecret(customId))

        // Clearing MCP secret preserves custom secret and keeps encryption key alive.
        secretStore.clearSecret(mcpId)
        assertFalse(secretStore.hasSecret(mcpId))
        assertNull(secretStore.getSecret(mcpId))
        assertTrue(secretStore.hasSecret(customId))
        assertEquals(customSecret, secretStore.getSecret(customId))
        assertNotNull(keyProvider.getKeyOrNull(TEST_KEY_ALIAS))

        // Clearing last remaining secret deletes encryption key and empties prefs.
        secretStore.clearSecret(customId)
        assertFalse(secretStore.hasSecret(customId))
        assertNull(secretStore.getSecret(customId))
        assertNull(keyProvider.getKeyOrNull(TEST_KEY_ALIAS))
        assertTrue(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun `saveSecret trims outer whitespace and blank input clears only target entry`() {
        val idA = ToolSecretIds.mcpServer("srv-a")
        val idB = ToolSecretIds.customTool("tool-b")

        secretStore.saveSecret(idA, "  tok_trimmed_A_12345\n\t ")
        secretStore.saveSecret(idB, "tok_keep_B_67890")
        assertEquals("tok_trimmed_A_12345", secretStore.getSecret(idA))
        assertEquals("tok_keep_B_67890", secretStore.getSecret(idB))

        secretStore.saveSecret(idA, "   \n\t ")
        assertFalse(secretStore.hasSecret(idA))
        assertNull(secretStore.getSecret(idA))
        assertTrue(secretStore.hasSecret(idB))
        assertEquals("tok_keep_B_67890", secretStore.getSecret(idB))
    }

    @Test
    fun `saveSecret rejects control chars internal whitespace and non-ASCII without echoing secret`() {
        val secretId = ToolSecretIds.mcpServer("srv-sec")
        val existingSecret = "tok_valid_existing_12345"
        secretStore.saveSecret(secretId, existingSecret)

        val invalidValues = listOf(
            "tok_bad\nnewline",
            "tok_bad\r\nX-Injected: 1",
            "tok_bad space",
            "tok_bad\ttab",
            "tok_bad\u0000null",
            "tok_bad\u007fdel",
            "tok_bad_nonascii_\u00e9",
        )

        for (invalid in invalidValues) {
            val thrown = try {
                secretStore.saveSecret(secretId, invalid)
                null
            } catch (e: IllegalArgumentException) {
                e
            }
            assertNotNull("Expected IllegalArgumentException for invalid secret", thrown)
            assertFalse(
                "Exception message leaked secret fragment",
                thrown!!.message.orEmpty().contains("tok_bad"),
            )
            assertEquals(existingSecret, secretStore.getSecret(secretId))
        }
    }

    @Test
    fun `blank secretId throws IllegalArgumentException`() {
        val operations: List<() -> Unit> = listOf(
            { secretStore.saveSecret("   ", "valid_secret_123") },
            { secretStore.getSecret("") },
            { secretStore.clearSecret(" \t ") },
            { secretStore.hasSecret("") },
            { secretStore.maskedSecret("  ") },
        )
        for (op in operations) {
            val thrown = try {
                op()
                null
            } catch (e: IllegalArgumentException) {
                e
            }
            assertNotNull("Expected IllegalArgumentException for blank secretId", thrown)
        }
    }

    @Test
    fun `maskedSecret formats absent short and long secrets`() {
        val absentId = ToolSecretIds.mcpServer("missing")
        val shortId = ToolSecretIds.mcpServer("short")
        val boundaryId = ToolSecretIds.customTool("eight")
        val longId = ToolSecretIds.customTool("long")

        assertNull(secretStore.maskedSecret(absentId))

        secretStore.saveSecret(shortId, "abc12")
        assertEquals("••••••••", secretStore.maskedSecret(shortId))

        secretStore.saveSecret(boundaryId, "12345678")
        assertEquals("••••••••", secretStore.maskedSecret(boundaryId))

        secretStore.saveSecret(longId, "sk-1234567890abcd")
        assertEquals("sk-••••••abcd", secretStore.maskedSecret(longId))
    }

    @Test
    fun `redactSecrets scrubs multiple stored secrets longest-first and HTTP credential headers`() {
        val shortPrefixSecret = "tok_shared_prefix"
        val longerSecret = "tok_shared_prefix_extended_999"
        val webhookSecret = "whk_custom_secret_555"

        secretStore.saveSecret(ToolSecretIds.mcpServer("srv-1"), shortPrefixSecret)
        secretStore.saveSecret(ToolSecretIds.mcpServer("srv-2"), longerSecret)
        secretStore.saveSecret(ToolSecretIds.customTool("hook-1"), webhookSecret)

        assertEquals("", secretStore.redactSecrets(""))

        val rawText = buildString {
            appendLine("first=$longerSecret")
            appendLine("second=$shortPrefixSecret")
            appendLine("third=$webhookSecret")
            appendLine("Authorization: Bearer transientBearerToken123")
            appendLine("authorization: basic dXNlcjpwYXNzd29yZA==")
            appendLine("Bearer standaloneBearer456")
            appendLine("X-API-Key: headerApiKey789")
            appendLine("x-api-key:   lowerApiKey321")
            appendLine("X-Subscription-Token: braveSubToken654")
            appendLine("safe=public_value_ok")
        }

        val redacted = secretStore.redactSecrets(rawText)

        assertFalse(redacted.contains(longerSecret))
        assertFalse(redacted.contains(shortPrefixSecret))
        assertFalse(redacted.contains(webhookSecret))
        assertFalse(redacted.contains("_extended_999"))
        assertFalse(redacted.contains("transientBearerToken123"))
        assertFalse(redacted.contains("dXNlcjpwYXNzd29yZA=="))
        assertFalse(redacted.contains("standaloneBearer456"))
        assertFalse(redacted.contains("headerApiKey789"))
        assertFalse(redacted.contains("lowerApiKey321"))
        assertFalse(redacted.contains("braveSubToken654"))

        assertTrue(redacted.contains("first=[REDACTED]"))
        assertTrue(redacted.contains("second=[REDACTED]"))
        assertTrue(redacted.contains("third=[REDACTED]"))
        assertTrue(redacted.contains("Authorization: Bearer [REDACTED]"))
        assertTrue(redacted.contains("authorization: basic [REDACTED]"))
        assertTrue(redacted.contains("Bearer [REDACTED]"))
        assertTrue(redacted.contains("X-API-Key: [REDACTED]"))
        assertTrue(redacted.contains("x-api-key:   [REDACTED]"))
        assertTrue(redacted.contains("X-Subscription-Token: [REDACTED]"))
        assertTrue(redacted.contains("safe=public_value_ok"))
    }

    @Test
    fun `corrupted entry or missing key returns null safely without breaking redaction`() {
        val validId = ToolSecretIds.mcpServer("valid")
        secretStore.saveSecret(validId, "valid_secret_value_123")

        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("secret_corrupted_entry", "not_base64:corrupted_payload")
            .commit()

        val redacted = secretStore.redactSecrets("leak=valid_secret_value_123 X-API-Key: hdr99")
        assertEquals("leak=[REDACTED] X-API-Key: [REDACTED]", redacted)

        keyProvider.deleteKey(TEST_KEY_ALIAS)
        assertNull(secretStore.getSecret(validId))
        assertNull(secretStore.maskedSecret(validId))
        assertFalse(secretStore.hasSecret(validId))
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
        const val PREFS_NAME = "test_tool_secrets"
        const val TEST_KEY_ALIAS = "test_tool_secrets_alias"
    }
}
