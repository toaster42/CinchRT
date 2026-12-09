package com.cinchrt.app.workspace

import com.cinchrt.shared.workspace.WorkspaceRecord

/**
 * Platform bridge for persisting folder access permissions, resolving display names,
 * and constructing [WorkspaceRecord] entries from user-selected folder references
 * (SAF tree URIs on Android or local directory paths on Desktop).
 */
interface WorkspaceFolderBridge {
    fun persistFolderPermission(folderRef: String) {}
    fun resolveFolderDisplayName(folderRef: String): String
    fun createFolderRecord(folderRef: String, displayName: String? = null): WorkspaceRecord
}
