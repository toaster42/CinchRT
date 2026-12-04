package com.cinchrt.app.models

import android.net.Uri
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafModelExporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var modelsDir: File
    private lateinit var outsideDir: File

    @Before
    fun setUp() {
        modelsDir = tempFolder.newFolder("models")
        outsideDir = tempFolder.newFolder("outside")
    }

    @Test
    fun `streams multi-chunk export preserves bytes and sha256 emits monotonic progress and keeps source intact`() =
        runTest {
            val payload = ByteArray(200 * 1024) { index ->
                ((index * 31 + 7) and 0xFF).toByte()
            }
            val expectedSha = ModelFileUtils.digestToHex(
                MessageDigest.getInstance("SHA-256").digest(payload),
            )
            val sourceFile = File(modelsDir, "gemma-3n-export.litertlm").apply {
                writeBytes(payload)
            }
            val record = createRecord(
                id = "gemma-3n-export",
                file = sourceFile,
                sha256 = expectedSha,
            )

            val outputCapture = RecordingOutputStream()
            val exporter = SafModelExporter(
                modelsDir = modelsDir,
                outputStreamSink = FakeSafOutputStreamSink { outputCapture },
            )
            val progressUpdates = mutableListOf<ModelExportProgress>()

            val result = exporter.exportModel(
                record = record,
                targetUri = Uri.parse("content://com.example/exports/gemma-3n-export.litertlm"),
                onProgress = { progressUpdates.add(it) },
            )

            assertTrue(result.isSuccess)
            val exportResult = result.getOrThrow()
            assertEquals(record.id, exportResult.modelId)
            assertEquals(payload.size.toLong(), exportResult.bytesWritten)
            assertEquals(expectedSha, exportResult.sha256)

            assertTrue(outputCapture.closed)
            assertTrue(outputCapture.flushed)
            assertTrue(outputCapture.maxChunkSizeBytes <= 64 * 1024)
            assertArrayEquals(payload, outputCapture.toByteArray())

            assertTrue(progressUpdates.size >= 4)
            assertTrue(progressUpdates.all { it.modelId == record.id && it.totalBytes == payload.size.toLong() })
            for (i in 1 until progressUpdates.size) {
                assertTrue(progressUpdates[i].bytesWritten >= progressUpdates[i - 1].bytesWritten)
                assertTrue(progressUpdates[i].fraction >= progressUpdates[i - 1].fraction)
            }
            assertEquals(payload.size.toLong(), progressUpdates.last().bytesWritten)
            assertEquals(1f, progressUpdates.last().fraction, 0.0001f)

            assertTrue(sourceFile.exists())
            assertArrayEquals(payload, sourceFile.readBytes())
        }

    @Test
    fun `rejects source path outside modelsDir and traversal path`() = runTest {
        val outsidePayload = "outside-secret-payload".toByteArray()
        val outsideFile = File(outsideDir, "secret.litertlm").apply {
            writeBytes(outsidePayload)
        }
        val traversalPath = File(modelsDir, "../outside/secret.litertlm").path
        var sinkOpened = false
        val exporter = SafModelExporter(
            modelsDir = modelsDir,
            outputStreamSink = FakeSafOutputStreamSink {
                sinkOpened = true
                ByteArrayOutputStream()
            },
        )

        val directOutsideRecord = createRecord(id = "outside-direct", file = outsideFile)
        val traversalRecord = createRecord(id = "outside-traversal", file = File(traversalPath))

        val directResult = exporter.exportModel(
            record = directOutsideRecord,
            targetUri = Uri.parse("content://com.example/exports/direct.litertlm"),
        )
        val traversalResult = exporter.exportModel(
            record = traversalRecord,
            targetUri = Uri.parse("content://com.example/exports/traversal.litertlm"),
        )

        assertTrue(directResult.isFailure)
        assertTrue(directResult.exceptionOrNull() is SafExportException)
        assertTrue(traversalResult.isFailure)
        assertTrue(traversalResult.exceptionOrNull() is SafExportException)
        assertTrue(!sinkOpened)
        assertArrayEquals(outsidePayload, outsideFile.readBytes())
    }

    @Test
    fun `missing source file returns SafExportException failure`() = runTest {
        val missingFile = File(modelsDir, "missing-model.litertlm")
        val record = createRecord(id = "missing-model", file = missingFile)
        var sinkOpened = false
        val exporter = SafModelExporter(
            modelsDir = modelsDir,
            outputStreamSink = FakeSafOutputStreamSink {
                sinkOpened = true
                ByteArrayOutputStream()
            },
        )

        val result = exporter.exportModel(
            record = record,
            targetUri = Uri.parse("content://com.example/exports/missing.litertlm"),
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SafExportException)
        assertTrue(!sinkOpened)
    }

    @Test
    fun `empty zero-byte source file returns SafExportException failure and preserves file`() = runTest {
        val emptyFile = File(modelsDir, "empty-model.litertlm").apply {
            writeBytes(ByteArray(0))
        }
        val record = createRecord(id = "empty-model", file = emptyFile)
        var sinkOpened = false
        val exporter = SafModelExporter(
            modelsDir = modelsDir,
            outputStreamSink = FakeSafOutputStreamSink {
                sinkOpened = true
                ByteArrayOutputStream()
            },
        )

        val result = exporter.exportModel(
            record = record,
            targetUri = Uri.parse("content://com.example/exports/empty.litertlm"),
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SafExportException)
        assertTrue(!sinkOpened)
        assertTrue(emptyFile.exists())
        assertEquals(0L, emptyFile.length())
    }

    @Test
    fun `null output stream returns failure and preserves source file`() = runTest {
        val payload = "valid-model-data".toByteArray()
        val sourceFile = File(modelsDir, "null-stream.litertlm").apply {
            writeBytes(payload)
        }
        val record = createRecord(id = "null-stream", file = sourceFile)
        val exporter = SafModelExporter(
            modelsDir = modelsDir,
            outputStreamSink = FakeSafOutputStreamSink { null },
        )

        val result = exporter.exportModel(
            record = record,
            targetUri = Uri.parse("content://com.example/exports/null.litertlm"),
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SafExportException)
        assertTrue(sourceFile.exists())
        assertArrayEquals(payload, sourceFile.readBytes())
    }

    @Test
    fun `source input open failure does not open or leak output stream`() = runTest {
        val payload = "valid-model-data".toByteArray()
        val sourceFile = File(modelsDir, "unreadable-open.litertlm").apply {
            writeBytes(payload)
        }
        val record = createRecord(id = "unreadable-open", file = sourceFile)
        var sinkOpened = false
        val outputCapture = RecordingOutputStream()
        val exporter = SafModelExporter(
            modelsDir = modelsDir,
            outputStreamSink = FakeSafOutputStreamSink {
                sinkOpened = true
                outputCapture
            },
            inputStreamOpener = {
                throw IOException("Simulated source file open failure after stat")
            },
        )

        val result = exporter.exportModel(
            record = record,
            targetUri = Uri.parse("content://com.example/exports/unreadable.litertlm"),
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SafExportException)
        assertTrue(!sinkOpened)
        assertTrue(!outputCapture.closed)
    }

    @Test
    fun `output stream open failure or null closes opened source input stream`() = runTest {
        val payload = "valid-model-data".toByteArray()
        val sourceFile = File(modelsDir, "sink-fail.litertlm").apply {
            writeBytes(payload)
        }
        val record = createRecord(id = "sink-fail", file = sourceFile)

        val nullSinkInput = TrackingByteArrayInputStream(payload)
        val nullSinkExporter = SafModelExporter(
            modelsDir = modelsDir,
            outputStreamSink = FakeSafOutputStreamSink { null },
            inputStreamOpener = { nullSinkInput },
        )
        val nullResult = nullSinkExporter.exportModel(
            record = record,
            targetUri = Uri.parse("content://com.example/exports/null-sink.litertlm"),
        )
        assertTrue(nullResult.isFailure)
        assertTrue(nullResult.exceptionOrNull() is SafExportException)
        assertTrue(nullSinkInput.closed)

        val throwingSinkInput = TrackingByteArrayInputStream(payload)
        val throwingSinkExporter = SafModelExporter(
            modelsDir = modelsDir,
            outputStreamSink = FakeSafOutputStreamSink {
                throw SecurityException("Simulated SAF permission denial")
            },
            inputStreamOpener = { throwingSinkInput },
        )
        val throwingResult = throwingSinkExporter.exportModel(
            record = record,
            targetUri = Uri.parse("content://com.example/exports/throwing-sink.litertlm"),
        )
        assertTrue(throwingResult.isFailure)
        assertTrue(throwingResult.exceptionOrNull() is SafExportException)
        assertTrue(throwingSinkInput.closed)
    }

    @Test
    fun `mid-write IOException returns failure closes stream and preserves source file`() = runTest {
        val payload = ByteArray(150 * 1024) { index -> (index and 0xFF).toByte() }
        val sourceFile = File(modelsDir, "failing-write.litertlm").apply {
            writeBytes(payload)
        }
        val record = createRecord(id = "failing-write", file = sourceFile)
        val failingStream = FailingAfterFirstWriteOutputStream()
        val exporter = SafModelExporter(
            modelsDir = modelsDir,
            outputStreamSink = FakeSafOutputStreamSink { failingStream },
        )

        val result = exporter.exportModel(
            record = record,
            targetUri = Uri.parse("content://com.example/exports/failing.litertlm"),
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SafExportException)
        assertTrue(failingStream.closed)
        assertTrue(sourceFile.exists())
        assertArrayEquals(payload, sourceFile.readBytes())
    }

    @Test
    fun `cooperative coroutine cancellation mid-stream rethrows CancellationException and preserves source`() =
        runTest {
            val payload = ByteArray(256 * 1024) { index -> ((index * 17) and 0xFF).toByte() }
            val sourceFile = File(modelsDir, "cancellable-model.litertlm").apply {
                writeBytes(payload)
            }
            val record = createRecord(id = "cancellable-model", file = sourceFile)
            val outputCapture = RecordingOutputStream()
            val exporter = SafModelExporter(
                modelsDir = modelsDir,
                outputStreamSink = FakeSafOutputStreamSink { outputCapture },
            )

            var job: Job? = null
            var caught: Throwable? = null
            job = launch {
                try {
                    exporter.exportModel(
                        record = record,
                        targetUri = Uri.parse("content://com.example/exports/cancellable.litertlm"),
                    ) { progress ->
                        if (progress.bytesWritten > 0L) {
                            job?.cancel()
                        }
                    }
                } catch (t: Throwable) {
                    caught = t
                    throw t
                }
            }
            job.join()

            assertTrue(caught is CancellationException)
            assertTrue(outputCapture.closed)
            assertTrue(outputCapture.bytesWritten < payload.size)
            assertTrue(sourceFile.exists())
            assertArrayEquals(payload, sourceFile.readBytes())
        }

    @Test
    fun `model export progress fraction handles zero total and clamps bounds`() {
        assertEquals(0f, ModelExportProgress("m1", bytesWritten = 100L, totalBytes = 0L).fraction, 0.0001f)
        assertEquals(0f, ModelExportProgress("m1", bytesWritten = -5L, totalBytes = 100L).fraction, 0.0001f)
        assertEquals(1f, ModelExportProgress("m1", bytesWritten = 200L, totalBytes = 100L).fraction, 0.0001f)
    }

    private fun createRecord(
        id: String,
        file: File,
        sha256: String = "0".repeat(64),
    ): InstalledModelRecord = InstalledModelRecord(
        id = id,
        displayName = id,
        filePath = file.path,
        fileSizeBytes = if (file.exists()) file.length() else 0L,
        sha256 = sha256,
        source = ModelSource.CATALOG_DOWNLOAD,
        installedAtEpochMs = 1_700_000_000_000L,
    )

    private class FakeSafOutputStreamSink(
        private val streamProvider: (Uri) -> OutputStream?,
    ) : SafOutputStreamSink {
        override fun openOutputStream(uri: Uri): OutputStream? = streamProvider(uri)
    }

    private class RecordingOutputStream : OutputStream() {
        private val buffer = ByteArrayOutputStream()
        var closed: Boolean = false
            private set
        var flushed: Boolean = false
            private set
        var maxChunkSizeBytes: Int = 0
            private set
        val bytesWritten: Int
            get() = buffer.size()

        override fun write(b: Int) {
            maxChunkSizeBytes = maxOf(maxChunkSizeBytes, 1)
            buffer.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            maxChunkSizeBytes = maxOf(maxChunkSizeBytes, len)
            buffer.write(b, off, len)
        }

        override fun flush() {
            flushed = true
            buffer.flush()
        }

        override fun close() {
            closed = true
            buffer.close()
        }

        fun toByteArray(): ByteArray = buffer.toByteArray()
    }

    private class FailingAfterFirstWriteOutputStream : OutputStream() {
        private var writeCount = 0
        var closed: Boolean = false
            private set

        override fun write(b: Int) {
            writeCount++
            if (writeCount > 1) {
                throw IOException("Simulated disk full error")
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            writeCount++
            if (writeCount > 1) {
                throw IOException("Simulated SAF write failure")
            }
        }

        override fun close() {
            closed = true
        }
    }

    private class TrackingByteArrayInputStream(
        bytes: ByteArray,
    ) : InputStream() {
        private val delegate = ByteArrayInputStream(bytes)
        var closed: Boolean = false
            private set

        override fun read(): Int = delegate.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

        override fun close() {
            closed = true
            delegate.close()
        }
    }
}
