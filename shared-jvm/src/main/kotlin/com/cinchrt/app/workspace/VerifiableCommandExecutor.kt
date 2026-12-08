package com.cinchrt.app.workspace

import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.TermuxEnvironmentStatus

/**
 * [CommandExecutor] extension supporting an active health/bridge verification probe.
 */
interface VerifiableCommandExecutor : CommandExecutor {
    suspend fun verifyBridge(): TermuxEnvironmentStatus
}
