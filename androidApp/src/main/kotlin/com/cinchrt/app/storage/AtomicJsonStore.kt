package com.cinchrt.app.storage

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Thread- and coroutine-safe atomic JSON file persistence helper.
 *
 * Writes serialized payloads to a sibling temporary file, fsyncs the descriptor,
 * and atomically renames over the target file to avoid partial/corrupted state on crash.
 */
internal class AtomicJsonStore<T>(
    private val targetFile: File,
    private val serializer: KSerializer<T>,
    private val json: Json,
    private val defaultValue: () -> T,
) {
    private val mutex = Mutex()
    private val ioLock = Any()

    fun readSnapshot(): T = synchronized(ioLock) {
        if (!targetFile.exists() || targetFile.length() == 0L) {
            return@synchronized defaultValue()
        }
        return@synchronized runCatching {
            val raw = targetFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) defaultValue() else json.decodeFromString(serializer, raw)
        }.getOrElse {
            defaultValue()
        }
    }

    suspend fun update(transform: (T) -> T): T = mutex.withLock {
        synchronized(ioLock) {
            val current = readSnapshot()
            val updated = transform(current)
            writeAtomic(updated)
            updated
        }
    }

    suspend fun write(value: T) = mutex.withLock {
        synchronized(ioLock) {
            writeAtomic(value)
        }
    }

    private fun writeAtomic(value: T) {
        val parent = targetFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(parent ?: File("."), "${targetFile.name}.${System.nanoTime()}.tmp")
        val payload = json.encodeToString(serializer, value)
        try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(payload.toByteArray(Charsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            moveAtomically(tmpFile, targetFile)
        } catch (e: IOException) {
            tmpFile.delete()
            throw e
        } catch (e: RuntimeException) {
            tmpFile.delete()
            throw e
        }
    }

    private fun moveAtomically(source: File, destination: File) {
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

    companion object {
        val DefaultJson: Json = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
