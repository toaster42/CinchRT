package com.cinchrt.app.models

import android.net.Uri
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelSource
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidModelFileTransferTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var modelsDir: File
    private lateinit var repo: InstalledModelsRepository

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
        modelsDir = File(filesDir, "models").apply { mkdirs() }
        repo = InstalledModelsRepository(filesDir)
    }

    @Test
    fun `importModel and exportModel reject blank refs without touching storage`() = runTest {
        val transfer = AndroidModelFileTransfer(
            safModelImporter = SafModelImporter(
                modelsDir = modelsDir,
                streamSource = FakeSafStreamSource("unused.litertlm", "x".toByteArray()),
                installedModelsRepository = repo,
            ),
            safModelExporter = SafModelExporter(
                modelsDir = modelsDir,
                outputStreamSink = object : SafOutputStreamSink {
                    override fun openOutputStream(uri: Uri): OutputStream = ByteArrayOutputStream()
                },
            ),
        )

        val importResult = transfer.importModel("   ")
        assertTrue(importResult.isFailure)
        assertTrue(importResult.exceptionOrNull() is SafImportException)

        val dummyRecord = InstalledModelRecord(
            id = "m1",
            displayName = "M1",
            filePath = File(modelsDir, "m1.litertlm").absolutePath,
            fileSizeBytes = 4L,
            sha256 = "0".repeat(64),
            source = ModelSource.LOCAL_IMPORT,
            installedAtEpochMs = 1L,
        )
        val exportResult = transfer.exportModel(dummyRecord, " \n ")
        assertTrue(exportResult.isFailure)
        assertTrue(exportResult.exceptionOrNull() is SafExportException)
    }

    @Test
    fun `importModel and exportModel roundtrip bytes and progress via SAF abstractions`() = runTest {
        val payload = "litertlm-android-transfer-payload-12345".toByteArray()
        val exportedBytes = ByteArrayOutputStream()
        val transfer = AndroidModelFileTransfer(
            safModelImporter = SafModelImporter(
                modelsDir = modelsDir,
                streamSource = FakeSafStreamSource("local-test.litertlm", payload),
                installedModelsRepository = repo,
                clockMillis = { 1_700_000_000_000L },
            ),
            safModelExporter = SafModelExporter(
                modelsDir = modelsDir,
                outputStreamSink = object : SafOutputStreamSink {
                    override fun openOutputStream(uri: Uri): OutputStream = exportedBytes
                },
            ),
        )

        val imported = transfer.importModel("content://com.example/models/local-test.litertlm").getOrThrow()
        assertEquals(ModelSource.LOCAL_IMPORT, imported.source)
        assertEquals(payload.size.toLong(), imported.fileSizeBytes)

        val progressUpdates = mutableListOf<ModelExportProgress>()
        val exported = transfer.exportModel(
            record = imported,
            destinationRef = "content://com.example/exports/out.litertlm",
            onProgress = { progressUpdates.add(it) },
        ).getOrThrow()

        val expectedSha = ModelFileUtils.digestToHex(MessageDigest.getInstance("SHA-256").digest(payload))
        assertEquals(expectedSha, imported.sha256)
        assertEquals(expectedSha, exported.sha256)
        assertEquals(payload.size.toLong(), exported.bytesWritten)
        assertArrayEquals(payload, exportedBytes.toByteArray())
        assertTrue(progressUpdates.isNotEmpty())
        assertEquals(1f, progressUpdates.last().fraction, 0.0001f)
    }

    private class FakeSafStreamSource(
        private val name: String,
        private val bytes: ByteArray,
    ) : SafStreamSource {
        override fun readMetadata(uri: Uri): SafSourceMetadata =
            SafSourceMetadata(displayName = name, sizeBytes = bytes.size.toLong())

        override fun openInputStream(uri: Uri): InputStream = ByteArrayInputStream(bytes)
    }
}
