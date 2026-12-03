package com.cinchrt.shared.mcp

import com.cinchrt.shared.agent.JsonSchemaPromptFormatter
import com.cinchrt.shared.agent.ToolRiskTier
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.McpToolDisplayMetadata
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolSource
import com.cinchrt.shared.web.NetworkConnectivityProvider
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

/**
 * Adapts a discovered MCP server tool into an [AgentTool] for `ToolRegistry` dispatch.
 */
class McpToolAdapter(
    override val name: String,
    private val server: McpServerConfig,
    private val tool: McpDiscoveredTool,
    private val policy: McpToolPolicy,
    private val transport: McpClientTransport,
    private val connectivityProvider: NetworkConnectivityProvider? = null
) : AgentTool {

    override val description: String =
        tool.description.ifBlank { "MCP tool ${tool.remoteName} (${server.name})" }

    override val parameterSchemaSummary: String =
        JsonSchemaPromptFormatter.summarizeJsonSchemaString(
            schemaJson = tool.inputSchemaJson,
            maxChars = JsonSchemaPromptFormatter.DEFAULT_MAX_SCHEMA_CHARS
        )

    override val source: ToolSource = ToolSource.MCP

    override val requiresNetwork: Boolean = when (server.transportType) {
        McpTransportType.TERMUX_STDIO -> false
        McpTransportType.STREAMABLE_HTTP,
        McpTransportType.LEGACY_SSE -> {
            val validated = McpEndpointValidator
                .validate(server.endpointUrl.orEmpty(), server.allowLocalhostHttp)
                .getOrNull()
            validated?.isLocalhost != true
        }
    }

    override val riskTierOverride: ToolRiskTier =
        if (policy.trustedReadOnly) ToolRiskTier.READ_ONLY else ToolRiskTier.MCP_EXTERNAL

    override val mcpMetadata: McpToolDisplayMetadata = McpToolDisplayMetadata(
        serverId = server.id,
        serverName = server.name,
        remoteToolName = tool.remoteName,
        readOnlyHint = tool.annotations.readOnlyHint,
        destructiveHint = tool.annotations.destructiveHint
    )

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        if (requiresNetwork && connectivityProvider?.isOnline() == false) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "Device is offline; MCP tool '$name' requires a network connection.",
                errorCode = McpErrorCodes.OFFLINE,
                metadata = baseMetadata()
            )
        }

        val callResult = try {
            transport.callTool(server, tool.remoteName, arguments)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val errorCode = (e as? McpTransportException)?.errorCode
                ?: McpErrorCodes.MCP_EXECUTION_FAILED
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = e.message?.takeIf { it.isNotBlank() }
                    ?: "MCP tool '${tool.remoteName}' failed on server '${server.name}'.",
                errorCode = errorCode,
                metadata = baseMetadata()
            )
        }

        return callResult.fold(
            onSuccess = { output ->
                if (output.isError) {
                    ToolExecutionResult(
                        toolName = name,
                        success = false,
                        output = output.text.ifBlank {
                            "MCP tool '${tool.remoteName}' returned an error."
                        },
                        errorCode = McpErrorCodes.MCP_EXECUTION_FAILED,
                        metadata = baseMetadata() + ("isError" to "true")
                    )
                } else {
                    ToolExecutionResult(
                        toolName = name,
                        success = true,
                        output = output.text,
                        metadata = baseMetadata()
                    )
                }
            },
            onFailure = { error ->
                val errorCode = (error as? McpTransportException)?.errorCode
                    ?: McpErrorCodes.MCP_EXECUTION_FAILED
                ToolExecutionResult(
                    toolName = name,
                    success = false,
                    output = error.message?.takeIf { it.isNotBlank() }
                        ?: "MCP tool '${tool.remoteName}' failed on server '${server.name}'.",
                    errorCode = errorCode,
                    metadata = baseMetadata()
                )
            }
        )
    }

    private fun baseMetadata(): Map<String, String> = mapOf(
        "serverId" to server.id,
        "serverName" to server.name,
        "remoteToolName" to tool.remoteName,
        "transport" to server.transportType.name
    )
}
