package com.cinchrt.app.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

interface PlatformUiActions {
    fun copyToClipboard(label: String, text: String)
    fun openExternalUrl(url: String): Boolean
    fun shareFile(
        filePath: String,
        mimeType: String,
        subject: String,
        chooserTitle: String,
    ): Result<Unit>

    val supportsTermuxSetup: Boolean
    val supportsBenchmarkShare: Boolean

    fun benchmarkSavedMessage(runId: String): String = "Saved JSON report ($runId)."
    fun secretSavedMessage(subject: String): String = "$subject encrypted and saved."
    fun secretStorageErrorMessage(subject: String): String = "Unable to encrypt $subject."

    @Composable
    fun rememberOpenFilePicker(
        onResult: (sourceRef: String?, displayName: String?) -> Unit,
    ): () -> Unit

    @Composable
    fun rememberCreateFilePicker(
        mimeType: String,
        onResult: (destinationRef: String?) -> Unit,
    ): (suggestedFileName: String) -> Unit

    @Composable
    fun rememberDirectoryPicker(
        onResult: (folderRef: String?, displayName: String?) -> Unit,
    ): () -> Unit

    @Composable
    fun rememberPermissionRequester(
        onResult: (granted: Boolean) -> Unit,
    ): (permission: String) -> Unit
}

object DefaultNoOpPlatformUiActions : PlatformUiActions {
    override fun copyToClipboard(label: String, text: String) = Unit

    override fun openExternalUrl(url: String): Boolean = false

    override fun shareFile(
        filePath: String,
        mimeType: String,
        subject: String,
        chooserTitle: String,
    ): Result<Unit> = Result.failure(UnsupportedOperationException("File sharing is unavailable."))

    override val supportsTermuxSetup: Boolean = false
    override val supportsBenchmarkShare: Boolean = false

    @Composable
    override fun rememberOpenFilePicker(
        onResult: (sourceRef: String?, displayName: String?) -> Unit,
    ): () -> Unit = { onResult(null, null) }

    @Composable
    override fun rememberCreateFilePicker(
        mimeType: String,
        onResult: (destinationRef: String?) -> Unit,
    ): (suggestedFileName: String) -> Unit = { _ -> onResult(null) }

    @Composable
    override fun rememberDirectoryPicker(
        onResult: (folderRef: String?, displayName: String?) -> Unit,
    ): () -> Unit = { onResult(null, null) }

    @Composable
    override fun rememberPermissionRequester(
        onResult: (granted: Boolean) -> Unit,
    ): (permission: String) -> Unit = { _ -> onResult(false) }
}

val LocalPlatformUiActions = staticCompositionLocalOf<PlatformUiActions> {
    DefaultNoOpPlatformUiActions
}
