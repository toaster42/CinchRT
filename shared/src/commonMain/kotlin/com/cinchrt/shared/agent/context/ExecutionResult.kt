package com.cinchrt.shared.agent.context

import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class ExecutionStatus { EXITED, TIMED_OUT, CANCELLED, STARTUP_ERROR, ERROR }

@Serializable
enum class StreamMode { SEPARATE, COMBINED, NONE }

@Serializable
enum class WorkspaceEffect { ISOLATED, KNOWN_PATHS, UNKNOWN_MUTATION }

@Serializable
enum class ProducerCoverage { COMPLETE, LIMITED_BY_PRODUCER, UNKNOWN }

/** Adapter bytes before redaction or store limits. An unknown total is never a zero. */
@Serializable
data class CapturedStream(
    val text: String,
    val capturedBytes: Long,
    val totalBytes: Long?,
    val truncated: Boolean?,
    val coverage: ProducerCoverage
) {
    init {
        require(text.encodeToByteArray(throwOnInvalidSequence = true).size.toLong() == capturedBytes)
        when (coverage) {
            ProducerCoverage.COMPLETE ->
                require(truncated == false && (totalBytes == null || totalBytes == capturedBytes))
            ProducerCoverage.LIMITED_BY_PRODUCER ->
                require(truncated == true && (totalBytes == null || totalBytes > capturedBytes))
            ProducerCoverage.UNKNOWN -> require(truncated == null && totalBytes == null)
        }
    }
}

/** Contains untrusted raw adapter output. Never serialize this object into evaluation telemetry. */
@Serializable
data class ExecutionResult(
    val schemaVersion: Int = 1,
    val callId: String,
    val status: ExecutionStatus,
    val exitCode: Int?,
    val streamMode: StreamMode,
    val stdout: CapturedStream? = null,
    val stderr: CapturedStream? = null,
    val combined: CapturedStream? = null,
    val workspaceEffect: WorkspaceEffect,
    val mutatedPaths: List<String> = emptyList()
) {
    init {
        require(schemaVersion == 1 && callId.isNotBlank())
        require(status != ExecutionStatus.STARTUP_ERROR || exitCode == null)
        when (streamMode) {
            StreamMode.SEPARATE -> require(stdout != null && stderr != null && combined == null)
            StreamMode.COMBINED -> require(stdout == null && stderr == null && combined != null)
            StreamMode.NONE -> require(stdout == null && stderr == null && combined == null)
        }
        require((workspaceEffect == WorkspaceEffect.KNOWN_PATHS) == mutatedPaths.isNotEmpty())
        require(mutatedPaths.all { WorkspacePathConfiner.normalizeRelativePath(it).getOrNull() == it })
    }

    companion object {
        val wireJson = Json { encodeDefaults = true }
    }
}
