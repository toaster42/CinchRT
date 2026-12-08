package com.cinchrt.desktop.models

import com.cinchrt.app.models.HfAuthClient
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.model.DownloadStatus
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.model.ModelCatalogEntry
import com.cinchrt.shared.model.ModelTier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.TimeUnit

class DesktopModelDownloadManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var filesDir: File
    private lateinit var modelsDir: File
    private lateinit var repository: InstalledModelsRepository
    private lateinit var scope: CoroutineScope
    private lateinit var manager: DesktopModelDownloadManager

    private class NoOpTokenStore : HfTokenStore {
        override fun saveToken(token: String) {}
        override fun getToken(): String? = null
        override fun clearToken() {}
        override fun hasToken(): Boolean = false
        override fun redactSecrets(text: String): String = text
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        filesDir = tempFolder.newFolder("files")
        modelsDir = File(filesDir, "models")
        repository = InstalledModelsRepository(filesDir)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        manager = DesktopModelDownloadManager(
            installedModelsRepository = repository,
            hfTokenStore = NoOpTokenStore(),
            modelsDir = modelsDir,
            scope = scope,
            hfAuthClient = HfAuthClient(NoOpTokenStore()),
            clockMillis = { 1_700_000_000_000L },
        )
    }

    @After
    fun tearDown() {
        manager.shutdown()
        scope.cancel()
        server.shutdown()
    }

    @Test
    fun `downloads verifies SHA-256 deletes and reports disk usage`() = runBlocking {
        val payload = "desktop-model-payload-0123456789".repeat(40).toByteArray()
        val expectedSha = sha256Hex(payload)
        val entry = sampleEntry(
            id = "gemma-4-e2b",
            size = payload.size.toLong(),
            sha256 = expectedSha,
            url = server.url("/gemma.litertlm").toString(),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(payload)),
        )

        manager.enqueueDownload(entry)
        waitUntilState(entry.id) { it.status == DownloadStatus.READY }

        val record = repository.getById(entry.id)
        assertNotNull(record)
        assertEquals(expectedSha, record!!.sha256)
        assertTrue(File(record.filePath).exists())
        assertFalse(manager.downloadEngine.partFileFor(entry.id).exists())

        val usage = manager.calculateDiskUsage()
        assertEquals(payload.size.toLong(), usage.installedBytes)
        assertEquals(0L, usage.partialBytes)

        assertTrue(manager.deleteInstalledModel(entry.id))
        assertNull(repository.getById(entry.id))
        assertFalse(File(record.filePath).exists())
    }

    @Test
    fun `pauses mid-stream and resumes with HTTP Range 206 to verified completion`() = runBlocking {
        val chunk1 = ByteArray(1024) { 'A'.code.toByte() }
        val chunk2 = ByteArray(1024) { 'B'.code.toByte() }
        val fullPayload = chunk1 + chunk2
        val expectedSha = sha256Hex(fullPayload)
        val entry = sampleEntry(
            id = "qwen-resume",
            size = fullPayload.size.toLong(),
            sha256 = expectedSha,
            url = server.url("/qwen.litertlm").toString(),
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", fullPayload.size)
                .setBody(Buffer().write(fullPayload))
                .throttleBody(64, 50, TimeUnit.MILLISECONDS),
        )

        manager.enqueueDownload(entry)
        val partFile = manager.downloadEngine.partFileFor(entry.id)
        val deadline = System.currentTimeMillis() + 5_000L
        while ((!partFile.exists() || partFile.length() < 128L) && System.currentTimeMillis() < deadline) {
            delay(25L)
        }
        assertTrue("Expected partial bytes to be written before pause", partFile.length() >= 128L)

        manager.pauseDownload(entry.id)
        val pausedState = manager.downloadStates.value[entry.id]
        assertEquals(DownloadStatus.PAUSED, pausedState?.status)
        assertTrue(partFile.exists())

        // Wait briefly for the throttled stream to stop before reading exact offset for MockWebServer 206.
        delay(200L)
        val resumeOffset = partFile.length().toInt()
        assertTrue(resumeOffset in 1 until fullPayload.size)
        val remaining = fullPayload.copyOfRange(resumeOffset, fullPayload.size)

        server.takeRequest()
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes $resumeOffset-${fullPayload.size - 1}/${fullPayload.size}")
                .setBody(Buffer().write(remaining)),
        )

        manager.resumeDownload(entry)
        waitUntilState(entry.id) { it.status == DownloadStatus.READY }

        val resumeReq = server.takeRequest()
        assertEquals("bytes=$resumeOffset-", resumeReq.getHeader("Range"))

        val record = repository.getById(entry.id)!!
        assertEquals(expectedSha, record.sha256)
        assertEquals(fullPayload.toList(), File(record.filePath).readBytes().toList())
    }

    @Test
    fun `cancel removes part file and cleanupPartialDownloads clears stale partials`() = runBlocking {
        val payload = ByteArray(2048) { 'Z'.code.toByte() }
        val entry = sampleEntry(
            id = "cancel-model",
            size = payload.size.toLong(),
            sha256 = sha256Hex(payload),
            url = server.url("/cancel.litertlm").toString(),
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", payload.size)
                .setBody(Buffer().write(payload))
                .throttleBody(32, 50, TimeUnit.MILLISECONDS),
        )

        manager.enqueueDownload(entry)
        val partFile = manager.downloadEngine.partFileFor(entry.id)
        val deadline = System.currentTimeMillis() + 5_000L
        while ((!partFile.exists() || partFile.length() < 64L) && System.currentTimeMillis() < deadline) {
            delay(25L)
        }

        manager.cancelDownload(entry.id)
        assertNull(manager.downloadStates.value[entry.id])

        // Allow cancelled I/O stream to unwind on Windows before asserting file deletion.
        val deleteDeadline = System.currentTimeMillis() + 3_000L
        while (partFile.exists() && System.currentTimeMillis() < deleteDeadline) {
            delay(25L)
        }
        assertFalse("Cancelled .part file should be deleted", partFile.exists())

        val stalePart = manager.downloadEngine.partFileFor("orphan-model").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        assertEquals(4L, manager.calculateDiskUsage().partialBytes)
        val cleaned = manager.cleanupPartialDownloads()
        assertEquals(1, cleaned)
        assertFalse(stalePart.exists())
    }

    @Test
    fun `fails and removes part file when SHA-256 mismatches`() = runBlocking {
        val payload = "corrupted-payload".toByteArray()
        val entry = sampleEntry(
            id = "bad-sha",
            size = payload.size.toLong(),
            sha256 = "0".repeat(64),
            url = server.url("/bad.litertlm").toString(),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))

        manager.enqueueDownload(entry)
        val failed = waitUntilState(entry.id) { it.status == DownloadStatus.FAILED }
        assertTrue(failed.errorMessage!!.contains("SHA-256"))
        assertFalse(manager.downloadEngine.partFileFor(entry.id).exists())
        assertNull(repository.getById(entry.id))
    }

    private suspend fun waitUntilState(
        modelId: String,
        timeoutMs: Long = 10_000L,
        predicate: (com.cinchrt.shared.model.DownloadProgress) -> Boolean,
    ): com.cinchrt.shared.model.DownloadProgress {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val state = manager.downloadStates.value[modelId]
            if (state != null && predicate(state)) {
                return state
            }
            delay(25L)
        }
        throw AssertionError(
            "Timed out waiting for download state of '$modelId'; last=${manager.downloadStates.value[modelId]}",
        )
    }

    private fun sampleEntry(
        id: String,
        size: Long,
        sha256: String,
        url: String,
    ) = ModelCatalogEntry(
        id = id,
        displayName = "Model $id",
        parameterCountLabel = "2B",
        quantization = "INT4",
        fileSizeBytes = size,
        estimatedRamMb = 1024,
        tier = ModelTier.PRIMARY_MOBILE,
        downloadUrl = url,
        sha256 = sha256,
        requiresHfToken = false,
        supportedBackends = listOf(HardwareBackend.CPU),
        description = "Test model",
    )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
