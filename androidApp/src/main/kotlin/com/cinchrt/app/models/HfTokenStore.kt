package com.cinchrt.app.models

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Storage contract for an optional Hugging Face Personal Access Token (PAT)
 * plus log/error secret redaction.
 */
interface HfTokenStore {
    fun saveToken(token: String)
    fun getToken(): String?
    fun clearToken()
    fun hasToken(): Boolean
    fun redactSecrets(text: String): String
}

/**
 * Abstraction over AES-256-GCM secret key provisioning, defaulting to [AndroidKeyStoreKeyProvider]
 * on Android devices and replaceable in JVM/Robolectric tests without AndroidKeyStore JCE.
 */
interface AesGcmKeyProvider {
    fun getOrCreateKey(alias: String): SecretKey
    fun getKeyOrNull(alias: String): SecretKey?
    fun deleteKey(alias: String)
}

/**
 * Production [AesGcmKeyProvider] backed by `AndroidKeyStore`.
 */
class AndroidKeyStoreKeyProvider : AesGcmKeyProvider {
    override fun getOrCreateKey(alias: String): SecretKey {
        getKeyOrNull(alias)?.let { return it }

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE_PROVIDER,
        )
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()

        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    override fun getKeyOrNull(alias: String): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
        if (!keyStore.containsAlias(alias)) return null
        val entry = keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry
        return entry?.secretKey
    }

    override fun deleteKey(alias: String) {
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
            if (keyStore.containsAlias(alias)) {
                keyStore.deleteEntry(alias)
            }
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
    }
}

/**
 * Encrypts and stores the Hugging Face PAT in `MODE_PRIVATE` SharedPreferences using
 * `AES/GCM/NoPadding` with a fresh 12-byte IV per write.
 */
class KeystoreHfTokenStore @JvmOverloads constructor(
    context: Context,
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
    prefsName: String = DEFAULT_PREFS_NAME,
    private val keyProvider: AesGcmKeyProvider = AndroidKeyStoreKeyProvider(),
) : HfTokenStore {

    private val prefs = context.applicationContext.getSharedPreferences(
        prefsName,
        Context.MODE_PRIVATE,
    )
    private val lock = Any()

    override fun saveToken(token: String) {
        val normalized = token.trim()
        if (normalized.isEmpty()) {
            clearToken()
            return
        }
        require(normalized.all { it in '\u0021'..'\u007e' }) {
            INVALID_TOKEN_MESSAGE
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
        var sanitized = text
        val activeToken = runCatching { getToken() }.getOrNull()
        if (!activeToken.isNullOrBlank()) {
            sanitized = sanitized.replace(activeToken, REDACTED_MARKER)
        }
        sanitized = BEARER_HEADER_REGEX.replace(sanitized, "$1$REDACTED_MARKER")
        sanitized = HF_TOKEN_PATTERN_REGEX.replace(sanitized, REDACTED_MARKER)
        return sanitized
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "cinchrt_hf_pat"
        const val DEFAULT_PREFS_NAME = "cinchrt_hf_secrets"
        private const val PREF_ENCRYPTED_TOKEN = "encrypted_hf_pat"
        private const val SEPARATOR = ":"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val REDACTED_MARKER = "[REDACTED]"
        private const val INVALID_TOKEN_MESSAGE =
            "Hugging Face token must contain only printable non-whitespace ASCII characters."

        private val BEARER_HEADER_REGEX = Regex("(?i)(Bearer\\s+)\\S+")
        private val HF_TOKEN_PATTERN_REGEX = Regex("hf_[A-Za-z0-9_-]{8,}")
    }
}
