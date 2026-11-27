package com.cinchrt.shared.benchmark

import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BenchmarkRunnerTest {

    @Test
    fun runsMultiPromptSuiteAndToolProbesWithAggregatedMetricsAndCleanUnload() = runTest {
        val engine = FakeInferenceEngine(
            FakeInferenceConfig(
                promptMatcher = { prompt ->
                    when {
                        "read_file" in prompt -> listOf(
                            """{"tool":"read_file","arguments":{"path":"src/Main.kt","startLine":1,"endLine":50}}"""
                        )
                        "apply_patch" in prompt -> listOf(
                            "```json\n",
                            """{"tool":"apply_patch","arguments":{"path":"src/Calculator.kt","patch":"@@ -1 +1 @@","dryRun":true}}""",
                            "\n```"
                        )
                        "run_command" in prompt -> listOf(
                            """{"tool":"run_command","arguments":{"command":"./gradlew test","workingDir":"."}}"""
                        )
                        else -> listOf("fun ", "binarySearch()", " { }")
                    }
                },
                ttftMs = 40L,
                perTokenDelayMs = 20L,
                prefillTokensOverride = 20,
                peakMemoryByBackend = mapOf(HardwareBackend.GPU to 3400L)
            )
        )

        val runner = BenchmarkRunner(
            engine = engine,
            timestampUtcProvider = { "2026-11-26T20:00:00Z" },
            runIdProvider = { "run-test-001" }
        )

        assertTrue(BenchmarkRunner.defaultPrompts.size >= 3)

        val report = runner.runBenchmark(
            modelId = "qwen-2.5-coder-3b-int4",
            modelPath = "/models/qwen.litertlm",
            cacheDir = "/cache",
            deviceModel = "Pixel Fold",
            deviceTotalRamMb = 12288L,
            requestedBackend = HardwareBackend.GPU,
            includeToolCallProbes = true
        )

        assertEquals(1, report.schemaVersion)
        assertEquals("run-test-001", report.runId)
        assertEquals("2026-11-26T20:00:00Z", report.timestampUtc)
        assertEquals("Pixel Fold", report.deviceModel)
        assertEquals(12288L, report.deviceTotalRamMb)
        assertEquals("qwen-2.5-coder-3b-int4", report.modelId)
        assertEquals(HardwareBackend.GPU, report.requestedBackend)
        assertEquals(BenchmarkStatus.PASSED, report.status)
        assertNull(report.failureDiagnostic)

        assertEquals(BenchmarkRunner.defaultPrompts.size, report.promptMetrics.size)
        report.promptMetrics.forEach { metric ->
            assertEquals(40L, metric.ttftMs)
            assertEquals(20, metric.prefillTokens)
            assertEquals(500.0, metric.prefillTokensPerSec)
            assertEquals(3, metric.decodeTokens)
            assertEquals(75.0, metric.decodeTokensPerSec)
            assertEquals(80L, metric.totalLatencyMs)
            assertEquals(3400L, metric.peakMemoryMb)
            assertTrue(metric.outputChars > 0)
        }
        assertEquals(40.0, BenchmarkRunner.medianTtftMs(report.promptMetrics))

        val summary = assertNotNull(report.summary)
        assertEquals(BenchmarkRunner.defaultPrompts.size, summary.promptCount)
        assertEquals(40.0, summary.avgTtftMs)
        assertEquals(500.0, summary.avgPrefillTokensPerSec)
        assertEquals(75.0, summary.avgDecodeTokensPerSec)
        assertEquals(80L * BenchmarkRunner.defaultPrompts.size, summary.totalDurationMs)
        assertEquals(3400L, summary.peakMemoryMb)
        assertEquals(HardwareBackend.GPU, summary.activeBackend)
        assertEquals(3, summary.toolProbeTotalCount)
        assertEquals(3, summary.toolProbePassedCount)
        assertTrue(report.toolCallProbes.all { it.passed })

        // Verify engine was unloaded cleanly in finally
        assertNull(engine.activeBackend)
        assertTrue(engine.factory.createdEngines.single().isClosed)
    }

    @Test
    fun strictBackendFailureReturnsBackendUnavailableWithoutFallback() = runTest {
        val engine = FakeInferenceEngine()
        engine.failBackend(
            backend = HardwareBackend.NPU,
            errorCode = "NPU_DELEGATE_MISSING",
            message = "HTP hexagon delegate not available"
        )
        val runner = BenchmarkRunner(
            engine = engine,
            timestampUtcProvider = { "2026-11-26T20:05:00Z" },
            runIdProvider = { "run-npu-fail" }
        )

        val report = runner.runBenchmark(
            modelId = "gemma-3-4b-it",
            modelPath = "/models/gemma.litertlm",
            cacheDir = "/cache",
            deviceModel = "Pixel Fold",
            deviceTotalRamMb = 12288L,
            requestedBackend = HardwareBackend.NPU
        )

        assertEquals(BenchmarkStatus.BACKEND_UNAVAILABLE, report.status)
        assertEquals(HardwareBackend.NPU, report.requestedBackend)
        assertNull(report.summary)
        assertTrue(report.promptMetrics.isEmpty())
        assertTrue(report.toolCallProbes.isEmpty())

        val diagnostic = assertNotNull(report.failureDiagnostic)
        assertTrue(diagnostic.contains("NPU_DELEGATE_MISSING"))
        assertTrue(diagnostic.contains("HTP hexagon delegate not available"))

        // Strict policy must never fall back to GPU or CPU
        assertEquals(listOf(HardwareBackend.NPU), engine.factory.openAttempts.map { it.second })
        assertNull(engine.activeBackend)
    }

    @Test
    fun mapsOomOnLoadAndDuringGenerationToOutOfMemoryStatus() = runTest {
        val engine = FakeInferenceEngine()
        engine.simulateOomOnLoad(HardwareBackend.GPU)
        val runner = BenchmarkRunner(
            engine = engine,
            timestampUtcProvider = { "2026-11-26T20:10:00Z" },
            runIdProvider = { "run-oom-load" }
        )

        val loadOomReport = runner.runBenchmark(
            modelId = "gemma-4-26b-a4b",
            modelPath = "/models/gemma26b.litertlm",
            cacheDir = "/cache",
            deviceModel = "Pixel 8",
            deviceTotalRamMb = 8192L,
            requestedBackend = HardwareBackend.GPU
        )

        assertEquals(BenchmarkStatus.OUT_OF_MEMORY, loadOomReport.status)
        assertNotNull(loadOomReport.failureDiagnostic)
        assertNull(engine.activeBackend)

        engine.clearBackendFailure(HardwareBackend.GPU)
        engine.simulateOomDuringGeneration(afterTokens = 1)

        val genOomReport = runner.runBenchmark(
            modelId = "gemma-4-26b-a4b",
            modelPath = "/models/gemma26b.litertlm",
            cacheDir = "/cache",
            deviceModel = "Pixel 8",
            deviceTotalRamMb = 8192L,
            requestedBackend = HardwareBackend.CPU
        )

        assertEquals(BenchmarkStatus.OUT_OF_MEMORY, genOomReport.status)
        assertNotNull(genOomReport.failureDiagnostic)
        assertNull(engine.activeBackend)
        assertTrue(engine.factory.createdEngines.single().isClosed)
    }

    @Test
    fun skipsToolCallProbesWhenDisabledAndRoundTripsJsonSchemaV1() = runTest {
        val engine = FakeInferenceEngine()
        val runner = BenchmarkRunner(
            engine = engine,
            timestampUtcProvider = { "2026-11-26T20:15:00Z" },
            runIdProvider = { "run-json-roundtrip" }
        )

        val report = runner.runBenchmark(
            modelId = "qwen-2.5-coder-3b-int4",
            modelPath = "/models/qwen.litertlm",
            cacheDir = "/cache",
            deviceModel = "Pixel Fold",
            deviceTotalRamMb = 12288L,
            requestedBackend = HardwareBackend.CPU,
            includeToolCallProbes = false
        )

        assertEquals(BenchmarkStatus.PASSED, report.status)
        assertTrue(report.toolCallProbes.isEmpty())
        assertEquals(0, report.summary?.toolProbeTotalCount)

        val encoded = BenchmarkReportJson.encode(report)
        assertTrue(encoded.contains("\"schemaVersion\": 1"))
        val decoded = BenchmarkReportJson.decode(encoded)
        assertEquals(report, decoded)

        // Unknown fields are ignored cleanly
        val withUnknownField = encoded.replaceFirst(
            "\"schemaVersion\": 1,",
            "\"schemaVersion\": 1,\n    \"extraFutureField\": \"ignored\","
        )
        assertEquals(report, BenchmarkReportJson.decode(withUnknownField))

        // Unsupported schemaVersion is rejected on both encode and decode
        assertFailsWith<IllegalArgumentException> {
            BenchmarkReportJson.encode(report.copy(schemaVersion = 2))
        }
        assertFailsWith<IllegalArgumentException> {
            BenchmarkReportJson.decode(encoded.replace("\"schemaVersion\": 1", "\"schemaVersion\": 99"))
        }
        assertFailsWith<IllegalArgumentException> {
            BenchmarkReportJson.decode("")
        }
        assertFailsWith<IllegalArgumentException> {
            BenchmarkReportJson.decode("{invalid-json")
        }
    }
}
