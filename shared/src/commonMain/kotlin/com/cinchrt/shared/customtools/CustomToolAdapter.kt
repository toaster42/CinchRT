package com.cinchrt.shared.customtools

import com.cinchrt.shared.agent.JsonSchemaPromptFormatter
import com.cinchrt.shared.agent.ToolRiskTier
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolSource
import com.cinchrt.shared.web.NetworkConnectivityProvider
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Adapts a [CustomToolDefinition] into an [AgentTool] with strict parameter validation,
 * safe Termux/HTTPS rendering, offline connectivity gating, and HITL risk tier mapping.
 */
class CustomToolAdapter(
    val definition: CustomToolDefinition,
    override val name: String = CustomToolNaming.qualifiedName(
        CustomToolNaming.sanitizeToolSlug(definition.name)
    ),
    private val shellExecutor: CustomShellExecutor? = null,
    private val webhookExecutor: CustomWebhookExecutor? = null,
    private val connectivityProvider: NetworkConnectivityProvider? = null
) : AgentTool {

    override val description: String = definition.description.ifBlank { definition.name }

    override val source: ToolSource = ToolSource.CUSTOM

    override val requiresNetwork: Boolean = definition.backend is CustomToolBackend.HttpsWebhook

    override val riskTierOverride: ToolRiskTier =
        if (definition.trustedReadOnly) ToolRiskTier.READ_ONLY else ToolRiskTier.CUSTOM_TOOL

    override val parameterSchemaSummary: String = buildSchemaSummary(definition.parameters)

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        if (requiresNetwork && connectivityProvider?.isOnline() == false) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "Device is offline; custom tool '$name' requires a network connection.",
                errorCode = CustomToolErrorCodes.OFFLINE
            )
        }

        val validatedArgs = CustomToolParameterValidator
            .validateInvocation(definition.parameters, arguments)
            .getOrElse { err ->
                return ToolExecutionResult(
                    toolName = name,
                    success = false,
                    output = err.message ?: "Invalid arguments for custom tool '$name'",
                    errorCode = CustomToolErrorCodes.INVALID_ARGUMENTS
                )
            }

        return when (val backend = definition.backend) {
            is CustomToolBackend.TermuxShell -> executeTermuxShell(backend, validatedArgs)
            is CustomToolBackend.HttpsWebhook -> executeHttpsWebhook(backend, validatedArgs)
        }
    }

    private suspend fun executeTermuxShell(
        backend: CustomToolBackend.TermuxShell,
        validatedArgs: Map<String, JsonPrimitive>
    ): ToolExecutionResult {
        val rendered = TermuxShellCommandRenderer
            .render(definition.parameters, backend, validatedArgs)
            .getOrElse { err ->
                return ToolExecutionResult(
                    toolName = name,
                    success = false,
                    output = err.message ?: "Failed to render Termux command for '$name'",
                    errorCode = (err as? CustomToolExecutionException)?.errorCode
                        ?: CustomToolErrorCodes.INVALID_ARGUMENTS
                )
            }

        val executor = shellExecutor
            ?: return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "Termux workspace and shell executor are required to run '$name'.",
                errorCode = CustomToolErrorCodes.TERMUX_WORKSPACE_REQUIRED
            )

        val execResult = try {
            executor.execute(definition, backend, rendered).getOrElse { err ->
                return ToolExecutionResult(
                    toolName = name,
                    success = false,
                    output = err.message?.takeIf { it.isNotBlank() }
                        ?: "Custom Termux tool '$name' failed",
                    errorCode = (err as? CustomToolExecutionException)?.errorCode
                        ?: CustomToolErrorCodes.COMMAND_FAILED,
                    metadata = mapOf("workingDir" to rendered.workingDir)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = e.message?.takeIf { it.isNotBlank() }
                    ?: "Custom Termux tool '$name' failed",
                errorCode = (e as? CustomToolExecutionException)?.errorCode
                    ?: CustomToolErrorCodes.COMMAND_FAILED,
                metadata = mapOf("workingDir" to rendered.workingDir)
            )
        }

        return formatShellResult(execResult, rendered.workingDir)
    }

    private suspend fun executeHttpsWebhook(
        backend: CustomToolBackend.HttpsWebhook,
        validatedArgs: Map<String, JsonPrimitive>
    ): ToolExecutionResult {
        val rendered = HttpsWebhookRequestRenderer
            .render(definition.parameters, backend, validatedArgs)
            .getOrElse { err ->
                return ToolExecutionResult(
                    toolName = name,
                    success = false,
                    output = err.message ?: "Failed to render HTTPS webhook request for '$name'",
                    errorCode = (err as? CustomToolExecutionException)?.errorCode
                        ?: CustomToolErrorCodes.INVALID_ARGUMENTS
                )
            }

        val executor = webhookExecutor
            ?: return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "HTTPS webhook executor is not configured for '$name'.",
                errorCode = CustomToolErrorCodes.WEBHOOK_FAILED
            )

        val response = try {
            executor.execute(definition, backend, rendered).getOrElse { err ->
                return ToolExecutionResult(
                    toolName = name,
                    success = false,
                    output = err.message?.takeIf { it.isNotBlank() }
                        ?: "Custom webhook tool '$name' failed",
                    errorCode = (err as? CustomToolExecutionException)?.errorCode
                        ?: CustomToolErrorCodes.WEBHOOK_FAILED,
                    metadata = mapOf("method" to rendered.method.name)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = e.message?.takeIf { it.isNotBlank() }
                    ?: "Custom webhook tool '$name' failed",
                errorCode = (e as? CustomToolExecutionException)?.errorCode
                    ?: CustomToolErrorCodes.WEBHOOK_FAILED,
                metadata = mapOf("method" to rendered.method.name)
            )
        }

        val isHttpSuccess = response.statusCode in 200..299
        val output = buildString {
            append("HTTP ").append(response.statusCode)
            if (response.truncated) {
                append(" (truncated)")
            }
            if (response.body.isNotEmpty()) {
                append('\n').append(response.body)
            }
        }

        return ToolExecutionResult(
            toolName = name,
            success = isHttpSuccess,
            output = output,
            errorCode = if (isHttpSuccess) null else CustomToolErrorCodes.WEBHOOK_FAILED,
            metadata = mapOf(
                "statusCode" to response.statusCode.toString(),
                "truncated" to response.truncated.toString(),
                "method" to rendered.method.name
            )
        )
    }

    private fun formatShellResult(
        execResult: CommandExecutionResult,
        workingDir: String
    ): ToolExecutionResult {
        val output = buildString {
            append("exitCode=").append(execResult.exitCode)
            if (execResult.timedOut) {
                append(" (TIMED OUT after ").append(execResult.durationMs).append("ms)")
            }
            if (execResult.internalErrorCode != -1) {
                append("\nbridgeError=").append(execResult.internalErrorCode)
                if (!execResult.internalErrorMessage.isNullOrBlank()) {
                    append(": ").append(execResult.internalErrorMessage)
                }
            }
            if (execResult.stdout.isNotEmpty()) {
                append("\n--- stdout")
                if (execResult.stdoutTruncated) {
                    append(" (truncated from ${execResult.stdoutOriginalLength} chars)")
                }
                append(" ---\n").append(execResult.stdout)
            }
            if (execResult.stderr.isNotEmpty()) {
                append("\n--- stderr")
                if (execResult.stderrTruncated) {
                    append(" (truncated from ${execResult.stderrOriginalLength} chars)")
                }
                append(" ---\n").append(execResult.stderr)
            }
        }

        val metadata = buildMap {
            put("workingDir", workingDir)
            put("exitCode", execResult.exitCode.toString())
            put("timedOut", execResult.timedOut.toString())
            put("durationMs", execResult.durationMs.toString())
        }

        return ToolExecutionResult(
            toolName = name,
            success = execResult.succeeded,
            output = output,
            errorCode = if (execResult.succeeded) null else CustomToolErrorCodes.COMMAND_FAILED,
            metadata = metadata
        )
    }

    private fun buildSchemaSummary(parameters: List<CustomToolParameter>): String {
        val schemaJson = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                for (param in parameters) {
                    put(param.name, buildJsonObject {
                        put(
                            "type",
                            when (param.type) {
                                CustomToolParamType.STRING -> "string"
                                CustomToolParamType.INTEGER -> "integer"
                                CustomToolParamType.NUMBER -> "number"
                                CustomToolParamType.BOOLEAN -> "boolean"
                            }
                        )
                        if (param.enumValues.isNotEmpty()) {
                            put("enum", buildJsonArray {
                                param.enumValues.forEach { add(JsonPrimitive(it)) }
                            })
                        }
                    })
                }
            })
            val requiredParams = parameters.filter { it.required && it.defaultValue == null }
            if (requiredParams.isNotEmpty()) {
                put("required", buildJsonArray {
                    requiredParams.forEach { add(JsonPrimitive(it.name)) }
                })
            }
        }
        return JsonSchemaPromptFormatter.summarizeJsonSchema(
            schema = schemaJson,
            maxChars = JsonSchemaPromptFormatter.DEFAULT_MAX_SCHEMA_CHARS
        )
    }
}
