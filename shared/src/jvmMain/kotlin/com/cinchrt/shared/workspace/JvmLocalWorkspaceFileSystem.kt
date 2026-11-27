package com.cinchrt.shared.workspace

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet

/**
 * Local JVM [WorkspaceFileSystem] backed by `java.nio.file.Path` with strict canonical root
 * confinement, symlink escape checks, bounded reads/listings, and atomic sibling temp-file writes.
 */
class JvmLocalWorkspaceFileSystem(
    rootDir: File,
    private val maxListEntries: Int = WorkspaceDefaults.DEFAULT_MAX_LIST_ENTRIES
) : WorkspaceFileSystem {
    constructor(
        rootPath: Path,
        maxListEntries: Int = WorkspaceDefaults.DEFAULT_MAX_LIST_ENTRIES
    ) : this(rootPath.toFile(), maxListEntries)

    private val rootPath: Path = rootDir.toPath()

    init {
        require(maxListEntries > 0) { "maxListEntries must be positive" }
    }

    override suspend fun listFiles(
        relativePath: String,
        maxDepth: Int,
        includeHidden: Boolean
    ): Result<List<WorkspaceFileEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            require(maxDepth >= 0) { "maxDepth must be >= 0 (got $maxDepth)" }
            val normalized = WorkspacePathConfiner.normalizeRelativePath(
                rawPath = relativePath,
                allowRoot = true
            ).getOrThrow()

            val canonicalRoot = resolveCanonicalRoot()
            require(Files.exists(canonicalRoot)) {
                "Workspace root does not exist: $canonicalRoot"
            }

            val startCandidate = if (normalized.isEmpty()) {
                canonicalRoot
            } else {
                canonicalRoot.resolve(normalized).normalize()
            }
            require(startCandidate.startsWith(canonicalRoot)) {
                "Resolved path escapes workspace root"
            }
            if (!Files.exists(startCandidate)) {
                throw FileNotFoundException("Directory not found: $normalized")
            }

            val realStart = startCandidate.toRealPath()
            require(realStart.startsWith(canonicalRoot)) {
                "Symlink target escapes workspace root"
            }
            require(Files.isDirectory(realStart)) {
                "Path is not a directory: $normalized"
            }

            if (maxDepth == 0) {
                return@runCatching emptyList()
            }

            val entries = ArrayList<WorkspaceFileEntry>()
            Files.walkFileTree(
                realStart,
                EnumSet.noneOf(FileVisitOption::class.java),
                maxDepth,
                object : SimpleFileVisitor<Path>() {
                    private fun shouldSkipDirectory(dir: Path): Boolean {
                        if (Files.isSymbolicLink(dir)) {
                            return true
                        }
                        val name = dir.fileName?.toString().orEmpty()
                        return name in WorkspaceDefaults.IGNORED_DIRECTORIES ||
                            (!includeHidden && name.startsWith("."))
                    }

                    private fun recordEntry(
                        path: Path,
                        isDirectory: Boolean,
                        sizeBytes: Long
                    ): FileVisitResult {
                        if (entries.size >= maxListEntries) {
                            return FileVisitResult.TERMINATE
                        }
                        entries.add(
                            WorkspaceFileEntry(
                                relativePath = toWorkspaceRelative(canonicalRoot, path),
                                isDirectory = isDirectory,
                                sizeBytes = sizeBytes
                            )
                        )
                        return FileVisitResult.CONTINUE
                    }

                    override fun preVisitDirectory(
                        dir: Path,
                        attrs: BasicFileAttributes
                    ): FileVisitResult {
                        if (dir == realStart) {
                            return FileVisitResult.CONTINUE
                        }
                        if (shouldSkipDirectory(dir)) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        return recordEntry(dir, isDirectory = true, sizeBytes = 0L)
                    }

                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes
                    ): FileVisitResult {
                        if (file == realStart) {
                            return FileVisitResult.CONTINUE
                        }
                        if (attrs.isDirectory) {
                            if (shouldSkipDirectory(file)) {
                                return FileVisitResult.CONTINUE
                            }
                            return recordEntry(file, isDirectory = true, sizeBytes = 0L)
                        }
                        if (Files.isSymbolicLink(file)) {
                            val realFile = runCatching { file.toRealPath() }.getOrNull()
                            if (realFile == null ||
                                !realFile.startsWith(canonicalRoot) ||
                                Files.isDirectory(realFile)
                            ) {
                                return FileVisitResult.CONTINUE
                            }
                        }
                        val name = file.fileName?.toString().orEmpty()
                        if (!includeHidden && name.startsWith(".")) {
                            return FileVisitResult.CONTINUE
                        }
                        return recordEntry(file, isDirectory = false, sizeBytes = attrs.size())
                    }
                }
            )

            entries.sortBy { it.relativePath }
            entries
        }
    }

    override suspend fun readFileBytes(
        relativePath: String,
        maxBytes: Int
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            require(maxBytes > 0) { "maxBytes must be positive" }
            val normalized = WorkspacePathConfiner.normalizeRelativePath(
                rawPath = relativePath,
                allowRoot = false
            ).getOrThrow()

            val canonicalRoot = resolveCanonicalRoot()
            val candidate = canonicalRoot.resolve(normalized).normalize()
            require(candidate.startsWith(canonicalRoot)) {
                "Resolved path escapes workspace root"
            }
            if (!Files.exists(candidate)) {
                throw FileNotFoundException("File not found: $normalized")
            }

            val realTarget = candidate.toRealPath()
            require(realTarget.startsWith(canonicalRoot)) {
                "Symlink target escapes workspace root"
            }
            require(Files.isRegularFile(realTarget)) {
                "Path is not a regular file: $normalized"
            }

            val reportedSize = Files.size(realTarget)
            require(reportedSize <= maxBytes) {
                "File '$normalized' size ($reportedSize bytes) exceeds maxBytes ($maxBytes)"
            }

            readBoundedBytes(realTarget, maxBytes, normalized)
        }
    }

    override suspend fun writeFileBytes(
        relativePath: String,
        bytes: ByteArray
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val normalized = WorkspacePathConfiner.normalizeRelativePath(
                rawPath = relativePath,
                allowRoot = false
            ).getOrThrow()

            if (!Files.exists(rootPath)) {
                Files.createDirectories(rootPath)
            }
            val canonicalRoot = resolveCanonicalRoot()
            val candidate = canonicalRoot.resolve(normalized).normalize()
            require(candidate.startsWith(canonicalRoot)) {
                "Resolved path escapes workspace root"
            }

            verifyExistingAncestorsInsideRoot(candidate.parent, canonicalRoot)

            if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                require(!Files.isSymbolicLink(candidate)) {
                    "Refusing to write through symbolic link: $normalized"
                }
                require(!Files.isDirectory(candidate)) {
                    "Cannot overwrite a directory with file bytes: $normalized"
                }
            }

            val parent = candidate.parent
                ?: throw IllegalStateException("Target path has no parent directory")
            Files.createDirectories(parent)
            require(parent.toRealPath().startsWith(canonicalRoot)) {
                "Resolved parent directory escapes workspace root"
            }

            val tempFile = Files.createTempFile(parent, ".cinchrt-tmp-", ".part")
            try {
                Files.write(tempFile, bytes)
                try {
                    Files.move(
                        tempFile,
                        candidate,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        tempFile,
                        candidate,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
            } finally {
                Files.deleteIfExists(tempFile)
            }
            Unit
        }
    }

    override suspend fun exists(relativePath: String): Boolean = withContext(Dispatchers.IO) {
        val normalized = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = relativePath,
            allowRoot = true
        ).getOrNull() ?: return@withContext false

        if (!Files.exists(rootPath)) {
            return@withContext false
        }

        val canonicalRoot = runCatching { resolveCanonicalRoot() }.getOrNull() ?: return@withContext false
        val candidate = if (normalized.isEmpty()) {
            canonicalRoot
        } else {
            canonicalRoot.resolve(normalized).normalize()
        }
        if (!candidate.startsWith(canonicalRoot) || !Files.exists(candidate)) {
            return@withContext false
        }

        val realTarget = runCatching { candidate.toRealPath() }.getOrNull() ?: return@withContext false
        realTarget.startsWith(canonicalRoot)
    }

    private fun resolveCanonicalRoot(): Path =
        if (Files.exists(rootPath)) {
            rootPath.toRealPath()
        } else {
            rootPath.toAbsolutePath().normalize()
        }

    private fun verifyExistingAncestorsInsideRoot(startParent: Path?, canonicalRoot: Path) {
        var probe = startParent
        while (probe != null && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
            probe = probe.parent
        }
        require(probe != null) { "Target path has no existing ancestor" }
        require(!Files.isSymbolicLink(probe)) {
            "Parent directory contains a symbolic link"
        }
        require(probe.toRealPath().startsWith(canonicalRoot)) {
            "Existing parent directory escapes workspace root"
        }
    }

    private fun readBoundedBytes(path: Path, maxBytes: Int, displayPath: String): ByteArray {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        val out = ByteArrayOutputStream()
        var total = 0
        Files.newInputStream(path).use { input ->
            while (true) {
                val read = input.read(buffer)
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

    private fun toWorkspaceRelative(canonicalRoot: Path, path: Path): String =
        canonicalRoot.relativize(path).toString().replace('\\', '/')
}
