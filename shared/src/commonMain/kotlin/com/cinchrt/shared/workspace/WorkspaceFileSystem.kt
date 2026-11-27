package com.cinchrt.shared.workspace

/**
 * Platform-agnostic filesystem abstraction confined to a single workspace root.
 */
interface WorkspaceFileSystem {
    suspend fun listFiles(
        relativePath: String = "",
        maxDepth: Int = WorkspaceDefaults.DEFAULT_MAX_DEPTH,
        includeHidden: Boolean = false
    ): Result<List<WorkspaceFileEntry>>

    suspend fun readFileBytes(
        relativePath: String,
        maxBytes: Int = WorkspaceDefaults.DEFAULT_MAX_READ_BYTES
    ): Result<ByteArray>

    suspend fun writeFileBytes(
        relativePath: String,
        bytes: ByteArray
    ): Result<Unit>

    suspend fun exists(relativePath: String): Boolean
}
