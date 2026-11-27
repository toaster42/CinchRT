package com.cinchrt.shared.workspace

import kotlinx.serialization.Serializable

/**
 * Storage and execution backing mode for a registered CinchRT workspace.
 */
@Serializable
enum class WorkspaceBacking {
    TERMUX_POSIX,
    SAF_TREE
}

/**
 * Persisted metadata describing a registered workspace.
 */
@Serializable
data class WorkspaceRecord(
    val id: String,
    val displayName: String,
    val backing: WorkspaceBacking,
    val termuxPath: String? = null,
    val safTreeUri: String? = null,
    val remoteUrl: String? = null,
    val createdAtUtc: String,
    val lastOpenedAtUtc: String
)

/**
 * Metadata entry returned when listing files within a workspace.
 */
@Serializable
data class WorkspaceFileEntry(
    val relativePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long
)

/**
 * Shared constants used across workspace filesystem and search implementations.
 */
object WorkspaceDefaults {
    const val DEFAULT_MAX_DEPTH: Int = 4
    const val DEFAULT_MAX_READ_BYTES: Int = 512 * 1024
    const val DEFAULT_MAX_LIST_ENTRIES: Int = 2_000

    val IGNORED_DIRECTORIES: Set<String> = setOf(
        ".git",
        "build",
        ".gradle",
        "node_modules"
    )
}
