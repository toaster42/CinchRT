package com.cinchrt.shared.benchmark

import com.cinchrt.shared.model.HardwareBackend
import kotlinx.serialization.Serializable

@Serializable
enum class BenchmarkStatus {
    PASSED,
    BACKEND_UNAVAILABLE,
    OUT_OF_MEMORY,
    FAILED
}

@Serializable
data class PromptBenchmarkMetric(
    val promptId: String,
    val promptLabel: String = "",
    val ttftMs: Long,
    val prefillTokens: Int,
    val prefillTokensPerSec: Double,
    val decodeTokens: Int,
    val decodeTokensPerSec: Double,
    val totalLatencyMs: Long,
    val peakMemoryMb: Long,
    val outputChars: Int = 0,
    val errorMessage: String? = null
)

@Serializable
data class BenchmarkSummary(
    val promptCount: Int,
    val avgTtftMs: Double,
    val avgPrefillTokensPerSec: Double,
    val avgDecodeTokensPerSec: Double,
    val totalDurationMs: Long,
    val peakMemoryMb: Long,
    val activeBackend: HardwareBackend,
    val toolProbePassedCount: Int = 0,
    val toolProbeTotalCount: Int = 0
)

@Serializable
data class ToolCallProbeCase(
    val id: String,
    val prompt: String,
    val expectedToolName: String,
    val requiredArgs: Map<String, String>,
    val expectedValues: Map<String, String> = emptyMap()
)

@Serializable
data class ToolCallProbeResult(
    val caseId: String,
    val rawOutput: String,
    val jsonValid: Boolean,
    val toolNameMatched: Boolean,
    val requiredArgsValid: Boolean,
    val passed: Boolean,
    val failureReason: String? = null
)

@Serializable
data class BenchmarkReport(
    val schemaVersion: Int = 1,
    val runId: String,
    val timestampUtc: String,
    val deviceModel: String,
    val deviceTotalRamMb: Long,
    val modelId: String,
    val requestedBackend: HardwareBackend,
    val status: BenchmarkStatus,
    val failureDiagnostic: String? = null,
    val promptMetrics: List<PromptBenchmarkMetric> = emptyList(),
    val summary: BenchmarkSummary? = null,
    val toolCallProbes: List<ToolCallProbeResult> = emptyList()
)
