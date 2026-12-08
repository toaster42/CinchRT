package com.cinchrt.desktop.workspace

import com.cinchrt.app.workspace.WorkspaceFileSystemResolver
import com.cinchrt.shared.workspace.JvmLocalWorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspaceRecord
import java.io.File
import java.io.FileNotFoundException

/**
 * Desktop [WorkspaceFileSystemResolver] mapping local directory workspaces (`TERMUX_POSIX`)
 * directly to [JvmLocalWorkspaceFileSystem]. Fails cleanly on missing directories or
 * Android-only `SAF_TREE` records.
 */
class DesktopWorkspaceFileSystemResolver : WorkspaceFileSystemResolver {

    override fun resolve(workspace: WorkspaceRecord): Result<WorkspaceFileSystem> = runCatching {
        when (workspace.backing) {
            WorkspaceBacking.SAF_TREE -> {
                throw UnsupportedOperationException(
                    "SAF_TREE workspace '${workspace.displayName}' is only supported on Android",
                )
            }
            WorkspaceBacking.TERMUX_POSIX -> {
                val localPath = workspace.termuxPath?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException(
                        "Workspace '${workspace.displayName}' is missing a local directory path",
                    )
                val dir = File(localPath)
                if (!dir.exists()) {
                    throw FileNotFoundException(
                        "Workspace directory does not exist: $localPath",
                    )
                }
                require(dir.isDirectory) {
                    "Workspace path is not a directory: $localPath"
                }
                JvmLocalWorkspaceFileSystem(dir)
            }
        }
    }
}
