package com.cinchrt.app.models

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelPathSanitizer
import com.cinchrt.shared.model.ModelSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

data class SafSourceMetadata(
    val displayName: String,
    val sizeBytes: Long? = null,
)

/**
 * Thin testable abstraction over Android Storage Access Framework (`DocumentFile` / `ContentResolver`).
 */
interface SafStreamSource {
    fun readMetadata(uri: Uri): SafSourceMetadata?
    fun openInputStream(uri: Uri): InputStream?
}

/**
 * Production [SafStreamSource] backed by [DocumentFile] and [android.content.ContentResolver].
 */
class AndroidSafStreamSource(
    context: Context,
) : SafStreamSource {
    private val appContext = context.applicationContext

    override fun readMetadata(uri: Uri): SafSourceMetadata? {
        val docFile = runCatching { DocumentFile.fromSingleUri(appContext, uri) }.getOrNull()
        val docName = docFile?.name?.takeIf { it.isNotBlank() }
        val docLength = docFile?.length()?.takeIf { it > 0L }

        if (docName != null) {
            return SafSourceMetadata(displayName = docName, sizeBytes = docLength)
        }

        return runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else null
                name?.takeIf { it.isNotBlank() }?.let {
                    SafSourceMetadata(displayName = it, sizeBytes = size?.takeIf { s -> s > 0L })
                }
            }
        }.getOrNull()
    }

    override fun openInputStream(uri: Uri): InputStream? =
        runCatching { appContext.contentResolver.openInputStream(uri) }.getOrNull()
}

class SafImportException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Imports user-selected `.litertlm` bundles via SAF, validates filename/extension and stream integrity,
 * computes streaming SHA-256, writes atomically to [modelsDir], and registers `LOCAL_IMPORT` metadata.
 */
class SafModelImporter(
    private val modelsDir: File,
    private val streamSource: SafStreamSource,
    private val installedModelsRepository: InstalledModelsRepository,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    constructor(
        context: Context,
        modelsDir: File,
        installedModelsRepository: InstalledModelsRepository,
        clockMillis: () -> Long = System::currentTimeMillis,
    ) : this(
        modelsDir = modelsDir,
        streamSource = AndroidSafStreamSource(context),
        installedModelsRepository = installedModelsRepository,
        clockMillis = clockMillis,
    )

    suspend fun importModel(
        uri: Uri,
        displayNameOverride: String? = null,
    ): Result<InstalledModelRecord> = withContext(Dispatchers.IO) {
        val metadata = streamSource.readMetadata(uri)
        val rawName = displayNameOverride?.takeIf { it.isNotBlank() }
            ?: metadata?.displayName
            ?: return@withContext Result.failure(
                SafImportException("Unable to resolve filename for selected document"),
            )

        val sanitizedName = ModelPathSanitizer.sanitizeImportedFilename(rawName)
            .getOrElse { err ->
                return@withContext Result.failure(
                    SafImportException(err.message ?: "Invalid .litertlm filename", err),
                )
            }

        modelsDir.mkdirs()

        val reportedSize = metadata?.sizeBytes
        if (reportedSize != null && reportedSize > 0L && modelsDir.usableSpace < reportedSize) {
            return@withContext Result.failure(
                SafImportException(
                    "Insufficient storage space: need $reportedSize bytes, available ${modelsDir.usableSpace} bytes",
                ),
            )
        }

        val inputStream = streamSource.openInputStream(uri)
            ?: return@withContext Result.failure(
                SafImportException("Unable to open readable stream for $sanitizedName"),
            )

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
            inputStream.use { input ->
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
                }
            }

            if (totalBytes <= 0L) {
                tempFile.delete()
                return@withContext Result.failure(
                    SafImportException("Selected file '$sanitizedName' is empty (0 bytes)"),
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
        } catch (e: Throwable) {
            tempFile.delete()
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(
                e as? SafImportException
                    ?: SafImportException("Failed to import '$sanitizedName': ${e.message}", e),
            )
        }
    }

    private companion object {
        const val STREAM_BUFFER_BYTES = 64 * 1024
    }
}
