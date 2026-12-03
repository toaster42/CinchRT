package com.cinchrt.shared.customtools

import kotlinx.serialization.json.Json

/**
 * Versioned JSON codec for exporting and importing [CustomToolDefinition] bundles safely.
 *
 * Exports strip any potentially sensitive header entries (such as `Authorization`, `X-API-Key`,
 * `X-Subscription-Token`, or `authHeaderName`). Imports validate `schemaVersion`, parameter
 * schemas, and backend safety rules, and unconditionally force `trustedReadOnly = false`.
 */
object CustomToolBundleCodec {
    private val exportJsonFormat = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    private val importJsonFormat = Json {
        ignoreUnknownKeys = true
    }

    private val sensitiveHeaderNames = setOf(
        "authorization",
        "proxy-authorization",
        "x-api-key",
        "api-key",
        "x-subscription-token",
        "x-auth-token",
        "x-access-token",
        "cookie",
        "set-cookie"
    )

    private val sensitiveHeaderSubstrings = listOf(
        "secret",
        "token",
        "password",
        "api-key",
        "apikey"
    )

    /**
     * Serializes [tools] as a versioned [CustomToolExportBundle] JSON string while stripping
     * sensitive headers from any [CustomToolBackend.HttpsWebhook] backends.
     */
    fun exportJson(tools: List<CustomToolDefinition>): String {
        val sanitizedTools = tools.map { tool ->
            when (val backend = tool.backend) {
                is CustomToolBackend.TermuxShell -> tool
                is CustomToolBackend.HttpsWebhook -> tool.copy(
                    backend = backend.copy(headers = stripSensitiveHeaders(backend))
                )
            }
        }
        return exportJsonFormat.encodeToString(
            CustomToolExportBundle.serializer(),
            CustomToolExportBundle(
                schemaVersion = CustomToolExportBundle.CURRENT_SCHEMA_VERSION,
                tools = sanitizedTools
            )
        )
    }

    /**
     * Parses and strictly validates [rawJson] into a list of [CustomToolDefinition]s,
     * generating deterministic IDs if missing and forcing `trustedReadOnly = false` on all
     * imported tools.
     */
    fun importJson(rawJson: String): Result<List<CustomToolDefinition>> = runCatching {
        require(rawJson.isNotBlank()) {
            "Custom tool bundle JSON must not be blank"
        }

        val bundle = importJsonFormat.decodeFromString(
            CustomToolExportBundle.serializer(),
            rawJson
        )
        require(bundle.schemaVersion == CustomToolExportBundle.CURRENT_SCHEMA_VERSION) {
            "Unsupported custom tool bundle schemaVersion ${bundle.schemaVersion}; expected ${CustomToolExportBundle.CURRENT_SCHEMA_VERSION}"
        }
        require(bundle.tools.isNotEmpty()) {
            "Custom tool bundle must contain at least one tool"
        }

        val seenIds = HashSet<String>(bundle.tools.size)
        val imported = ArrayList<CustomToolDefinition>(bundle.tools.size)

        for ((index, tool) in bundle.tools.withIndex()) {
            val trimmedName = tool.name.trim()
            require(trimmedName.isNotEmpty()) {
                "Imported tool at index $index must have a non-blank name"
            }

            CustomToolParameterValidator.validateSchema(tool.parameters).getOrThrow()

            val sanitizedBackend = when (val backend = tool.backend) {
                is CustomToolBackend.TermuxShell -> {
                    TermuxShellCommandRenderer.validateBackend(tool.parameters, backend).getOrThrow()
                    backend
                }
                is CustomToolBackend.HttpsWebhook -> {
                    HttpsWebhookRequestRenderer.validateBackend(tool.parameters, backend).getOrThrow()
                    backend
                }
            }

            val resolvedId = tool.id.trim().ifEmpty {
                "custom_${CustomToolNaming.sanitizeToolSlug(trimmedName)}_${index + 1}"
            }
            require(seenIds.add(resolvedId)) {
                "Duplicate custom tool id '$resolvedId' in import bundle"
            }

            imported.add(
                tool.copy(
                    id = resolvedId,
                    name = trimmedName,
                    trustedReadOnly = false,
                    backend = sanitizedBackend
                )
            )
        }

        imported
    }

    private fun stripSensitiveHeaders(backend: CustomToolBackend.HttpsWebhook): Map<String, String> {
        val authHeaderLower = backend.authHeaderName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val filtered = LinkedHashMap<String, String>(backend.headers.size)
        for ((key, value) in backend.headers) {
            val lowerKey = key.trim().lowercase()
            val isSensitive = lowerKey in sensitiveHeaderNames ||
                (authHeaderLower != null && lowerKey == authHeaderLower) ||
                sensitiveHeaderSubstrings.any { it in lowerKey }
            if (!isSensitive) {
                filtered[key] = value
            }
        }
        return filtered
    }
}
