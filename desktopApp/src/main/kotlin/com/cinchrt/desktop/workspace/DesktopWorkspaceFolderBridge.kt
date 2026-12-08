package com.cinchrt.desktop.workspace

import com.cinchrt.app.workspace.WorkspaceFolderBridge
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceRecord
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * Desktop [WorkspaceFolderBridge] validating local directories and constructing
 * [WorkspaceRecord] entries with canonical forward-slash paths.
 */
class DesktopWorkspaceFolderBridge(
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = {
        "ws_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    },
) : WorkspaceFolderBridge {

    override fun resolveFolderDisplayName(folderRef: String): String {
        val trimmed = folderRef.trim()
        if (trimmed.isEmpty()) return "Workspace"
        val file = File(trimmed)
        val resolved = runCatching {
            if (file.exists()) file.canonicalFile else file.absoluteFile
        }.getOrDefault(file)
        return resolved.name.takeIf { it.isNotBlank() }
            ?: resolved.absolutePath.replace('\\', '/')
    }

    override fun createFolderRecord(folderRef: String, displayName: String?): WorkspaceRecord {
        val trimmedRef = folderRef.trim()
        require(trimmedRef.isNotEmpty()) { "Workspace folder path must not be blank" }
        require('\u0000' !in trimmedRef) { "Workspace folder path contains NUL byte" }

        val dir = File(trimmedRef)
        require(dir.exists() && dir.isDirectory) {
            "Workspace folder does not exist or is not a directory: $trimmedRef"
        }

        val canonicalPath = dir.canonicalFile.absolutePath.replace('\\', '/')
        val resolvedName = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolveFolderDisplayName(canonicalPath)
        val nowUtc = Instant.ofEpochMilli(clockMillis()).toString()

        return WorkspaceRecord(
            id = idGenerator(),
            displayName = resolvedName,
            backing = WorkspaceBacking.TERMUX_POSIX,
            termuxPath = canonicalPath,
            safTreeUri = null,
            remoteUrl = null,
            createdAtUtc = nowUtc,
            lastOpenedAtUtc = nowUtc,
        )
    }
}
