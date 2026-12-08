package com.cinchrt.app.workspace

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Android [DocumentOutputWriter] persisting exported payloads to SAF document URIs via
 * [android.content.ContentResolver.openOutputStream].
 */
class AndroidDocumentOutputWriter(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DocumentOutputWriter {
    private val contentResolver = (context.applicationContext ?: context).contentResolver

    override suspend fun writeBytes(destinationRef: String, bytes: ByteArray): Result<Unit> =
        withContext(ioDispatcher) {
            runCatching {
                val trimmed = destinationRef.trim()
                require(trimmed.isNotEmpty()) { "Destination URI must not be blank" }
                val uri = Uri.parse(trimmed)
                val outputStream = contentResolver.openOutputStream(uri)
                    ?: error("Unable to open output stream for selected destination")
                outputStream.use { stream ->
                    stream.write(bytes)
                    stream.flush()
                }
            }
        }
}
