package com.cinchrt.app.models

import android.net.Uri
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.model.ModelSource
import kotlinx.coroutines.test.runTest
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
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafModelImporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var modelsDir: File
    private lateinit var repository: InstalledModelsRepository

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
        modelsDir = File(filesDir, "models")
        repository = InstalledModelsRepository(filesDir)
    }

    @Test
    fun `imports valid litertlm stream computes sha256 and registers LOCAL_IMPORT`() = runTest {
        val payload = "valid-saf-litertlm-model-payload-123456".toByteArray()
        val expectedSha = ModelFileUtils.digestToHex(
            MessageDigest.getInstance("SHA-256").digest(payload),
        )
        val uri = Uri.parse("content://com.android.externalstorage/document/custom_coder.litertlm")
        val source = FakeSafStreamSource(
            metadata = SafSourceMetadata(
                displayName = "My Custom Coder.litertlm",
                sizeBytes = payload.size.toLong(),
            ),
            streamProvider = { ByteArrayInputStream(payload) },
        )

        val importer = SafModelImporter(
            modelsDir = modelsDir,
            streamSource = source,
            installedModelsRepository = repository,
            clockMillis = { 1_700_000_123_456L },
        )

        val result = importer.importModel(uri)
        assertTrue(result.isSuccess)
        val record = result.getOrThrow()

        assertEquals(ModelSource.LOCAL_IMPORT, record.source)
        assertEquals(expectedSha, record.sha256)
        assertEquals(payload.size.toLong(), record.fileSizeBytes)
        assertEquals(1_700_000_123_456L, record.installedAtEpochMs)

        val importedFile = File(record.filePath)
        assertTrue(importedFile.exists())
        assertTrue(importedFile.name.startsWith("imported_1700000123456_"))
        assertTrue(importedFile.name.endsWith(".litertlm"))
        assertEquals(payload.toList(), importedFile.readBytes().toList())
        assertEquals(1, repository.models.value.size)
        assertEquals(record.id, repository.models.value.single().id)
    }

    @Test
    fun `rejects non-litertlm extension`() = runTest {
        val uri = Uri.parse("content://com.example/model.gguf")
        val source = FakeSafStreamSource(
            metadata = SafSourceMetadata(displayName = "bad-model.gguf", sizeBytes = 128L),
            streamProvider = { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
        )
        val importer = SafModelImporter(modelsDir, source, repository)

        val result = importer.importModel(uri)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains(".litertlm") == true)
        assertTrue(repository.models.value.isEmpty())
    }

    @Test
    fun `rejects empty zero-byte stream and leaves no partial file`() = runTest {
        val uri = Uri.parse("content://com.example/empty.litertlm")
        val source = FakeSafStreamSource(
            metadata = SafSourceMetadata(displayName = "empty.litertlm", sizeBytes = 0L),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
        )
        val importer = SafModelImporter(modelsDir, source, repository)

        val result = importer.importModel(uri)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("empty", ignoreCase = true) == true)
        assertTrue(modelsDir.listFiles().orEmpty().isEmpty())
        assertTrue(repository.models.value.isEmpty())
    }

    @Test
    fun `rejects path traversal filenames`() = runTest {
        val uri = Uri.parse("content://com.example/evil.litertlm")
        val source = FakeSafStreamSource(
            metadata = SafSourceMetadata(displayName = "../../evil.litertlm", sizeBytes = 16L),
            streamProvider = { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
        )
        val importer = SafModelImporter(modelsDir, source, repository)

        val result = importer.importModel(uri)
        assertTrue(result.isFailure)
        assertTrue(repository.models.value.isEmpty())
    }

    @Test
    fun `cleans up temporary file when stream fails mid-copy`() = runTest {
        val uri = Uri.parse("content://com.example/broken.litertlm")
        val failingStream = object : InputStream() {
            private var emitted = false
            override fun read(): Int {
                if (!emitted) {
                    emitted = true
                    return 0x42
                }
                throw IOException("Simulated SAF read failure")
            }
        }
        val source = FakeSafStreamSource(
            metadata = SafSourceMetadata(displayName = "broken.litertlm", sizeBytes = 1024L),
            streamProvider = { failingStream },
        )
        val importer = SafModelImporter(modelsDir, source, repository)

        val result = importer.importModel(uri)
        assertTrue(result.isFailure)
        assertTrue(modelsDir.listFiles().orEmpty().isEmpty())
        assertTrue(repository.models.value.isEmpty())
    }

    private class FakeSafStreamSource(
        private val metadata: SafSourceMetadata?,
        private val streamProvider: () -> InputStream?,
    ) : SafStreamSource {
        override fun readMetadata(uri: Uri): SafSourceMetadata? = metadata
        override fun openInputStream(uri: Uri): InputStream? = streamProvider()
    }
}
