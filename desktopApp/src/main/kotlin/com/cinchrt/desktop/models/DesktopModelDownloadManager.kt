package com.cinchrt.desktop.models

import com.cinchrt.app.models.DownloadOutcome
import com.cinchrt.app.models.HfAuthClient
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.models.ModelDownloadController
import com.cinchrt.app.models.ModelFileUtils
import com.cinchrt.app.models.ModelStorageUsage
import com.cinchrt.app.models.ResumableDownloadEngine
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.model.DownloadProgress
import com.cinchrt.shared.model.DownloadStatus
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelCatalogEntry
import com.cinchrt.shared.model.ModelPathSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Desktop [ModelDownloadController] executing resumable coroutine model downloads directly via
 * [ResumableDownloadEngine] with per-model pause/resume/cancel lifecycle, live [downloadStates],
 * SHA-256 verification, partial cleanup, and disk usage accounting.
 */
class DesktopModelDownloadManager(
    val installedModelsRepository: InstalledModelsRepository,
    hfTokenStore: HfTokenStore,
    val modelsDir: File,
    private val scope: CoroutineScope,
    private val hfAuthClient: HfAuthClient = HfAuthClient(hfTokenStore),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    clockMillis: () -> Long = System::currentTimeMillis,
) : ModelDownloadController {

    val downloadEngine: ResumableDownloadEngine = ResumableDownloadEngine(
        modelsDir = modelsDir,
        hfAuthClient = hfAuthClient,
        installedModelsRepository = installedModelsRepository,
        clockMillis = clockMillis,
    )

    private val _downloadStates = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    override val downloadStates: StateFlow<Map<String, DownloadProgress>> = _downloadStates.asStateFlow()

    override val installedModels: StateFlow<List<InstalledModelRecord>> =
        installedModelsRepository.models

    private val lock = Any()
    private val generationCounter = AtomicLong(0L)
    private val activeDownloads = HashMap<String, ActiveDownload>()
    private val latestGenerationByModelId = HashMap<String, Long>()

    init {
        modelsDir.mkdirs()
    }

    override fun enqueueDownload(entry: ModelCatalogEntry) {
        ModelPathSanitizer.sanitizeIdentifier(entry.id)

        val existingBytes = runCatching {
            val part = downloadEngine.partFileFor(entry.id)
            if (part.exists()) part.length() else 0L
        }.getOrDefault(0L)

        val generation = generationCounter.incrementAndGet()
        val pausedFlag = AtomicBoolean(false)
        val deletePartOnExit = AtomicBoolean(false)

        val previousJob: Job?
        synchronized(lock) {
            previousJob = activeDownloads[entry.id]?.job
            latestGenerationByModelId[entry.id] = generation
            publishProgress(
                DownloadProgress(
                    modelId = entry.id,
                    status = DownloadStatus.QUEUED,
                    bytesDownloaded = existingBytes,
                    totalBytes = entry.fileSizeBytes.takeIf { it > 0L } ?: -1L,
                ),
            )
        }

        val job = scope.launch(ioDispatcher) {
            if (previousJob != null && previousJob.isActive) {
                runCatching { previousJob.cancelAndJoin() }
            }

            if (!isCurrentGeneration(entry.id, generation) || deletePartOnExit.get()) {
                return@launch
            }
            if (pausedFlag.get()) {
                val partBytes = currentPartBytes(entry.id, existingBytes)
                publishIfCurrent(
                    generation = generation,
                    progress = DownloadProgress(
                        modelId = entry.id,
                        status = DownloadStatus.PAUSED,
                        bytesDownloaded = partBytes,
                        totalBytes = entry.fileSizeBytes.takeIf { it > 0L } ?: -1L,
                    ),
                )
                return@launch
            }

            try {
                downloadEngine.download(
                    entry = entry,
                    isPaused = { pausedFlag.get() },
                    onProgress = { progress ->
                        if (!deletePartOnExit.get()) {
                            publishIfCurrent(generation, progress)
                        }
                    },
                )
            } catch (cancelled: CancellationException) {
                if (pausedFlag.get() && !deletePartOnExit.get()) {
                    val partBytes = currentPartBytes(entry.id, existingBytes)
                    publishIfCurrent(
                        generation = generation,
                        progress = DownloadProgress(
                            modelId = entry.id,
                            status = DownloadStatus.PAUSED,
                            bytesDownloaded = partBytes,
                            totalBytes = entry.fileSizeBytes.takeIf { it > 0L } ?: -1L,
                        ),
                    )
                }
                throw cancelled
            } finally {
                if (deletePartOnExit.get()) {
                    deletePartFileSafely(entry.id)
                }
                synchronized(lock) {
                    val current = activeDownloads[entry.id]
                    if (current?.generation == generation) {
                        activeDownloads.remove(entry.id)
                    }
                }
            }
        }

        synchronized(lock) {
            if (latestGenerationByModelId[entry.id] == generation) {
                activeDownloads[entry.id] = ActiveDownload(
                    generation = generation,
                    job = job,
                    pausedFlag = pausedFlag,
                    deletePartOnExit = deletePartOnExit,
                )
            } else {
                job.cancel()
            }
        }
    }

    override fun pauseDownload(modelId: String) {
        ModelPathSanitizer.sanitizeIdentifier(modelId)

        val active: ActiveDownload?
        synchronized(lock) {
            active = activeDownloads[modelId]
            active?.pausedFlag?.set(true)
        }

        val current = _downloadStates.value[modelId]
        val partBytes = currentPartBytes(modelId, current?.bytesDownloaded ?: 0L)
        publishProgress(
            DownloadProgress(
                modelId = modelId,
                status = DownloadStatus.PAUSED,
                bytesDownloaded = partBytes,
                totalBytes = current?.totalBytes ?: -1L,
            ),
        )

        active?.job?.cancel()
    }

    override fun resumeDownload(entry: ModelCatalogEntry) {
        enqueueDownload(entry)
    }

    override fun cancelDownload(modelId: String) {
        ModelPathSanitizer.sanitizeIdentifier(modelId)

        val active: ActiveDownload?
        synchronized(lock) {
            latestGenerationByModelId[modelId] = generationCounter.incrementAndGet()
            active = activeDownloads.remove(modelId)
            active?.pausedFlag?.set(false)
            active?.deletePartOnExit?.set(true)
        }

        active?.job?.cancel()
        deletePartFileSafely(modelId)
        _downloadStates.update { current -> current - modelId }
    }

    override suspend fun deleteInstalledModel(modelId: String): Boolean {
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

    override fun cleanupPartialDownloads(): Int {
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

    override fun calculateDiskUsage(): ModelStorageUsage {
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

    fun shutdown() {
        val jobs = synchronized(lock) {
            activeDownloads.values.map { it.job }.also { activeDownloads.clear() }
        }
        for (job in jobs) {
            job.cancel()
        }
    }

    private fun isCurrentGeneration(modelId: String, generation: Long): Boolean =
        synchronized(lock) { latestGenerationByModelId[modelId] == generation }

    private fun publishIfCurrent(generation: Long, progress: DownloadProgress) {
        synchronized(lock) {
            if (latestGenerationByModelId[progress.modelId] == generation) {
                publishProgress(progress)
            }
        }
    }

    private fun publishProgress(progress: DownloadProgress) {
        _downloadStates.update { current ->
            current + (progress.modelId to progress)
        }
    }

    private fun currentPartBytes(modelId: String, fallback: Long): Long =
        runCatching {
            val part = downloadEngine.partFileFor(modelId)
            if (part.exists()) part.length() else 0L
        }.getOrDefault(fallback)

    private fun deletePartFileSafely(modelId: String) {
        runCatching {
            val part = downloadEngine.partFileFor(modelId)
            if (part.exists()) part.delete()
        }
    }

    private data class ActiveDownload(
        val generation: Long,
        val job: Job,
        val pausedFlag: AtomicBoolean,
        val deletePartOnExit: AtomicBoolean,
    )
}
