package com.cinchrt.app.models

import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.model.DownloadProgress
import com.cinchrt.shared.model.DownloadStatus
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.model.ModelCatalogEntry
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.model.ModelTier
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class ResumableDownloadEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var filesDir: File
    private lateinit var modelsDir: File
    private lateinit var repository: InstalledModelsRepository
    private lateinit var engine: ResumableDownloadEngine

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        filesDir = tempFolder.newFolder("files")
        modelsDir = File(filesDir, "models")
        repository = InstalledModelsRepository(filesDir)
        val tokenStore = FakeTokenStore()
        val authClient = HfAuthClient(tokenStore = tokenStore)
        engine = ResumableDownloadEngine(
            modelsDir = modelsDir,
            hfAuthClient = authClient,
            installedModelsRepository = repository,
            clockMillis = { 1_700_000_000_000L },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `fresh download emits monotonic states verifies sha256 and promotes atomically`() = runTest {
        val payload = "litertlm-model-binary-content-0123456789".repeat(32).toByteArray()
        val expectedSha = sha256Hex(payload)
        val entry = sampleEntry(
            id = "qwen-2.5-coder-3b",
            size = payload.size.toLong(),
            sha256 = expectedSha,
            url = server.url("/model.litertlm").toString(),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(payload)),
        )

        val progressEvents = mutableListOf<DownloadProgress>()
        val outcome = engine.download(entry, onProgress = progressEvents::add)

        assertTrue(outcome is DownloadOutcome.Succeeded)
        val record = (outcome as DownloadOutcome.Succeeded).record
        assertEquals("qwen-2.5-coder-3b", record.id)
        assertEquals(ModelSource.CATALOG_DOWNLOAD, record.source)
        assertEquals(expectedSha, record.sha256)
        assertEquals(payload.size.toLong(), record.fileSizeBytes)

        val finalFile = File(record.filePath)
        assertTrue(finalFile.exists())
        assertEquals(payload.toList(), finalFile.readBytes().toList())
        assertFalse(engine.partFileFor(entry.id).exists())
        assertNotNull(repository.getById(entry.id))

        val statuses = progressEvents.map { it.status }
        assertEquals(DownloadStatus.QUEUED, statuses.first())
        assertTrue(statuses.contains(DownloadStatus.DOWNLOADING))
        assertTrue(statuses.contains(DownloadStatus.VERIFYING))
        assertEquals(DownloadStatus.READY, statuses.last())
        assertTrue(statuses.indexOf(DownloadStatus.DOWNLOADING) < statuses.indexOf(DownloadStatus.VERIFYING))
        assertTrue(statuses.indexOf(DownloadStatus.VERIFYING) < statuses.indexOf(DownloadStatus.READY))

        val downloadBytes = progressEvents
            .filter { it.status == DownloadStatus.DOWNLOADING }
            .map { it.bytesDownloaded }
        assertEquals(downloadBytes.sorted(), downloadBytes)
    }

    @Test
    fun `resumes from existing part file using Range header and 206 partial content`() = runTest {
        val fullPayload = ("chunkA-part-one-".repeat(20) + "chunkB-part-two-".repeat(20)).toByteArray()
        val splitOffset = 160
        val prefix = fullPayload.copyOfRange(0, splitOffset)
        val suffix = fullPayload.copyOfRange(splitOffset, fullPayload.size)
        val expectedSha = sha256Hex(fullPayload)

        val entry = sampleEntry(
            id = "gemma-4-e2b",
            size = fullPayload.size.toLong(),
            sha256 = expectedSha,
            url = server.url("/gemma.litertlm").toString(),
        )

        val partFile = engine.partFileFor(entry.id).apply {
            parentFile?.mkdirs()
            writeBytes(prefix)
        }
        assertTrue(partFile.exists())

        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes $splitOffset-${fullPayload.size - 1}/${fullPayload.size}")
                .setBody(Buffer().write(suffix)),
        )

        val progressEvents = mutableListOf<DownloadProgress>()
        val outcome = engine.download(entry, onProgress = progressEvents::add)

        val recordedRequest = server.takeRequest()
        assertEquals("bytes=$splitOffset-", recordedRequest.getHeader("Range"))

        assertTrue(outcome is DownloadOutcome.Succeeded)
        val finalFile = engine.finalFileFor(entry.id)
        assertTrue(finalFile.exists())
        assertEquals(fullPayload.toList(), finalFile.readBytes().toList())
        assertFalse(partFile.exists())
        assertEquals(DownloadStatus.READY, progressEvents.last().status)
    }

    @Test
    fun `restarts cleanly from offset zero when server returns 200 instead of 206`() = runTest {
        val fullPayload = "full-fresh-payload-after-ignored-range".toByteArray()
        val expectedSha = sha256Hex(fullPayload)
        val entry = sampleEntry(
            id = "range-ignored-model",
            size = fullPayload.size.toLong(),
            sha256 = expectedSha,
            url = server.url("/ignored-range.litertlm").toString(),
        )

        val partFile = engine.partFileFor(entry.id).apply {
            parentFile?.mkdirs()
            writeBytes("stale-partial-prefix".toByteArray())
        }

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(fullPayload)),
        )

        val outcome = engine.download(entry)
        assertTrue(outcome is DownloadOutcome.Succeeded)
        assertFalse(partFile.exists())
        assertEquals(fullPayload.toList(), engine.finalFileFor(entry.id).readBytes().toList())
    }

    @Test
    fun `handles 416 when part file already has complete valid content`() = runTest {
        val fullPayload = "already-complete-payload".toByteArray()
        val expectedSha = sha256Hex(fullPayload)
        val entry = sampleEntry(
            id = "already-complete",
            size = fullPayload.size.toLong(),
            sha256 = expectedSha,
            url = server.url("/complete.litertlm").toString(),
        )

        val partFile = engine.partFileFor(entry.id).apply {
            parentFile?.mkdirs()
            writeBytes(fullPayload)
        }

        server.enqueue(
            MockResponse()
                .setResponseCode(416)
                .setHeader("Content-Range", "bytes */${fullPayload.size}"),
        )

        val outcome = engine.download(entry)
        assertTrue(outcome is DownloadOutcome.Succeeded)
        assertFalse(partFile.exists())
        assertEquals(fullPayload.toList(), engine.finalFileFor(entry.id).readBytes().toList())
    }

    @Test
    fun `sha256 mismatch deletes corrupt part file emits FAILED and never promotes`() = runTest {
        val corruptPayload = "corrupted-bytes-from-mirror".toByteArray()
        val wrongExpectedSha = "0".repeat(64)
        val entry = sampleEntry(
            id = "corrupt-model",
            size = corruptPayload.size.toLong(),
            sha256 = wrongExpectedSha,
            url = server.url("/corrupt.litertlm").toString(),
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(corruptPayload)),
        )

        val progressEvents = mutableListOf<DownloadProgress>()
        val outcome = engine.download(entry, onProgress = progressEvents::add)

        assertTrue(outcome is DownloadOutcome.Failed)
        assertFalse(engine.partFileFor(entry.id).exists())
        assertFalse(engine.finalFileFor(entry.id).exists())
        assertNull(repository.getById(entry.id))
        assertEquals(DownloadStatus.FAILED, progressEvents.last().status)
        assertTrue(progressEvents.last().errorMessage?.contains("SHA-256") == true)
    }

    @Test
    fun `cooperative pause preserves part file and emits PAUSED`() = runTest {
        val payload = ByteArray(256 * 1024) { (it % 127).toByte() }
        val entry = sampleEntry(
            id = "pausable-model",
            size = payload.size.toLong(),
            sha256 = sha256Hex(payload),
            url = server.url("/pausable.litertlm").toString(),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(payload)),
        )

        var shouldPause = false
        val progressEvents = mutableListOf<DownloadProgress>()
        val outcome = engine.download(
            entry = entry,
            isPaused = { shouldPause },
            onProgress = { progress ->
                progressEvents.add(progress)
                if (progress.status == DownloadStatus.DOWNLOADING && progress.bytesDownloaded > 0L) {
                    shouldPause = true
                }
            },
        )

        assertTrue(outcome is DownloadOutcome.Paused)
        assertTrue(engine.partFileFor(entry.id).exists())
        assertFalse(engine.finalFileFor(entry.id).exists())
        assertEquals(DownloadStatus.PAUSED, progressEvents.last().status)
    }

    @Test
    fun `rejects path traversal modelId safely`() = runTest {
        val entry = sampleEntry(
            id = "../escape-attempt",
            size = 10L,
            sha256 = "a".repeat(64),
            url = server.url("/evil.litertlm").toString(),
        )

        val events = mutableListOf<DownloadProgress>()
        val outcome = engine.download(entry, onProgress = events::add)

        assertTrue(outcome is DownloadOutcome.Failed)
        assertEquals(DownloadStatus.FAILED, events.last().status)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `rejects 206 response with missing Content-Range without corrupting partial file`() = runTest {
        val fullPayload = "0123456789abcdefghij".toByteArray()
        val prefix = fullPayload.copyOfRange(0, 10)
        val suffix = fullPayload.copyOfRange(10, fullPayload.size)
        val entry = sampleEntry(
            id = "missing-content-range",
            size = fullPayload.size.toLong(),
            sha256 = sha256Hex(fullPayload),
            url = server.url("/missing-range.litertlm").toString(),
        )

        val partFile = engine.partFileFor(entry.id).apply {
            parentFile?.mkdirs()
            writeBytes(prefix)
        }

        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setBody(Buffer().write(suffix)),
        )

        val events = mutableListOf<DownloadProgress>()
        val outcome = engine.download(entry, onProgress = events::add)

        assertTrue(outcome is DownloadOutcome.Failed)
        assertEquals(DownloadStatus.FAILED, events.last().status)
        assertEquals(prefix.toList(), partFile.readBytes().toList())
        assertFalse(engine.finalFileFor(entry.id).exists())
    }

    @Test
    fun `rejects 206 response with mismatched non-zero Content-Range start offset`() = runTest {
        val fullPayload = "0123456789abcdefghij".toByteArray()
        val prefix = fullPayload.copyOfRange(0, 10)
        val wrongOffsetChunk = fullPayload.copyOfRange(5, fullPayload.size)
        val entry = sampleEntry(
            id = "mismatched-content-range",
            size = fullPayload.size.toLong(),
            sha256 = sha256Hex(fullPayload),
            url = server.url("/mismatched-range.litertlm").toString(),
        )

        val partFile = engine.partFileFor(entry.id).apply {
            parentFile?.mkdirs()
            writeBytes(prefix)
        }

        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-${fullPayload.size - 1}/${fullPayload.size}")
                .setBody(Buffer().write(wrongOffsetChunk)),
        )

        val events = mutableListOf<DownloadProgress>()
        val outcome = engine.download(entry, onProgress = events::add)

        assertTrue(outcome is DownloadOutcome.Failed)
        assertEquals(DownloadStatus.FAILED, events.last().status)
        assertEquals(prefix.toList(), partFile.readBytes().toList())
        assertFalse(engine.finalFileFor(entry.id).exists())
    }

    @Test
    fun `rejects download stream exceeding positive entry fileSizeBytes`() = runTest {
        val expectedPayload = "expected-model-bytes".toByteArray()
        val oversizedPayload = expectedPayload + "-unexpected-extra-overrun-bytes".toByteArray()
        val entry = sampleEntry(
            id = "oversized-stream",
            size = expectedPayload.size.toLong(),
            sha256 = sha256Hex(expectedPayload),
            url = server.url("/oversized.litertlm").toString(),
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setChunkedBody(Buffer().write(oversizedPayload), 8),
        )

        val events = mutableListOf<DownloadProgress>()
        val outcome = engine.download(entry, onProgress = events::add)

        assertTrue(outcome is DownloadOutcome.Failed)
        assertEquals(DownloadStatus.FAILED, events.last().status)
        assertTrue(
            (outcome as DownloadOutcome.Failed).errorMessage.contains("exceed", ignoreCase = true),
        )
        assertFalse(engine.partFileFor(entry.id).exists())
        assertFalse(engine.finalFileFor(entry.id).exists())
        assertNull(repository.getById(entry.id))
    }

    @Test
    fun `rejects 206 response with non-zero Content-Range when starting from empty part file`() = runTest {
        val fullPayload = "0123456789abcdefghij".toByteArray()
        val entry = sampleEntry(
            id = "fresh-nonzero-206",
            size = fullPayload.size.toLong(),
            sha256 = sha256Hex(fullPayload),
            url = server.url("/fresh-nonzero-206.litertlm").toString(),
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-${fullPayload.size - 1}/${fullPayload.size}")
                .setBody(Buffer().write(fullPayload.copyOfRange(5, fullPayload.size))),
        )

        val events = mutableListOf<DownloadProgress>()
        val outcome = engine.download(entry, onProgress = events::add)

        assertTrue(outcome is DownloadOutcome.Failed)
        assertEquals(DownloadStatus.FAILED, events.last().status)
        assertFalse(engine.partFileFor(entry.id).exists())
        assertFalse(engine.finalFileFor(entry.id).exists())
    }

    @Test
    fun `rejects 206 resume whose Content-Range total exceeds positive entry fileSizeBytes`() = runTest {
        val fullPayload = "0123456789abcdefghij".toByteArray()
        val prefix = fullPayload.copyOfRange(0, 10)
        val entry = sampleEntry(
            id = "oversized-206-range",
            size = fullPayload.size.toLong(),
            sha256 = sha256Hex(fullPayload),
            url = server.url("/oversized-206.litertlm").toString(),
        )

        val partFile = engine.partFileFor(entry.id).apply {
            parentFile?.mkdirs()
            writeBytes(prefix)
        }

        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 10-${fullPayload.size + 4}/${fullPayload.size + 5}")
                .setBody(Buffer().write(fullPayload.copyOfRange(10, fullPayload.size) + "extra".toByteArray())),
        )

        val events = mutableListOf<DownloadProgress>()
        val outcome = engine.download(entry, onProgress = events::add)

        assertTrue(outcome is DownloadOutcome.Failed)
        assertEquals(DownloadStatus.FAILED, events.last().status)
        assertEquals(prefix.toList(), partFile.readBytes().toList())
        assertFalse(engine.finalFileFor(entry.id).exists())
    }

    private fun sampleEntry(
        id: String,
        size: Long,
        sha256: String,
        url: String,
    ) = ModelCatalogEntry(
        id = id,
        displayName = "Test Model $id",
        parameterCountLabel = "3B",
        quantization = "INT4",
        fileSizeBytes = size,
        estimatedRamMb = 3200,
        sha256 = sha256,
        downloadUrl = url,
        requiresHfToken = false,
        tier = ModelTier.PRIMARY_MOBILE,
        supportedBackends = listOf(HardwareBackend.CPU, HardwareBackend.GPU),
        description = "Test catalog entry",
    )

    private fun sha256Hex(bytes: ByteArray): String =
        ModelFileUtils.digestToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private class FakeTokenStore : HfTokenStore {
        private var token: String? = null
        override fun saveToken(token: String) {
            this.token = token
        }

        override fun getToken(): String? = token
        override fun clearToken() {
            token = null
        }

        override fun hasToken(): Boolean = token != null
        override fun redactSecrets(text: String): String =
            token?.let { text.replace(it, "[REDACTED]") } ?: text
    }
}
