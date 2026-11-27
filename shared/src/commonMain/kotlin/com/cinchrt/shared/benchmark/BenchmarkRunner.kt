@file:OptIn(ExperimentalTime::class)

package com.cinchrt.shared.benchmark

import com.cinchrt.shared.engine.BackendUnavailableException
import com.cinchrt.shared.engine.EngineException
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.engine.InferenceEngine
import com.cinchrt.shared.engine.TokenStreamEvent
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

data class BenchmarkPrompt(
    val id: String,
    val label: String,
    val prompt: String
)

/**
 * Executes standardized multi-prompt coding benchmarks and optional dry-run tool-call conformance
 * probes against an [InferenceEngine] under strict backend pinning ([BackendPolicy.Strict]).
 */
class BenchmarkRunner(
    private val engine: InferenceEngine,
    private val prompts: List<BenchmarkPrompt> = defaultPrompts,
    private val probeCases: List<ToolCallProbeCase> = ToolCallProbeSuite.defaultCases,
    private val generationConfig: GenerationConfig = GenerationConfig(
        maxOutputTokens = 256,
        temperature = 0.0f,
        topK = 1,
        enableThinking = false,
        thinkingTokenBudget = 0
    ),
    private val timestampUtcProvider: () -> String = { Clock.System.now().toString() },
    private val runIdProvider: () -> String = { defaultRunId() }
) {
    init {
        require(prompts.isNotEmpty()) { "Benchmark prompt suite must not be empty" }
    }

    /**
     * Loads the model on [requestedBackend] using [BackendPolicy.Strict], executes the coding
     * prompt suite sequentially (plus optional [ToolCallProbeSuite] cases), aggregates summary
     * metrics, and guarantees [InferenceEngine.unload] in `finally`.
     */
    suspend fun runBenchmark(
        modelId: String,
        modelPath: String,
        cacheDir: String,
        deviceModel: String,
        deviceTotalRamMb: Long,
        requestedBackend: HardwareBackend,
        includeToolCallProbes: Boolean = true,
        maxTokens: Int = 2048,
        cpuThreads: Int = 4
    ): BenchmarkReport {
        val runId = runIdProvider()
        val timestampUtc = timestampUtcProvider()

        return try {
            val loadRequest = EngineLoadRequest(
                modelId = modelId,
                modelPath = modelPath,
                cacheDir = cacheDir,
                backendPolicy = BackendPolicy.Strict(requestedBackend),
                maxTokens = maxTokens,
                cpuThreads = cpuThreads
            )

            val loadResult = try {
                engine.load(loadRequest)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                return failureReport(
                    runId = runId,
                    timestampUtc = timestampUtc,
                    deviceModel = deviceModel,
                    deviceTotalRamMb = deviceTotalRamMb,
                    modelId = modelId,
                    requestedBackend = requestedBackend,
                    error = error
                )
            }

            val loadedBackend = loadResult.getOrElse { error ->
                return failureReport(
                    runId = runId,
                    timestampUtc = timestampUtc,
                    deviceModel = deviceModel,
                    deviceTotalRamMb = deviceTotalRamMb,
                    modelId = modelId,
                    requestedBackend = requestedBackend,
                    error = error
                )
            }

            val promptMetrics = mutableListOf<PromptBenchmarkMetric>()
            for (promptSpec in prompts) {
                when (val outcome = executePrompt(promptSpec)) {
                    is PromptExecutionOutcome.Success -> {
                        promptMetrics += outcome.metric
                    }
                    is PromptExecutionOutcome.Failure -> {
                        promptMetrics += outcome.partialMetric
                        return BenchmarkReport(
                            schemaVersion = BenchmarkReportJson.CURRENT_SCHEMA_VERSION,
                            runId = runId,
                            timestampUtc = timestampUtc,
                            deviceModel = deviceModel,
                            deviceTotalRamMb = deviceTotalRamMb,
                            modelId = modelId,
                            requestedBackend = requestedBackend,
                            status = if (outcome.isOom) BenchmarkStatus.OUT_OF_MEMORY else BenchmarkStatus.FAILED,
                            failureDiagnostic = outcome.diagnostic,
                            promptMetrics = promptMetrics.toList()
                        )
                    }
                }
            }

            val probeResults = mutableListOf<ToolCallProbeResult>()
            if (includeToolCallProbes) {
                for (probeCase in probeCases) {
                    when (val outcome = executeProbe(probeCase)) {
                        is ProbeExecutionOutcome.Evaluated -> {
                            probeResults += outcome.result
                        }
                        is ProbeExecutionOutcome.OutOfMemory -> {
                            return BenchmarkReport(
                                schemaVersion = BenchmarkReportJson.CURRENT_SCHEMA_VERSION,
                                runId = runId,
                                timestampUtc = timestampUtc,
                                deviceModel = deviceModel,
                                deviceTotalRamMb = deviceTotalRamMb,
                                modelId = modelId,
                                requestedBackend = requestedBackend,
                                status = BenchmarkStatus.OUT_OF_MEMORY,
                                failureDiagnostic = outcome.diagnostic,
                                promptMetrics = promptMetrics.toList(),
                                toolCallProbes = probeResults.toList()
                            )
                        }
                    }
                }
            }

            val summary = buildSummary(
                promptMetrics = promptMetrics,
                activeBackend = loadedBackend,
                probeResults = probeResults
            )

            BenchmarkReport(
                schemaVersion = BenchmarkReportJson.CURRENT_SCHEMA_VERSION,
                runId = runId,
                timestampUtc = timestampUtc,
                deviceModel = deviceModel,
                deviceTotalRamMb = deviceTotalRamMb,
                modelId = modelId,
                requestedBackend = requestedBackend,
                status = BenchmarkStatus.PASSED,
                promptMetrics = promptMetrics.toList(),
                summary = summary,
                toolCallProbes = probeResults.toList()
            )
        } finally {
            withContext(NonCancellable) {
                engine.unload()
            }
        }
    }

    private suspend fun executePrompt(promptSpec: BenchmarkPrompt): PromptExecutionOutcome {
        val outputBuilder = StringBuilder()
        var completed: TokenStreamEvent.Completed? = null
        var failed: TokenStreamEvent.Failed? = null

        try {
            engine.generateStream(promptSpec.prompt, generationConfig).collect { event ->
                when (event) {
                    is TokenStreamEvent.ThinkingToken,
                    is TokenStreamEvent.ToolCallEvent -> Unit
                    is TokenStreamEvent.Token -> outputBuilder.append(event.text)
                    is TokenStreamEvent.Completed -> completed = event
                    is TokenStreamEvent.Failed -> failed = event
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val isOom = isOutOfMemoryError(error)
            val diagnostic = error.message ?: "Prompt '${promptSpec.id}' failed"
            return PromptExecutionOutcome.Failure(
                isOom = isOom,
                diagnostic = diagnostic,
                partialMetric = PromptBenchmarkMetric(
                    promptId = promptSpec.id,
                    promptLabel = promptSpec.label,
                    ttftMs = 0L,
                    prefillTokens = 0,
                    prefillTokensPerSec = 0.0,
                    decodeTokens = 0,
                    decodeTokensPerSec = 0.0,
                    totalLatencyMs = 0L,
                    peakMemoryMb = 0L,
                    outputChars = outputBuilder.length,
                    errorMessage = diagnostic
                )
            )
        }

        failed?.let { failure ->
            val isOom = isOomCodeOrMessage(failure.errorCode, failure.message)
            val diagnostic = "${failure.errorCode}: ${failure.message}"
            return PromptExecutionOutcome.Failure(
                isOom = isOom,
                diagnostic = diagnostic,
                partialMetric = PromptBenchmarkMetric(
                    promptId = promptSpec.id,
                    promptLabel = promptSpec.label,
                    ttftMs = 0L,
                    prefillTokens = 0,
                    prefillTokensPerSec = 0.0,
                    decodeTokens = 0,
                    decodeTokensPerSec = 0.0,
                    totalLatencyMs = 0L,
                    peakMemoryMb = 0L,
                    outputChars = outputBuilder.length,
                    errorMessage = diagnostic
                )
            )
        }

        val terminal = completed ?: return PromptExecutionOutcome.Failure(
            isOom = false,
            diagnostic = "Stream for prompt '${promptSpec.id}' ended without completion event",
            partialMetric = PromptBenchmarkMetric(
                promptId = promptSpec.id,
                promptLabel = promptSpec.label,
                ttftMs = 0L,
                prefillTokens = 0,
                prefillTokensPerSec = 0.0,
                decodeTokens = 0,
                decodeTokensPerSec = 0.0,
                totalLatencyMs = 0L,
                peakMemoryMb = 0L,
                outputChars = outputBuilder.length,
                errorMessage = "Stream ended without completion event"
            )
        )

        val outputText = if (terminal.fullText.isNotEmpty()) terminal.fullText else outputBuilder.toString()
        val telemetry = terminal.telemetry
        return PromptExecutionOutcome.Success(
            PromptBenchmarkMetric(
                promptId = promptSpec.id,
                promptLabel = promptSpec.label,
                ttftMs = telemetry.ttftMs,
                prefillTokens = telemetry.prefillTokens,
                prefillTokensPerSec = telemetry.prefillTokensPerSec,
                decodeTokens = telemetry.decodeTokens,
                decodeTokensPerSec = telemetry.decodeTokensPerSec,
                totalLatencyMs = telemetry.totalLatencyMs,
                peakMemoryMb = telemetry.peakMemoryMb,
                outputChars = outputText.length
            )
        )
    }

    private suspend fun executeProbe(probeCase: ToolCallProbeCase): ProbeExecutionOutcome {
        val outputBuilder = StringBuilder()
        var completedText: String? = null
        var failed: TokenStreamEvent.Failed? = null

        try {
            engine.generateStream(probeCase.prompt, generationConfig).collect { event ->
                when (event) {
                    is TokenStreamEvent.ThinkingToken,
                    is TokenStreamEvent.ToolCallEvent -> Unit
                    is TokenStreamEvent.Token -> outputBuilder.append(event.text)
                    is TokenStreamEvent.Completed -> completedText = event.fullText
                    is TokenStreamEvent.Failed -> failed = event
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (isOutOfMemoryError(error)) {
                return ProbeExecutionOutcome.OutOfMemory(
                    error.message ?: "Out of memory during tool-call probe '${probeCase.id}'"
                )
            }
            return ProbeExecutionOutcome.Evaluated(
                ToolCallProbeResult(
                    caseId = probeCase.id,
                    rawOutput = outputBuilder.toString(),
                    jsonValid = false,
                    toolNameMatched = false,
                    requiredArgsValid = false,
                    passed = false,
                    failureReason = "Generation failed: ${error.message ?: "Unknown error"}"
                )
            )
        }

        failed?.let { failure ->
            if (isOomCodeOrMessage(failure.errorCode, failure.message)) {
                return ProbeExecutionOutcome.OutOfMemory("${failure.errorCode}: ${failure.message}")
            }
            return ProbeExecutionOutcome.Evaluated(
                ToolCallProbeResult(
                    caseId = probeCase.id,
                    rawOutput = outputBuilder.toString(),
                    jsonValid = false,
                    toolNameMatched = false,
                    requiredArgsValid = false,
                    passed = false,
                    failureReason = "Generation failed (${failure.errorCode}): ${failure.message}"
                )
            )
        }

        val rawOutput = completedText?.takeIf { it.isNotEmpty() } ?: outputBuilder.toString()
        return ProbeExecutionOutcome.Evaluated(
            ToolCallProbeSuite.evaluateOutput(probeCase, rawOutput)
        )
    }

    private fun buildSummary(
        promptMetrics: List<PromptBenchmarkMetric>,
        activeBackend: HardwareBackend,
        probeResults: List<ToolCallProbeResult>
    ): BenchmarkSummary {
        val count = promptMetrics.size
        val avgTtftMs = if (count > 0) promptMetrics.map { it.ttftMs.toDouble() }.average() else 0.0
        val avgPrefill = if (count > 0) promptMetrics.map { it.prefillTokensPerSec }.average() else 0.0
        val avgDecode = if (count > 0) promptMetrics.map { it.decodeTokensPerSec }.average() else 0.0
        val totalDurationMs = promptMetrics.sumOf { it.totalLatencyMs }
        val peakMemoryMb = promptMetrics.maxOfOrNull { it.peakMemoryMb } ?: 0L

        return BenchmarkSummary(
            promptCount = count,
            avgTtftMs = avgTtftMs,
            avgPrefillTokensPerSec = avgPrefill,
            avgDecodeTokensPerSec = avgDecode,
            totalDurationMs = totalDurationMs,
            peakMemoryMb = peakMemoryMb,
            activeBackend = activeBackend,
            toolProbePassedCount = probeResults.count { it.passed },
            toolProbeTotalCount = probeResults.size
        )
    }

    private fun failureReport(
        runId: String,
        timestampUtc: String,
        deviceModel: String,
        deviceTotalRamMb: Long,
        modelId: String,
        requestedBackend: HardwareBackend,
        error: Throwable
    ): BenchmarkReport {
        val status = when {
            isOutOfMemoryError(error) -> BenchmarkStatus.OUT_OF_MEMORY
            error is BackendUnavailableException -> BenchmarkStatus.BACKEND_UNAVAILABLE
            else -> BenchmarkStatus.FAILED
        }
        val diagnostic = formatDiagnostic(requestedBackend, error)
        return BenchmarkReport(
            schemaVersion = BenchmarkReportJson.CURRENT_SCHEMA_VERSION,
            runId = runId,
            timestampUtc = timestampUtc,
            deviceModel = deviceModel,
            deviceTotalRamMb = deviceTotalRamMb,
            modelId = modelId,
            requestedBackend = requestedBackend,
            status = status,
            failureDiagnostic = diagnostic
        )
    }

    private fun formatDiagnostic(requestedBackend: HardwareBackend, error: Throwable): String {
        if (error is BackendUnavailableException && error.attempts.isNotEmpty()) {
            val attemptsText = error.attempts.joinToString("; ") { attempt ->
                "${attempt.backend} [${attempt.errorCode}]: ${attempt.message}"
            }
            return "Strict backend $requestedBackend failed: $attemptsText"
        }
        return error.message?.takeIf { it.isNotBlank() }
            ?: "Benchmark failed on backend $requestedBackend (${error::class.simpleName ?: "Error"})"
    }

    private fun isOutOfMemoryError(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            when (current) {
                is OutOfMemoryError -> return true
                is EngineException -> if (isOomCodeOrMessage(current.errorCode, current.message)) return true
                is BackendUnavailableException -> {
                    if (current.attempts.any { isOomCodeOrMessage(it.errorCode, it.message) }) {
                        return true
                    }
                }
            }
            if (isOomCodeOrMessage("", current.message ?: "")) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private fun isOomCodeOrMessage(errorCode: String, message: String): Boolean {
        if (errorCode.equals("OUT_OF_MEMORY", ignoreCase = true)) return true
        return message.contains("OUT_OF_MEMORY", ignoreCase = true) ||
            message.contains("out of memory", ignoreCase = true) ||
            message.contains("out-of-memory", ignoreCase = true)
    }

    private sealed interface PromptExecutionOutcome {
        data class Success(val metric: PromptBenchmarkMetric) : PromptExecutionOutcome
        data class Failure(
            val isOom: Boolean,
            val diagnostic: String,
            val partialMetric: PromptBenchmarkMetric
        ) : PromptExecutionOutcome
    }

    private sealed interface ProbeExecutionOutcome {
        data class Evaluated(val result: ToolCallProbeResult) : ProbeExecutionOutcome
        data class OutOfMemory(val diagnostic: String) : ProbeExecutionOutcome
    }

    companion object {
        val defaultPrompts: List<BenchmarkPrompt> = listOf(
            BenchmarkPrompt(
                id = "code_synthesis",
                label = "Function Synthesis",
                prompt = """
                    Write a pure Kotlin function `binarySearch(sorted: IntArray, target: Int): Int`
                    that returns the index of `target` or `-1` if absent, handling empty arrays
                    without integer overflow when computing the midpoint.
                """.trimIndent()
            ),
            BenchmarkPrompt(
                id = "bug_diagnosis",
                label = "Bug Diagnosis",
                prompt = """
                    Identify the bug in the following Kotlin snippet and show the corrected code:
                    ```kotlin
                    fun average(values: List<Int>): Double {
                        var sum = 0
                        for (i in 0..values.size) {
                            sum += values[i]
                        }
                        return sum.toDouble() / values.size
                    }
                    ```
                """.trimIndent()
            ),
            BenchmarkPrompt(
                id = "diff_refactor",
                label = "Diff & Refactor Explanation",
                prompt = """
                    Explain the behavioral and thread-safety differences introduced by this unified diff:
                    ```diff
                    - fun fetchTokens(onToken: (String) -> Unit) {
                    -     thread { emitAll(onToken) }
                    - }
                    + fun streamTokens(): Flow<String> = flow {
                    +     emitAllTokens()
                    + }.flowOn(Dispatchers.IO)
                    ```
                """.trimIndent()
            )
        )

        /**
         * Computes the median TTFT (ms) from a list of [PromptBenchmarkMetric] entries.
         */
        fun medianTtftMs(metrics: List<PromptBenchmarkMetric>): Double {
            if (metrics.isEmpty()) return 0.0
            val sorted = metrics.map { it.ttftMs }.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) {
                sorted[mid].toDouble()
            } else {
                (sorted[mid - 1] + sorted[mid]) / 2.0
            }
        }

        private fun defaultRunId(): String {
            val epochMs = Clock.System.now().toEpochMilliseconds()
            val suffix = Random.nextInt(1000, 9999)
            return "bench-$epochMs-$suffix"
        }
    }
}
