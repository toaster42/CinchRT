package com.cinchrt.desktop.mcp

import com.cinchrt.desktop.execution.ProcessExecutionSupport
import com.cinchrt.shared.mcp.McpClientTransport
import com.cinchrt.shared.mcp.McpDiscoveredTool
import com.cinchrt.shared.mcp.McpErrorCodes
import com.cinchrt.shared.mcp.McpJsonRpcCodec
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpToolCallOutput
import com.cinchrt.shared.mcp.McpToolsListPage
import com.cinchrt.shared.mcp.McpTransportException
import com.cinchrt.shared.mcp.McpTransportType
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Desktop [McpClientTransport] for [McpTransportType.TERMUX_STDIO] (`Local Stdio`) servers
 * spawned directly via [ProcessBuilder].
 *
 * Validates `stdioCommand`, `stdioArgs`, and canonical `stdioWorkingDir` confinement inside the
 * active workspace directory, writes newline-delimited JSON-RPC batches (`initialize`,
 * `notifications/initialized`, and `tools/list` / `tools/call`) directly to the child process's
 * stdin, parses matching JSON-RPC responses under bounded output caps, enforces timeout &
 * cooperative coroutine cancellation (destroying the child process tree), and redacts secrets.
 */
class ProcessBuilderStdioMcpTransport(
    private val workspaceDirProvider: () -> String?,
    private val secretRedactor: (String) -> String = { it },
    private val maxOutputBytes: Int = ProcessExecutionSupport.DEFAULT_MAX_OUTPUT_BYTES,
    private val envAllowlist: Set<String> = ProcessExecutionSupport.DEFAULT_ENV_ALLOWLIST,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : McpClientTransport {

    init {
        require(maxOutputBytes > 0) { "maxOutputBytes must be positive (got $maxOutputBytes)" }
    }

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
                        "No matching JSON-RPC response (id=$reqId) found in stdio MCP output",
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
                        "No matching JSON-RPC response (id=$reqId) found in stdio MCP output",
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
    ): Result<String> = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()

        val batchPayload = buildString {
            append(McpJsonRpcCodec.buildInitializeRequest(initId))
            append('\n')
            append(McpJsonRpcCodec.buildInitializedNotification())
            append('\n')
            append(requestJson)
            append('\n')
        }

        val processBuilder = ProcessBuilder(listOf(context.command) + context.args)
            .directory(context.resolvedWorkingDir)
        ProcessExecutionSupport.populateSanitizedEnvironment(
            targetEnv = processBuilder.environment(),
            inheritedEnv = System.getenv(),
            allowlist = envAllowlist,
        )

        val process = try {
            processBuilder.start()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            return@withContext Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_EXECUTION_FAILED,
                    message = secretRedactor(
                        error.message?.takeIf { it.isNotBlank() }
                            ?: "Failed to spawn stdio MCP process",
                    ),
                    cause = error,
                ),
            )
        }

        try {
            coroutineScope {
                val stdoutDeferred = async(ioDispatcher) {
                    ProcessExecutionSupport.readBoundedStream(process.inputStream, maxOutputBytes)
                }
                val stderrDeferred = async(ioDispatcher) {
                    ProcessExecutionSupport.readBoundedStream(process.errorStream, maxOutputBytes)
                }

                // Write JSON-RPC batch to stdin on ioDispatcher and close stdin to signal EOF.
                runCatching {
                    process.outputStream.use { stdin ->
                        stdin.write(batchPayload.toByteArray(Charsets.UTF_8))
                        stdin.flush()
                    }
                }

                val exitCode = ProcessExecutionSupport.awaitProcessWithTimeout(
                    process = process,
                    timeoutMs = context.timeoutMs,
                    ioDispatcher = ioDispatcher,
                )

                val (stdoutResult, stderrResult) = ProcessExecutionSupport.collectOutputsAfterExit(
                    stdoutDeferred = stdoutDeferred,
                    stderrDeferred = stderrDeferred,
                )

                if (exitCode == null) {
                    return@coroutineScope Result.failure(
                        McpTransportException(
                            errorCode = McpErrorCodes.MCP_EXECUTION_FAILED,
                            message = secretRedactor(
                                "Stdio MCP process '${context.serverName}' timed out after ${context.timeoutMs} ms",
                            ),
                        ),
                    )
                }

                if (exitCode != 0) {
                    val stderrSnippet = stderrResult.text.trim().take(MAX_ERROR_SNIPPET_CHARS)
                    val msg = if (stderrSnippet.isNotEmpty()) {
                        "Stdio MCP process exited with code $exitCode: $stderrSnippet"
                    } else {
                        "Stdio MCP process exited with code $exitCode"
                    }
                    return@coroutineScope Result.failure(
                        McpTransportException(
                            errorCode = McpErrorCodes.MCP_EXECUTION_FAILED,
                            message = secretRedactor(msg),
                        ),
                    )
                }

                Result.success(stdoutResult.text)
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                ProcessExecutionSupport.destroyProcessTree(process)
            }
            throw cancelled
        }
    }

    private fun validateContext(server: McpServerConfig): Result<ValidatedStdioContext> {
        if (server.transportType != McpTransportType.TERMUX_STDIO) {
            return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                    message = "ProcessBuilderStdioMcpTransport does not support ${server.transportType}",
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

        val baseWorkspacePath = workspaceDirProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_EXECUTION_FAILED,
                    message = "Active workspace directory is required for local stdio MCP servers",
                ),
            )

        val baseDir = File(baseWorkspacePath)
        if (!baseDir.exists() || !baseDir.isDirectory) {
            return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_EXECUTION_FAILED,
                    message = "Active workspace directory does not exist: $baseWorkspacePath",
                ),
            )
        }

        val candidateDir = if (normalizedWorkingDir.isEmpty()) {
            baseDir
        } else {
            File(baseDir, normalizedWorkingDir)
        }
        val confinedDir = ProcessExecutionSupport.resolveExistingWorkingDir(
            workingDir = candidateDir.path,
            allowedRoot = baseDir,
        ).getOrElse { err ->
            val msg = err.message ?: "Invalid stdioWorkingDir"
            val code = if (msg.contains("escapes", ignoreCase = true)) {
                McpErrorCodes.UNSAFE_ENDPOINT
            } else {
                McpErrorCodes.MCP_EXECUTION_FAILED
            }
            return Result.failure(
                McpTransportException(
                    errorCode = code,
                    message = secretRedactor(msg),
                ),
            )
        }

        val timeoutMs = server.timeoutSec.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC) * 1000L

        return Result.success(
            ValidatedStdioContext(
                serverName = server.name,
                command = command,
                args = server.stdioArgs,
                resolvedWorkingDir = confinedDir,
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
        val resolvedWorkingDir: File,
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
