package com.cinchrt.shared.execution

import kotlinx.serialization.Serializable

/**
 * Readiness states for the Termux `RUN_COMMAND` execution bridge.
 */
@Serializable
enum class TermuxReadinessStatus {
    READY,
    TERMUX_NOT_INSTALLED,
    PERMISSION_DENIED,
    EXTERNAL_APPS_DISABLED
}

/**
 * Diagnostic snapshot describing whether Termux is installed, granted permission,
 * and configured to allow external app commands.
 */
data class TermuxEnvironmentStatus(
    val status: TermuxReadinessStatus,
    val termuxInstalled: Boolean,
    val runCommandPermissionGranted: Boolean,
    val externalAppsConfirmed: Boolean,
    val diagnosticMessage: String
)

/**
 * Direct executable command request (non-shell argument vector).
 */
data class CommandRequest(
    val executablePath: String,
    val arguments: List<String> = emptyList(),
    val workingDir: String,
    val background: Boolean = true,
    val timeoutMs: Long = 60_000L,
    val label: String? = null
)

/**
 * Structured output and diagnostic metadata returned from a command execution.
 */
@Serializable
data class CommandExecutionResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val stdoutTruncated: Boolean = false,
    val stderrTruncated: Boolean = false,
    val stdoutOriginalLength: Int = stdout.length,
    val stderrOriginalLength: Int = stderr.length,
    val durationMs: Long = 0L,
    val timedOut: Boolean = false,
    val internalErrorCode: Int = -1,
    val internalErrorMessage: String? = null
) {
    val succeeded: Boolean
        get() = !timedOut && internalErrorCode == -1 && exitCode == 0
}

/**
 * Platform-agnostic command execution abstraction implemented on Android via Termux
 * and in unit tests via fakes.
 */
interface CommandExecutor {
    suspend fun checkEnvironment(): TermuxEnvironmentStatus
    suspend fun execute(request: CommandRequest): CommandExecutionResult
}
