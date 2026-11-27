package com.cinchrt.app.models

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal object ModelFileUtils {
    private const val STREAM_BUFFER_BYTES = 64 * 1024
    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
    )

    fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digestToHex(digest.digest())
    }

    fun digestToHex(bytes: ByteArray): String {
        val result = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            result[i * 2] = HEX_CHARS[v ushr 4]
            result[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(result)
    }

    fun atomicMove(source: File, destination: File) {
        destination.parentFile?.mkdirs()
        val srcPath = source.toPath()
        val dstPath = destination.toPath()
        try {
            Files.move(
                srcPath,
                dstPath,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: IOException) {
            Files.move(srcPath, dstPath, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun ensureChildOf(parentDir: File, candidate: File) {
        val parentCanonical = parentDir.canonicalPath
        val candidateCanonical = candidate.canonicalPath
        val expectedPrefix = if (parentCanonical.endsWith(File.separator)) {
            parentCanonical
        } else {
            parentCanonical + File.separator
        }
        require(candidateCanonical.startsWith(expectedPrefix)) {
            "Resolved path escapes target directory"
        }
    }
}
