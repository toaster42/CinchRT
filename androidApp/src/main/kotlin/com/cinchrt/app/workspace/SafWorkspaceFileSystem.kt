package com.cinchrt.app.workspace

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.cinchrt.shared.workspace.WorkspaceDefaults
import com.cinchrt.shared.workspace.WorkspaceFileEntry
import com.cinchrt.shared.workspace.WorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Testable node abstraction over Android Storage Access Framework (`DocumentFile` + `ContentResolver`).
 */
interface SafTreeNode {
    val name: String
    val isDirectory: Boolean
    val isFile: Boolean
    val sizeBytes: Long
    fun listChildren(): List<SafTreeNode>
    fun findChild(name: String): SafTreeNode?
    fun createDirectory(name: String): SafTreeNode?
    fun createFile(mimeType: String, name: String): SafTreeNode?
    fun openInputStream(): InputStream?
    fun openOutputStreamForOverwrite(): OutputStream?
}

/**
 * Resolves a persisted SAF tree URI into a root [SafTreeNode].
 */
interface SafTreeRootProvider {
    fun openRoot(treeUri: String): SafTreeNode?
}

/**
 * Production [SafTreeRootProvider] backed by [DocumentFile.fromTreeUri] and [ContentResolver].
 */
class AndroidSafTreeRootProvider(
    context: Context,
) : SafTreeRootProvider {
    private val appContext = context.applicationContext ?: context
    private val contentResolver: ContentResolver = appContext.contentResolver

    override fun openRoot(treeUri: String): SafTreeNode? {
        if (treeUri.isBlank()) return null
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return null
        val rootDoc = runCatching { DocumentFile.fromTreeUri(appContext, uri) }.getOrNull()
            ?: return null
        if (!rootDoc.exists() || !rootDoc.isDirectory) {
            return null
        }
        return AndroidSafTreeNode(contentResolver, rootDoc)
    }

    private class AndroidSafTreeNode(
        private val contentResolver: ContentResolver,
        private val document: DocumentFile,
    ) : SafTreeNode {
        override val name: String
            get() = document.name.orEmpty()

        override val isDirectory: Boolean
            get() = document.isDirectory

        override val isFile: Boolean
            get() = document.isFile

        override val sizeBytes: Long
            get() = document.length()

        override fun listChildren(): List<SafTreeNode> =
            document.listFiles().map { AndroidSafTreeNode(contentResolver, it) }

        override fun findChild(name: String): SafTreeNode? =
            document.findFile(name)?.let { AndroidSafTreeNode(contentResolver, it) }

        override fun createDirectory(name: String): SafTreeNode? =
            document.createDirectory(name)?.let { AndroidSafTreeNode(contentResolver, it) }

        override fun createFile(mimeType: String, name: String): SafTreeNode? =
            document.createFile(mimeType, name)?.let { AndroidSafTreeNode(contentResolver, it) }

        override fun openInputStream(): InputStream? =
            contentResolver.openInputStream(document.uri)

        override fun openOutputStreamForOverwrite(): OutputStream? {
            return try {
                contentResolver.openOutputStream(document.uri, "wt")
            } catch (_: IllegalArgumentException) {
                contentResolver.openOutputStream(document.uri, "w")
            } catch (_: UnsupportedOperationException) {
                contentResolver.openOutputStream(document.uri, "w")
            }
        }
    }
}

/**
 * [WorkspaceFileSystem] backed by Android Storage Access Framework (`DocumentFile` tree).
 *
 * All paths are validated through [WorkspacePathConfiner.normalizeRelativePath] before accessing
 * any [SafTreeNode] child.
 */
