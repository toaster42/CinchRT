package com.cinchrt.app.mcp

import android.util.Base64
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.mcp.McpClientTransport
import com.cinchrt.shared.mcp.McpDiscoveredTool
import com.cinchrt.shared.mcp.McpErrorCodes
import com.cinchrt.shared.mcp.McpJsonRpcCodec
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpToolCallOutput
import com.cinchrt.shared.mcp.McpToolsListPage
import com.cinchrt.shared.mcp.McpTransportException
import com.cinchrt.shared.mcp.McpTransportType
import com.cinchrt.shared.tools.RunCommandTool
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Stateless one-shot Termux `stdio` [McpClientTransport] backed by [CommandExecutor].
 *
 * Pipes base64-encoded JSON-RPC batches (`initialize`, `notifications/initialized`, and
 * `tools/list` or `tools/call`) into the validated, POSIX-single-quoted command invocation
 * inside a [WorkspacePathConfiner]-confined Termux working directory.
 */
class TermuxStdioMcpTransport(
    private val executor: CommandExecutor,
    private val termuxDirProvider: () -> String?,
    private val secretRedactor: (String) -> String = { it },
    private val shellExecutablePath: String = RunCommandTool.DEFAULT_SHELL_EXECUTABLE,
) : McpClientTransport {

    override suspend fun listTools(server: McpServerConfig): Result<List<McpDiscoveredTool>> {
        val context = validateContext(server).getOrElse { return Result.failure(it) }
        val nextId = AtomicLong(1L)
        return McpJsonRpcCodec.collectPaginatedTools(
            maxPages = McpJsonRpcCodec.MAX_LIST_PAGES,
            maxTools = McpJsonRpcCodec.MAX_TOOLS,
        ) { cursor ->
            fetchToolsPage(context, nextId, cursor)
        }
    }

    override suspend fun callTool(
        server: McpServerConfig,
        remoteToolName: String,
        arguments: JsonObject,
    ): Result<McpToolCallOutput> {
        val context = validateContext(server).getOrElse { return Result.failure(it) }
        val initId = 1L
        val reqId = 2L
        val requestJson = McpJsonRpcCodec.buildToolsCallRequest(
            id = reqId,
            remoteToolName = remoteToolName,
            arguments = arguments,
        )
        val stdout = executeOneShotBatch(
            context = context,
            initId = initId,
            requestJson = requestJson,
        ).getOrElse { return Result.failure(it) }

        checkInitializeErrorIfPresent(stdout, initId)?.let { return Result.failure(it) }
        val responseLine = findResponseLine(stdout, reqId)
            ?: return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                    message = secretRedactor(
                        "No matching JSON-RPC response (id=$reqId) found in Termux stdio output",
                    ),
                ),
            )

        return McpJsonRpcCodec.parseToolsCallResponse(responseLine, expectedId = reqId)
            .map { output -> output.copy(text = secretRedactor(output.text)) }
            .recoverCatching { err ->
                throw McpTransportException(
                    errorCode = (err as? McpTransportException)?.errorCode
                        ?: McpErrorCodes.MCP_PROTOCOL_ERROR,
                    message = secretRedactor(err.message ?: "Failed to parse MCP tools/call response"),
                )
            }
    }

    private suspend fun fetchToolsPage(
        context: ValidatedStdioContext,
        nextId: AtomicLong,
        cursor: String?,
    ): Result<McpToolsListPage> {
        val initId = nextId.getAndIncrement()
        val reqId = nextId.getAndIncrement()
        val requestJson = McpJsonRpcCodec.buildToolsListRequest(id = reqId, cursor = cursor)
        val stdout = executeOneShotBatch(
            context = context,
            initId = initId,
            requestJson = requestJson,
        ).getOrElse { return Result.failure(it) }

        checkInitializeErrorIfPresent(stdout, initId)?.let { return Result.failure(it) }
        val responseLine = findResponseLine(stdout, reqId)
            ?: return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                    message = secretRedactor(
                        "No matching JSON-RPC response (id=$reqId) found in Termux stdio output",
                    ),
                ),
            )

        return McpJsonRpcCodec.parseToolsListResponse(responseLine, expectedId = reqId)
            .recoverCatching { err ->
                throw McpTransportException(
                    errorCode = (err as? McpTransportException)?.errorCode
                        ?: McpErrorCodes.MCP_PROTOCOL_ERROR,
                    message = secretRedactor(err.message ?: "Failed to parse MCP tools/list response"),
                )
            }
    }

    private suspend fun executeOneShotBatch(
        context: ValidatedStdioContext,
        initId: Long,
        requestJson: String,
    ): Result<String> {
        val batchPayload = buildString {
            append(McpJsonRpcCodec.buildInitializeRequest(initId))
            append('\n')
            append(McpJsonRpcCodec.buildInitializedNotification())
            append('\n')
            append(requestJson)
            append('\n')
        }
        val b64 = Base64.encodeToString(batchPayload.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val quotedExec = posixSingleQuote(context.command)
        val invocation = if (context.args.isEmpty()) {
            quotedExec
        } else {
            val quotedArgs = context.args.joinToString(" ", transform = ::posixSingleQuote)
            "$quotedExec $quotedArgs"
        }
        val shellCommand = "printf '%s' '$b64' | base64 -d | $invocation"

        val request = CommandRequest(
            executablePath = shellExecutablePath,
            arguments = listOf("-c", shellCommand),
            workingDir = context.resolvedWorkingDir,
            background = true,
            timeoutMs = context.timeoutMs,
            label = "MCP ${context.serverName}",
        )

        val execResult = try {
            executor.execute(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_EXECUTION_FAILED,
                    message = secretRedactor(
                        e.message?.takeIf { it.isNotBlank() }
                            ?: "Termux stdio MCP command execution failed",
                    ),
                ),
            )
        }

        if (execResult.timedOut) {
            return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_EXECUTION_FAILED,
                    message = secretRedactor(
                        "Termux stdio MCP command timed out after ${context.timeoutMs} ms",
                    ),
                ),
            )
        }

        if (execResult.internalErrorCode != -1) {
            val detail = execResult.internalErrorMessage?.takeIf { it.isNotBlank() }
                ?: "Termux bridge error (${execResult.internalErrorCode})"
            return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_EXECUTION_FAILED,
                    message = secretRedactor(detail),
                ),
            )
        }

        if (execResult.exitCode != 0) {
            val stderrSnippet = execResult.stderr.trim().take(MAX_ERROR_SNIPPET_CHARS)
            val msg = if (stderrSnippet.isNotEmpty()) {
                "Termux stdio MCP process exited with code ${execResult.exitCode}: $stderrSnippet"
            } else {
                "Termux stdio MCP process exited with code ${execResult.exitCode}"
            }
            return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_EXECUTION_FAILED,
                    message = secretRedactor(msg),
                ),
            )
        }

        return Result.success(execResult.stdout)
    }

    private fun validateContext(server: McpServerConfig): Result<ValidatedStdioContext> {
        if (server.transportType != McpTransportType.TERMUX_STDIO) {
            return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                    message = "TermuxStdioMcpTransport does not support ${server.transportType}",
                ),
            )
        }

        val command = server.stdioCommand?.trim().orEmpty()
        val commandError = validateStdioCommand(command)
        if (commandError != null) {
            return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                    message = commandError,
                ),
            )
        }

        for ((index, arg) in server.stdioArgs.withIndex()) {
            if ('\u0000' in arg) {
                return Result.failure(
                    McpTransportException(
                        errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                        message = "stdioArgs[$index] must not contain NUL bytes",
                    ),
                )
            }
        }

        val normalizedWorkingDir = WorkspacePathConfiner
            .normalizeRelativePath(server.stdioWorkingDir, allowRoot = true)
            .getOrElse { err ->
                return Result.failure(
                    McpTransportException(
                        errorCode = McpErrorCodes.UNSAFE_ENDPOINT,
                        message = err.message ?: "Invalid stdioWorkingDir",
                    ),
                )
            }

        val baseTermuxDir = termuxDirProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_EXECUTION_FAILED,
                    message = "Active Termux workspace directory is required for Termux stdio MCP servers",
                ),
            )

        val trimmedBase = if (baseTermuxDir.length > 1) baseTermuxDir.trimEnd('/') else baseTermuxDir
        val resolvedWorkingDir = when {
            normalizedWorkingDir.isEmpty() -> trimmedBase
            trimmedBase == "/" -> "/$normalizedWorkingDir"
            else -> "$trimmedBase/$normalizedWorkingDir"
        }

        val timeoutMs = server.timeoutSec.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC) * 1000L

        return Result.success(
            ValidatedStdioContext(
                serverName = server.name,
                command = command,
                args = server.stdioArgs,
                resolvedWorkingDir = resolvedWorkingDir,
                timeoutMs = timeoutMs,
            ),
        )
    }

    private fun checkInitializeErrorIfPresent(stdout: String, initId: Long): McpTransportException? {
        val initLine = findResponseLine(stdout, initId) ?: return null
        val parsed = McpJsonRpcCodec.parseInitializeResponse(initLine, expectedId = initId)
        return parsed.exceptionOrNull()?.let { err ->
            McpTransportException(
                errorCode = (err as? McpTransportException)?.errorCode
                    ?: McpErrorCodes.MCP_PROTOCOL_ERROR,
                message = secretRedactor(err.message ?: "MCP initialize failed"),
            )
        }
    }

    private fun findResponseLine(stdout: String, expectedId: Long): String? {
        for (rawLine in stdout.lineSequence()) {
            val line = rawLine.trim()
            if (!line.startsWith('{')) continue
            if (McpJsonRpcCodec.extractResponseId(line) == expectedId) {
                return line
            }
        }
        return null
    }

    private data class ValidatedStdioContext(
        val serverName: String,
        val command: String,
        val args: List<String>,
        val resolvedWorkingDir: String,
        val timeoutMs: Long,
    )

    companion object {
        private const val MIN_TIMEOUT_SEC = 1
        private const val MAX_TIMEOUT_SEC = 300
        private const val MAX_ERROR_SNIPPET_CHARS = 512

        private val FORBIDDEN_COMMAND_CHARS = setOf(
            ';', '&', '|', '$', '`', '>', '<', '(', ')', '\'', '"', '\\',
            '*', '?', '{', '}', '[', ']', '~', '!', '#',
        )

        internal fun posixSingleQuote(value: String): String =
            "'" + value.replace("'", "'\"'\"'") + "'"

        internal fun validateStdioCommand(command: String): String? {
            if (command.isBlank()) {
                return "stdioCommand must not be blank"
            }
            for (ch in command) {
                if (ch == '\u0000' || ch == '\r' || ch == '\n' || ch.code < 0x20 || ch.code == 0x7F) {
                    return "stdioCommand must not contain NUL, newline, or control characters"
                }
                if (ch.isWhitespace()) {
                    return "stdioCommand must not contain whitespace"
                }
                if (ch in FORBIDDEN_COMMAND_CHARS) {
                    return "stdioCommand contains disallowed shell metacharacter '$ch'"
                }
            }
            return null
        }
    }
}
