package com.cinchrt.app.models

import android.net.Uri
import com.cinchrt.shared.model.InstalledModelRecord

/**
 * Android [ModelFileTransfer] implementation delegating SAF document URIs to
 * [SafModelImporter] and [SafModelExporter].
 */
class AndroidModelFileTransfer(
    private val safModelImporter: SafModelImporter,
    private val safModelExporter: SafModelExporter,
) : ModelFileTransfer {

    override suspend fun importModel(
        sourceRef: String,
        displayNameHint: String?,
    ): Result<InstalledModelRecord> {
        val trimmed = sourceRef.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(SafImportException("Model import URI must not be blank"))
        }
        val uri = runCatching { Uri.parse(trimmed) }.getOrElse { err ->
            return Result.failure(SafImportException("Invalid import URI: ${err.message}", err))
        }
        return safModelImporter.importModel(uri, displayNameHint)
    }

    override suspend fun exportModel(
        record: InstalledModelRecord,
        destinationRef: String,
        onProgress: (ModelExportProgress) -> Unit,
    ): Result<ModelExportResult> {
        val trimmed = destinationRef.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(SafExportException("Model export URI must not be blank"))
        }
        val uri = runCatching { Uri.parse(trimmed) }.getOrElse { err ->
            return Result.failure(SafExportException("Invalid export URI: ${err.message}", err))
        }
        return safModelExporter.exportModel(record, uri, onProgress)
    }
}
