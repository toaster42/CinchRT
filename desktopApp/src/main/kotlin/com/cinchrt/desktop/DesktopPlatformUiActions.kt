package com.cinchrt.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import com.cinchrt.app.ui.platform.PlatformUiActions
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.io.FilenameFilter
import java.net.URI
import java.util.Locale
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

/**
 * Desktop (Windows, macOS, Linux) [PlatformUiActions] implementation backed by AWT/Swing
 * clipboard, browser, and native file/directory chooser dialogs.
 */
class DesktopPlatformUiActions(
    private val osNameProvider: () -> String = { System.getProperty("os.name", "") },
    private val clipboardWriter: (String) -> Unit = ::writeSystemClipboard,
    private val urlOpener: (String) -> Boolean = ::browseExternalUrl,
    private val openFilePrompt: () -> Pair<String?, String?> = { promptOpenModelFile(osNameProvider()) },
    private val createFilePrompt: (mimeType: String, suggestedFileName: String) -> String? = ::promptSaveFile,
    private val directoryPrompt: () -> Pair<String?, String?> = { promptWorkspaceDirectory(osNameProvider()) },
    private val uiInvoker: (() -> Unit) -> Unit = { task -> SwingUtilities.invokeLater(task) },
) : PlatformUiActions {

    override val supportsTermuxSetup: Boolean = false
    override val supportsBenchmarkShare: Boolean = false

    override fun copyToClipboard(label: String, text: String) {
        runCatching { clipboardWriter(text) }
    }

    override fun openExternalUrl(url: String): Boolean {
        val uri = parseSafeHttpUri(url) ?: return false
        return runCatching { urlOpener(uri.toString()) }.getOrDefault(false)
    }

    override fun shareFile(
        filePath: String,
        mimeType: String,
        subject: String,
        chooserTitle: String,
    ): Result<Unit> = Result.failure(
        UnsupportedOperationException("Desktop file sharing is unavailable; copy or save the file instead."),
    )

    override fun benchmarkSavedMessage(runId: String): String = "Saved JSON report ($runId)."

    override fun secretSavedMessage(subject: String): String = "$subject encrypted and saved."

    @Composable
    override fun rememberOpenFilePicker(
        onResult: (sourceRef: String?, displayName: String?) -> Unit,
    ): () -> Unit {
        val currentOnResult by rememberUpdatedState(onResult)
        return remember(uiInvoker, openFilePrompt) {
            {
                uiInvoker {
                    val (path, name) = runCatching { openFilePrompt() }
                        .getOrDefault(null to null)
                    currentOnResult(path, name)
                }
            }
        }
    }

    @Composable
    override fun rememberCreateFilePicker(
        mimeType: String,
        onResult: (destinationRef: String?) -> Unit,
    ): (suggestedFileName: String) -> Unit {
        val currentOnResult by rememberUpdatedState(onResult)
        return remember(mimeType, uiInvoker, createFilePrompt) {
            { suggestedFileName ->
                uiInvoker {
                    val path = runCatching { createFilePrompt(mimeType, suggestedFileName) }
                        .getOrNull()
                    currentOnResult(path)
                }
            }
        }
    }

    @Composable
    override fun rememberDirectoryPicker(
        onResult: (folderRef: String?, displayName: String?) -> Unit,
    ): () -> Unit {
        val currentOnResult by rememberUpdatedState(onResult)
        return remember(uiInvoker, directoryPrompt) {
            {
                uiInvoker {
                    val (path, name) = runCatching { directoryPrompt() }
                        .getOrDefault(null to null)
                    currentOnResult(path, name)
                }
            }
        }
    }

    @Composable
    override fun rememberPermissionRequester(
        onResult: (granted: Boolean) -> Unit,
    ): (permission: String) -> Unit {
        val currentOnResult by rememberUpdatedState(onResult)
        return remember {
            { _ -> currentOnResult(true) }
        }
    }

    internal companion object {
        private const val MAC_FILE_DIALOG_DIRS_PROP = "apple.awt.fileDialogForDirectories"

        internal fun parseSafeHttpUri(rawUrl: String): URI? {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme != "http" && scheme != "https") return null
            if (uri.host.isNullOrBlank()) return null
            return uri
        }

        private fun writeSystemClipboard(text: String) {
            if (GraphicsEnvironment.isHeadless()) return
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        }

        private fun browseExternalUrl(url: String): Boolean {
            if (GraphicsEnvironment.isHeadless()) return false
            if (!Desktop.isDesktopSupported()) return false
            val desktop = Desktop.getDesktop()
            if (!desktop.isSupported(Desktop.Action.BROWSE)) return false
            desktop.browse(URI(url))
            return true
        }

        private fun promptOpenModelFile(osName: String): Pair<String?, String?> {
            if (GraphicsEnvironment.isHeadless()) return null to null
            val dialog = FileDialog(null as Frame?, "Import .litertlm Model", FileDialog.LOAD)
            try {
                dialog.filenameFilter = FilenameFilter { _, name ->
                    name.endsWith(".litertlm", ignoreCase = true)
                }
                if (osName.startsWith("Windows", ignoreCase = true)) {
                    dialog.file = "*.litertlm"
                }
                dialog.isVisible = true
                val dir = dialog.directory
                val fileName = dialog.file
                if (dir.isNullOrBlank() || fileName.isNullOrBlank()) {
                    return null to null
                }
                val selected = File(dir, fileName)
                return selected.absolutePath to selected.name
            } finally {
                dialog.dispose()
            }
        }

        private fun promptSaveFile(mimeType: String, suggestedFileName: String): String? {
            if (GraphicsEnvironment.isHeadless()) return null
            val isJson = mimeType.equals("application/json", ignoreCase = true)
            val title = if (isJson) "Save JSON Report" else "Export Model File"
            val dialog = FileDialog(null as Frame?, title, FileDialog.SAVE)
            try {
                val fallbackName = if (isJson) "cinchrt-report.json" else "model.litertlm"
                dialog.file = suggestedFileName.trim().ifEmpty { fallbackName }
                dialog.filenameFilter = FilenameFilter { _, name ->
                    if (isJson) {
                        name.endsWith(".json", ignoreCase = true)
                    } else {
                        name.endsWith(".litertlm", ignoreCase = true)
                    }
                }
                dialog.isVisible = true
                val dir = dialog.directory
                val fileName = dialog.file
                if (dir.isNullOrBlank() || fileName.isNullOrBlank()) {
                    return null
                }
                return File(dir, fileName).absolutePath
            } finally {
                dialog.dispose()
            }
        }

        private fun promptWorkspaceDirectory(osName: String): Pair<String?, String?> {
            if (GraphicsEnvironment.isHeadless()) return null to null
            if (osName.startsWith("Mac", ignoreCase = true)) {
                val previousProp = System.getProperty(MAC_FILE_DIALOG_DIRS_PROP)
                System.setProperty(MAC_FILE_DIALOG_DIRS_PROP, "true")
                val dialog = FileDialog(null as Frame?, "Select Workspace Folder", FileDialog.LOAD)
                try {
                    dialog.isVisible = true
                    val dir = dialog.directory
                    val fileName = dialog.file
                    if (dir.isNullOrBlank() || fileName.isNullOrBlank()) {
                        return null to null
                    }
                    val selected = File(dir, fileName)
                    if (!selected.isDirectory) return null to null
                    return selected.absolutePath to selected.name.ifBlank { selected.absolutePath }
                } finally {
                    dialog.dispose()
                    if (previousProp == null) {
                        System.clearProperty(MAC_FILE_DIALOG_DIRS_PROP)
                    } else {
                        System.setProperty(MAC_FILE_DIALOG_DIRS_PROP, previousProp)
                    }
                }
            }

            val chooser = JFileChooser().apply {
                dialogTitle = "Select Workspace Folder"
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                isAcceptAllFileFilterUsed = false
            }
            val result = chooser.showOpenDialog(null)
            if (result != JFileChooser.APPROVE_OPTION) {
                return null to null
            }
            val selected = chooser.selectedFile ?: return null to null
            return selected.absolutePath to selected.name.ifBlank { selected.absolutePath }
        }
    }
}
