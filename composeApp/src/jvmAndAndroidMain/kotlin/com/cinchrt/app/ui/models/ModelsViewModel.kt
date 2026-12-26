package com.cinchrt.app.ui.models

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.models.ModelDownloadController
import com.cinchrt.app.models.ModelExportProgress
import com.cinchrt.app.models.ModelFileTransfer
import com.cinchrt.app.models.ModelStorageUsage
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.runtime.GpuAcceleratorSetupController
import com.cinchrt.app.runtime.GpuAcceleratorSetupState
import com.cinchrt.app.runtime.NoOpGpuAcceleratorSetupController
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.model.DownloadProgress
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelCatalogEntry
import com.cinchrt.shared.model.ModelTier
import com.cinchrt.shared.model.RamCompatibility
import com.cinchrt.shared.model.RamCompatibilityClassifier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

data class CatalogModelUiItem(
    val entry: ModelCatalogEntry,
    val ramCompatibility: RamCompatibility,
    val requiresHighRamWarning: Boolean,
    val downloadProgress: DownloadProgress?,
    val installedRecord: InstalledModelRecord?,
)

data class InstalledModelUiItem(
    val record: InstalledModelRecord,
    val ramCompatibility: RamCompatibility,
    val requiresHighRamWarning: Boolean,
)

data class ModelsUiState(
    val deviceTotalRamMb: Long = 0L,
    val deviceAvailableRamMb: Long = 0L,
    val storageUsage: ModelStorageUsage = ModelStorageUsage(0L, 0L, 0L),
    val catalogItems: List<CatalogModelUiItem> = emptyList(),
    val installedModels: List<InstalledModelUiItem> = emptyList(),
    val selectedCatalogId: String? = null,
    val hasHfToken: Boolean = false,
    val maskedHfToken: String? = null,
    val isImporting: Boolean = false,
    val exportingModelId: String? = null,
    val exportProgress: ModelExportProgress? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val pendingHighRamEntry: ModelCatalogEntry? = null,
    val gpuSetupState: GpuAcceleratorSetupState = GpuAcceleratorSetupState.NotApplicable,
)

private data class ModelsLocalState(
    val deviceTotalRamMb: Long,
    val deviceAvailableRamMb: Long,
    val storageUsage: ModelStorageUsage,
    val selectedCatalogId: String? = null,
    val hasHfToken: Boolean = false,
    val maskedHfToken: String? = null,
    val isImporting: Boolean = false,
    val exportingModelId: String? = null,
    val exportProgress: ModelExportProgress? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val pendingHighRamEntry: ModelCatalogEntry? = null,
    val gpuSetupState: GpuAcceleratorSetupState = GpuAcceleratorSetupState.NotApplicable,
)

