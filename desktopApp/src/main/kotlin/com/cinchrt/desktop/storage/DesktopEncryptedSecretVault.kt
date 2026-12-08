package com.cinchrt.desktop.storage

import com.cinchrt.app.models.SecretTokenValidator
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
internal data class EncryptedSecretEnvelope(
    val version: Int = 1,
    val ivBase64: String,
    val ciphertextBase64: String,
)

/**
 * AES-256-GCM encrypted key-value secret vault stored under `<appConfigDir>/secrets/`.
 *
 * Persists a 256-bit master key in `<appConfigDir>/secrets/.master.key` and per-namespace
 * encrypted JSON map blobs in `<appConfigDir>/secrets/<namespace>.enc` using a fresh random
 * 12-byte IV per write, atomic temp-file + move writes, and best-effort owner-only filesystem
 * permissions (POSIX `0600`/`0700` or Windows owner-only ACL).
 *
 * Gracefully recovers from missing or corrupted key/store files by returning `null` / empty
 * state on reads without throwing.
 */
class DesktopEncryptedSecretVault(
    appConfigDir: File,
    private val secureRandom: SecureRandom = SecureRandom(),
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    },
) {
    val secretsDir: File = File(appConfigDir, SECRETS_DIR_NAME)
    internal val masterKeyFile: File = File(secretsDir, MASTER_KEY_FILE_NAME)

    private val lock = Any()
    private val mapSerializer = MapSerializer(String.serializer(), String.serializer())

    fun namespaceFile(namespace: String): File {
        val validNs = validateNamespace(namespace)
        return File(secretsDir, "$validNs$ENCRYPTED_EXT")
    }

    fun saveSecret(namespace: String, key: String, value: String) {
        require(key.isNotBlank()) { "Secret key must not be blank" }
        val normalized = SecretTokenValidator.normalizeOrNull(value)
        if (normalized == null) {
            clearSecret(namespace, key)
            return
        }

        synchronized(lock) {
            ensureSecretsDir()
            val masterKey = getOrCreateMasterKey()
            val current = readDecryptedMapLocked(namespace, masterKey).toMutableMap()
            current[key] = normalized
            writeEncryptedMapLocked(namespace, current, masterKey)
        }
    }

    fun getSecret(namespace: String, key: String): String? {
        if (key.isBlank()) return null
        return synchronized(lock) {
            val masterKey = readMasterKeyOrNull() ?: return@synchronized null
            readDecryptedMapLocked(namespace, masterKey)[key]?.takeIf { it.isNotBlank() }
        }
    }

    fun clearSecret(namespace: String, key: String) {
        if (key.isBlank()) return
        synchronized(lock) {
            val file = namespaceFile(namespace)
            if (!file.exists()) return@synchronized
            val masterKey = readMasterKeyOrNull() ?: run {
                runCatching { Files.deleteIfExists(file.toPath()) }
                return@synchronized
            }
            val current = readDecryptedMapLocked(namespace, masterKey).toMutableMap()
            if (current.remove(key) != null) {
                if (current.isEmpty()) {
                    runCatching { Files.deleteIfExists(file.toPath()) }
                } else {
                    writeEncryptedMapLocked(namespace, current, masterKey)
                }
            }
        }
    }

    fun clearNamespace(namespace: String) {
        synchronized(lock) {
            val file = namespaceFile(namespace)
            runCatching { Files.deleteIfExists(file.toPath()) }
        }
    }

    fun hasSecret(namespace: String, key: String): Boolean = getSecret(namespace, key) != null

    fun maskedSecret(namespace: String, key: String): String? =
        SecretTokenValidator.maskSecret(getSecret(namespace, key))

    fun listActiveSecrets(namespace: String): List<String> = synchronized(lock) {
        val masterKey = readMasterKeyOrNull() ?: return@synchronized emptyList()
        readDecryptedMapLocked(namespace, masterKey)
            .values
            .asSequence()
            .filter { it.isNotBlank() }
            .distinct()
            .sortedByDescending { it.length }
            .toList()
    }

    fun redactSecrets(
        namespace: String,
        text: String,
        includeUrlCreds: Boolean = true,
        includeApiKeyHeaders: Boolean = true,
        includeKnownTokenPatterns: Boolean = true,
        includeGitBasicAuthVariants: Boolean = false,
    ): String {
        if (text.isEmpty()) return text
        val activeSecrets = listActiveSecrets(namespace)
        val expandedSecrets = if (includeGitBasicAuthVariants && activeSecrets.isNotEmpty()) {
            buildList(activeSecrets.size * 2) {
                for (secret in activeSecrets) {
                    add(secret)
                    val credBytes = "x-access-token:$secret".toByteArray(Charsets.UTF_8)
                    val encoded = try {
                        Base64.getEncoder().encodeToString(credBytes)
                    } finally {
                        credBytes.fill(0)
                    }
                    if (encoded.isNotBlank()) {
                        add(encoded)
                    }
                }
            }
        } else {
            activeSecrets
        }

        var sanitized = SecretTokenValidator.redactSecrets(
            text = text,
            activeSecrets = expandedSecrets,
            includeUrlCreds = includeUrlCreds,
            includeApiKeyHeaders = includeApiKeyHeaders,
            includeKnownTokenPatterns = includeKnownTokenPatterns,
        )
        sanitized = BASIC_AUTH_TOKEN_REGEX.replace(sanitized, "$1${SecretTokenValidator.REDACTED_MARKER}")
        return sanitized
    }

    private fun readDecryptedMapLocked(namespace: String, masterKey: SecretKey): Map<String, String> {
        val file = namespaceFile(namespace)
        if (!file.exists() || !file.isFile || file.length() == 0L) {
            return emptyMap()
        }
        return runCatching {
            val rawText = file.readText(Charsets.UTF_8)
            if (rawText.isBlank()) return@runCatching emptyMap()
            val envelope = json.decodeFromString(EncryptedSecretEnvelope.serializer(), rawText)
            if (envelope.version != ENVELOPE_VERSION) return@runCatching emptyMap()

            val iv = Base64.getDecoder().decode(envelope.ivBase64)
            val ciphertext = Base64.getDecoder().decode(envelope.ciphertextBase64)
            if (iv.size != GCM_IV_LENGTH_BYTES || ciphertext.isEmpty()) {
                return@runCatching emptyMap()
            }

            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            val plainBytes = cipher.doFinal(ciphertext)
            try {
                val payloadJson = String(plainBytes, Charsets.UTF_8)
                json.decodeFromString(mapSerializer, payloadJson)
            } finally {
                plainBytes.fill(0)
            }
        }.getOrElse {
            emptyMap()
        }
    }

    private fun writeEncryptedMapLocked(
        namespace: String,
        values: Map<String, String>,
        masterKey: SecretKey,
    ) {
        val targetFile = namespaceFile(namespace)
        val iv = ByteArray(GCM_IV_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
        val payloadJson = json.encodeToString(mapSerializer, values)
        val plainBytes = payloadJson.toByteArray(Charsets.UTF_8)
        val ciphertext = try {
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, masterKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            cipher.doFinal(plainBytes)
        } finally {
            plainBytes.fill(0)
        }

        val envelope = EncryptedSecretEnvelope(
            version = ENVELOPE_VERSION,
            ivBase64 = Base64.getEncoder().encodeToString(iv),
            ciphertextBase64 = Base64.getEncoder().encodeToString(ciphertext),
        )
        val serializedEnvelope = json.encodeToString(EncryptedSecretEnvelope.serializer(), envelope)
        writeAtomicBytes(
            targetFile = targetFile,
            bytes = serializedEnvelope.toByteArray(Charsets.UTF_8),
        )
    }

    private fun getOrCreateMasterKey(): SecretKey {
        readMasterKeyOrNull()?.let { return it }

        ensureSecretsDir()
        val keyBytes = ByteArray(AES_KEY_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
        val encodedKey = Base64.getEncoder().encodeToString(keyBytes)
        return try {
            writeAtomicBytes(
                targetFile = masterKeyFile,
                bytes = encodedKey.toByteArray(Charsets.UTF_8),
            )
            SecretKeySpec(keyBytes, KEY_ALGORITHM)
        } finally {
            keyBytes.fill(0)
        }
    }

    private fun readMasterKeyOrNull(): SecretKey? {
        if (!masterKeyFile.exists() || !masterKeyFile.isFile || masterKeyFile.length() == 0L) {
            return null
        }
        return runCatching {
            val encoded = masterKeyFile.readText(Charsets.UTF_8).trim()
            if (encoded.isEmpty()) return@runCatching null
            val keyBytes = Base64.getDecoder().decode(encoded)
            try {
                if (keyBytes.size != AES_KEY_LENGTH_BYTES) {
                    return@runCatching null
                }
                SecretKeySpec(keyBytes, KEY_ALGORITHM)
            } finally {
                keyBytes.fill(0)
            }
        }.getOrNull()
    }

    private fun ensureSecretsDir() {
        if (!secretsDir.exists()) {
            Files.createDirectories(secretsDir.toPath())
        }
        applyOwnerOnlyPermissions(secretsDir.toPath(), isDirectory = true)
    }

    private fun writeAtomicBytes(targetFile: File, bytes: ByteArray) {
        val parent = targetFile.parentFile
        if (parent != null && !parent.exists()) {
            Files.createDirectories(parent.toPath())
            applyOwnerOnlyPermissions(parent.toPath(), isDirectory = true)
        }
        val tmpFile = File(parent ?: secretsDir, ".${targetFile.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            applyOwnerOnlyPermissions(tmpFile.toPath(), isDirectory = false)
            moveAtomically(tmpFile.toPath(), targetFile.toPath())
            applyOwnerOnlyPermissions(targetFile.toPath(), isDirectory = false)
        } catch (e: IOException) {
            tmpFile.delete()
            throw e
        } catch (e: RuntimeException) {
            tmpFile.delete()
            throw e
        }
    }

    private fun moveAtomically(source: Path, destination: Path) {
        try {
            Files.move(
                source,
                destination,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: IOException) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun applyOwnerOnlyPermissions(path: Path, isDirectory: Boolean) {
        runCatching {
            val views = FileSystems.getDefault().supportedFileAttributeViews()
            if ("posix" in views) {
                val mode = if (isDirectory) "rwx------" else "rw-------"
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode))
                return@runCatching
            }
            if ("acl" in views) {
                val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
                    ?: return@runCatching
                val owner = aclView.owner ?: Files.getOwner(path)
                val entryBuilder = AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(AclEntryPermission.entries.toSet())
                if (isDirectory) {
                    entryBuilder.setFlags(
                        AclEntryFlag.FILE_INHERIT,
                        AclEntryFlag.DIRECTORY_INHERIT,
                    )
                }
                aclView.acl = listOf(entryBuilder.build())
            }
        }
    }

    private fun validateNamespace(namespace: String): String {
        val trimmed = namespace.trim()
        require(trimmed.isNotEmpty() && NAMESPACE_REGEX.matches(trimmed)) {
            "Invalid secret namespace"
        }
        return trimmed
    }

    companion object {
        const val SECRETS_DIR_NAME = "secrets"
        const val MASTER_KEY_FILE_NAME = ".master.key"
        private const val ENCRYPTED_EXT = ".enc"
        private const val ENVELOPE_VERSION = 1
        private const val KEY_ALGORITHM = "AES"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val AES_KEY_LENGTH_BYTES = 32
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128

        private val NAMESPACE_REGEX = Regex("^[A-Za-z0-9._-]+$")
        private val BASIC_AUTH_TOKEN_REGEX = Regex("(?i)\\b(Basic\\s+)[A-Za-z0-9+/=]{6,}")
    }
}
