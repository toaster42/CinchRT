package com.cinchrt.app.models

import android.content.Context
import android.net.Uri
import com.cinchrt.shared.model.InstalledModelRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Thin testable abstraction over Android Storage Access Framework output streams.
 */
interface SafOutputStreamSink {
    fun openOutputStream(uri: Uri): OutputStream?
}

/**
 * Production [SafOutputStreamSink] backed by [android.content.ContentResolver].
 */
class AndroidSafOutputStreamSink(context: Context) : SafOutputStreamSink {
    private val appContext = context.applicationContext ?: context

    override fun openOutputStream(uri: Uri): OutputStream? =
        runCatching { appContext.contentResolver.openOutputStream(uri) }.getOrNull()
}

/**
 * Streaming export progress snapshot for an installed model bundle.
 */
data class ModelExportProgress(
    val modelId: String,
    val bytesWritten: Long,
    val totalBytes: Long,
) {
    val fraction: Float
        get() = if (totalBytes > 0L) {
            (bytesWritten.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
}

/**
 * Result metadata returned after a successful streaming SAF model export.
 */
data class ModelExportResult(
    val modelId: String,
    val bytesWritten: Long,
    val sha256: String,
)

class SafExportException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Exports installed `.litertlm` model bundles from [modelsDir] to a user-selected SAF destination
 * in bounded 64 KB chunks without buffering the file in memory or mutating the source file.
 */
class SafModelExporter internal constructor(
    private val modelsDir: File,
    private val outputStreamSink: SafOutputStreamSink,
    private val inputStreamOpener: (File) -> InputStream,
) {
    constructor(
        modelsDir: File,
        outputStreamSink: SafOutputStreamSink,
    ) : this(
        modelsDir = modelsDir,
        outputStreamSink = outputStreamSink,
        inputStreamOpener = ::FileInputStream,
    )

    constructor(
        context: Context,
        modelsDir: File,
    ) : this(
        modelsDir = modelsDir,
        outputStreamSink = AndroidSafOutputStreamSink(context),
        inputStreamOpener = ::FileInputStream,
    )

    suspend fun exportModel(
        record: InstalledModelRecord,
        targetUri: Uri,
        onProgress: (ModelExportProgress) -> Unit = {},
    ): Result<ModelExportResult> = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()

        if (record.filePath.isBlank()) {
            return@withContext Result.failure(
                SafExportException("Model file path for '${record.displayName}' is blank"),
            )
        }

        val sourceFile = File(record.filePath)
        try {
            ModelFileUtils.ensureChildOf(modelsDir, sourceFile)
        } catch (e: IllegalArgumentException) {
            return@withContext Result.failure(
                SafExportException(e.message ?: "Model file path escapes models directory", e),
            )
        } catch (e: IOException) {
            return@withContext Result.failure(
                SafExportException("Unable to resolve canonical path for '${record.displayName}': ${e.message}", e),
            )
        }

        val isSymbolicLink = try {
            Files.isSymbolicLink(sourceFile.toPath())
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            return@withContext Result.failure(
                SafExportException("Unable to inspect model file '${record.displayName}': ${e.message}", e),
            )
        }
        if (isSymbolicLink) {
            return@withContext Result.failure(
                SafExportException("Refusing to export symbolic link '${record.displayName}'"),
            )
        }

        if (!sourceFile.exists() || !sourceFile.isFile) {
            return@withContext Result.failure(
                SafExportException("Model file '${record.displayName}' does not exist or is not a regular file"),
            )
        }

        val totalBytes = sourceFile.length().coerceAtLeast(0L)
        if (totalBytes <= 0L) {
            return@withContext Result.failure(
                SafExportException("Model file '${record.displayName}' is empty (0 bytes)"),
            )
        }

        var bytesWritten = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_BYTES)

        try {
            inputStreamOpener(sourceFile).use { input ->
                currentCoroutineContext().ensureActive()

                val outputStream = try {
                    outputStreamSink.openOutputStream(targetUri)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    return@withContext Result.failure(
                        e as? SafExportException
                            ?: SafExportException("Failed to open export destination for '${record.displayName}': ${e.message}", e),
                    )
                } ?: return@withContext Result.failure(
                    SafExportException("Unable to open writable stream for export destination"),
                )

                outputStream.use { output ->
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
                }
            }

            if (bytesWritten <= 0L) {
                return@withContext Result.failure(
                    SafExportException("Model file '${record.displayName}' produced 0 exported bytes"),
                )
            }

            val sha256 = ModelFileUtils.digestToHex(digest.digest())
            Result.success(
                ModelExportResult(
                    modelId = record.id,
                    bytesWritten = bytesWritten,
                    sha256 = sha256,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(
                e as? SafExportException
                    ?: SafExportException("Failed to export '${record.displayName}': ${e.message}", e),
            )
        }
    }

    private companion object {
        const val STREAM_BUFFER_BYTES = 64 * 1024
    }
}
