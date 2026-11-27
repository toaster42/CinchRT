package com.cinchrt.app.models

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.cinchrt.app.storage.AtomicJsonStore
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.model.DownloadProgress
import com.cinchrt.shared.model.DownloadStatus
import com.cinchrt.shared.model.ModelCatalogEntry
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * In-process bridge linking [ModelDownloadWorker] execution with the live
 * [ModelDownloadManager] state flow and pause flags, while supporting process-restart fallback.
 */
internal object ModelDownloadRuntimeRegistry {
    @Volatile
    var activeManager: ModelDownloadManager? = null

    private val pausedModelIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val cancelledModelIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun markPaused(modelId: String) {
        cancelledModelIds.remove(modelId)
        pausedModelIds.add(modelId)
    }

    fun markCancelled(modelId: String) {
        pausedModelIds.remove(modelId)
        cancelledModelIds.add(modelId)
    }

    fun clearFlags(modelId: String) {
        pausedModelIds.remove(modelId)
        cancelledModelIds.remove(modelId)
    }

    fun isPaused(modelId: String): Boolean = pausedModelIds.contains(modelId)

    fun isCancelled(modelId: String): Boolean = cancelledModelIds.contains(modelId)
}

/**
 * Background WorkManager [CoroutineWorker] executing resumable model downloads and SHA-256 verification.
 */
class ModelDownloadWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val rawEntry = inputData.getString(KEY_CATALOG_ENTRY_JSON)
            ?: return Result.failure(workDataOf(KEY_ERROR_MESSAGE to "Missing catalog entry payload"))

        val entry = runCatching {
            AtomicJsonStore.DefaultJson.decodeFromString(ModelCatalogEntry.serializer(), rawEntry)
        }.getOrElse { err ->
            return Result.failure(workDataOf(KEY_ERROR_MESSAGE to "Invalid catalog payload: ${err.message}"))
        }

        val manager = ModelDownloadRuntimeRegistry.activeManager
        val repository = manager?.installedModelsRepository
            ?: InstalledModelsRepository(applicationContext.filesDir)
        val engine = manager?.downloadEngine ?: run {
            val modelsDir = File(applicationContext.filesDir, MODELS_DIR_NAME)
            val tokenStore = KeystoreHfTokenStore(applicationContext)
            val authClient = HfAuthClient(tokenStore)
            ResumableDownloadEngine(
                modelsDir = modelsDir,
                hfAuthClient = authClient,
                installedModelsRepository = repository,
            )
        }

        return try {
            val outcome = engine.download(
                entry = entry,
                isPaused = { ModelDownloadRuntimeRegistry.isPaused(entry.id) },
                onProgress = { progress ->
                    if (!ModelDownloadRuntimeRegistry.isCancelled(entry.id)) {
                        manager?.publishProgress(progress)
                        setProgressAsync(
                            workDataOf(
                                KEY_MODEL_ID to progress.modelId,
                                KEY_STATUS to progress.status.name,
                                KEY_BYTES_DOWNLOADED to progress.bytesDownloaded,
                                KEY_TOTAL_BYTES to progress.totalBytes,
                            ),
                        )
                    }
                },
            )

            if (ModelDownloadRuntimeRegistry.isCancelled(entry.id)) {
                runCatching { engine.partFileFor(entry.id).delete() }
                return Result.failure(workDataOf(KEY_MODEL_ID to entry.id))
            }

            when (outcome) {
                is DownloadOutcome.Succeeded -> Result.success(
                    workDataOf(
                        KEY_MODEL_ID to entry.id,
                        KEY_STATUS to DownloadStatus.READY.name,
                    ),
                )

                is DownloadOutcome.Paused -> Result.success(
                    workDataOf(
                        KEY_MODEL_ID to entry.id,
                        KEY_STATUS to DownloadStatus.PAUSED.name,
                        KEY_BYTES_DOWNLOADED to outcome.bytesDownloaded,
                    ),
                )

                is DownloadOutcome.Failed -> {
                    if (outcome.isRetryable && runAttemptCount < MAX_RETRY_ATTEMPTS) {
                        Result.retry()
                    } else {
                        Result.failure(
                            workDataOf(
                                KEY_MODEL_ID to entry.id,
                                KEY_ERROR_MESSAGE to outcome.errorMessage,
                            ),
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            if (ModelDownloadRuntimeRegistry.isCancelled(entry.id)) {
                runCatching { engine.partFileFor(entry.id).delete() }
            } else if (ModelDownloadRuntimeRegistry.isPaused(entry.id)) {
                manager?.publishProgress(
                    DownloadProgress(
                        modelId = entry.id,
                        status = DownloadStatus.PAUSED,
                        bytesDownloaded = engine.partFileFor(entry.id).takeIf { it.exists() }?.length() ?: 0L,
                        totalBytes = entry.fileSizeBytes,
                    ),
                )
            }
            throw e
        }
    }

    companion object {
        const val MODELS_DIR_NAME = "models"
        const val KEY_CATALOG_ENTRY_JSON = "catalog_entry_json"
        const val KEY_MODEL_ID = "model_id"
        const val KEY_STATUS = "status"
        const val KEY_BYTES_DOWNLOADED = "bytes_downloaded"
        const val KEY_TOTAL_BYTES = "total_bytes"
        const val KEY_ERROR_MESSAGE = "error_message"
        private const val MAX_RETRY_ATTEMPTS = 3
    }
}
