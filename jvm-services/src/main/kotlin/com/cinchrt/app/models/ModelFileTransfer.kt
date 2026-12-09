package com.cinchrt.app.models

import com.cinchrt.shared.model.InstalledModelRecord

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
 * Result metadata returned after a successful streaming model export.
 */
data class ModelExportResult(
    val modelId: String,
    val bytesWritten: Long,
    val sha256: String,
)

/**
 * Platform-agnostic contract for importing and exporting `.litertlm` model bundles
 * (implemented via Android SAF URIs or Desktop local file paths).
 */
interface ModelFileTransfer {
    suspend fun importModel(
        sourceRef: String,
        displayNameHint: String? = null,
    ): Result<InstalledModelRecord>

    suspend fun exportModel(
        record: InstalledModelRecord,
        destinationRef: String,
        onProgress: (ModelExportProgress) -> Unit = {},
    ): Result<ModelExportResult>
}
