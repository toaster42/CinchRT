package com.cinchrt.app.workspace

/**
 * Platform-agnostic writer for persisting exported text/binary payloads (such as benchmark JSON
 * reports) to a user-selected destination reference (Android SAF URI or Desktop file path).
 */
fun interface DocumentOutputWriter {
    suspend fun writeBytes(destinationRef: String, bytes: ByteArray): Result<Unit>
}
