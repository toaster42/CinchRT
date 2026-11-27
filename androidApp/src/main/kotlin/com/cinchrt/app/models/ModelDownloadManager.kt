package com.cinchrt.app.models

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.cinchrt.app.storage.AtomicJsonStore
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.model.DownloadProgress
import com.cinchrt.shared.model.DownloadStatus
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelCatalogEntry
import com.cinchrt.shared.model.ModelPathSanitizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

data class ModelStorageUsage(
    val installedBytes: Long,
    val partialBytes: Long,
    val availableBytes: Long,
) {
    val totalUsedBytes: Long
        get() = installedBytes + partialBytes
}

/**
 * Coordinates WorkManager background model downloads, pause/resume/cancel lifecycle,
 * live [DownloadProgress] state observation, model deletion, partial cleanup, and disk accounting.
 */
class ModelDownloadManager(
    context: Context,
    val installedModelsRepository: InstalledModelsRepository,
    hfTokenStore: HfTokenStore,
    val modelsDir: File = File(context.applicationContext.filesDir, ModelDownloadWorker.MODELS_DIR_NAME),
    private val workManager: WorkManager = WorkManager.getInstance(context.applicationContext),
    private val hfAuthClient: HfAuthClient = HfAuthClient(hfTokenStore),
) {
    val downloadEngine: ResumableDownloadEngine = ResumableDownloadEngine(
        modelsDir = modelsDir,
        hfAuthClient = hfAuthClient,
        installedModelsRepository = installedModelsRepository,
    )

    private val _downloadStates = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    val downloadStates: StateFlow<Map<String, DownloadProgress>> = _downloadStates.asStateFlow()

    val installedModels: StateFlow<List<InstalledModelRecord>> = installedModelsRepository.models

    init {
        modelsDir.mkdirs()
        ModelDownloadRuntimeRegistry.activeManager = this
    }

    fun enqueueDownload(entry: ModelCatalogEntry) {
        val sanitizedId = ModelPathSanitizer.sanitizeIdentifier(entry.id)
        ModelDownloadRuntimeRegistry.clearFlags(entry.id)

        val existingBytes = runCatching {
            val part = downloadEngine.partFileFor(entry.id)
            if (part.exists()) part.length() else 0L
        }.getOrDefault(0L)

        publishProgress(
            DownloadProgress(
                modelId = entry.id,
                status = DownloadStatus.QUEUED,
                bytesDownloaded = existingBytes,
                totalBytes = entry.fileSizeBytes,
            ),
        )

        val entryJson = AtomicJsonStore.DefaultJson.encodeToString(
            ModelCatalogEntry.serializer(),
            entry,
        )
        val request = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
            .setInputData(workDataOf(ModelDownloadWorker.KEY_CATALOG_ENTRY_JSON to entryJson))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .addTag(WORK_TAG_MODEL_DOWNLOAD)
            .addTag(modelTag(sanitizedId))
            .build()

        workManager.enqueueUniqueWork(
            uniqueWorkName(sanitizedId),
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    fun pauseDownload(modelId: String) {
        val sanitizedId = ModelPathSanitizer.sanitizeIdentifier(modelId)
        ModelDownloadRuntimeRegistry.markPaused(modelId)
        workManager.cancelUniqueWork(uniqueWorkName(sanitizedId))

        val current = _downloadStates.value[modelId]
        val partBytes = runCatching {
            val part = downloadEngine.partFileFor(modelId)
            if (part.exists()) part.length() else 0L
        }.getOrDefault(current?.bytesDownloaded ?: 0L)

        publishProgress(
            DownloadProgress(
                modelId = modelId,
                status = DownloadStatus.PAUSED,
                bytesDownloaded = partBytes,
                totalBytes = current?.totalBytes ?: -1L,
            ),
        )
    }

    fun resumeDownload(entry: ModelCatalogEntry) {
        enqueueDownload(entry)
    }

    fun cancelDownload(modelId: String) {
        val sanitizedId = ModelPathSanitizer.sanitizeIdentifier(modelId)
        ModelDownloadRuntimeRegistry.markCancelled(modelId)
        workManager.cancelUniqueWork(uniqueWorkName(sanitizedId))

        runCatching {
            val part = downloadEngine.partFileFor(modelId)
            if (part.exists()) part.delete()
        }

        _downloadStates.update { current -> current - modelId }
    }

    suspend fun deleteInstalledModel(modelId: String): Boolean {
        val removed = installedModelsRepository.remove(modelId) ?: return false
        val target = File(removed.filePath)
        runCatching {
            ModelFileUtils.ensureChildOf(modelsDir, target)
            if (target.exists()) {
                target.delete()
            }
        }
        _downloadStates.update { current ->
            current - modelId - (removed.catalogEntryId ?: modelId)
        }
        return true
    }

    fun cleanupPartialDownloads(): Int {
        val tmpDir = File(modelsDir, ResumableDownloadEngine.TMP_DIR_NAME)
        if (!tmpDir.exists()) return 0

        val activeIds = _downloadStates.value.values
            .filter {
                it.status == DownloadStatus.QUEUED ||
                    it.status == DownloadStatus.DOWNLOADING ||
                    it.status == DownloadStatus.VERIFYING
            }
            .mapNotNull { runCatching { ModelPathSanitizer.sanitizeIdentifier(it.modelId) }.getOrNull() }
            .toSet()

        var deletedCount = 0
        tmpDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(ResumableDownloadEngine.PART_EXTENSION)) {
                val id = file.name.removeSuffix(ResumableDownloadEngine.PART_EXTENSION)
                if (id !in activeIds && file.delete()) {
                    deletedCount += 1
                }
            }
        }
        return deletedCount
    }

    fun calculateDiskUsage(): ModelStorageUsage {
        modelsDir.mkdirs()
        val installedBytes = modelsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(ModelPathSanitizer.MODEL_FILE_EXTENSION) }
            ?.sumOf { it.length() }
            ?: 0L

        val tmpDir = File(modelsDir, ResumableDownloadEngine.TMP_DIR_NAME)
        val partialBytes = tmpDir.listFiles()
            ?.filter { it.isFile }
            ?.sumOf { it.length() }
            ?: 0L

        return ModelStorageUsage(
            installedBytes = installedBytes,
            partialBytes = partialBytes,
            availableBytes = modelsDir.usableSpace,
        )
    }

    internal fun publishProgress(progress: DownloadProgress) {
        _downloadStates.update { current ->
            current + (progress.modelId to progress)
        }
    }

    private fun uniqueWorkName(sanitizedId: String): String = "model_download_$sanitizedId"
    private fun modelTag(sanitizedId: String): String = "model_id_$sanitizedId"

    companion object {
        const val WORK_TAG_MODEL_DOWNLOAD = "cinchrt_model_download"
    }
}
