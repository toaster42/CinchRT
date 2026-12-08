package com.cinchrt.app.storage

import com.cinchrt.shared.benchmark.BenchmarkReport
import com.cinchrt.shared.benchmark.BenchmarkReportJson
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Local atomic JSON repository for benchmark and tool-call conformance runs
 * (`filesDir/benchmark_history.json`).
 */
class BenchmarkHistoryStore(
    filesDir: File,
    private val json: Json = AtomicJsonStore.DefaultJson,
) {
    private val storeFile = File(filesDir, FILE_NAME)
    private val jsonStore = AtomicJsonStore(
        targetFile = storeFile,
        serializer = ListSerializer(BenchmarkReport.serializer()),
        json = json,
        defaultValue = { emptyList() },
    )

    private val _reports = MutableStateFlow(jsonStore.readSnapshot())
    val reports: StateFlow<List<BenchmarkReport>> = _reports.asStateFlow()

    suspend fun saveReport(report: BenchmarkReport) {
        val updated = jsonStore.update { existing ->
            listOf(report) + existing.filterNot { it.runId == report.runId }
        }
        _reports.value = updated
    }

    suspend fun deleteReport(runId: String): Boolean {
        var found = false
        val updated = jsonStore.update { existing ->
            found = existing.any { it.runId == runId }
            existing.filterNot { it.runId == runId }
        }
        _reports.value = updated
        return found
    }

    suspend fun clear() {
        jsonStore.write(emptyList())
        _reports.value = emptyList()
    }

    fun getByRunId(runId: String): BenchmarkReport? =
        _reports.value.firstOrNull { it.runId == runId }

    fun listForComparison(
        modelId: String? = null,
        backend: HardwareBackend? = null,
    ): List<BenchmarkReport> = _reports.value.filter { report ->
        (modelId == null || report.modelId == modelId) &&
            (backend == null || report.requestedBackend == backend)
    }

    fun exportReportJson(report: BenchmarkReport): String =
        BenchmarkReportJson.encode(report)

    fun importReportJson(rawJson: String): BenchmarkReport =
        BenchmarkReportJson.decode(rawJson)

    fun reload() {
        _reports.value = jsonStore.readSnapshot()
    }

    companion object {
        const val FILE_NAME = "benchmark_history.json"
    }
}
