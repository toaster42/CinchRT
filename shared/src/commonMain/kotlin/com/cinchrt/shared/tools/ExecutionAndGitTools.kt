package com.cinchrt.shared.tools

import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.git.GitStatusSnapshot
import com.cinchrt.shared.git.GitWorkflowService
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

/**
 * Executes a shell command inside a workspace-confined directory via [CommandExecutor] (Termux).
 */
class RunCommandTool(
    private val executor: CommandExecutor,
    private val termuxDirProvider: () -> String?,
    private val shellExecutablePath: String = DEFAULT_SHELL_EXECUTABLE,
    private val secretRedactor: (String) -> String = { it }
) : AgentTool {
    constructor(
        executor: CommandExecutor,
        termuxWorkspaceDir: String,
        shellExecutablePath: String = DEFAULT_SHELL_EXECUTABLE,
        secretRedactor: (String) -> String = { it }
    ) : this(executor, { termuxWorkspaceDir }, shellExecutablePath, secretRedactor)

    override val name: String = TOOL_NAME
    override val description: String =
        "Execute a shell command inside the active Termux workspace directory."

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult = runToolWithValidation(name) {
        val command = ToolArguments.requiredNonBlankString(arguments, "command")
        if (command.contains('\u0000')) {
            throw InvalidToolArgumentsException("Argument 'command' must not contain NUL bytes")
        }

        val rawWorkingDir = ToolArguments.optionalString(arguments, "workingDir", ".") ?: "."
        val normalizedWorkingDir = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = rawWorkingDir,
            allowRoot = true
        ).getOrElse { err ->
            throw InvalidToolArgumentsException(err.message ?: "Invalid workingDir")
        }

        val timeoutSec = ToolArguments.optionalInt(
            arguments = arguments,
            key = "timeoutSec",
            default = DEFAULT_TIMEOUT_SEC,
            min = MIN_TIMEOUT_SEC,
            max = MAX_TIMEOUT_SEC
        )

        val baseTermuxDir = termuxDirProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "Active Termux workspace directory is required to run commands",
                errorCode = ToolErrorCodes.TERMUX_WORKSPACE_REQUIRED
            )

        val trimmedBase = if (baseTermuxDir.length > 1) baseTermuxDir.trimEnd('/') else baseTermuxDir
        val effectiveWorkingDir = when {
            normalizedWorkingDir.isEmpty() -> trimmedBase
            trimmedBase == "/" -> "/$normalizedWorkingDir"
            else -> "$trimmedBase/$normalizedWorkingDir"
        }

        val request = CommandRequest(
            executablePath = shellExecutablePath,
            arguments = listOf("-c", command),
            workingDir = effectiveWorkingDir,
            background = true,
            timeoutMs = timeoutSec * 1000L,
            label = "Tool run_command"
        )

        val execResult = try {
            executor.execute(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val safeMsg = secretRedactor(
                e.message?.takeIf { it.isNotBlank() } ?: "Command execution failed"
            )
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = safeMsg,
                errorCode = ToolErrorCodes.COMMAND_BRIDGE_ERROR,
                metadata = mapOf(
                    "workingDir" to normalizedWorkingDir.ifEmpty { "." },
                    "resolvedWorkingDir" to effectiveWorkingDir
                )
            )
        }

        formatCommandResult(
            execResult = execResult,
            normalizedWorkingDir = normalizedWorkingDir,
            effectiveWorkingDir = effectiveWorkingDir
        )
    }

    private fun formatCommandResult(
        execResult: CommandExecutionResult,
        normalizedWorkingDir: String,
        effectiveWorkingDir: String
    ): ToolExecutionResult {
        val safeStdout = secretRedactor(execResult.stdout)
        val safeStderr = secretRedactor(execResult.stderr)
        val safeInternalError = execResult.internalErrorMessage?.let(secretRedactor)

        val errorCode = when {
            execResult.timedOut -> ToolErrorCodes.COMMAND_TIMED_OUT
            execResult.internalErrorCode != -1 -> ToolErrorCodes.COMMAND_BRIDGE_ERROR
            execResult.exitCode != 0 -> ToolErrorCodes.COMMAND_FAILED
            else -> null
        }

        val output = buildString {
            append("exitCode=").append(execResult.exitCode)
            if (execResult.timedOut) {
                append(" (TIMED OUT after ").append(execResult.durationMs).append("ms)")
            }
            if (execResult.internalErrorCode != -1) {
                append("\nbridgeError=").append(execResult.internalErrorCode)
                if (!safeInternalError.isNullOrBlank()) {
                    append(": ").append(safeInternalError)
                }
            }
            if (safeStdout.isNotEmpty()) {
                append("\n--- stdout")
                if (execResult.stdoutTruncated) {
                    append(" (truncated from ${execResult.stdoutOriginalLength} chars)")
                }
                append(" ---\n").append(safeStdout)
            }
            if (safeStderr.isNotEmpty()) {
                append("\n--- stderr")
                if (execResult.stderrTruncated) {
                    append(" (truncated from ${execResult.stderrOriginalLength} chars)")
                }
                append(" ---\n").append(safeStderr)
            }
        }

        val metadata = buildMap {
            put("workingDir", normalizedWorkingDir.ifEmpty { "." })
            put("resolvedWorkingDir", effectiveWorkingDir)
            put("exitCode", execResult.exitCode.toString())
            put("timedOut", execResult.timedOut.toString())
            put("durationMs", execResult.durationMs.toString())
            put("stdout", safeStdout)
            put("stderr", safeStderr)
            put("stdoutTruncated", execResult.stdoutTruncated.toString())
            put("stderrTruncated", execResult.stderrTruncated.toString())
            put("stdoutOriginalLength", execResult.stdoutOriginalLength.toString())
            put("stderrOriginalLength", execResult.stderrOriginalLength.toString())
            if (execResult.internalErrorCode != -1) {
                put("internalErrorCode", execResult.internalErrorCode.toString())
            }
            if (!safeInternalError.isNullOrBlank()) {
                put("internalErrorMessage", safeInternalError)
            }
        }

        return ToolExecutionResult(
            toolName = name,
            success = execResult.succeeded,
            output = output,
            errorCode = errorCode,
            metadata = metadata
        )
    }

    companion object {
        const val TOOL_NAME = "run_command"
        const val DEFAULT_SHELL_EXECUTABLE = "/data/data/com.termux/files/usr/bin/sh"
        const val DEFAULT_TIMEOUT_SEC = 60
        const val MIN_TIMEOUT_SEC = 1
        const val MAX_TIMEOUT_SEC = 300
    }
}

