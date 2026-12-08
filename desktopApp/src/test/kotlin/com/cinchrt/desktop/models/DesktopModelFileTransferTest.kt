package com.cinchrt.desktop.models

import com.cinchrt.app.models.ModelExportProgress
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.model.ModelSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class DesktopModelFileTransferTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var modelsDir: File
    private lateinit var repository: InstalledModelsRepository
    private lateinit var transfer: DesktopModelFileTransfer

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
        modelsDir = File(filesDir, "models")
        repository = InstalledModelsRepository(filesDir)
        transfer = DesktopModelFileTransfer(
            modelsDir = modelsDir,
            installedModelsRepository = repository,
            clockMillis = { 1_700_000_000_000L },
        )
    }

    @Test
    fun `imports and exports litertlm model with streaming SHA-256 and progress`() = runBlocking {
        val payload = "litertlm-bundle-data-".repeat(4000).toByteArray()
        val expectedSha = sha256Hex(payload)
        val sourceFile = tempFolder.newFile("custom-gemma.litertlm").apply {
            writeBytes(payload)
        }

        val imported = transfer.importModel(sourceFile.absolutePath).getOrThrow()
        assertEquals("custom-gemma", imported.displayName)
        assertEquals(ModelSource.LOCAL_IMPORT, imported.source)
        assertEquals(payload.size.toLong(), imported.fileSizeBytes)
        assertEquals(expectedSha, imported.sha256)
        assertTrue(File(imported.filePath).exists())
        assertEquals(imported, repository.getById(imported.id))

        val exportDest = File(tempFolder.root, "exports/exported.litertlm")
        val progressEvents = mutableListOf<ModelExportProgress>()
        val exported = transfer.exportModel(
            record = imported,
            destinationRef = exportDest.absolutePath,
            onProgress = progressEvents::add,
        ).getOrThrow()

        assertEquals(imported.id, exported.modelId)
        assertEquals(payload.size.toLong(), exported.bytesWritten)
        assertEquals(expectedSha, exported.sha256)
        assertEquals(payload.toList(), exportDest.readBytes().toList())
        assertTrue(progressEvents.isNotEmpty())
        assertEquals(1f, progressEvents.last().fraction, 0.0001f)
    }

    @Test
    fun `rejects invalid extensions empty files directories missing files and symlinks`() = runBlocking {
        val wrongExt = tempFolder.newFile("model.bin").apply { writeText("abc") }
        assertTrue(transfer.importModel(wrongExt.absolutePath).isFailure)

        val emptyFile = tempFolder.newFile("empty.litertlm")
        assertTrue(transfer.importModel(emptyFile.absolutePath).isFailure)

        val dir = tempFolder.newFolder("dir.litertlm")
        assertTrue(transfer.importModel(dir.absolutePath).isFailure)

        val missing = File(tempFolder.root, "missing.litertlm")
        assertTrue(transfer.importModel(missing.absolutePath).isFailure)

        val validTarget = tempFolder.newFile("real.litertlm").apply { writeText("real-model") }
        val symlinkPath = File(tempFolder.root, "link.litertlm").toPath()
        val symlinkCreated = runCatching {
            Files.createSymbolicLink(symlinkPath, validTarget.toPath())
        }.isSuccess
        if (symlinkCreated) {
            assertTrue(transfer.importModel(symlinkPath.toString()).isFailure)
        }

        // Export rejects paths escaping modelsDir
        val outsideModel = transfer.importModel(validTarget.absolutePath).getOrThrow()
            .copy(filePath = validTarget.absolutePath)
        val exportDest = File(tempFolder.root, "out.litertlm")
        assertTrue(transfer.exportModel(outsideModel, exportDest.absolutePath).isFailure)

        // Export rejects directory destination
        val validImported = transfer.importModel(validTarget.absolutePath).getOrThrow()
        assertTrue(transfer.exportModel(validImported, tempFolder.newFolder("dest-dir").absolutePath).isFailure)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
