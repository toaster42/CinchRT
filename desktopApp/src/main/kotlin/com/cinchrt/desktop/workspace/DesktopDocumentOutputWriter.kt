package com.cinchrt.desktop.workspace

import com.cinchrt.app.workspace.DocumentOutputWriter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/**
 * Desktop [DocumentOutputWriter] persisting exported bytes atomically to local filesystem paths.
 */
class DesktopDocumentOutputWriter(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DocumentOutputWriter {

    override suspend fun writeBytes(destinationRef: String, bytes: ByteArray): Result<Unit> =
        withContext(ioDispatcher) {
            runCatching {
                val trimmed = destinationRef.trim()
                require(trimmed.isNotEmpty()) { "Destination file path must not be blank" }
                require('\u0000' !in trimmed) { "Destination file path contains NUL byte" }

                val targetPath = Paths.get(trimmed).toAbsolutePath().normalize()
                if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                    require(!Files.isSymbolicLink(targetPath)) {
                        "Refusing to write through symbolic link: $trimmed"
                    }
                    require(!Files.isDirectory(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                        "Destination path is a directory: $trimmed"
                    }
                }

                val parent = targetPath.parent
                    ?: throw IllegalArgumentException("Destination path has no parent directory")
                Files.createDirectories(parent)

                val tmpPath = Files.createTempFile(parent, ".cinchrt-export-", ".tmp")
                try {
                    FileOutputStream(tmpPath.toFile()).use { fos ->
                        fos.write(bytes)
                        fos.flush()
                        runCatching { fos.fd.sync() }
                    }
                    try {
                        Files.move(
                            tmpPath,
                            targetPath,
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE,
                        )
                    } catch (_: IOException) {
                        Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
                    }
                } finally {
                    Files.deleteIfExists(tmpPath)
                }
                Unit
            }
        }
}
