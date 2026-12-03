package com.cinchrt.shared.mcp

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonObject

/**
 * Supported Model Context Protocol (MCP) client transports.
 */
@Serializable
enum class McpTransportType {
    STREAMABLE_HTTP,
    LEGACY_SSE,
    TERMUX_STDIO
}

/**
 * Untrusted behavioral hint annotations advertised by an MCP server for a tool.
 *
 * These hints are surfaced strictly as informational UI metadata and never bypass HITL gating.
 */
@Serializable
data class McpToolAnnotations(
    val readOnlyHint: Boolean = false,
    val destructiveHint: Boolean = false,
    val idempotentHint: Boolean = false,
    val openWorldHint: Boolean = false
)

/**
 * Tool definition discovered from an MCP server via `tools/list`.
 */
@Serializable
data class McpDiscoveredTool(
    val remoteName: String,
    val description: String = "",
    val inputSchemaJson: String = "{}",
    val annotations: McpToolAnnotations = McpToolAnnotations()
)

/**
 * Per-tool user-controlled exposure and trust overrides for an MCP server.
 */
@Serializable
data class McpToolPolicy(
    val enabled: Boolean = true,
    val trustedReadOnly: Boolean = false
)

/**
 * Persisted configuration for a user-configured MCP server (excluding secret credentials).
 */
@Serializable
data class McpServerConfig(
    val id: String,
    val name: String,
    val slug: String,
    val transportType: McpTransportType,
    val enabled: Boolean = true,
    val endpointUrl: String? = null,
    val allowLocalhostHttp: Boolean = false,
    val authHeaderName: String? = null,
    val authHeaderPrefix: String = "Bearer ",
    val stdioCommand: String? = null,
    val stdioArgs: List<String> = emptyList(),
    val stdioWorkingDir: String = ".",
    val timeoutSec: Int = 30,
    val toolPolicies: Map<String, McpToolPolicy> = emptyMap(),
    val cachedTools: List<McpDiscoveredTool> = emptyList(),
    val lastSyncEpochMs: Long? = null,
    val lastError: String? = null
)

/**
 * Normalized content block returned by an MCP `tools/call` invocation.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("blockType")
sealed interface McpContentBlock {
    @Serializable
    @SerialName("text")
    data class Text(val text: String) : McpContentBlock

    @Serializable
    @SerialName("resource")
    data class Resource(
        val uri: String,
        val mimeType: String? = null,
        val text: String? = null
    ) : McpContentBlock

    @Serializable
    @SerialName("image")
    data class Image(
        val mimeType: String,
        val byteCount: Int? = null
    ) : McpContentBlock

    @Serializable
    @SerialName("other")
    data class Other(
        val type: String,
        val summary: String = ""
    ) : McpContentBlock
}

/**
 * Normalized output returned by [McpClientTransport.callTool].
 */
@Serializable
data class McpToolCallOutput(
    val text: String,
    val isError: Boolean = false,
    val contentBlocks: List<McpContentBlock> = emptyList()
)

/**
 * Transport abstraction for listing and invoking tools on an MCP server.
 */
interface McpClientTransport {
    suspend fun listTools(server: McpServerConfig): Result<List<McpDiscoveredTool>>
    suspend fun callTool(
        server: McpServerConfig,
        remoteToolName: String,
        arguments: JsonObject
    ): Result<McpToolCallOutput>
}

/**
 * Standardized error codes emitted by MCP validation, transport, and tool execution layers.
 */
object McpErrorCodes {
    const val OFFLINE = "OFFLINE"
    const val UNSAFE_ENDPOINT = "UNSAFE_ENDPOINT"
    const val MCP_PROTOCOL_ERROR = "MCP_PROTOCOL_ERROR"
    const val MCP_EXECUTION_FAILED = "MCP_EXECUTION_FAILED"
}

/**
 * Typed exception carrying a standardized [McpErrorCodes] code across transport and codec layers.
 */
class McpTransportException(
    val errorCode: String,
    override val message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Deterministic naming and collision-resolution utilities for MCP tools exposed in `ToolRegistry`.
 */
object McpToolNaming {
    const val MAX_SERVER_SLUG_LENGTH: Int = 32
    const val MAX_TOOL_SLUG_LENGTH: Int = 48

    private const val SERVER_FALLBACK = "server"
    private const val TOOL_FALLBACK = "tool"

    fun sanitizeServerSlug(raw: String): String =
        sanitizeSlug(raw = raw, maxLength = MAX_SERVER_SLUG_LENGTH, fallback = SERVER_FALLBACK)

    fun sanitizeToolSlug(raw: String): String =
        sanitizeSlug(raw = raw, maxLength = MAX_TOOL_SLUG_LENGTH, fallback = TOOL_FALLBACK)

    fun qualifiedName(serverSlug: String, toolSlug: String): String =
        "mcp__${serverSlug}__${toolSlug}"

    /**
     * Maps each `tool.remoteName` deterministically to a unique `mcp__<serverSlug>__<toolSlug>`
     * identifier, appending `_2`, `_3`, ... on slug collisions while keeping tool slugs bounded
     * within [MAX_TOOL_SLUG_LENGTH].
     */
    fun assignQualifiedNames(
        serverSlug: String,
        tools: List<McpDiscoveredTool>
    ): Map<String, String> {
        val cleanServerSlug = sanitizeServerSlug(serverSlug)
        val assigned = LinkedHashMap<String, String>(tools.size)
        val usedToolSlugs = HashSet<String>(tools.size)

        for (tool in tools) {
            if (tool.remoteName in assigned) continue
            val baseSlug = sanitizeToolSlug(tool.remoteName)
            var candidate = baseSlug
            if (candidate in usedToolSlugs) {
                var suffixCounter = 2
                while (true) {
                    val suffix = "_$suffixCounter"
                    val prefixLimit = (MAX_TOOL_SLUG_LENGTH - suffix.length).coerceAtLeast(1)
                    val trimmedPrefix = baseSlug.take(prefixLimit).trimEnd('_', '-')
                    val numbered = if (trimmedPrefix.isEmpty()) {
                        "$TOOL_FALLBACK$suffix"
                    } else {
                        "$trimmedPrefix$suffix"
                    }
                    if (numbered !in usedToolSlugs) {
                        candidate = numbered
                        break
                    }
                    suffixCounter++
                }
            }
            usedToolSlugs.add(candidate)
            assigned[tool.remoteName] = qualifiedName(cleanServerSlug, candidate)
        }
        return assigned
    }

    private fun sanitizeSlug(raw: String, maxLength: Int, fallback: String): String {
        val lowered = raw.trim().lowercase()
        val replaced = buildString(lowered.length) {
            var lastWasFallbackSeparator = false
            for (ch in lowered) {
                if (ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-') {
                    append(ch)
                    lastWasFallbackSeparator = false
                } else if (!lastWasFallbackSeparator) {
                    append('_')
                    lastWasFallbackSeparator = true
                }
            }
        }
        val trimmed = replaced.trim('_', '-')
        if (trimmed.isEmpty()) return fallback
        val bounded = if (trimmed.length <= maxLength) {
            trimmed
        } else {
            trimmed.substring(0, maxLength).trimEnd('_', '-')
        }
        return if (bounded.isEmpty()) fallback else bounded
    }
}
