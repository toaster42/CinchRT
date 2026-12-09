package com.cinchrt.desktop.tools

import com.cinchrt.desktop.execution.ProcessBuilderCommandExecutor
import com.cinchrt.desktop.execution.ProcessExecutionSupport
import com.cinchrt.shared.customtools.CustomShellExecutor
import com.cinchrt.shared.customtools.CustomToolBackend
import com.cinchrt.shared.customtools.CustomToolDefinition
import com.cinchrt.shared.customtools.CustomToolErrorCodes
import com.cinchrt.shared.customtools.CustomToolExecutionException
import com.cinchrt.shared.customtools.RenderedShellCommand
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.coroutines.CancellationException
import java.io.File

/**
 * Desktop [CustomShellExecutor] running custom shell tools inside the confined active workspace
 * directory via [ProcessBuilderCommandExecutor].
 *
 * Parses the POSIX-single-quoted executable and argument vector from [RenderedShellCommand.shellCommand]
 * (stripping `exec` / `env KEY=VAL` prefixes) and passes [RenderedShellCommand.envVars] directly to
 * `ProcessBuilderCommandExecutor.execute(request, extraEnv = rendered.envVars)`, redacting secrets
 * from all outputs and errors.
 */
class DesktopCustomShellExecutor(
    private val commandExecutor: ProcessBuilderCommandExecutor,
    private val workspaceDirProvider: () -> String?,
    private val secretRedactor: (String) -> String = { it },
) : CustomShellExecutor {

    override suspend fun execute(
        tool: CustomToolDefinition,
        backend: CustomToolBackend.TermuxShell,
        rendered: RenderedShellCommand,
    ): Result<CommandExecutionResult> {
        val baseWorkspaceDir = workspaceDirProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Result.failure(
                CustomToolExecutionException(
                    errorCode = CustomToolErrorCodes.TERMUX_WORKSPACE_REQUIRED,
                    message = "Active workspace directory is required to run custom tool '${tool.name}'.",
                ),
            )

        val normalizedSubdir = WorkspacePathConfiner
            .normalizeRelativePath(rendered.workingDir, allowRoot = true)
            .getOrElse { err ->
                return Result.failure(
                    CustomToolExecutionException(
                        errorCode = CustomToolErrorCodes.INVALID_ARGUMENTS,
                        message = secretRedactor(
                            err.message ?: "Invalid workingDir for custom tool '${tool.name}'",
                        ),
                        cause = err,
                    ),
                )
            }

        val effectiveWorkingDir = if (normalizedSubdir.isEmpty()) {
            baseWorkspaceDir
        } else {
            File(baseWorkspaceDir, normalizedSubdir).path
        }

        // Enforce canonical root confinement locally even if the shared commandExecutor
        // is configured with a null allowedRootProvider (e.g. for cloning workflows).
        val resolvedWorkingDir = ProcessExecutionSupport
            .resolveExistingWorkingDir(
                workingDir = effectiveWorkingDir,
                allowedRoot = File(baseWorkspaceDir),
            )
            .getOrElse { err ->
                return Result.failure(
                    CustomToolExecutionException(
                        errorCode = CustomToolErrorCodes.INVALID_ARGUMENTS,
                        message = secretRedactor(
                            err.message ?: "Invalid workingDir for custom tool '${tool.name}'",
                        ),
                        cause = err,
                    ),
                )
            }

        val (executable, arguments) = parseExecutableAndArgs(
            shellCommand = rendered.shellCommand,
            envKeys = rendered.envVars.keys,
            fallbackExecutable = backend.executable,
        ).getOrElse { err ->
            return Result.failure(
                CustomToolExecutionException(
                    errorCode = CustomToolErrorCodes.INVALID_ARGUMENTS,
                    message = secretRedactor(
                        err.message ?: "Failed to parse command for custom tool '${tool.name}'",
                    ),
                    cause = err,
                ),
            )
        }

        val request = CommandRequest(
            executablePath = executable,
            arguments = arguments,
            workingDir = resolvedWorkingDir.path,
            background = true,
            timeoutMs = rendered.timeoutMs,
            label = "Custom tool ${tool.name}",
        )

        val execResult = try {
            commandExecutor.execute(request = request, extraEnv = rendered.envVars)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val safeMessage = secretRedactor(
                error.message?.takeIf { it.isNotBlank() }
                    ?: "Custom tool '${tool.name}' failed",
            )
            return Result.failure(
                CustomToolExecutionException(
                    errorCode = CustomToolErrorCodes.COMMAND_FAILED,
                    message = safeMessage,
                    cause = error,
                ),
            )
        }

        return Result.success(
            execResult.copy(
                stdout = secretRedactor(execResult.stdout),
                stderr = secretRedactor(execResult.stderr),
                internalErrorMessage = execResult.internalErrorMessage?.let(secretRedactor),
            ),
        )
    }

    internal companion object {
        private val ENV_ASSIGNMENT_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*$", RegexOption.DOT_MATCHES_ALL)

        fun parseExecutableAndArgs(
            shellCommand: String,
            envKeys: Set<String> = emptySet(),
            fallbackExecutable: String? = null,
        ): Result<Pair<String, List<String>>> = runCatching {
            val tokens = tokenizePosixShell(shellCommand)
            var index = 0
            if (index < tokens.size && tokens[index] == "exec") {
                index += 1
            }
            if (index < tokens.size && tokens[index] == "env") {
                index += 1
                while (index < tokens.size) {
                    val token = tokens[index]
                    val eqIdx = token.indexOf('=')
                    val isEnvAssignment = eqIdx > 0 && (
                        token.substring(0, eqIdx) in envKeys ||
                            ENV_ASSIGNMENT_REGEX.matches(token)
                        )
                    if (!isEnvAssignment) break
                    index += 1
                }
            }

            if (index >= tokens.size) {
                val fallback = fallbackExecutable?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("Rendered shell command contains no executable")
                fallback to emptyList()
            } else {
                val executable = tokens[index]
                require(executable.isNotBlank()) { "Rendered shell command executable is blank" }
                executable to tokens.subList(index + 1, tokens.size)
            }
        }

        fun tokenizePosixShell(command: String): List<String> {
            val tokens = ArrayList<String>()
            val current = StringBuilder()
            var hasTokenContent = false
            var inSingleQuote = false
            var inDoubleQuote = false
            var i = 0

            while (i < command.length) {
                val ch = command[i]
                when {
                    inSingleQuote -> {
                        if (ch == '\'') {
                            inSingleQuote = false
                        } else {
                            current.append(ch)
                        }
                        hasTokenContent = true
                    }
                    inDoubleQuote -> {
                        if (ch == '"') {
                            inDoubleQuote = false
                        } else if (ch == '\\' && i + 1 < command.length) {
                            val next = command[i + 1]
                            if (next == '"' || next == '\\' || next == '$' || next == '`') {
                                current.append(next)
                                i += 1
                            } else {
                                current.append(ch)
                            }
                        } else {
                            current.append(ch)
                        }
                        hasTokenContent = true
                    }
                    ch == '\'' -> {
                        inSingleQuote = true
                        hasTokenContent = true
                    }
                    ch == '"' -> {
                        inDoubleQuote = true
                        hasTokenContent = true
                    }
                    ch == '\\' && i + 1 < command.length -> {
                        i += 1
                        current.append(command[i])
                        hasTokenContent = true
                    }
                    ch.isWhitespace() -> {
                        if (hasTokenContent) {
                            tokens.add(current.toString())
                            current.setLength(0)
                            hasTokenContent = false
                        }
                    }
                    else -> {
                        current.append(ch)
                        hasTokenContent = true
                    }
                }
                i += 1
            }

            require(!inSingleQuote && !inDoubleQuote) {
                "Unterminated quote in rendered shell command"
            }
            if (hasTokenContent) {
                tokens.add(current.toString())
            }
            return tokens
        }
    }
}
