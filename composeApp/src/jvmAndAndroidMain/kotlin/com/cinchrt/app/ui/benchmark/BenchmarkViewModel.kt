package com.cinchrt.app.ui.benchmark

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.storage.BenchmarkHistoryStore
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.app.workspace.DocumentOutputWriter
import com.cinchrt.shared.benchmark.BenchmarkReport
import com.cinchrt.shared.benchmark.BenchmarkReportJson
import com.cinchrt.shared.benchmark.BenchmarkRunner
import com.cinchrt.shared.chat.ChatSessionController
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelPathSanitizer
import com.cinchrt.shared.model.ModelTier
import com.cinchrt.shared.model.RamCompatibilityClassifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class BenchmarkUiState(
    val installedModels: List<InstalledModelRecord> = emptyList(),
    val selectedModelId: String? = null,
    val selectedBackend: HardwareBackend = HardwareBackend.CPU,
    val includeToolCallProbes: Boolean = true,
    val isRunning: Boolean = false,
    val latestReport: BenchmarkReport? = null,
    val historyReports: List<BenchmarkReport> = emptyList(),
    val compareLeftRunId: String? = null,
    val compareRightRunId: String? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val deviceTotalRamMb: Long = 0L,
    val pendingHighRamModel: InstalledModelRecord? = null,
) {
    val selectedModel: InstalledModelRecord?
        get() = installedModels.firstOrNull { it.id == selectedModelId }

    val compareLeftReport: BenchmarkReport?
        get() = historyReports.firstOrNull { it.runId == compareLeftRunId }

    val compareRightReport: BenchmarkReport?
        get() = historyReports.firstOrNull { it.runId == compareRightRunId }
}

private data class BenchmarkControlsState(
    val selectedModelId: String? = null,
    val selectedBackend: HardwareBackend = HardwareBackend.CPU,
    val includeToolCallProbes: Boolean = true,
    val isRunning: Boolean = false,
    val latestReport: BenchmarkReport? = null,
    val compareLeftRunId: String? = null,
    val compareRightRunId: String? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val deviceTotalRamMb: Long = 0L,
    val pendingHighRamModel: InstalledModelRecord? = null,
)