class ModelsViewModel(
    private val catalogEntries: List<ModelCatalogEntry>,
    private val ramClassifier: RamCompatibilityClassifier,
    private val memoryMonitor: DeviceMemoryMonitor,
    private val hfTokenStore: HfTokenStore,
    private val installedModelsRepository: InstalledModelsRepository,
    private val modelDownloadController: ModelDownloadController,
    private val modelFileTransfer: ModelFileTransfer,
    private val gpuAcceleratorSetupController: GpuAcceleratorSetupController = NoOpGpuAcceleratorSetupController,
    internal val chat: com.cinchrt.shared.chat.ChatSessionController? = null,
) : ViewModel() {

    private val localState = MutableStateFlow(
        ModelsLocalState(
            deviceTotalRamMb = memoryMonitor.deviceTotalRamMb(),
            deviceAvailableRamMb = memoryMonitor.deviceAvailableRamMb(),
            storageUsage = modelDownloadController.calculateDiskUsage(),
            selectedCatalogId = catalogEntries.firstOrNull()?.id,
            hasHfToken = safeHasToken(),
            maskedHfToken = safeMaskedToken(),
        ),
    )

    val uiState: StateFlow<ModelsUiState> = combine(
        localState,
        installedModelsRepository.models,
        modelDownloadController.downloadStates,
        gpuAcceleratorSetupController.state,
    ) { local, installed, downloads, gpuSetupState ->
        val installedByCatalogId = installed
            .filter { it.catalogEntryId != null }
            .associateBy { it.catalogEntryId!! }
        val installedById = installed.associateBy { it.id }

        val catalogItems = catalogEntries.map { entry ->
            val compat = ramClassifier.classify(
                entry = entry,
                deviceTotalRamMb = local.deviceTotalRamMb,
                deviceAvailableRamMb = local.deviceAvailableRamMb,
            )
            val highRam = ramClassifier.requiresHighRamWarning(
                entry = entry,
                deviceTotalRamMb = local.deviceTotalRamMb,
            )
            CatalogModelUiItem(
                entry = entry,
                ramCompatibility = compat,
                requiresHighRamWarning = highRam,
                downloadProgress = downloads[entry.id],
                installedRecord = installedByCatalogId[entry.id] ?: installedById[entry.id],
            )
        }

        val installedItems = installed.map { record ->
            val estimatedMb = record.estimatedRamMb
                ?: (record.fileSizeBytes / (1024L * 1024L)).toInt().coerceAtLeast(1)
            val compat = ramClassifier.classify(
                estimatedRamMb = estimatedMb,
                tier = record.tier,
                deviceTotalRamMb = local.deviceTotalRamMb,
                deviceAvailableRamMb = local.deviceAvailableRamMb,
            )
            val highRam = ramClassifier.requiresHighRamWarning(
                estimatedRamMb = estimatedMb,
                tier = record.tier,
                deviceTotalRamMb = local.deviceTotalRamMb,
            )
            InstalledModelUiItem(
                record = record,
                ramCompatibility = compat,
                requiresHighRamWarning = highRam,
            )
        }

        ModelsUiState(
            deviceTotalRamMb = local.deviceTotalRamMb,
            deviceAvailableRamMb = local.deviceAvailableRamMb,
            storageUsage = local.storageUsage,
            catalogItems = catalogItems,
            installedModels = installedItems,
            selectedCatalogId = local.selectedCatalogId ?: catalogItems.firstOrNull()?.entry?.id,
            hasHfToken = local.hasHfToken,
            maskedHfToken = local.maskedHfToken,
            isImporting = local.isImporting,
            exportingModelId = local.exportingModelId,
            exportProgress = local.exportProgress,
            statusMessage = local.statusMessage,
            errorMessage = local.errorMessage,
            pendingHighRamEntry = local.pendingHighRamEntry,
            gpuSetupState = gpuSetupState,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = buildInitialState(),
    )

    private fun buildInitialState(): ModelsUiState {
        val local = localState.value
        return ModelsUiState(
            deviceTotalRamMb = local.deviceTotalRamMb,
            deviceAvailableRamMb = local.deviceAvailableRamMb,
            storageUsage = local.storageUsage,
            catalogItems = catalogEntries.map { entry ->
                CatalogModelUiItem(
                    entry = entry,
                    ramCompatibility = ramClassifier.classify(
                        entry = entry,
                        deviceTotalRamMb = local.deviceTotalRamMb,
                        deviceAvailableRamMb = local.deviceAvailableRamMb,
                    ),
                    requiresHighRamWarning = ramClassifier.requiresHighRamWarning(
                        entry = entry,
                        deviceTotalRamMb = local.deviceTotalRamMb,
                    ),
                    downloadProgress = null,
                    installedRecord = null,
                )
            },
            selectedCatalogId = local.selectedCatalogId,
            hasHfToken = local.hasHfToken,
            maskedHfToken = local.maskedHfToken,
            gpuSetupState = gpuAcceleratorSetupController.state.value,
        )
    }

    fun selectCatalogModel(modelId: String) {
        localState.update { it.copy(selectedCatalogId = modelId) }
    }

    fun refreshDeviceAndStorage() {
        localState.update {
            it.copy(
                deviceTotalRamMb = memoryMonitor.deviceTotalRamMb(),
                deviceAvailableRamMb = memoryMonitor.deviceAvailableRamMb(),
                storageUsage = modelDownloadController.calculateDiskUsage(),
                hasHfToken = safeHasToken(),
                maskedHfToken = safeMaskedToken(),
            )
        }
    }

    fun requestDownload(entry: ModelCatalogEntry) {
        val totalRamMb = memoryMonitor.deviceTotalRamMb()
        val needsWarning = ramClassifier.requiresHighRamWarning(entry, totalRamMb) ||
            entry.tier == ModelTier.EXPERIMENTAL_HIGH_RAM
        if (needsWarning) {
            localState.update { it.copy(pendingHighRamEntry = entry, errorMessage = null) }
            return
        }
        startDownload(entry)
    }

    fun confirmHighRamDownload() {
        val entry = localState.value.pendingHighRamEntry ?: return
        localState.update { it.copy(pendingHighRamEntry = null) }
        startDownload(entry)
    }

    fun dismissHighRamDialog() {
        localState.update { it.copy(pendingHighRamEntry = null) }
    }

    private fun startDownload(entry: ModelCatalogEntry) {
        if (entry.requiresHfToken && !safeHasToken()) {
            localState.update {
                it.copy(
                    errorMessage = "Optional Hugging Face PAT recommended: ${entry.displayName} is gated on Hugging Face. Configure your PAT or import a local .litertlm bundle.",
                )
            }
        } else {
            localState.update { it.copy(errorMessage = null) }
        }
        modelDownloadController.enqueueDownload(entry)
        refreshDeviceAndStorage()
    }

    fun pauseDownload(modelId: String) {
        modelDownloadController.pauseDownload(modelId)
        refreshDeviceAndStorage()
    }

    fun resumeDownload(entry: ModelCatalogEntry) {
        modelDownloadController.resumeDownload(entry)
        refreshDeviceAndStorage()
    }

    fun cancelDownload(modelId: String) {
        modelDownloadController.cancelDownload(modelId)
        refreshDeviceAndStorage()
    }

    fun deleteInstalledModel(modelId: String) {
        viewModelScope.launch {
            val deleted = modelDownloadController.deleteInstalledModel(modelId)
            localState.update {
                it.copy(
                    storageUsage = modelDownloadController.calculateDiskUsage(),
                    statusMessage = if (deleted) "Deleted model from local storage." else null,
                    errorMessage = if (!deleted) "Model could not be removed." else null,
                )
            }
        }
    }

    fun cleanPartialDownloads() {
        val deleted = modelDownloadController.cleanupPartialDownloads()
        localState.update {
            it.copy(
                storageUsage = modelDownloadController.calculateDiskUsage(),
                statusMessage = if (deleted > 0) {
                    "Cleaned $deleted partial download file(s)."
                } else {
                    "No stale partial downloads found."
                },
                errorMessage = null,
            )
        }
    }

    fun saveHfToken(
        token: String,
        savedMessage: String = "Hugging Face PAT encrypted and saved.",
        storageErrorMessage: String = "Unable to encrypt Hugging Face PAT.",
    ) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            clearHfToken()
            return
        }
        runTokenMutation(
            attemptedToken = trimmed,
            validationFallback = "Invalid Hugging Face token format.",
            storageFallback = storageErrorMessage,
            successMessage = savedMessage,
        ) {
            hfTokenStore.saveToken(trimmed)
        }
    }

    fun clearHfToken() {
        runTokenMutation(
            attemptedToken = "",
            validationFallback = "Unable to clear stored Hugging Face PAT.",
            storageFallback = "Unable to clear stored Hugging Face PAT.",
            successMessage = "Cleared stored Hugging Face PAT.",
        ) {
            hfTokenStore.clearToken()
        }
    }

    private fun runTokenMutation(
        attemptedToken: String,
        validationFallback: String,
        storageFallback: String,
        successMessage: String,
        mutation: () -> Unit,
    ) {
        try {
            mutation()
            localState.update {
                it.copy(
                    hasHfToken = safeHasToken(),
                    maskedHfToken = safeMaskedToken(),
                    statusMessage = successMessage,
                    errorMessage = null,
                )
            }
        } catch (e: Exception) {
            when (e) {
                is IllegalArgumentException -> recordTokenError(e, attemptedToken, validationFallback)
                is GeneralSecurityException,
                is ProviderException,
                is IllegalStateException,
                is SecurityException,
                is IOException -> recordTokenError(e, attemptedToken, storageFallback)
                else -> throw e
            }
        }
    }

    private fun recordTokenError(
        error: Throwable,
        attemptedToken: String,
        fallback: String,
    ) {
        val redactedError = sanitizeTokenErrorMessage(
            error = error,
            attemptedToken = attemptedToken,
            fallback = fallback,
        )
        localState.update {
            it.copy(
                hasHfToken = safeHasToken(),
                maskedHfToken = safeMaskedToken(),
                statusMessage = null,
                errorMessage = redactedError,
            )
        }
    }

    private fun sanitizeTokenErrorMessage(
        error: Throwable,
        attemptedToken: String,
        fallback: String,
    ): String {
        val rawMessage = error.message?.takeIf { it.isNotBlank() } ?: return fallback
        var sanitized = rawMessage
        if (shouldRedactSegment(attemptedToken)) {
            sanitized = sanitized.replace(attemptedToken, REDACTED_MARKER)
        }
        if (attemptedToken.isNotEmpty()) {
            for (segment in attemptedToken.split(WHITESPACE_REGEX)) {
                if (shouldRedactSegment(segment)) {
                    sanitized = sanitized.replace(segment, REDACTED_MARKER)
                }
            }
        }
        return try {
            hfTokenStore.redactSecrets(sanitized).ifBlank { fallback }
        } catch (_: Exception) {
            fallback
        }
    }

    private fun safeHasToken(): Boolean = try {
        hfTokenStore.hasToken()
    } catch (_: Exception) {
        false
    }

    private fun safeMaskedToken(): String? = try {
        maskToken(hfTokenStore.getToken())
    } catch (_: Exception) {
        null
    }

    fun importLocalModel(
        sourceRef: String,
        displayNameHint: String? = null,
    ) {
        if (localState.value.isImporting) return
        localState.update { it.copy(isImporting = true, errorMessage = null, statusMessage = null) }
        viewModelScope.launch {
            val result = modelFileTransfer.importModel(sourceRef, displayNameHint)
            result.fold(
                onSuccess = { record ->
                    localState.update {
                        it.copy(
                            isImporting = false,
                            storageUsage = modelDownloadController.calculateDiskUsage(),
                            statusMessage = "Imported '${record.displayName}' (${formatBytes(record.fileSizeBytes)}).",
                            errorMessage = null,
                        )
                    }
                },
                onFailure = { error ->
                    localState.update {
                        it.copy(
                            isImporting = false,
                            storageUsage = modelDownloadController.calculateDiskUsage(),
                            errorMessage = hfTokenStore.redactSecrets(
                                error.message ?: "Failed to import .litertlm bundle.",
                            ),
                        )
                    }
                },
            )
        }
    }

    fun exportInstalledModel(modelId: String, destinationRef: String) {
        if (localState.value.exportingModelId != null) return
        val record = installedModelsRepository.getById(modelId)
        if (record == null) {
            localState.update {
                it.copy(
                    statusMessage = null,
                    errorMessage = "Model '$modelId' is no longer available for export.",
                )
            }
            return
        }
        localState.update {
            it.copy(
                exportingModelId = modelId,
                exportProgress = ModelExportProgress(
                    modelId = modelId,
                    bytesWritten = 0L,
                    totalBytes = record.fileSizeBytes.coerceAtLeast(0L),
                ),
                statusMessage = null,
                errorMessage = null,
            )
        }
        viewModelScope.launch {
            val result = try {
                modelFileTransfer.exportModel(record, destinationRef) { progress ->
                    localState.update { it.copy(exportProgress = progress) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                localState.update {
                    it.copy(
                        exportingModelId = null,
                        exportProgress = null,
                    )
                }
                throw e
            }
            result.fold(
                onSuccess = { res ->
                    localState.update {
                        it.copy(
                            exportingModelId = null,
                            exportProgress = null,
                            statusMessage = "Exported '${record.displayName}' (${formatBytes(res.bytesWritten)}).",
                            errorMessage = null,
                        )
                    }
                },
                onFailure = { err ->
                    localState.update {
                        it.copy(
                            exportingModelId = null,
                            exportProgress = null,
                            statusMessage = null,
                            errorMessage = hfTokenStore.redactSecrets(
                                err.message ?: "Failed to export '${record.displayName}'.",
                            ),
                        )
                    }
                },
            )
        }
    }

    fun reportExportFailure(message: String) {
        localState.update {
            it.copy(
                statusMessage = null,
                errorMessage = hfTokenStore.redactSecrets(message),
            )
        }
    }

    fun clearMessages() {
        localState.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    fun startGpuSetupDownload() {
        gpuAcceleratorSetupController.startDownload()
    }

    fun cancelGpuSetupDownload() {
        gpuAcceleratorSetupController.cancelDownload()
    }

    fun refreshGpuSetupStatus() {
        gpuAcceleratorSetupController.refreshStatus()
    }

    private companion object {
        const val REDACTED_MARKER = "[REDACTED]"
        val WHITESPACE_REGEX = Regex("\\s+")

        fun shouldRedactSegment(segment: String): Boolean =
            segment.length >= 8 || (segment.length >= 4 && segment.any { !it.isLetterOrDigit() })

        fun maskToken(token: String?): String? {
            if (token.isNullOrBlank()) return null
            val trimmed = token.trim()
            return if (trimmed.length <= 8) {
                "••••••••"
            } else {
                "${trimmed.take(3)}••••••${trimmed.takeLast(4)}"
            }
        }
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return "%.1f MB".format(mb)
    val gb = mb / 1024.0
    return "%.2f GB".format(gb)
}
