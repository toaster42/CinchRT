package com.cinchrt.app.tools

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
