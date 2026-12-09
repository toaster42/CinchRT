package com.cinchrt.app.tools

import com.cinchrt.app.models.SecretTokenValidator

/**
 * Pure-JVM in-memory [ToolSecretStore] for unit tests without Robolectric/AndroidKeyStore.
 */
class InMemoryToolSecretStore : ToolSecretStore {
    private val secrets = LinkedHashMap<String, String>()
    private val lock = Any()

    override fun saveSecret(secretId: String, value: String) {
        require(secretId.isNotBlank()) { "Secret ID must not be blank." }
        val normalized = SecretTokenValidator.normalizeOrNull(
            rawToken = value,
            invalidMessage = "Tool secret must contain only printable non-whitespace ASCII characters.",
        )
        synchronized(lock) {
            if (normalized == null) {
                secrets.remove(secretId)
            } else {
                secrets[secretId] = normalized
            }
        }
    }

    override fun getSecret(secretId: String): String? {
        require(secretId.isNotBlank()) { "Secret ID must not be blank." }
        return synchronized(lock) { secrets[secretId] }
    }

    override fun clearSecret(secretId: String) {
        require(secretId.isNotBlank()) { "Secret ID must not be blank." }
        synchronized(lock) {
            secrets.remove(secretId)
        }
    }

    override fun hasSecret(secretId: String): Boolean = getSecret(secretId) != null

    override fun maskedSecret(secretId: String): String? =
        SecretTokenValidator.maskSecret(getSecret(secretId))

    override fun redactSecrets(text: String): String {
        val activeSecrets = synchronized(lock) { secrets.values.toList() }
        return SecretTokenValidator.redactSecrets(
            text = text,
            activeSecrets = activeSecrets,
            includeUrlCreds = false,
            includeApiKeyHeaders = true,
            includeKnownTokenPatterns = false,
        )
    }
}
