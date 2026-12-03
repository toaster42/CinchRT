package com.cinchrt.shared.customtools

import com.cinchrt.shared.execution.CommandExecutionResult
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Supported JSON primitive types for user-defined Custom Tool parameters.
 */
@Serializable
enum class CustomToolParamType {
    STRING,
    INTEGER,
    NUMBER,
    BOOLEAN
}

/**
 * Typed parameter schema entry for a [CustomToolDefinition].
 */
@Serializable
data class CustomToolParameter(
    val name: String,
    val type: CustomToolParamType = CustomToolParamType.STRING,
    val description: String = "",
    val required: Boolean = true,
    val defaultValue: String? = null,
    val enumValues: List<String> = emptyList()
)

/**
 * Supported HTTP methods for [CustomToolBackend.HttpsWebhook].
 */
@Serializable
enum class CustomHttpMethod {
    GET,
    POST,
    PUT,
    DELETE
}

/**
 * Execution backend configuration for a user-defined Custom Tool.
 */
@Serializable
sealed interface CustomToolBackend {
    @Serializable
    @SerialName("termux_shell")
    data class TermuxShell(
        val executable: String,
        val argsTemplate: List<String> = emptyList(),
        val workingDir: String = ".",
        val timeoutSec: Int = 30
    ) : CustomToolBackend

    @Serializable
    @SerialName("https_webhook")
    data class HttpsWebhook(
        val urlTemplate: String,
        val method: CustomHttpMethod = CustomHttpMethod.GET,
        val headers: Map<String, String> = emptyMap(),
        val authHeaderName: String? = null,
        val authHeaderPrefix: String = "Bearer ",
        val bodyTemplateJson: String? = null,
        val timeoutSec: Int = 20,
        val maxResponseChars: Int = 4000
    ) : CustomToolBackend
}

/**
 * Persistent definition of a user-defined Custom Tool.
 */
@Serializable
data class CustomToolDefinition(
    val id: String = "",
    val name: String,
    val description: String = "",
    val enabled: Boolean = true,
    val trustedReadOnly: Boolean = false,
    val parameters: List<CustomToolParameter> = emptyList(),
    val backend: CustomToolBackend
)

/**
 * Versioned JSON bundle format used for safe import and export of Custom Tool definitions.
 */
@Serializable
data class CustomToolExportBundle(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val tools: List<CustomToolDefinition>
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
    }
}

/**
 * Safe, POSIX-quoted Termux command payload produced by [TermuxShellCommandRenderer].
 */
data class RenderedShellCommand(
    val shellCommand: String,
    val workingDir: String,
    val timeoutMs: Long,
    val envVars: Map<String, String>
)

/**
 * Safe, SSRF-validated HTTPS request payload produced by [HttpsWebhookRequestRenderer].
 */
data class RenderedWebhookRequest(
    val url: String,
    val method: CustomHttpMethod,
    val headers: Map<String, String>,
    val bodyJson: String?,
    val timeoutSec: Int,
    val maxResponseChars: Int
)

/**
 * Bounded HTTP response returned by [CustomWebhookExecutor].
 */
data class CustomWebhookResponse(
    val statusCode: Int,
    val body: String,
    val truncated: Boolean = false
)

/**
 * Platform-agnostic executor for rendered [CustomToolBackend.TermuxShell] commands.
 */
interface CustomShellExecutor {
    suspend fun execute(
        tool: CustomToolDefinition,
        backend: CustomToolBackend.TermuxShell,
        rendered: RenderedShellCommand
    ): Result<CommandExecutionResult>
}

/**
 * Platform-agnostic executor for rendered [CustomToolBackend.HttpsWebhook] requests.
 */
interface CustomWebhookExecutor {
    suspend fun execute(
        tool: CustomToolDefinition,
        backend: CustomToolBackend.HttpsWebhook,
        rendered: RenderedWebhookRequest
    ): Result<CustomWebhookResponse>
}

/**
 * Structured execution error carrying one of [CustomToolErrorCodes].
 */
class CustomToolExecutionException(
    val errorCode: String,
    override val message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

/**
 * Deterministic naming and collision-resolution helpers for `custom__<slug>` tool names.
 */
object CustomToolNaming {
    const val MAX_SLUG_LENGTH: Int = 48
    const val QUALIFIED_PREFIX: String = "custom__"

    private val validSlugRegex = Regex("^[a-z0-9][a-z0-9_-]{0,47}$")
    private val disallowedSlugCharsRegex = Regex("[^a-z0-9_-]+")

    /**
     * Sanitizes [rawName] into a deterministic slug matching `^[a-z0-9][a-z0-9_-]{0,47}$`.
     */
    fun sanitizeToolSlug(rawName: String): String {
        val lowered = rawName.trim().lowercase()
        val replaced = disallowedSlugCharsRegex.replace(lowered, "_")
        val trimmed = replaced.trim('_', '-')
        val candidate = trimmed.take(MAX_SLUG_LENGTH).trimEnd('_', '-')
        return if (candidate.isNotEmpty() && validSlugRegex.matches(candidate)) {
            candidate
        } else {
            "tool"
        }
    }

    /**
     * Formats a sanitized [toolSlug] into its qualified registry name `custom__<slug>`.
     */
    fun qualifiedName(toolSlug: String): String {
        val normalized = if (validSlugRegex.matches(toolSlug)) {
            toolSlug
        } else {
            sanitizeToolSlug(toolSlug)
        }
        return "$QUALIFIED_PREFIX$normalized"
    }

    /**
     * Assigns deterministic, collision-free `custom__<slug>` names for [tools], keyed by `tool.id`,
     * appending `_2`, `_3`, ... suffixes on slug collisions.
     */
    fun assignQualifiedNames(tools: List<CustomToolDefinition>): Map<String, String> {
        val usedSlugs = HashSet<String>(tools.size)
        val result = LinkedHashMap<String, String>(tools.size)

        for (tool in tools) {
            val baseSlug = sanitizeToolSlug(tool.name)
            var candidate = baseSlug
            var suffixIndex = 2
            while (!usedSlugs.add(candidate)) {
                val suffix = "_$suffixIndex"
                val maxBaseLen = (MAX_SLUG_LENGTH - suffix.length).coerceAtLeast(1)
                val prefix = baseSlug.take(maxBaseLen).trimEnd('_', '-').ifEmpty { "t" }
                candidate = "$prefix$suffix"
                suffixIndex++
            }
            result[tool.id] = qualifiedName(candidate)
        }

        return result
    }
}

/**
 * Standardized error codes returned by Custom Tools.
 */
object CustomToolErrorCodes {
    const val OFFLINE = "OFFLINE"
    const val INVALID_ARGUMENTS = "INVALID_ARGUMENTS"
    const val UNSAFE_URL = "UNSAFE_URL"
    const val TERMUX_WORKSPACE_REQUIRED = "TERMUX_WORKSPACE_REQUIRED"
    const val COMMAND_FAILED = "COMMAND_FAILED"
    const val WEBHOOK_FAILED = "WEBHOOK_FAILED"
}
