package com.cinchrt.app.models

import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.model.DownloadProgress
import com.cinchrt.shared.model.DownloadStatus
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelCatalogEntry
import com.cinchrt.shared.model.ModelPathSanitizer
import com.cinchrt.shared.model.ModelSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

sealed interface DownloadOutcome {
    data class Succeeded(val record: InstalledModelRecord) : DownloadOutcome
    data class Paused(val bytesDownloaded: Long, val totalBytes: Long) : DownloadOutcome
    data class Failed(val errorMessage: String, val isRetryable: Boolean = false) : DownloadOutcome
}

/**
 * Pure JVM/OkHttp resumable model downloader with HTTP `Range` resume,
 * monotonic [DownloadProgress] reporting, cooperative pause/cancellation,
 * streaming SHA-256 verification, and atomic promotion into [modelsDir].
 */
class ResumableDownloadEngine(
    private val modelsDir: File,
    private val hfAuthClient: HfAuthClient,
    private val installedModelsRepository: InstalledModelsRepository,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    private val tmpDir: File
        get() = File(modelsDir, TMP_DIR_NAME)

    fun partFileFor(modelId: String): File {
        val sanitizedId = ModelPathSanitizer.sanitizeIdentifier(modelId)
        return File(tmpDir, "$sanitizedId$PART_EXTENSION").also {
            ModelFileUtils.ensureChildOf(tmpDir, it)
        }
    }

    fun finalFileFor(modelId: String): File {
        val sanitizedId = ModelPathSanitizer.sanitizeIdentifier(modelId)
        return File(modelsDir, "$sanitizedId${ModelPathSanitizer.MODEL_FILE_EXTENSION}").also {
            ModelFileUtils.ensureChildOf(modelsDir, it)
        }
    }

    suspend fun download(
        entry: ModelCatalogEntry,
        isPaused: () -> Boolean = { false },
        onProgress: (DownloadProgress) -> Unit = {},
    ): DownloadOutcome = withContext(Dispatchers.IO) {
        val sanitizedId = try {
            ModelPathSanitizer.sanitizeIdentifier(entry.id)
        } catch (e: IllegalArgumentException) {
            val msg = e.message ?: "Invalid model identifier"
            onProgress(DownloadProgress(entry.id, DownloadStatus.FAILED, errorMessage = msg))
            return@withContext DownloadOutcome.Failed(msg, isRetryable = false)
        }

        val expectedSha256 = entry.sha256.trim().lowercase(Locale.ROOT)
        if (expectedSha256.isBlank()) {
            val msg = "Missing expected SHA-256 digest for ${entry.id}"
            onProgress(DownloadProgress(entry.id, DownloadStatus.FAILED, errorMessage = msg))
            return@withContext DownloadOutcome.Failed(msg, isRetryable = false)
        }

        modelsDir.mkdirs()
        tmpDir.mkdirs()

        val partFile = File(tmpDir, "$sanitizedId$PART_EXTENSION")
        val finalFile = File(modelsDir, "$sanitizedId${ModelPathSanitizer.MODEL_FILE_EXTENSION}")
        ModelFileUtils.ensureChildOf(tmpDir, partFile)
        ModelFileUtils.ensureChildOf(modelsDir, finalFile)

        val initialOffset = if (partFile.exists()) partFile.length() else 0L
        val expectedTotal = entry.fileSizeBytes.takeIf { it > 0L } ?: -1L

        onProgress(
            DownloadProgress(
                modelId = entry.id,
                status = DownloadStatus.QUEUED,
                bytesDownloaded = initialOffset,
                totalBytes = expectedTotal,
            ),
        )

        if (isPaused()) {
            onProgress(
                DownloadProgress(
                    modelId = entry.id,
                    status = DownloadStatus.PAUSED,
                    bytesDownloaded = initialOffset,
                    totalBytes = expectedTotal,
                ),
            )
            return@withContext DownloadOutcome.Paused(initialOffset, expectedTotal)
        }

        val remainingEstimate = if (entry.fileSizeBytes > 0L) {
            (entry.fileSizeBytes - initialOffset).coerceAtLeast(0L)
        } else {
            0L
        }
        if (remainingEstimate > 0L && modelsDir.usableSpace < remainingEstimate) {
            val msg = "Insufficient storage space: need $remainingEstimate bytes, available ${modelsDir.usableSpace} bytes"
            onProgress(
                DownloadProgress(
                    modelId = entry.id,
                    status = DownloadStatus.FAILED,
                    bytesDownloaded = initialOffset,
                    totalBytes = expectedTotal,
                    errorMessage = msg,
                ),
            )
            return@withContext DownloadOutcome.Failed(msg, isRetryable = false)
        }

        return@withContext executeDownloadAttempt(
            entry = entry,
            sanitizedId = sanitizedId,
            expectedSha256 = expectedSha256,
            partFile = partFile,
            finalFile = finalFile,
            allowRetry416 = true,
            isPaused = isPaused,
            onProgress = onProgress,
        )
    }

    private suspend fun executeDownloadAttempt(
        entry: ModelCatalogEntry,
        sanitizedId: String,
        expectedSha256: String,
        partFile: File,
        finalFile: File,
        allowRetry416: Boolean,
        isPaused: () -> Boolean,
        onProgress: (DownloadProgress) -> Unit,
    ): DownloadOutcome {
        val existingOffset = if (partFile.exists()) partFile.length() else 0L
        val requestBuilder = Request.Builder()
            .url(entry.downloadUrl)
            .get()
        if (existingOffset > 0L) {
            requestBuilder.header("Range", "bytes=$existingOffset-")
        }

        val response: Response = try {
            hfAuthClient.execute(requestBuilder.build())
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            val redacted = hfAuthClient.redactSecrets(e.message ?: "Download connection failed")
            onProgress(
                DownloadProgress(
                    modelId = entry.id,
                    status = DownloadStatus.FAILED,
                    bytesDownloaded = existingOffset,
                    totalBytes = entry.fileSizeBytes.takeIf { it > 0L } ?: -1L,
                    errorMessage = redacted,
                ),
            )
            return DownloadOutcome.Failed(redacted, isRetryable = true)
        } catch (e: IllegalArgumentException) {
            val redacted = hfAuthClient.redactSecrets(e.message ?: "Invalid download URL")
            onProgress(
                DownloadProgress(
                    modelId = entry.id,
                    status = DownloadStatus.FAILED,
                    bytesDownloaded = existingOffset,
                    totalBytes = entry.fileSizeBytes.takeIf { it > 0L } ?: -1L,
                    errorMessage = redacted,
                ),
            )
            return DownloadOutcome.Failed(redacted, isRetryable = false)
        }

        response.use { resp ->
            when (resp.code) {
                206 -> {
                    val expectedSizeLimit = entry.fileSizeBytes.takeIf { it > 0L } ?: -1L
                    val contentRange = parseContentRange(resp.header("Content-Range"))
                    if (contentRange == null) {
                        return failDownload(
                            modelId = entry.id,
                            bytesDownloaded = existingOffset,
                            totalBytes = expectedSizeLimit,
                            message = "Missing or invalid Content-Range header on HTTP 206 for ${entry.id}",
                            isRetryable = false,
                            onProgress = onProgress,
                        )
                    }
                    val appendMode: Boolean
                    val startOffset: Long
                    if (contentRange.start == existingOffset) {
                        appendMode = existingOffset > 0L
                        startOffset = existingOffset
                    } else if (contentRange.start == 0L) {
                        appendMode = false
                        startOffset = 0L
                    } else {
                        return failDownload(
                            modelId = entry.id,
                            bytesDownloaded = existingOffset,
                            totalBytes = expectedSizeLimit,
                            message = "Mismatched Content-Range start ${contentRange.start} (expected $existingOffset or 0) for ${entry.id}",
                            isRetryable = false,
                            onProgress = onProgress,
                        )
                    }

                    val bodyLen = resp.body?.contentLength() ?: -1L
                    if (expectedSizeLimit > 0L && (
                            (contentRange.total != null && contentRange.total > expectedSizeLimit) ||
                                contentRange.end >= expectedSizeLimit ||
                                (bodyLen > 0L && bodyLen > expectedSizeLimit - startOffset)
                            )
                    ) {
                        return failDownload(
                            modelId = entry.id,
                            bytesDownloaded = existingOffset,
                            totalBytes = expectedSizeLimit,
                            message = "Download size exceeds expected ${entry.fileSizeBytes} bytes for ${entry.id}",
                            isRetryable = false,
                            onProgress = onProgress,
                        )
                    }

                    val totalBytes = contentRange.total
                        ?: (if (bodyLen > 0L) startOffset + bodyLen else expectedSizeLimit)

                    return streamBodyToPartAndVerify(
                        resp = resp,
                        entry = entry,
                        sanitizedId = sanitizedId,
                        expectedSha256 = expectedSha256,
                        partFile = partFile,
                        finalFile = finalFile,
                        append = appendMode,
                        initialBytes = startOffset,
                        totalBytes = totalBytes,
                        isPaused = isPaused,
                        onProgress = onProgress,
                    )
                }

                200 -> {
                    val expectedSizeLimit = entry.fileSizeBytes.takeIf { it > 0L } ?: -1L
                    val bodyLen = resp.body?.contentLength() ?: -1L
                    if (expectedSizeLimit > 0L && bodyLen > expectedSizeLimit) {
                        return failDownload(
                            modelId = entry.id,
                            bytesDownloaded = existingOffset,
                            totalBytes = expectedSizeLimit,
                            message = "Download size exceeds expected ${entry.fileSizeBytes} bytes for ${entry.id}",
                            isRetryable = false,
                            onProgress = onProgress,
                        )
                    }
                    val totalBytes = bodyLen.takeIf { it > 0L }
                        ?: expectedSizeLimit

                    return streamBodyToPartAndVerify(
                        resp = resp,
                        entry = entry,
                        sanitizedId = sanitizedId,
                        expectedSha256 = expectedSha256,
                        partFile = partFile,
                        finalFile = finalFile,
                        append = false,
                        initialBytes = 0L,
                        totalBytes = totalBytes,
                        isPaused = isPaused,
                        onProgress = onProgress,
                    )
                }

                416 -> {
                    val rangeHeader = parseUnsatisfiedContentRangeTotal(resp.header("Content-Range"))
                    val expectedSize = rangeHeader ?: entry.fileSizeBytes.takeIf { it > 0L } ?: -1L
                    if (existingOffset > 0L && expectedSize > 0L && existingOffset == expectedSize) {
                        val verified = verifyAndPromote(
                            entry = entry,
                            sanitizedId = sanitizedId,
                            expectedSha256 = expectedSha256,
                            partFile = partFile,
                            finalFile = finalFile,
                            downloadedBytes = existingOffset,
                            totalBytes = expectedSize,
                            onProgress = onProgress,
                        )
                        if (verified is DownloadOutcome.Succeeded || !allowRetry416) {
                            return verified
                        }
                    }

                    partFile.delete()
                    if (allowRetry416) {
                        return executeDownloadAttempt(
                            entry = entry,
                            sanitizedId = sanitizedId,
                            expectedSha256 = expectedSha256,
                            partFile = partFile,
                            finalFile = finalFile,
                            allowRetry416 = false,
                            isPaused = isPaused,
                            onProgress = onProgress,
                        )
                    }
                    val msg = "Server rejected range request (HTTP 416)"
                    onProgress(
                        DownloadProgress(
                            modelId = entry.id,
                            status = DownloadStatus.FAILED,
                            bytesDownloaded = 0L,
                            totalBytes = entry.fileSizeBytes.takeIf { it > 0L } ?: -1L,
                            errorMessage = msg,
                        ),
                    )
                    return DownloadOutcome.Failed(msg, isRetryable = false)
                }

                else -> {
                    val code = resp.code
                    val msg = hfAuthClient.redactSecrets("HTTP $code while downloading ${entry.id}")
                    val retryable = code == 429 || code >= 500
                    onProgress(
                        DownloadProgress(
                            modelId = entry.id,
                            status = DownloadStatus.FAILED,
                            bytesDownloaded = existingOffset,
                            totalBytes = entry.fileSizeBytes.takeIf { it > 0L } ?: -1L,
                            errorMessage = msg,
                        ),
                    )
                    return DownloadOutcome.Failed(msg, isRetryable = retryable)
                }
            }
        }
    }

    private suspend fun streamBodyToPartAndVerify(
        resp: Response,
        entry: ModelCatalogEntry,
        sanitizedId: String,
        expectedSha256: String,
        partFile: File,
        finalFile: File,
        append: Boolean,
        initialBytes: Long,
        totalBytes: Long,
        isPaused: () -> Boolean,
        onProgress: (DownloadProgress) -> Unit,
    ): DownloadOutcome {
        val body = resp.body ?: run {
            val msg = "Empty response body for ${entry.id}"
            onProgress(
                DownloadProgress(
                    modelId = entry.id,
                    status = DownloadStatus.FAILED,
                    bytesDownloaded = initialBytes,
                    totalBytes = totalBytes,
                    errorMessage = msg,
                ),
            )
            return DownloadOutcome.Failed(msg, isRetryable = true)
        }

        val maxBytes = entry.fileSizeBytes.takeIf { it > 0L } ?: -1L
        if (maxBytes > 0L && initialBytes > maxBytes) {
            partFile.delete()
            return failDownload(
                modelId = entry.id,
                bytesDownloaded = initialBytes,
                totalBytes = totalBytes,
                message = "Download size ($initialBytes) exceeds expected ${entry.fileSizeBytes} bytes for ${entry.id}",
                isRetryable = false,
                onProgress = onProgress,
            )
        }

        var downloaded = initialBytes
        var lastReportedBytes = -1L
        onProgress(
            DownloadProgress(
                modelId = entry.id,
                status = DownloadStatus.DOWNLOADING,
                bytesDownloaded = downloaded,
                totalBytes = totalBytes,
            ),
        )
        lastReportedBytes = downloaded

        var exceededExpectedSize = false
        try {
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            body.byteStream().use { input ->
                FileOutputStream(partFile, append).use { output ->
                    while (true) {
                        if (isPaused()) {
                            output.flush()
                            onProgress(
                                DownloadProgress(
                                    modelId = entry.id,
                                    status = DownloadStatus.PAUSED,
                                    bytesDownloaded = downloaded,
                                    totalBytes = totalBytes,
                                ),
                            )
                            return DownloadOutcome.Paused(downloaded, totalBytes)
                        }
                        currentCoroutineContext().ensureActive()

                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read > 0) {
                            if (maxBytes > 0L && read.toLong() > maxBytes - downloaded) {
                                exceededExpectedSize = true
                                break
                            }
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (downloaded - lastReportedBytes >= PROGRESS_EMIT_STEP_BYTES) {
                                onProgress(
                                    DownloadProgress(
                                        modelId = entry.id,
                                        status = DownloadStatus.DOWNLOADING,
                                        bytesDownloaded = downloaded,
                                        totalBytes = totalBytes,
                                    ),
                                )
                                lastReportedBytes = downloaded
                            }
                        }
                    }
                    if (!exceededExpectedSize) {
                        output.flush()
                    }
                }
            }
        } catch (e: CancellationException) {
            if (isPaused()) {
                onProgress(
                    DownloadProgress(
                        modelId = entry.id,
                        status = DownloadStatus.PAUSED,
                        bytesDownloaded = downloaded,
                        totalBytes = totalBytes,
                    ),
                )
                return DownloadOutcome.Paused(downloaded, totalBytes)
            }
            throw e
        } catch (e: IOException) {
            val msg = hfAuthClient.redactSecrets(e.message ?: "Stream error during download")
            onProgress(
                DownloadProgress(
                    modelId = entry.id,
                    status = DownloadStatus.FAILED,
                    bytesDownloaded = downloaded,
                    totalBytes = totalBytes,
                    errorMessage = msg,
                ),
            )
            return DownloadOutcome.Failed(msg, isRetryable = true)
        }

        if (exceededExpectedSize) {
            partFile.delete()
            return failDownload(
                modelId = entry.id,
                bytesDownloaded = downloaded,
                totalBytes = totalBytes,
                message = "Download size exceeded expected ${entry.fileSizeBytes} bytes for ${entry.id}",
                isRetryable = false,
                onProgress = onProgress,
            )
        }

        if (downloaded > lastReportedBytes) {
            onProgress(
                DownloadProgress(
                    modelId = entry.id,
                    status = DownloadStatus.DOWNLOADING,
                    bytesDownloaded = downloaded,
                    totalBytes = totalBytes,
                ),
            )
        }

        val resolvedTotal = if (totalBytes > 0L) totalBytes else downloaded
        return verifyAndPromote(
            entry = entry,
            sanitizedId = sanitizedId,
            expectedSha256 = expectedSha256,
            partFile = partFile,
            finalFile = finalFile,
            downloadedBytes = downloaded,
            totalBytes = resolvedTotal,
            onProgress = onProgress,
        )
    }

    private suspend fun verifyAndPromote(
        entry: ModelCatalogEntry,
        sanitizedId: String,
        expectedSha256: String,
        partFile: File,
        finalFile: File,
        downloadedBytes: Long,
        totalBytes: Long,
        onProgress: (DownloadProgress) -> Unit,
    ): DownloadOutcome {
        onProgress(
            DownloadProgress(
                modelId = entry.id,
                status = DownloadStatus.VERIFYING,
                bytesDownloaded = downloadedBytes,
                totalBytes = totalBytes,
            ),
        )

        val actualSha256 = try {
            ModelFileUtils.sha256File(partFile)
        } catch (e: IOException) {
            val msg = "Failed to verify downloaded file: ${e.message ?: "I/O error"}"
            partFile.delete()
            onProgress(
                DownloadProgress(
                    modelId = entry.id,
                    status = DownloadStatus.FAILED,
                    bytesDownloaded = downloadedBytes,
                    totalBytes = totalBytes,
                    errorMessage = msg,
                ),
            )
            return DownloadOutcome.Failed(msg, isRetryable = false)
        }

        if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
            partFile.delete()
            val msg = "SHA-256 verification failed for ${entry.id}: expected $expectedSha256, got $actualSha256"
            onProgress(
                DownloadProgress(
                    modelId = entry.id,
                    status = DownloadStatus.FAILED,
                    bytesDownloaded = downloadedBytes,
                    totalBytes = totalBytes,
                    errorMessage = msg,
                ),
            )
            return DownloadOutcome.Failed(msg, isRetryable = false)
        }

        try {
            ModelFileUtils.atomicMove(partFile, finalFile)
        } catch (e: IOException) {
            val msg = "Failed to promote verified model file: ${e.message ?: "I/O error"}"
            onProgress(
                DownloadProgress(
                    modelId = entry.id,
                    status = DownloadStatus.FAILED,
                    bytesDownloaded = downloadedBytes,
                    totalBytes = totalBytes,
                    errorMessage = msg,
                ),
            )
            return DownloadOutcome.Failed(msg, isRetryable = false)
        }

        val finalSize = finalFile.length()
        val record = InstalledModelRecord(
            id = sanitizedId,
            displayName = entry.displayName,
            filePath = finalFile.absolutePath,
            fileSizeBytes = finalSize,
            sha256 = actualSha256,
            source = ModelSource.CATALOG_DOWNLOAD,
            installedAtEpochMs = clockMillis(),
            catalogEntryId = entry.id,
            parameterCountLabel = entry.parameterCountLabel,
            quantization = entry.quantization,
            estimatedRamMb = entry.estimatedRamMb,
            tier = entry.tier,
            supportedBackends = entry.supportedBackends,
        )
        installedModelsRepository.upsert(record)

        onProgress(
            DownloadProgress(
                modelId = entry.id,
                status = DownloadStatus.READY,
                bytesDownloaded = finalSize,
                totalBytes = finalSize,
            ),
        )
        return DownloadOutcome.Succeeded(record)
    }

    private fun failDownload(
        modelId: String,
        bytesDownloaded: Long,
        totalBytes: Long,
        message: String,
        isRetryable: Boolean = false,
        onProgress: (DownloadProgress) -> Unit,
    ): DownloadOutcome.Failed {
        onProgress(
            DownloadProgress(
                modelId = modelId,
                status = DownloadStatus.FAILED,
                bytesDownloaded = bytesDownloaded,
                totalBytes = totalBytes,
                errorMessage = message,
            ),
        )
        return DownloadOutcome.Failed(message, isRetryable = isRetryable)
    }

    private data class ParsedContentRange(
        val start: Long,
        val end: Long,
        val total: Long?,
    )

    private fun parseContentRange(header: String?): ParsedContentRange? {
        if (header.isNullOrBlank()) return null
        val match = CONTENT_RANGE_REGEX.matchEntire(header.trim()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        if (end < start) return null
        val totalToken = match.groupValues[3]
        val total = if (totalToken == "*") {
            null
        } else {
            totalToken.toLongOrNull()?.takeIf { it > end } ?: return null
        }
        return ParsedContentRange(start, end, total)
    }

    private fun parseUnsatisfiedContentRangeTotal(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val match = UNSATISFIED_RANGE_REGEX.matchEntire(header.trim()) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    companion object {
        const val TMP_DIR_NAME = "tmp"
        const val PART_EXTENSION = ".part"
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val PROGRESS_EMIT_STEP_BYTES = 64 * 1024L

        private val CONTENT_RANGE_REGEX = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)
        private val UNSATISFIED_RANGE_REGEX = Regex("^bytes\\s+\\*/(\\d+)$", RegexOption.IGNORE_CASE)
    }
}
