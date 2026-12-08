package com.cinchrt.desktop.storage

import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.models.SecretTokenValidator
import com.cinchrt.app.tools.ToolSecretStore
import com.cinchrt.app.web.WebSearchTokenStore
import com.cinchrt.app.workspace.GitTokenStore

/**
 * Desktop [HfTokenStore] backed by [DesktopEncryptedSecretVault].
 */
class DesktopHfTokenStore(
    private val vault: DesktopEncryptedSecretVault,
) : HfTokenStore {

    override fun saveToken(token: String) {
        val normalized = SecretTokenValidator.normalizeOrNull(token, INVALID_TOKEN_MESSAGE)
        if (normalized == null) {
            clearToken()
        } else {
            vault.saveSecret(NAMESPACE, KEY_TOKEN, normalized)
        }
    }

    override fun getToken(): String? = vault.getSecret(NAMESPACE, KEY_TOKEN)

    override fun clearToken() {
        vault.clearSecret(NAMESPACE, KEY_TOKEN)
    }

    override fun hasToken(): Boolean = vault.hasSecret(NAMESPACE, KEY_TOKEN)

    override fun redactSecrets(text: String): String =
        vault.redactSecrets(
            namespace = NAMESPACE,
            text = text,
            includeUrlCreds = true,
            includeApiKeyHeaders = true,
            includeKnownTokenPatterns = true,
        )

    companion object {
        const val NAMESPACE = "hf_token"
        private const val KEY_TOKEN = "token"
        private const val INVALID_TOKEN_MESSAGE =
            "Hugging Face token must contain only printable non-whitespace ASCII characters."
    }
}

/**
 * Desktop [GitTokenStore] backed by [DesktopEncryptedSecretVault].
 */
class DesktopGitTokenStore(
    private val vault: DesktopEncryptedSecretVault,
) : GitTokenStore {

    override fun saveToken(token: String) {
        val normalized = SecretTokenValidator.normalizeOrNull(token, INVALID_TOKEN_MESSAGE)
        if (normalized == null) {
            clearToken()
        } else {
            vault.saveSecret(NAMESPACE, KEY_TOKEN, normalized)
        }
    }

    override fun getToken(): String? = vault.getSecret(NAMESPACE, KEY_TOKEN)

    override fun clearToken() {
        vault.clearSecret(NAMESPACE, KEY_TOKEN)
    }

    override fun hasToken(): Boolean = vault.hasSecret(NAMESPACE, KEY_TOKEN)

    override fun redactSecrets(text: String): String =
        vault.redactSecrets(
            namespace = NAMESPACE,
            text = text,
            includeUrlCreds = true,
            includeApiKeyHeaders = true,
            includeKnownTokenPatterns = true,
            includeGitBasicAuthVariants = true,
        )

    companion object {
        const val NAMESPACE = "git_token"
        private const val KEY_TOKEN = "token"
        private const val INVALID_TOKEN_MESSAGE =
            "Git token must contain only printable non-whitespace ASCII characters."
    }
}

/**
 * Desktop [WebSearchTokenStore] backed by [DesktopEncryptedSecretVault].
 */
class DesktopWebSearchTokenStore(
    private val vault: DesktopEncryptedSecretVault,
) : WebSearchTokenStore {

    override fun saveToken(token: String) {
        val normalized = SecretTokenValidator.normalizeOrNull(token, INVALID_TOKEN_MESSAGE)
        if (normalized == null) {
            clearToken()
        } else {
            vault.saveSecret(NAMESPACE, KEY_TOKEN, normalized)
        }
    }

    override fun getToken(): String? = vault.getSecret(NAMESPACE, KEY_TOKEN)

    override fun clearToken() {
        vault.clearSecret(NAMESPACE, KEY_TOKEN)
    }

    override fun hasToken(): Boolean = vault.hasSecret(NAMESPACE, KEY_TOKEN)

    override fun redactSecrets(text: String): String =
        vault.redactSecrets(
            namespace = NAMESPACE,
            text = text,
            includeUrlCreds = true,
            includeApiKeyHeaders = true,
            includeKnownTokenPatterns = true,
        )

    companion object {
        const val NAMESPACE = "web_search_token"
        private const val KEY_TOKEN = "token"
        private const val INVALID_TOKEN_MESSAGE =
            "Web search API key must contain only printable non-whitespace ASCII characters."
    }
}

/**
 * Desktop [ToolSecretStore] backed by [DesktopEncryptedSecretVault] for MCP server and
 * custom tool credentials.
 */
class DesktopToolSecretStore(
    private val vault: DesktopEncryptedSecretVault,
) : ToolSecretStore {

    override fun saveSecret(secretId: String, value: String) {
        require(secretId.isNotBlank()) { INVALID_SECRET_ID_MESSAGE }
        val normalized = SecretTokenValidator.normalizeOrNull(value, INVALID_SECRET_MESSAGE)
        if (normalized == null) {
            clearSecret(secretId)
        } else {
            vault.saveSecret(NAMESPACE, secretId, normalized)
        }
    }

    override fun getSecret(secretId: String): String? {
        if (secretId.isBlank()) return null
        return vault.getSecret(NAMESPACE, secretId)
    }

    override fun clearSecret(secretId: String) {
        if (secretId.isBlank()) return
        vault.clearSecret(NAMESPACE, secretId)
    }

    override fun hasSecret(secretId: String): Boolean {
        if (secretId.isBlank()) return false
        return vault.hasSecret(NAMESPACE, secretId)
    }

    override fun maskedSecret(secretId: String): String? {
        if (secretId.isBlank()) return null
        return vault.maskedSecret(NAMESPACE, secretId)
    }

    override fun redactSecrets(text: String): String =
        vault.redactSecrets(
            namespace = NAMESPACE,
            text = text,
            includeUrlCreds = true,
            includeApiKeyHeaders = true,
            includeKnownTokenPatterns = true,
        )

    companion object {
        const val NAMESPACE = "tool_secrets"
        private const val INVALID_SECRET_ID_MESSAGE = "Secret ID must not be blank."
        private const val INVALID_SECRET_MESSAGE =
            "Tool secret must contain only printable non-whitespace ASCII characters."
    }
}