/**
 * Inspects structured Git repository status in the active Termux workspace.
 */
class GitStatusTool(
    private val gitWorkflowService: GitWorkflowService,
    private val termuxDirProvider: () -> String?
) : AgentTool {
    constructor(
        gitWorkflowService: GitWorkflowService,
        termuxWorkspaceDir: String
    ) : this(gitWorkflowService, { termuxWorkspaceDir })

    override val name: String = TOOL_NAME
    override val description: String =
        "Inspect current branch, ahead/behind counts, staged, unstaged, and untracked files via Git."

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        val termuxDir = termuxDirProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "Active Termux workspace directory is required for git_status",
                errorCode = ToolErrorCodes.TERMUX_WORKSPACE_REQUIRED
            )

        val snapshot = gitWorkflowService.status(termuxDir).getOrElse { error ->
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = error.message ?: "Failed to query git status",
                errorCode = ToolErrorCodes.GIT_STATUS_FAILED
            )
        }

        val isClean = snapshot.staged.isEmpty() &&
            snapshot.unstaged.isEmpty() &&
            snapshot.untracked.isEmpty()

        return ToolExecutionResult(
            toolName = name,
            success = true,
            output = formatSnapshot(snapshot, isClean),
            metadata = mapOf(
                "branch" to snapshot.branch,
                "ahead" to snapshot.ahead.toString(),
                "behind" to snapshot.behind.toString(),
                "stagedCount" to snapshot.staged.size.toString(),
                "unstagedCount" to snapshot.unstaged.size.toString(),
                "untrackedCount" to snapshot.untracked.size.toString(),
                "clean" to isClean.toString()
            )
        )
    }

    private fun formatSnapshot(snapshot: GitStatusSnapshot, isClean: Boolean): String = buildString {
        append("Branch: ").append(snapshot.branch.ifEmpty { "(unknown)" })
        if (snapshot.ahead > 0 || snapshot.behind > 0) {
            append(" [ahead ${snapshot.ahead}, behind ${snapshot.behind}]")
        }
        if (isClean) {
            append("\nWorking tree clean")
            return@buildString
        }
        if (snapshot.staged.isNotEmpty()) {
            append("\nStaged (${snapshot.staged.size}):")
            for (entry in snapshot.staged) {
                append("\n  ${entry.indexStatus}${entry.workTreeStatus} ${entry.path}")
            }
        }
        if (snapshot.unstaged.isNotEmpty()) {
            append("\nUnstaged (${snapshot.unstaged.size}):")
            for (entry in snapshot.unstaged) {
                append("\n  ${entry.indexStatus}${entry.workTreeStatus} ${entry.path}")
            }
        }
        if (snapshot.untracked.isNotEmpty()) {
            append("\nUntracked (${snapshot.untracked.size}):")
            for (path in snapshot.untracked) {
                append("\n  ?? $path")
            }
        }
    }

    companion object {
        const val TOOL_NAME = "git_status"
    }
}

/**
 * Inspects unstaged or staged unified diffs in the active Termux workspace.
 */
class GitDiffTool(
    private val gitWorkflowService: GitWorkflowService,
    private val termuxDirProvider: () -> String?
) : AgentTool {
    constructor(
        gitWorkflowService: GitWorkflowService,
        termuxWorkspaceDir: String
    ) : this(gitWorkflowService, { termuxWorkspaceDir })

    override val name: String = TOOL_NAME
    override val description: String =
        "Show unstaged or staged unified Git diff for the workspace or a specific relative file path."

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult = runToolWithValidation(name) {
        val staged = ToolArguments.optionalBoolean(
            arguments = arguments,
            key = "staged",
            default = false
        )
        val rawPath = ToolArguments.optionalString(arguments, "path", null)
        val normalizedPath = rawPath?.let { path ->
            WorkspacePathConfiner.normalizeRelativePath(path, allowRoot = false)
                .getOrElse { err ->
                    throw InvalidToolArgumentsException(err.message ?: "Invalid diff path")
                }
        }

        val termuxDir = termuxDirProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "Active Termux workspace directory is required for git_diff",
                errorCode = ToolErrorCodes.TERMUX_WORKSPACE_REQUIRED
            )

        val diffText = gitWorkflowService.diff(
            workspaceDir = termuxDir,
            staged = staged,
            relativePath = normalizedPath
        ).getOrElse { error ->
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = error.message ?: "Failed to query git diff",
                errorCode = ToolErrorCodes.GIT_DIFF_FAILED
            )
        }

        val metadata = buildMap {
            put("staged", staged.toString())
            put("hasChanges", diffText.isNotBlank().toString())
            if (normalizedPath != null) {
                put("path", normalizedPath)
            }
        }

        ToolExecutionResult(
            toolName = name,
            success = true,
            output = diffText.ifEmpty { "(no changes)" },
            metadata = metadata
        )
    }

    companion object {
        const val TOOL_NAME = "git_diff"
    }
}
