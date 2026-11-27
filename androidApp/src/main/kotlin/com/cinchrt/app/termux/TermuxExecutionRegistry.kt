package com.cinchrt.app.termux

import com.cinchrt.shared.execution.CommandExecutionResult
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/**
 * In-flight Termux `RUN_COMMAND` callback registration paired with a one-time random nonce.
 */
internal data class PendingExecution(
    val nonce: String,
    val deferred: CompletableDeferred<CommandExecutionResult>,
)

/**
 * Thread-safe registry mapping random execution IDs to active [PendingExecution] handles.
 */
internal object TermuxExecutionRegistry {
    private val pendingExecutions = ConcurrentHashMap<String, PendingExecution>()

    fun register(executionId: String, pending: PendingExecution) {
        val previous = pendingExecutions.putIfAbsent(executionId, pending)
        require(previous == null) { "Duplicate Termux executionId registered" }
    }

    fun get(executionId: String): PendingExecution? = pendingExecutions[executionId]

    fun remove(executionId: String, pending: PendingExecution): Boolean =
        pendingExecutions.remove(executionId, pending)

    fun activeCount(): Int = pendingExecutions.size

    fun clear() {
        pendingExecutions.clear()
    }
}
