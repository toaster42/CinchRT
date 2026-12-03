package com.cinchrt.shared.tools

import com.cinchrt.shared.agent.ToolRiskTier
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Origin category of an [AgentTool] registered in [ToolRegistry].
 */
@Serializable
enum class ToolSource {
    BUILT_IN,
    MCP,
    CUSTOM
}

/**
 * Informational display metadata attached to MCP-backed tools.
 *
 * Note: [readOnlyHint] and [destructiveHint] come from untrusted remote server annotations
 * and never bypass HITL gating unless explicitly trusted by the user.
 */
@Serializable
data class McpToolDisplayMetadata(
    val serverId: String,
    val serverName: String,
    val remoteToolName: String,
    val readOnlyHint: Boolean = false,
    val destructiveHint: Boolean = false
)

/**
 * Structured result returned by an [AgentTool] invocation via [ToolRegistry].
 */
@Serializable
data class ToolExecutionResult(
    val toolName: String,
    val success: Boolean,
    val output: String,
    val errorCode: String? = null,
    val metadata: Map<String, String> = emptyMap()
)

/**
 * Contract for a deterministic, schema-validated coding tool invocable with JSON arguments.
 */
interface AgentTool {
    val name: String
    val description: String
    val parameterSchemaSummary: String? get() = null
    val source: ToolSource get() = ToolSource.BUILT_IN
    val requiresNetwork: Boolean get() = false
    val riskTierOverride: ToolRiskTier? get() = null
    val mcpMetadata: McpToolDisplayMetadata? get() = null
    suspend fun execute(arguments: JsonObject): ToolExecutionResult
}

/**
 * Registry and safe dispatcher for [AgentTool] implementations.
 *
 * Unknown tools return `errorCode = "UNKNOWN_TOOL"`, and unexpected non-cancellation exceptions
 * are caught and surfaced as `errorCode = "TOOL_EXECUTION_FAILED"`.
 */
class ToolRegistry(tools: List<AgentTool>) {
    private val toolsByName: Map<String, AgentTool> = linkedMapOf<String, AgentTool>().apply {
        for (tool in tools) {
            put(tool.name, tool)
        }
    }

    fun listToolNames(): List<String> = toolsByName.keys.toList()

    fun listTools(): List<AgentTool> = toolsByName.values.toList()

    fun getTool(toolName: String): AgentTool? = toolsByName[toolName]

    suspend fun invoke(
        toolName: String,
        arguments: JsonObject = JsonObject(emptyMap())
    ): ToolExecutionResult {
        val tool = toolsByName[toolName]
            ?: return ToolExecutionResult(
                toolName = toolName,
                success = false,
                output = "Unknown tool: '$toolName'",
                errorCode = ToolErrorCodes.UNKNOWN_TOOL
            )

        return try {
            tool.execute(arguments)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            ToolExecutionResult(
                toolName = toolName,
                success = false,
                output = e.message?.takeIf { it.isNotBlank() } ?: "Tool '$toolName' failed unexpectedly",
                errorCode = ToolErrorCodes.TOOL_EXECUTION_FAILED
            )
        }
    }
}

internal object ToolErrorCodes {
    const val UNKNOWN_TOOL = "UNKNOWN_TOOL"
    const val TOOL_EXECUTION_FAILED = "TOOL_EXECUTION_FAILED"
    const val INVALID_ARGUMENTS = "INVALID_ARGUMENTS"
    const val WORKSPACE_REQUIRED = "WORKSPACE_REQUIRED"
    const val TERMUX_WORKSPACE_REQUIRED = "TERMUX_WORKSPACE_REQUIRED"
    const val BINARY_FILE = "BINARY_FILE"
    const val FILE_TOO_LARGE = "FILE_TOO_LARGE"
    const val FILE_NOT_FOUND = "FILE_NOT_FOUND"
    const val READ_FAILED = "READ_FAILED"
    const val LIST_FAILED = "LIST_FAILED"
    const val SEARCH_FAILED = "SEARCH_FAILED"
    const val PATCH_CONFLICT = "PATCH_CONFLICT"
    const val WRITE_FAILED = "WRITE_FAILED"
    const val COMMAND_TIMED_OUT = "COMMAND_TIMED_OUT"
    const val COMMAND_BRIDGE_ERROR = "COMMAND_BRIDGE_ERROR"
    const val COMMAND_FAILED = "COMMAND_FAILED"
    const val GIT_STATUS_FAILED = "GIT_STATUS_FAILED"
    const val GIT_DIFF_FAILED = "GIT_DIFF_FAILED"
    const val OFFLINE = "OFFLINE"
}

internal class InvalidToolArgumentsException(message: String) : IllegalArgumentException(message)

/**
 * Strict JSON primitive argument extractors that never coerce string values to numbers or booleans.
 */
internal object ToolArguments {
    fun requiredNonBlankString(arguments: JsonObject, key: String): String {
        val value = requiredString(arguments, key)
        if (value.isBlank()) {
            throw InvalidToolArgumentsException("Argument '$key' must not be blank")
        }
        return value
    }

    fun requiredString(arguments: JsonObject, key: String): String {
        val element = arguments[key]
            ?: throw InvalidToolArgumentsException("Missing required string argument '$key'")
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive is JsonNull || !primitive.isString) {
            throw InvalidToolArgumentsException("Argument '$key' must be a JSON string")
        }
        return primitive.content
    }

    fun optionalString(arguments: JsonObject, key: String, default: String? = null): String? {
        val element = arguments[key] ?: return default
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive is JsonNull || !primitive.isString) {
            throw InvalidToolArgumentsException("Argument '$key' must be a JSON string")
        }
        return primitive.content
    }

    fun optionalInt(
        arguments: JsonObject,
        key: String,
        default: Int,
        min: Int = Int.MIN_VALUE,
        max: Int = Int.MAX_VALUE
    ): Int {
        val element = arguments[key] ?: return default
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive is JsonNull || primitive.isString) {
            throw InvalidToolArgumentsException("Argument '$key' must be a JSON integer")
        }
        val intValue = primitive.intOrNull
            ?: throw InvalidToolArgumentsException("Argument '$key' must be a valid 32-bit JSON integer")
        if (intValue < min || intValue > max) {
            throw InvalidToolArgumentsException("Argument '$key' must be in range $min..$max (got $intValue)")
        }
        return intValue
    }

    fun optionalBoolean(arguments: JsonObject, key: String, default: Boolean): Boolean {
        val element = arguments[key] ?: return default
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive is JsonNull || primitive.isString) {
            throw InvalidToolArgumentsException("Argument '$key' must be a JSON boolean")
        }
        return primitive.booleanOrNull
            ?: throw InvalidToolArgumentsException("Argument '$key' must be a JSON boolean")
    }
}

internal inline fun runToolWithValidation(
    toolName: String,
    block: () -> ToolExecutionResult
): ToolExecutionResult {
    return try {
        block()
    } catch (e: InvalidToolArgumentsException) {
        ToolExecutionResult(
            toolName = toolName,
            success = false,
            output = e.message ?: "Invalid tool arguments",
            errorCode = ToolErrorCodes.INVALID_ARGUMENTS
        )
    }
}
