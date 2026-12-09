package com.cinchrt.app.models

import com.cinchrt.shared.model.DownloadProgress
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelCatalogEntry
import kotlinx.coroutines.flow.StateFlow

data class ModelStorageUsage(
    val installedBytes: Long,
    val partialBytes: Long,
    val availableBytes: Long,
) {
    val totalUsedBytes: Long
        get() = installedBytes + partialBytes
}

/**
 * Platform-agnostic contract for managing model downloads, pause/resume/cancel lifecycle,
 * installed model deletion, partial download cleanup, and storage accounting.
 */
interface ModelDownloadController {
    val downloadStates: StateFlow<Map<String, DownloadProgress>>
    val installedModels: StateFlow<List<InstalledModelRecord>>

    fun enqueueDownload(entry: ModelCatalogEntry)
    fun pauseDownload(modelId: String)
    fun resumeDownload(entry: ModelCatalogEntry)
    fun cancelDownload(modelId: String)
    suspend fun deleteInstalledModel(modelId: String): Boolean
    fun cleanupPartialDownloads(): Int
    fun calculateDiskUsage(): ModelStorageUsage
}