class BenchmarkViewModel(
    private val benchmarkRunner: BenchmarkRunner,
    private val benchmarkHistoryStore: BenchmarkHistoryStore,
    installedModelsRepository: InstalledModelsRepository,
    private val memoryMonitor: DeviceMemoryMonitor,
    private val chatSessionController: ChatSessionController,
    private val cacheDir: File,
    private val deviceModelName: String,
    private val ramClassifier: RamCompatibilityClassifier = RamCompatibilityClassifier,
    private val documentOutputWriter: DocumentOutputWriter? = null,
) : ViewModel() {

    private val controls = MutableStateFlow(
        BenchmarkControlsState(
            selectedModelId = installedModelsRepository.models.value.firstOrNull()?.id,
            latestReport = benchmarkHistoryStore.reports.value.firstOrNull(),
            compareLeftRunId = benchmarkHistoryStore.reports.value.getOrNull(0)?.runId,
            compareRightRunId = benchmarkHistoryStore.reports.value.getOrNull(1)?.runId,
            deviceTotalRamMb = memoryMonitor.deviceTotalRamMb(),
        ),
    )

    val uiState: StateFlow<BenchmarkUiState> = combine(
        controls,
        installedModelsRepository.models,
        benchmarkHistoryStore.reports,
    ) { ctrl, installed, history ->
        val effectiveModelId = when {
            ctrl.selectedModelId != null && installed.any { it.id == ctrl.selectedModelId } ->
                ctrl.selectedModelId
            else -> installed.firstOrNull()?.id
        }
        val effectiveLeftId = ctrl.compareLeftRunId
            ?.takeIf { id -> history.any { it.runId == id } }
            ?: history.getOrNull(0)?.runId
        val effectiveRightId = ctrl.compareRightRunId
            ?.takeIf { id -> history.any { it.runId == id } }
            ?: history.getOrNull(1)?.runId

        BenchmarkUiState(
            installedModels = installed,
            selectedModelId = effectiveModelId,
            selectedBackend = ctrl.selectedBackend,
            includeToolCallProbes = ctrl.includeToolCallProbes,
            isRunning = ctrl.isRunning,
            latestReport = ctrl.latestReport ?: history.firstOrNull(),
            historyReports = history,
            compareLeftRunId = effectiveLeftId,
            compareRightRunId = effectiveRightId,
            statusMessage = ctrl.statusMessage,
            errorMessage = ctrl.errorMessage,
            deviceTotalRamMb = ctrl.deviceTotalRamMb,
            pendingHighRamModel = ctrl.pendingHighRamModel,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = BenchmarkUiState(
            installedModels = installedModelsRepository.models.value,
            selectedModelId = installedModelsRepository.models.value.firstOrNull()?.id,
            latestReport = benchmarkHistoryStore.reports.value.firstOrNull(),
            historyReports = benchmarkHistoryStore.reports.value,
            compareLeftRunId = benchmarkHistoryStore.reports.value.getOrNull(0)?.runId,
            compareRightRunId = benchmarkHistoryStore.reports.value.getOrNull(1)?.runId,
            deviceTotalRamMb = controls.value.deviceTotalRamMb,
        ),
    )

    fun selectModel(modelId: String) {
        controls.update {
            it.copy(
                selectedModelId = modelId,
                pendingHighRamModel = null,
                errorMessage = null,
            )
        }
    }

    fun selectStrictBackend(backend: HardwareBackend) {
        controls.update { it.copy(selectedBackend = backend, errorMessage = null) }
    }

    fun setIncludeToolCallProbes(enabled: Boolean) {
        controls.update { it.copy(includeToolCallProbes = enabled) }
    }

    fun selectLeftCompareRun(runId: String) {
        controls.update { it.copy(compareLeftRunId = runId) }
    }

    fun selectRightCompareRun(runId: String) {
        controls.update { it.copy(compareRightRunId = runId) }
    }

    fun selectLatestReport(report: BenchmarkReport) {
        controls.update { it.copy(latestReport = report) }
    }

    fun runBenchmark() {
        val state = uiState.value
        if (state.isRunning) return
        val model = state.selectedModel
        if (model == null) {
            controls.update {
                it.copy(errorMessage = "Install or import a .litertlm model before running a benchmark.")
            }
            return
        }

        val totalRamMb = memoryMonitor.deviceTotalRamMb()
        controls.update { it.copy(deviceTotalRamMb = totalRamMb, errorMessage = null) }
        if (requiresHighRamConfirmation(model, totalRamMb)) {
            controls.update { it.copy(pendingHighRamModel = model) }
            return
        }

        performRunBenchmark(
            model = model,
            backend = state.selectedBackend,
            includeToolCallProbes = state.includeToolCallProbes,
            deviceTotalRamMb = totalRamMb,
        )
    }

    fun confirmHighRamBenchmark() {
        val state = uiState.value
        if (state.isRunning) return
        val model = controls.value.pendingHighRamModel ?: return
        val totalRamMb = memoryMonitor.deviceTotalRamMb()
        controls.update {
            it.copy(
                pendingHighRamModel = null,
                deviceTotalRamMb = totalRamMb,
                errorMessage = null,
            )
        }
        performRunBenchmark(
            model = model,
            backend = state.selectedBackend,
            includeToolCallProbes = state.includeToolCallProbes,
            deviceTotalRamMb = totalRamMb,
        )
    }

    fun dismissHighRamConfirmation() {
        controls.update { it.copy(pendingHighRamModel = null) }
    }

    fun requiresHighRamConfirmation(
        model: InstalledModelRecord,
        deviceTotalRamMb: Long,
    ): Boolean {
        if (model.tier == ModelTier.EXPERIMENTAL_HIGH_RAM) return true
        val estimatedMb = model.estimatedRamMb
            ?: (model.fileSizeBytes / (1024L * 1024L)).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        return ramClassifier.requiresHighRamWarning(
            estimatedRamMb = estimatedMb,
            tier = model.tier,
            deviceTotalRamMb = deviceTotalRamMb,
        )
    }

    private fun performRunBenchmark(
        model: InstalledModelRecord,
        backend: HardwareBackend,
        includeToolCallProbes: Boolean,
        deviceTotalRamMb: Long,
    ) {
        controls.update {
            it.copy(
                isRunning = true,
                statusMessage = "Running strict ${backend.name} benchmark…",
                errorMessage = null,
            )
        }

        viewModelScope.launch {
            runCatching {
                chatSessionController.unloadModel()
                val report = benchmarkRunner.runBenchmark(
                    modelId = model.id,
                    modelPath = model.filePath,
                    cacheDir = cacheDir.absolutePath,
                    deviceModel = deviceModelName,
                    deviceTotalRamMb = deviceTotalRamMb,
                    requestedBackend = backend,
                    includeToolCallProbes = includeToolCallProbes,
                )
                benchmarkHistoryStore.saveReport(report)
                report
            }.fold(
                onSuccess = { report ->
                    val previousLeft = controls.value.compareLeftRunId
                    controls.update { current ->
                        current.copy(
                            isRunning = false,
                            latestReport = report,
                            compareLeftRunId = report.runId,
                            compareRightRunId = previousLeft?.takeIf { it != report.runId }
                                ?: current.compareRightRunId,
                            statusMessage = "Benchmark ${report.runId} finished: ${report.status.name}.",
                            errorMessage = null,
                        )
                    }
                },
                onFailure = { err ->
                    controls.update {
                        it.copy(
                            isRunning = false,
                            statusMessage = null,
                            errorMessage = err.message ?: "Benchmark run failed unexpectedly.",
                        )
                    }
                },
            )
        }
    }

    fun deleteRun(runId: String) {
        viewModelScope.launch {
            benchmarkHistoryStore.deleteReport(runId)
            controls.update { current ->
                current.copy(
                    latestReport = if (current.latestReport?.runId == runId) null else current.latestReport,
                    compareLeftRunId = if (current.compareLeftRunId == runId) null else current.compareLeftRunId,
                    compareRightRunId = if (current.compareRightRunId == runId) null else current.compareRightRunId,
                    statusMessage = "Removed benchmark run $runId.",
                )
            }
        }
    }

    fun buildExportJson(report: BenchmarkReport): String =
        BenchmarkReportJson.encode(report)

    suspend fun writeShareExportFile(report: BenchmarkReport): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val exportsDir = File(cacheDir, EXPORTS_DIR_NAME).apply { mkdirs() }
                val safeRunId = ModelPathSanitizer.sanitizeIdentifier(report.runId)
                val exportFile = File(exportsDir, "cinchrt-benchmark-$safeRunId.json")
                exportFile.writeText(buildExportJson(report), Charsets.UTF_8)
                exportFile
            }
        }

    fun saveExportToDestination(
        destinationRef: String,
        report: BenchmarkReport,
        savedMessage: String = "Saved JSON report (${report.runId}).",
    ) {
        viewModelScope.launch {
            val writer = documentOutputWriter
            val result = if (writer == null) {
                Result.failure(IllegalStateException("Document output writer is unavailable."))
            } else {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val jsonBytes = buildExportJson(report).toByteArray(Charsets.UTF_8)
                        writer.writeBytes(destinationRef, jsonBytes).getOrThrow()
                    }
                }
            }
            controls.update { state ->
                result.fold(
                    onSuccess = {
                        state.copy(
                            statusMessage = savedMessage,
                            errorMessage = null,
                        )
                    },
                    onFailure = { error ->
                        state.copy(
                            errorMessage = error.message ?: "Failed to save JSON report.",
                        )
                    },
                )
            }
        }
    }

    fun reportSharePrepared(fileName: String) {
        controls.update {
            it.copy(
                statusMessage = "Prepared JSON export '$fileName'.",
                errorMessage = null,
            )
        }
    }

    fun reportExportFailure(message: String) {
        controls.update { it.copy(errorMessage = message) }
    }

    fun clearMessages() {
        controls.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    companion object {
        const val EXPORTS_DIR_NAME = "exports"
    }
}
