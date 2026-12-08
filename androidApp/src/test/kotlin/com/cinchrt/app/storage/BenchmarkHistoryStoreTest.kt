package com.cinchrt.app.storage

import com.cinchrt.shared.benchmark.BenchmarkReport
import com.cinchrt.shared.benchmark.BenchmarkStatus
import com.cinchrt.shared.benchmark.BenchmarkSummary
import com.cinchrt.shared.benchmark.PromptBenchmarkMetric
import com.cinchrt.shared.benchmark.ToolCallProbeResult
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BenchmarkHistoryStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
    }

    @Test
    fun `persists benchmark reports across store reloads and preserves schemaVersion 1`() = runTest {
        val store1 = BenchmarkHistoryStore(filesDir)
        val npuReport = sampleReport(runId = "run-npu-1", modelId = "gemma-4-e2b", backend = HardwareBackend.NPU)
        val gpuReport = sampleReport(runId = "run-gpu-1", modelId = "qwen-2.5-coder-3b", backend = HardwareBackend.GPU)

        store1.saveReport(npuReport)
        store1.saveReport(gpuReport)

        val historyFile = File(filesDir, BenchmarkHistoryStore.FILE_NAME)
        assertTrue(historyFile.exists())
        val rawJson = historyFile.readText()
        assertTrue(rawJson.contains("\"schemaVersion\": 1"))

        // Reload with a fresh repository instance simulating app restart.
        val store2 = BenchmarkHistoryStore(filesDir)
        assertEquals(2, store2.reports.value.size)
        assertEquals("run-gpu-1", store2.reports.value[0].runId)
        assertEquals("run-npu-1", store2.reports.value[1].runId)
        assertEquals(1, store2.getByRunId("run-npu-1")?.schemaVersion)

        // Side-by-side filtering
        val npuFiltered = store2.listForComparison(backend = HardwareBackend.NPU)
        assertEquals(1, npuFiltered.size)
        assertEquals("run-npu-1", npuFiltered.single().runId)

        val modelFiltered = store2.listForComparison(modelId = "qwen-2.5-coder-3b")
        assertEquals(1, modelFiltered.size)
        assertEquals("run-gpu-1", modelFiltered.single().runId)
    }

    @Test
    fun `exportReportJson and importReportJson round-trip cleanly with schemaVersion 1`() = runTest {
        val store = BenchmarkHistoryStore(filesDir)
        val report = sampleReport(runId = "run-export-1", modelId = "gemma-4-e4b", backend = HardwareBackend.CPU)

        val exportedJson = store.exportReportJson(report)
        assertTrue(exportedJson.contains("\"schemaVersion\": 1"))

        val roundTripped = store.importReportJson(exportedJson)
        assertEquals(report, roundTripped)
        assertEquals(1, roundTripped.schemaVersion)
    }

    @Test
    fun `exportReportJson and importReportJson reject unsupported schemaVersion and invalid json`() = runTest {
        val store = BenchmarkHistoryStore(filesDir)
        val report = sampleReport(runId = "run-invalid-schema", modelId = "gemma-4-e4b", backend = HardwareBackend.CPU)
        val validJson = store.exportReportJson(report)

        val unsupportedExportError = runCatching {
            store.exportReportJson(report.copy(schemaVersion = 2))
        }.exceptionOrNull()
        assertTrue(unsupportedExportError is IllegalArgumentException)

        val unsupportedImportError = runCatching {
            store.importReportJson(validJson.replace("\"schemaVersion\": 1", "\"schemaVersion\": 99"))
        }.exceptionOrNull()
        assertTrue(unsupportedImportError is IllegalArgumentException)

        val blankImportError = runCatching {
            store.importReportJson("   ")
        }.exceptionOrNull()
        assertTrue(blankImportError is IllegalArgumentException)

        val malformedImportError = runCatching {
            store.importReportJson("{not-valid-json")
        }.exceptionOrNull()
        assertTrue(malformedImportError is IllegalArgumentException)
    }

    @Test
    fun `deleteReport and clear update state and disk storage`() = runTest {
        val store = BenchmarkHistoryStore(filesDir)
        store.saveReport(sampleReport("run-1", "m1", HardwareBackend.CPU))
        store.saveReport(sampleReport("run-2", "m2", HardwareBackend.GPU))

        assertTrue(store.deleteReport("run-1"))
        assertFalse(store.deleteReport("non-existent"))
        assertNull(store.getByRunId("run-1"))
        assertNotNull(store.getByRunId("run-2"))

        val reloaded = BenchmarkHistoryStore(filesDir)
        assertEquals(1, reloaded.reports.value.size)

        reloaded.clear()
        assertTrue(reloaded.reports.value.isEmpty())
        assertTrue(BenchmarkHistoryStore(filesDir).reports.value.isEmpty())
    }

    private fun sampleReport(
        runId: String,
        modelId: String,
        backend: HardwareBackend,
    ) = BenchmarkReport(
        schemaVersion = 1,
        runId = runId,
        timestampUtc = "2026-11-26T12:00:00Z",
        deviceModel = "Pixel Fold",
        deviceTotalRamMb = 12288L,
        modelId = modelId,
        requestedBackend = backend,
        status = BenchmarkStatus.PASSED,
        promptMetrics = listOf(
            PromptBenchmarkMetric(
                promptId = "p1",
                promptLabel = "Kotlin QuickSort",
                ttftMs = 140L,
                prefillTokens = 64,
                prefillTokensPerSec = 180.5,
                decodeTokens = 128,
                decodeTokensPerSec = 28.4,
                totalLatencyMs = 4650L,
                peakMemoryMb = 2400L,
                outputChars = 512,
            ),
        ),
        summary = BenchmarkSummary(
            promptCount = 1,
            avgTtftMs = 140.0,
            avgPrefillTokensPerSec = 180.5,
            avgDecodeTokensPerSec = 28.4,
            totalDurationMs = 4650L,
            peakMemoryMb = 2400L,
            activeBackend = backend,
            toolProbePassedCount = 1,
            toolProbeTotalCount = 1,
        ),
        toolCallProbes = listOf(
            ToolCallProbeResult(
                caseId = "read_file_1",
                rawOutput = """{"tool":"read_file","args":{"path":"Main.kt"}}""",
                jsonValid = true,
                toolNameMatched = true,
                requiredArgsValid = true,
                passed = true,
            ),
        ),
    )
}
