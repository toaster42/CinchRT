package com.cinchrt.app.workspace

import com.cinchrt.shared.workspace.WorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspaceRecord

/**
 * Platform-agnostic contract resolving a [WorkspaceFileSystem] driver for a [WorkspaceRecord]
 * (Android SAF / Termux bridge vs. Desktop local filesystem).
 */
fun interface WorkspaceFileSystemResolver {
    fun resolve(workspace: WorkspaceRecord): Result<WorkspaceFileSystem>
}
