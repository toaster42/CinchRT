package com.cinchrt.desktop.models

import com.cinchrt.app.models.ModelExportProgress
import com.cinchrt.app.models.ModelExportResult
import com.cinchrt.app.models.ModelFileTransfer
import com.cinchrt.app.models.ModelFileUtils
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelPathSanitizer
import com.cinchrt.shared.model.ModelSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.security.MessageDigest

class DesktopModelTransferException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Desktop [ModelFileTransfer] importing and exporting `.litertlm` model bundles using local
 * filesystem paths with `.litertlm` extension validation, symlink/directory/empty-file guards,
 * streaming SHA-256 computation, atomic promotion into [modelsDir], and repository registration.
 */
class DesktopModelFileTransfer(
    private val modelsDir: File,
    private val installedModelsRepository: InstalledModelsRepository,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ModelFileTransfer {

    override suspend fun importModel(
        sourceRef: String,
        displayNameHint: String?,
    ): Result<InstalledModelRecord> = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()

        val trimmedSource = sourceRef.trim()
        if (trimmedSource.isEmpty() || '\u0000' in trimmedSource) {
            return@withContext Result.failure(
                DesktopModelTransferException("Model import source path must not be blank or contain NUL bytes"),
            )
        }

        val sourcePath = try {
            Paths.get(trimmedSource)
        } catch (e: Exception) {
            return@withContext Result.failure(
                DesktopModelTransferException("Invalid model import path: ${e.message}", e),
            )
        }

        if (!Files.exists(sourcePath, LinkOption.NOFOLLOW_LINKS)) {
            return@withContext Result.failure(
                DesktopModelTransferException("Selected model file does not exist: $trimmedSource"),
            )
        }
        if (Files.isSymbolicLink(sourcePath)) {
            return@withContext Result.failure(
                DesktopModelTransferException("Refusing to import symbolic link: $trimmedSource"),
            )
        }
        if (!Files.isRegularFile(sourcePath, LinkOption.NOFOLLOW_LINKS)) {
            return@withContext Result.failure(
                DesktopModelTransferException("Selected import path is not a regular file: $trimmedSource"),
            )
        }

        val sourceFileSize = Files.size(sourcePath)
        if (sourceFileSize <= 0L) {
            return@withContext Result.failure(
                DesktopModelTransferException("Selected model file is empty (0 bytes)"),
            )
        }

        val rawName = displayNameHint?.trim()?.takeIf { it.isNotEmpty() }
            ?: sourcePath.fileName?.toString()
            ?: return@withContext Result.failure(
                DesktopModelTransferException("Unable to determine filename for selected model"),
            )

        val sanitizedName = ModelPathSanitizer.sanitizeImportedFilename(rawName)
            .getOrElse { err ->
                return@withContext Result.failure(
                    DesktopModelTransferException(err.message ?: "Invalid .litertlm filename", err),
                )
            }

        modelsDir.mkdirs()
        if (modelsDir.usableSpace < sourceFileSize) {
            return@withContext Result.failure(
                DesktopModelTransferException(
                    "Insufficient storage space: need $sourceFileSize bytes, available ${modelsDir.usableSpace} bytes",
                ),
            )
        }

        val timestamp = clockMillis()
        val targetFilename = "imported_${timestamp}_$sanitizedName"
        val tempFile = File(modelsDir, ".$targetFilename.tmp")
        val finalFile = File(modelsDir, targetFilename)
        ModelFileUtils.ensureChildOf(modelsDir, tempFile)
        ModelFileUtils.ensureChildOf(modelsDir, finalFile)

        var totalBytes = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_BYTES)

        try {
            FileInputStream(sourcePath.toFile()).use { input ->
                FileOutputStream(tempFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read > 0) {
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            totalBytes += read
                        }
                    }
                    output.flush()
                    runCatching { output.fd.sync() }
                }
            }

            if (totalBytes <= 0L) {
                tempFile.delete()
                return@withContext Result.failure(
                    DesktopModelTransferException("Selected file '$sanitizedName' is empty (0 bytes)"),
                )
            }

            val sha256 = ModelFileUtils.digestToHex(digest.digest())
            ModelFileUtils.atomicMove(tempFile, finalFile)

            val stem = sanitizedName.removeSuffix(ModelPathSanitizer.MODEL_FILE_EXTENSION)
            val recordId = ModelPathSanitizer.sanitizeIdentifier("imported_${timestamp}_$stem")
            val record = InstalledModelRecord(
                id = recordId,
                displayName = stem,
                filePath = finalFile.absolutePath,
                fileSizeBytes = totalBytes,
                sha256 = sha256,
                source = ModelSource.LOCAL_IMPORT,
                installedAtEpochMs = timestamp,
            )
            installedModelsRepository.upsert(record)
            Result.success(record)
        } catch (cancelled: CancellationException) {
            tempFile.delete()
            throw cancelled
        } catch (error: Throwable) {
            tempFile.delete()
            Result.failure(
                error as? DesktopModelTransferException
                    ?: DesktopModelTransferException("Failed to import '$sanitizedName': ${error.message}", error),
            )
        }
    }

    override suspend fun exportModel(
        record: InstalledModelRecord,
        destinationRef: String,
        onProgress: (ModelExportProgress) -> Unit,
    ): Result<ModelExportResult> = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()

        if (record.filePath.isBlank()) {
            return@withContext Result.failure(
                DesktopModelTransferException("Model file path for '${record.displayName}' is blank"),
            )
        }

        val sourceFile = File(record.filePath)
        try {
            ModelFileUtils.ensureChildOf(modelsDir, sourceFile)
        } catch (e: IllegalArgumentException) {
            return@withContext Result.failure(
                DesktopModelTransferException(e.message ?: "Model file path escapes models directory", e),
            )
        } catch (e: IOException) {
            return@withContext Result.failure(
                DesktopModelTransferException("Unable to resolve canonical path for '${record.displayName}': ${e.message}", e),
            )
        }

        val sourcePath = sourceFile.toPath()
        if (Files.isSymbolicLink(sourcePath)) {
            return@withContext Result.failure(
                DesktopModelTransferException("Refusing to export symbolic link '${record.displayName}'"),
            )
        }
        if (!sourceFile.exists() || !sourceFile.isFile) {
            return@withContext Result.failure(
                DesktopModelTransferException("Model file '${record.displayName}' does not exist or is not a regular file"),
            )
        }

        val totalBytes = sourceFile.length().coerceAtLeast(0L)
        if (totalBytes <= 0L) {
            return@withContext Result.failure(
                DesktopModelTransferException("Model file '${record.displayName}' is empty (0 bytes)"),
            )
        }

        val trimmedDest = destinationRef.trim()
        if (trimmedDest.isEmpty() || '\u0000' in trimmedDest) {
            return@withContext Result.failure(
                DesktopModelTransferException("Export destination path must not be blank or contain NUL bytes"),
            )
        }

        val destPath = try {
            Paths.get(trimmedDest).toAbsolutePath().normalize()
        } catch (e: Exception) {
            return@withContext Result.failure(
                DesktopModelTransferException("Invalid export destination path: ${e.message}", e),
            )
        }

        if (Files.exists(destPath, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(destPath)) {
                return@withContext Result.failure(
                    DesktopModelTransferException("Refusing to export to symbolic link: $trimmedDest"),
                )
            }
            if (Files.isDirectory(destPath, LinkOption.NOFOLLOW_LINKS)) {
                return@withContext Result.failure(
                    DesktopModelTransferException("Export destination is a directory: $trimmedDest"),
                )
            }
        }

        val destFile = destPath.toFile()
        val destParent = destFile.parentFile
            ?: return@withContext Result.failure(
                DesktopModelTransferException("Export destination has no parent directory"),
            )
        destParent.mkdirs()

        val tempDestFile = File(destParent, ".${destFile.name}.${System.nanoTime()}.tmp")
        var bytesWritten = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_BYTES)

        try {
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(tempDestFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read > 0) {
                            currentCoroutineContext().ensureActive()
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            bytesWritten += read
                            onProgress(
                                ModelExportProgress(
                                    modelId = record.id,
                                    bytesWritten = bytesWritten,
                                    totalBytes = totalBytes,
                                ),
                            )
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    output.flush()
                    runCatching { output.fd.sync() }
                }
            }

            if (bytesWritten <= 0L) {
                tempDestFile.delete()
                return@withContext Result.failure(
                    DesktopModelTransferException("Model file '${record.displayName}' produced 0 exported bytes"),
                )
            }

            ModelFileUtils.atomicMove(tempDestFile, destFile)
            val sha256 = ModelFileUtils.digestToHex(digest.digest())
            Result.success(
                ModelExportResult(
                    modelId = record.id,
                    bytesWritten = bytesWritten,
                    sha256 = sha256,
                ),
            )
        } catch (cancelled: CancellationException) {
            tempDestFile.delete()
            throw cancelled
        } catch (error: Throwable) {
            tempDestFile.delete()
            Result.failure(
                error as? DesktopModelTransferException
                    ?: DesktopModelTransferException("Failed to export '${record.displayName}': ${error.message}", error),
            )
        }
    }

    private companion object {
        const val STREAM_BUFFER_BYTES = 64 * 1024
    }
}
