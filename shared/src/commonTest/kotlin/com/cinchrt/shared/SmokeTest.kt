package com.cinchrt.shared

import com.cinchrt.shared.benchmark.BenchmarkReport
import com.cinchrt.shared.benchmark.BenchmarkStatus
import com.cinchrt.shared.benchmark.BenchmarkSummary
import com.cinchrt.shared.benchmark.PromptBenchmarkMetric
import com.cinchrt.shared.benchmark.ToolCallProbeCase
import com.cinchrt.shared.benchmark.ToolCallProbeResult
import com.cinchrt.shared.engine.BackendUnavailableException
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.DownloadProgress
import com.cinchrt.shared.model.DownloadStatus
import com.cinchrt.shared.model.FallbackAttempt
import com.cinchrt.shared.model.GenerationTelemetry
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelCatalogEntry
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.model.ModelTier
import com.cinchrt.shared.model.RamCompatibility
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SmokeTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun domainAndBenchmarkContractsRoundTripThroughJson() {
        val entry = ModelCatalogEntry(
            id = "qwen-2.5-coder-3b-int4",
            displayName = "Qwen 2.5 Coder 3B (INT4)",
            parameterCountLabel = "3B",
            quantization = "INT4",
            fileSizeBytes = 1_800_000_000L,
            estimatedRamMb = 3200,
            sha256 = "abc123",
            downloadUrl = "https://huggingface.co/example/model.litertlm",
            requiresHfToken = false,
            tier = ModelTier.PRIMARY_MOBILE,
            supportedBackends = listOf(HardwareBackend.NPU, HardwareBackend.GPU, HardwareBackend.CPU),
            description = "Compact on-device coding model"
        )
        val decodedEntry = json.decodeFromString<ModelCatalogEntry>(json.encodeToString(entry))
        assertEquals(entry, decodedEntry)

        val installed = InstalledModelRecord(
            id = entry.id,
            displayName = entry.displayName,
            filePath = "/data/user/0/com.cinchrt.app/files/models/qwen.litertlm",
            fileSizeBytes = entry.fileSizeBytes,
            sha256 = entry.sha256,
            source = ModelSource.CATALOG_DOWNLOAD,
            installedAtEpochMs = 1_700_000_000_000L,
            catalogEntryId = entry.id,
            parameterCountLabel = entry.parameterCountLabel,
            quantization = entry.quantization,
            estimatedRamMb = entry.estimatedRamMb,
            tier = entry.tier
        )
        assertEquals(installed, json.decodeFromString<InstalledModelRecord>(json.encodeToString(installed)))

        val progress = DownloadProgress(
            modelId = entry.id,
            status = DownloadStatus.DOWNLOADING,
            bytesDownloaded = 500L,
            totalBytes = 1000L
        )
        assertEquals(0.5f, progress.progressFraction)
        assertEquals(progress, json.decodeFromString<DownloadProgress>(json.encodeToString(progress)))

        val autoPolicy = BackendPolicy.Auto()
        assertEquals(
            listOf(HardwareBackend.GPU, HardwareBackend.NPU, HardwareBackend.CPU),
            autoPolicy.order
        )
        val policy: BackendPolicy = autoPolicy
        assertEquals(policy, json.decodeFromString<BackendPolicy>(json.encodeToString(policy)))
        assertEquals(RamCompatibility.RECOMMENDED, RamCompatibility.valueOf("RECOMMENDED"))

        val report = BenchmarkReport(
            runId = "run-1",
            timestampUtc = "2026-11-26T20:00:00Z",
            deviceModel = "Pixel Fold",
            deviceTotalRamMb = 12288L,
            modelId = entry.id,
            requestedBackend = HardwareBackend.GPU,
            status = BenchmarkStatus.PASSED,
            promptMetrics = listOf(
                PromptBenchmarkMetric(
                    promptId = "p1",
                    promptLabel = "FizzBuzz",
                    ttftMs = 120L,
                    prefillTokens = 32,
                    prefillTokensPerSec = 250.0,
                    decodeTokens = 64,
                    decodeTokensPerSec = 28.5,
                    totalLatencyMs = 2365L,
                    peakMemoryMb = 2800L,
                    outputChars = 210
                )
            ),
            summary = BenchmarkSummary(
                promptCount = 1,
                avgTtftMs = 120.0,
                avgPrefillTokensPerSec = 250.0,
                avgDecodeTokensPerSec = 28.5,
                totalDurationMs = 2365L,
                peakMemoryMb = 2800L,
                activeBackend = HardwareBackend.GPU,
                toolProbePassedCount = 1,
                toolProbeTotalCount = 1
            ),
            toolCallProbes = listOf(
                ToolCallProbeResult(
                    caseId = "probe-read-file",
                    rawOutput = """{"tool":"read_file","path":"README.md"}""",
                    jsonValid = true,
                    toolNameMatched = true,
                    requiredArgsValid = true,
                    passed = true
                )
            )
        )
        val decodedReport = json.decodeFromString<BenchmarkReport>(json.encodeToString(report))
        assertEquals(report, decodedReport)
        assertEquals(1, decodedReport.schemaVersion)

        val probeCase = ToolCallProbeCase(
            id = "probe-read-file",
            prompt = "Read README.md",
            expectedToolName = "read_file",
            requiredArgs = mapOf("path" to "string")
        )
        assertEquals(probeCase, json.decodeFromString<ToolCallProbeCase>(json.encodeToString(probeCase)))

        val telemetry = GenerationTelemetry(
            activeBackend = HardwareBackend.GPU,
            fallbackHistory = listOf(FallbackAttempt(HardwareBackend.NPU, "UNSUPPORTED", "No NPU")),
            ttftMs = 100L,
            prefillTokens = 20,
            prefillTokensPerSec = 200.0,
            decodeTokens = 40,
            decodeTokensPerSec = 25.0,
            totalLatencyMs = 1700L,
            peakMemoryMb = 2400L
        )
        assertEquals(telemetry, json.decodeFromString<GenerationTelemetry>(json.encodeToString(telemetry)))

        val ex = BackendUnavailableException(
            requestedBackend = HardwareBackend.NPU,
            attempts = telemetry.fallbackHistory,
            message = "NPU unavailable"
        )
        assertTrue(ex.message.contains("NPU"))
    }
}