class SafWorkspaceFileSystem(
    private val treeUri: String,
    private val rootProvider: SafTreeRootProvider,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxListEntries: Int = WorkspaceDefaults.DEFAULT_MAX_LIST_ENTRIES,
) : WorkspaceFileSystem {

    constructor(
        context: Context,
        treeUri: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        maxListEntries: Int = WorkspaceDefaults.DEFAULT_MAX_LIST_ENTRIES,
    ) : this(
        treeUri = treeUri,
        rootProvider = AndroidSafTreeRootProvider(context),
        ioDispatcher = ioDispatcher,
        maxListEntries = maxListEntries,
    )

    init {
        require(maxListEntries > 0) { "maxListEntries must be positive (got $maxListEntries)" }
    }

    override suspend fun listFiles(
        relativePath: String,
        maxDepth: Int,
        includeHidden: Boolean,
    ): Result<List<WorkspaceFileEntry>> = withContext(ioDispatcher) {
        runCancellableCatching {
            require(maxDepth >= 0) { "maxDepth must be >= 0 (got $maxDepth)" }
            val normalized = WorkspacePathConfiner.normalizeRelativePath(
                rawPath = relativePath,
                allowRoot = true,
            ).getOrThrow()

            val root = openRootOrThrow()
            val startNode = if (normalized.isEmpty()) {
                root
            } else {
                resolveExistingNode(root, normalized)
                    ?: throw FileNotFoundException("Directory not found: $normalized")
            }
            require(startNode.isDirectory) {
                "Path is not a directory: $normalized"
            }

            val entries = ArrayList<WorkspaceFileEntry>()
            if (maxDepth > 0) {
                collectChildren(
                    node = startNode,
                    currentRelPath = normalized,
                    remainingDepth = maxDepth,
                    includeHidden = includeHidden,
                    entries = entries,
                )
            }
            entries.sortBy { it.relativePath }
            entries
        }
    }

    override suspend fun readFileBytes(
        relativePath: String,
        maxBytes: Int,
    ): Result<ByteArray> = withContext(ioDispatcher) {
        runCancellableCatching {
            require(maxBytes > 0) { "maxBytes must be positive (got $maxBytes)" }
            val normalized = WorkspacePathConfiner.normalizeRelativePath(
                rawPath = relativePath,
                allowRoot = false,
            ).getOrThrow()

            val root = openRootOrThrow()
            val targetNode = resolveExistingNode(root, normalized)
                ?: throw FileNotFoundException("File not found: $normalized")

            require(!targetNode.isDirectory && targetNode.isFile) {
                "Path is not a regular file: $normalized"
            }

            val reportedSize = targetNode.sizeBytes
            require(reportedSize <= maxBytes) {
                "File '$normalized' size ($reportedSize bytes) exceeds maxBytes ($maxBytes)"
            }

            val input = targetNode.openInputStream()
                ?: throw IOException("Unable to open SAF input stream for '$normalized'")
            readBoundedBytes(input, maxBytes, normalized)
        }
    }

    override suspend fun writeFileBytes(
        relativePath: String,
        bytes: ByteArray,
    ): Result<Unit> = withContext(ioDispatcher) {
        runCancellableCatching {
            val normalized = WorkspacePathConfiner.normalizeRelativePath(
                rawPath = relativePath,
                allowRoot = false,
            ).getOrThrow()

            val root = openRootOrThrow()
            val segments = normalized.split('/')
            var currentDir = root
            for (index in 0 until segments.size - 1) {
                currentCoroutineContext().ensureActive()
                val dirName = segments[index]
                val existingChild = currentDir.findChild(dirName)
                currentDir = if (existingChild != null) {
                    require(existingChild.isDirectory) {
                        "Parent path segment '$dirName' is not a directory"
                    }
                    existingChild
                } else {
                    currentDir.createDirectory(dirName)
                        ?: throw IOException("Failed to create SAF directory '$dirName'")
                }
            }

            val fileName = segments.last()
            val existingTarget = currentDir.findChild(fileName)
            val targetFile = if (existingTarget != null) {
                require(!existingTarget.isDirectory) {
                    "Cannot overwrite a directory with file bytes: $normalized"
                }
                existingTarget
            } else {
                currentDir.createFile(inferMimeType(fileName), fileName)
                    ?: throw IOException("Failed to create SAF file '$normalized'")
            }

            val output = targetFile.openOutputStreamForOverwrite()
                ?: throw IOException("Unable to open SAF output stream for '$normalized'")
            output.use { stream ->
                stream.write(bytes)
                stream.flush()
            }
        }
    }

    override suspend fun exists(relativePath: String): Boolean = withContext(ioDispatcher) {
        val normalized = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = relativePath,
            allowRoot = true,
        ).getOrNull() ?: return@withContext false

        val root = runCatching { rootProvider.openRoot(treeUri) }.getOrNull()
            ?: return@withContext false

        if (normalized.isEmpty()) {
            return@withContext true
        }
        runCatching { resolveExistingNode(root, normalized) != null }.getOrDefault(false)
    }

    private fun openRootOrThrow(): SafTreeNode =
        rootProvider.openRoot(treeUri)
            ?: throw IllegalStateException("SAF workspace root is unavailable or inaccessible")

    private fun resolveExistingNode(root: SafTreeNode, normalizedPath: String): SafTreeNode? {
        var current: SafTreeNode = root
        for (segment in normalizedPath.split('/')) {
            if (!current.isDirectory) return null
            current = current.findChild(segment) ?: return null
        }
        return current
    }

    private suspend fun collectChildren(
        node: SafTreeNode,
        currentRelPath: String,
        remainingDepth: Int,
        includeHidden: Boolean,
        entries: MutableList<WorkspaceFileEntry>,
    ) {
        if (remainingDepth <= 0 || entries.size >= maxListEntries) return
        currentCoroutineContext().ensureActive()

        for (child in node.listChildren()) {
            currentCoroutineContext().ensureActive()
            if (entries.size >= maxListEntries) break

            val childName = child.name
            if (!isSafeChildName(childName)) continue
            if (child.isDirectory && childName in WorkspaceDefaults.IGNORED_DIRECTORIES) continue
            if (!includeHidden && childName.startsWith(".")) continue

            val childRelPath = if (currentRelPath.isEmpty()) {
                childName
            } else {
                "$currentRelPath/$childName"
            }

            if (child.isDirectory) {
                entries.add(
                    WorkspaceFileEntry(
                        relativePath = childRelPath,
                        isDirectory = true,
                        sizeBytes = 0L,
                    ),
                )
                if (remainingDepth > 1 && entries.size < maxListEntries) {
                    collectChildren(
                        node = child,
                        currentRelPath = childRelPath,
                        remainingDepth = remainingDepth - 1,
                        includeHidden = includeHidden,
                        entries = entries,
                    )
                }
            } else if (child.isFile) {
                entries.add(
                    WorkspaceFileEntry(
                        relativePath = childRelPath,
                        isDirectory = false,
                        sizeBytes = child.sizeBytes.coerceAtLeast(0L),
                    ),
                )
            }
        }
    }

    private fun isSafeChildName(name: String): Boolean =
        name.isNotEmpty() &&
            name != "." &&
            name != ".." &&
            !name.contains('/') &&
            !name.contains('\\') &&
            name.none { ch -> ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F }

    private fun readBoundedBytes(
        input: InputStream,
        maxBytes: Int,
        displayPath: String,
    ): ByteArray {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        val out = ByteArrayOutputStream()
        var total = 0
        input.use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                require(total <= maxBytes) {
                    "File '$displayPath' exceeds maxBytes ($maxBytes)"
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun inferMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        val platformMime = runCatching {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        }.getOrNull()
        return platformMime ?: when (ext) {
            "kt", "kts", "md", "gradle", "toml", "yaml", "yml", "sh", "txt" -> "text/plain"
            "json" -> "application/json"
            else -> "application/octet-stream"
        }
    }

    private inline fun <T> runCancellableCatching(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }
}
