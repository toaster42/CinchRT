package com.cinchrt.app.tools

import android.content.Context
import android.util.Base64
import com.cinchrt.app.models.AesGcmKeyProvider
import com.cinchrt.app.models.AndroidKeyStoreKeyProvider
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Storage contract for multiple named MCP server and custom tool secrets,
 * masked UI hints, and log/error secret redaction.
 */
interface ToolSecretStore {
    fun saveSecret(secretId: String, value: String)
    fun getSecret(secretId: String): String?
    fun clearSecret(secretId: String)
    fun hasSecret(secretId: String): Boolean
    fun maskedSecret(secretId: String): String?
    fun redactSecrets(text: String): String
}

/**
 * Canonical secret identifier builders shared by MCP server and custom tool callers.
 */
object ToolSecretIds {
    fun mcpServer(serverId: String): String = "mcp:$serverId"
    fun customTool(toolId: String): String = "custom:$toolId"
}

/**
 * Encrypts and stores multiple tool secrets in `MODE_PRIVATE` SharedPreferences using
 * `AES/GCM/NoPadding` with a fresh 12-byte IV per write, reusing [AesGcmKeyProvider].
 */
class KeystoreToolSecretStore @JvmOverloads constructor(
    context: Context,
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
    prefsName: String = DEFAULT_PREFS_NAME,
    private val keyProvider: AesGcmKeyProvider = AndroidKeyStoreKeyProvider(),
) : ToolSecretStore {

    private val prefs = (context.applicationContext ?: context).getSharedPreferences(
        prefsName,
        Context.MODE_PRIVATE,
    )
    private val lock = Any()

    override fun saveSecret(secretId: String, value: String) {
        val prefKey = prefKeyFor(secretId)
        val normalized = value.trim()
        if (normalized.isEmpty()) {
            clearSecret(secretId)
            return
        }
        require(normalized.all { it in '\u0021'..'\u007e' }) {
            INVALID_SECRET_MESSAGE
        }

        synchronized(lock) {
            val secretKey = keyProvider.getOrCreateKey(keyAlias)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            val plainBytes = normalized.toByteArray(Charsets.UTF_8)
            val ciphertext = try {
                cipher.doFinal(plainBytes)
            } finally {
                plainBytes.fill(0)
            }

            val encodedIv = Base64.encodeToString(iv, Base64.NO_WRAP)
            val encodedCiphertext = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
            prefs.edit()
                .putString(prefKey, "$encodedIv$SEPARATOR$encodedCiphertext")
                .commit()
        }
    }

    override fun getSecret(secretId: String): String? {
        val prefKey = prefKeyFor(secretId)
        return synchronized(lock) {
            decryptEntry(prefs.getString(prefKey, null))
        }
    }

    override fun clearSecret(secretId: String) {
        val prefKey = prefKeyFor(secretId)
        synchronized(lock) {
            prefs.edit().remove(prefKey).commit()
            val hasRemainingEntries = prefs.all.keys.any { it.startsWith(PREF_KEY_PREFIX) }
            if (!hasRemainingEntries) {
                keyProvider.deleteKey(keyAlias)
            }
        }
    }

    override fun hasSecret(secretId: String): Boolean = getSecret(secretId) != null

    override fun maskedSecret(secretId: String): String? {
        val secret = getSecret(secretId) ?: return null
        return if (secret.length <= SHORT_SECRET_MAX_LENGTH) {
            MASK_SHORT
        } else {
            "${secret.take(3)}$MASK_MIDDLE${secret.takeLast(4)}"
        }
    }

    override fun redactSecrets(text: String): String {
        if (text.isEmpty()) return text
        var sanitized = text
        val activeSecrets = synchronized(lock) {
            prefs.all.entries
                .asSequence()
                .filter { (key, value) -> key.startsWith(PREF_KEY_PREFIX) && value is String }
                .mapNotNull { (_, value) -> decryptEntry(value as String) }
                .filter { it.isNotBlank() }
                .distinct()
                .sortedByDescending { it.length }
                .toList()
        }
        for (secret in activeSecrets) {
            sanitized = sanitized.replace(secret, REDACTED_MARKER)
        }
        sanitized = AUTHORIZATION_HEADER_REGEX.replace(sanitized, "$1$REDACTED_MARKER")
        sanitized = BEARER_HEADER_REGEX.replace(sanitized, "$1$REDACTED_MARKER")
        sanitized = X_API_KEY_HEADER_REGEX.replace(sanitized, "$1$REDACTED_MARKER")
        sanitized = X_SUBSCRIPTION_TOKEN_HEADER_REGEX.replace(sanitized, "$1$REDACTED_MARKER")
        return sanitized
    }

    private fun decryptEntry(raw: String?): String? {
        if (raw == null) return null
        val parts = raw.split(SEPARATOR, limit = 2)
        if (parts.size != 2) return null

        return runCatching {
            val secretKey = keyProvider.getKeyOrNull(keyAlias) ?: return@runCatching null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
            if (iv.size != GCM_IV_LENGTH_BYTES || ciphertext.isEmpty()) {
                return@runCatching null
            }

            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            val plainBytes = cipher.doFinal(ciphertext)
            try {
                String(plainBytes, Charsets.UTF_8).takeIf { it.isNotBlank() }
            } finally {
                plainBytes.fill(0)
            }
        }.getOrNull()
    }

    private fun prefKeyFor(secretId: String): String {
        require(secretId.isNotBlank()) { INVALID_SECRET_ID_MESSAGE }
        val digest = MessageDigest.getInstance(SHA_256_ALGORITHM)
            .digest(secretId.toByteArray(Charsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xff
                append(HEX_CHARS[value ushr 4])
                append(HEX_CHARS[value and 0x0f])
            }
        }
        return "$PREF_KEY_PREFIX$hex"
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "cinchrt_tool_secrets_key"
        const val DEFAULT_PREFS_NAME = "cinchrt_tool_secrets"

        private const val PREF_KEY_PREFIX = "secret_"
        private const val SHA_256_ALGORITHM = "SHA-256"
        private const val HEX_CHARS = "0123456789abcdef"
        private const val SEPARATOR = ":"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val SHORT_SECRET_MAX_LENGTH = 8
        private const val MASK_SHORT = "••••••••"
        private const val MASK_MIDDLE = "••••••"
        internal const val REDACTED_MARKER = "[REDACTED]"
        private const val INVALID_SECRET_ID_MESSAGE = "Secret ID must not be blank."
        private const val INVALID_SECRET_MESSAGE =
            "Tool secret must contain only printable non-whitespace ASCII characters."

        private val AUTHORIZATION_HEADER_REGEX =
            Regex("(?i)(Authorization\\s*:\\s*(?:Bearer|Basic)\\s+)\\S+")
        private val BEARER_HEADER_REGEX = Regex("(?i)(Bearer\\s+)\\S+")
        private val X_API_KEY_HEADER_REGEX = Regex("(?i)(X-API-Key\\s*:\\s*)\\S+")
        private val X_SUBSCRIPTION_TOKEN_HEADER_REGEX =
            Regex("(?i)(X-Subscription-Token\\s*:\\s*)\\S+")
    }
}
