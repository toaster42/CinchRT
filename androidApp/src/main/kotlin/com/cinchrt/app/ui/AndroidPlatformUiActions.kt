package com.cinchrt.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import com.cinchrt.app.ui.platform.PlatformUiActions
import java.io.File

/**
 * Android [PlatformUiActions] implementation backed by Activity Result Contracts (SAF
 * `OpenDocument`, `CreateDocument`, `OpenDocumentTree`, `RequestPermission`), [ClipboardManager],
 * `Intent.ACTION_VIEW`, and [FileProvider] + `Intent.ACTION_SEND`.
 */
class AndroidPlatformUiActions(
    private val context: Context,
    private val shareUriResolver: (File) -> Uri = { exportFile ->
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", exportFile)
    },
) : PlatformUiActions {

    override fun copyToClipboard(label: String, text: String) {
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    override fun openExternalUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return false
        if (uri.scheme != "https" && uri.scheme != "http") return false
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    override fun shareFile(
        filePath: String,
        mimeType: String,
        subject: String,
        chooserTitle: String,
    ): Result<Unit> = runCatching {
        val exportFile = File(filePath)
        val contentUri = shareUriResolver(exportFile)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, contentUri)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, chooserTitle).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        context.startActivity(chooser)
    }

    override val supportsTermuxSetup: Boolean = true
    override val supportsBenchmarkShare: Boolean = true

    override fun benchmarkSavedMessage(runId: String): String =
        "Saved JSON report ($runId) via SAF."

    @Composable
    override fun rememberOpenFilePicker(
        onResult: (sourceRef: String?, displayName: String?) -> Unit,
    ): () -> Unit {
        val launcher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri: Uri? ->
            onResult(uri?.toString(), null)
        }
        return { launcher.launch(arrayOf("*/*")) }
    }

    @Composable
    override fun rememberCreateFilePicker(
        mimeType: String,
        onResult: (destinationRef: String?) -> Unit,
    ): (suggestedFileName: String) -> Unit {
        val launcher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument(mimeType),
        ) { uri: Uri? ->
            onResult(uri?.toString())
        }
        return { suggestedFileName -> launcher.launch(suggestedFileName) }
    }

    @Composable
    override fun rememberDirectoryPicker(
        onResult: (folderRef: String?, displayName: String?) -> Unit,
    ): () -> Unit {
        val launcher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocumentTree(),
        ) { uri: Uri? ->
            onResult(uri?.toString(), null)
        }
        return { launcher.launch(null) }
    }

    @Composable
    override fun rememberPermissionRequester(
        onResult: (granted: Boolean) -> Unit,
    ): (permission: String) -> Unit {
        val launcher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { granted: Boolean ->
            onResult(granted)
        }
        return { permission -> launcher.launch(permission) }
    }
}

@Composable
fun rememberAndroidPlatformUiActions(): PlatformUiActions {
    val context = LocalContext.current
    return remember(context) { AndroidPlatformUiActions(context) }
}
