package com.cinchrt.app.workspace

import android.content.Context
import android.util.Base64
import com.cinchrt.app.models.AesGcmKeyProvider
import com.cinchrt.app.models.AndroidKeyStoreKeyProvider
import com.cinchrt.app.models.SecretTokenValidator
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts and stores the Git HTTPS PAT in `MODE_PRIVATE` SharedPreferences using
 * `AES/GCM/NoPadding` with a fresh 12-byte IV per write, reusing [AesGcmKeyProvider].
 */
class KeystoreGitTokenStore @JvmOverloads constructor(
    context: Context,
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
    prefsName: String = DEFAULT_PREFS_NAME,
    private val keyProvider: AesGcmKeyProvider = AndroidKeyStoreKeyProvider(),
) : GitTokenStore {

    private val prefs = (context.applicationContext ?: context).getSharedPreferences(
        prefsName,
        Context.MODE_PRIVATE,
    )
    private val lock = Any()

    override fun saveToken(token: String) {
        val normalized = SecretTokenValidator.normalizeOrNull(token, INVALID_TOKEN_MESSAGE)
        if (normalized == null) {
            clearToken()
            return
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
                .putString(PREF_ENCRYPTED_TOKEN, "$encodedIv$SEPARATOR$encodedCiphertext")
                .commit()
        }
    }

    override fun getToken(): String? = synchronized(lock) {
        val raw = prefs.getString(PREF_ENCRYPTED_TOKEN, null) ?: return null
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

    override fun clearToken() {
        synchronized(lock) {
            prefs.edit().remove(PREF_ENCRYPTED_TOKEN).commit()
            keyProvider.deleteKey(keyAlias)
        }
    }

    override fun hasToken(): Boolean = getToken() != null

    override fun redactSecrets(text: String): String {
        if (text.isEmpty()) return text
        val activeToken = runCatching { getToken() }.getOrNull()
        val literals = buildList {
            if (!activeToken.isNullOrBlank()) {
                add(activeToken)
                val basicCredentialsBytes = "x-access-token:$activeToken".toByteArray(Charsets.UTF_8)
                val encodedBasicCredentials = try {
                    Base64.encodeToString(basicCredentialsBytes, Base64.NO_WRAP)
                } finally {
                    basicCredentialsBytes.fill(0)
                }
                if (encodedBasicCredentials.isNotBlank()) {
                    add(encodedBasicCredentials)
                }
            }
        }
        val literalRedacted = SecretTokenValidator.redactLiteralSecrets(text, literals)
        var sanitized = SecretTokenValidator.redactCommonPatterns(
            text = literalRedacted,
            includeUrlCreds = true,
            includeApiKeyHeaders = false,
            includeKnownTokenPatterns = false,
        )
        sanitized = SecretTokenValidator.GIT_PAT_PATTERN_REGEX.replace(
            sanitized,
            SecretTokenValidator.REDACTED_MARKER,
        )
        return sanitized
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "cinchrt_git_pat"
        const val DEFAULT_PREFS_NAME = "cinchrt_git_secrets"
        private const val PREF_ENCRYPTED_TOKEN = "encrypted_git_pat"
        private const val SEPARATOR = ":"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val INVALID_TOKEN_MESSAGE =
            "Git token must contain only printable non-whitespace ASCII characters."
    }
}
