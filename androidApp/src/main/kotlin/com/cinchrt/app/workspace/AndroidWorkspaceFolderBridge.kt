package com.cinchrt.app.workspace

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceRecord
import java.time.Instant
import java.util.UUID

/**
 * Android [WorkspaceFolderBridge] handling persistable SAF URI permissions, [DocumentFile]
 * display name resolution, and [WorkspaceBacking.SAF_TREE] record creation.
 */
class AndroidWorkspaceFolderBridge(
    context: Context,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { "saf-${UUID.randomUUID()}" },
) : WorkspaceFolderBridge {

    private val appContext: Context = context.applicationContext ?: context

    override fun persistFolderPermission(folderRef: String) {
        val uri = runCatching { Uri.parse(folderRef) }.getOrNull() ?: return
        val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(uri, rwFlags)
        }.onFailure {
            runCatching {
                appContext.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
    }

    override fun resolveFolderDisplayName(folderRef: String): String {
        val uri = runCatching { Uri.parse(folderRef) }.getOrNull() ?: return DEFAULT_DISPLAY_NAME
        val docName = runCatching { DocumentFile.fromTreeUri(appContext, uri)?.name }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (docName != null) return docName
        val segment = uri.lastPathSegment
            ?.substringAfterLast(':')
            ?.substringAfterLast('/')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return segment ?: DEFAULT_DISPLAY_NAME
    }

    override fun createFolderRecord(folderRef: String, displayName: String?): WorkspaceRecord {
        val trimmedRef = folderRef.trim()
        require(trimmedRef.isNotEmpty()) { "Workspace folder URI must not be blank" }
        val resolvedName = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolveFolderDisplayName(trimmedRef)
        val nowUtc = Instant.ofEpochMilli(clockMillis()).toString()
        return WorkspaceRecord(
            id = idGenerator(),
            displayName = resolvedName,
            backing = WorkspaceBacking.SAF_TREE,
            safTreeUri = trimmedRef,
            createdAtUtc = nowUtc,
            lastOpenedAtUtc = nowUtc,
        )
    }

    private companion object {
        const val DEFAULT_DISPLAY_NAME = "Local Folder"
    }
}
