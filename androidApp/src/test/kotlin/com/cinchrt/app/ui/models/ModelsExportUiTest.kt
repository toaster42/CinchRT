package com.cinchrt.app.ui.models

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.AppContainer
import com.cinchrt.app.AppContainerHolder
import com.cinchrt.app.MainActivity
import com.cinchrt.app.models.AndroidSafOutputStreamSink
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.models.ModelFileUtils
import com.cinchrt.app.models.SafOutputStreamSink
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelPathSanitizer
import com.cinchrt.shared.model.ModelSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w840dp-h900dp")
class ModelsExportUiTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")
    }

    @After
    fun tearDown() {
        AppContainerHolder.reset()
    }

    @Test
    fun exportInstalledModelPersistsPendingIdAcrossRecreationAndPreservesBytesAndSource() {
        val container = createTestContainer()
        AppContainerHolder.setForTesting(container)

        val payload = ByteArray(160 * 1024) { idx -> ((idx * 19 + 5) and 0xFF).toByte() }
        val expectedSha = sha256Hex(payload)
        val record = seedInstalledModel(
            container = container,
            id = "qwen-2.5-coder-3b-int4",
            displayName = "Qwen 2.5 Coder 3B (INT4)",
            payload = payload,
            sha256 = expectedSha,
        )
        val sourceFile = File(record.filePath)
        val outputFile = File(cacheDir, "exported-qwen.litertlm")

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("models_export_button_${record.id}")
                .performScrollTo()
                .performClick()
            composeRule.waitForIdle()

            var requestCode = -1
            scenario.onActivity { activity ->
                val started = shadowOf(activity).nextStartedActivityForResult
                assertNotNull(started)
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, started.intent.action)
                assertEquals("application/octet-stream", started.intent.type)
                assertEquals(
                    "${ModelPathSanitizer.sanitizeIdentifier(record.id)}${ModelPathSanitizer.MODEL_FILE_EXTENSION}",
                    started.intent.getStringExtra(Intent.EXTRA_TITLE),
                )
                requestCode = started.requestCode
            }

            // Simulate Activity recreation (e.g., fold/unfold) while SAF picker is open.
            scenario.recreate()
            composeRule.waitForIdle()

            val resultIntent = Intent().setData(Uri.fromFile(outputFile))
            scenario.onActivity { recreatedActivity ->
                val dispatched = recreatedActivity.activityResultRegistry.dispatchResult(
                    requestCode,
                    Activity.RESULT_OK,
                    resultIntent,
                )
                assertTrue(dispatched)
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithText("Exported '${record.displayName}'", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            composeRule.onNodeWithText("Exported '${record.displayName}'", substring = true)
                .assertIsDisplayed()

            assertTrue(outputFile.exists())
            assertArrayEquals(payload, outputFile.readBytes())
            assertEquals(expectedSha, sha256Hex(outputFile.readBytes()))

            assertTrue(sourceFile.exists())
            assertArrayEquals(payload, sourceFile.readBytes())
        }
    }

    @Test
    fun exportCancellationAfterRecreationClearsPendingStateCleanly() {
        val container = createTestContainer()
        AppContainerHolder.setForTesting(container)

        val payload = "cancel-test-litertlm-payload".toByteArray()
        val record = seedInstalledModel(
            container = container,
            id = "gemma-4-e2b-it-int4",
            displayName = "Gemma 4 E2B IT (INT4)",
            payload = payload,
            sha256 = sha256Hex(payload),
        )
        val sourceFile = File(record.filePath)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("models_export_button_${record.id}")
                .performScrollTo()
                .performClick()
            composeRule.waitForIdle()

            var requestCode = -1
            scenario.onActivity { activity ->
                val started = shadowOf(activity).nextStartedActivityForResult
                assertNotNull(started)
                requestCode = started.requestCode
            }

            scenario.recreate()
            composeRule.waitForIdle()

            scenario.onActivity { recreatedActivity ->
                assertTrue(
                    recreatedActivity.activityResultRegistry.dispatchResult(
                        requestCode,
                        Activity.RESULT_CANCELED,
                        null,
                    ),
                )
            }
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()

            assertFalse(
                composeRule.onAllNodesWithText("Exported '", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty(),
            )
            assertFalse(
                composeRule.onAllNodesWithText("Failed to export", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty(),
            )
            assertFalse(
                composeRule.onAllNodesWithText("no longer available", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty(),
            )
            composeRule.onNodeWithTag("models_export_button_${record.id}").assertIsEnabled()
            assertTrue(sourceFile.exists())
            assertArrayEquals(payload, sourceFile.readBytes())
        }
    }

    @Test
    fun exportWriteErrorSurfacesErrorBannerAndKeepsSourceIntact() {
        val failingSink = object : SafOutputStreamSink {
            override fun openOutputStream(uri: Uri): OutputStream =
                object : OutputStream() {
                    override fun write(b: Int) {
                        throw IOException("Disk full on SAF target")
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        throw IOException("Disk full on SAF target")
                    }
                }
        }
        val container = createTestContainer(safOutputStreamSink = failingSink)
        AppContainerHolder.setForTesting(container)

        val payload = "write-error-source-bytes".toByteArray()
        val record = seedInstalledModel(
            container = container,
            id = "error-test-model",
            displayName = "Error Test Model",
            payload = payload,
            sha256 = sha256Hex(payload),
        )
        val sourceFile = File(record.filePath)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("models_export_button_${record.id}")
                .performScrollTo()
                .performClick()
            composeRule.waitForIdle()

            var requestCode = -1
            scenario.onActivity { activity ->
                val started = shadowOf(activity).nextStartedActivityForResult
                assertNotNull(started)
                requestCode = started.requestCode
            }

            val resultIntent = Intent().setData(Uri.parse("content://test/export-fail.litertlm"))
            scenario.onActivity { activity ->
                assertTrue(
                    activity.activityResultRegistry.dispatchResult(
                        requestCode,
                        Activity.RESULT_OK,
                        resultIntent,
                    ),
                )
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithText("Disk full on SAF target", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            composeRule.onNodeWithText("Disk full on SAF target", substring = true)
                .assertIsDisplayed()
            composeRule.onNodeWithTag("models_export_button_${record.id}").assertIsEnabled()
            assertTrue(sourceFile.exists())
            assertArrayEquals(payload, sourceFile.readBytes())
        }
    }

    @Test
    fun exportShowsLiveProgressIndicatorAndDisablesDuplicateTriggersWhileStreaming() {
        val firstChunkWritten = CountDownLatch(1)
        val releaseExport = CountDownLatch(1)
        val captured = ByteArrayOutputStream()
        val controllableSink = object : SafOutputStreamSink {
            override fun openOutputStream(uri: Uri): OutputStream =
                object : OutputStream() {
                    override fun write(b: Int) {
                        captured.write(b)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        captured.write(b, off, len)
                        firstChunkWritten.countDown()
                        releaseExport.await(5, TimeUnit.SECONDS)
                    }
                }
        }
        val container = createTestContainer(safOutputStreamSink = controllableSink)
        AppContainerHolder.setForTesting(container)

        val payload = ByteArray(100 * 1024) { idx -> (idx and 0xFF).toByte() }
        val record = seedInstalledModel(
            container = container,
            id = "progress-model",
            displayName = "Progress Model",
            payload = payload,
            sha256 = sha256Hex(payload),
        )

        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                composeRule.waitForIdle()

                composeRule.onNodeWithTag("models_export_button_${record.id}")
                    .performScrollTo()
                    .performClick()
                composeRule.waitForIdle()

                var requestCode = -1
                scenario.onActivity { activity ->
                    val started = shadowOf(activity).nextStartedActivityForResult
                    assertNotNull(started)
                    requestCode = started.requestCode
                }

                val resultIntent = Intent().setData(Uri.parse("content://test/progress.litertlm"))
                scenario.onActivity { activity ->
                    assertTrue(
                        activity.activityResultRegistry.dispatchResult(
                            requestCode,
                            Activity.RESULT_OK,
                            resultIntent,
                        ),
                    )
                }

                assertTrue(firstChunkWritten.await(5, TimeUnit.SECONDS))

                composeRule.waitUntil(timeoutMillis = 5_000L) {
                    shadowOf(Looper.getMainLooper()).idle()
                    composeRule.onAllNodesWithTag("models_export_progress_${record.id}")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }

                composeRule.onNodeWithTag("models_export_progress_${record.id}").assertIsDisplayed()
                composeRule.onNodeWithTag("models_export_button_${record.id}").assertIsNotEnabled()

                releaseExport.countDown()

                composeRule.waitUntil(timeoutMillis = 5_000L) {
                    shadowOf(Looper.getMainLooper()).idle()
                    composeRule.onAllNodesWithText("Exported '${record.displayName}'", substring = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }

                assertArrayEquals(payload, captured.toByteArray())
                composeRule.onNodeWithTag("models_export_button_${record.id}").assertIsEnabled()
                assertTrue(
                    composeRule.onAllNodesWithTag("models_export_progress_${record.id}")
                        .fetchSemanticsNodes()
                        .isEmpty(),
                )
            }
        } finally {
            releaseExport.countDown()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun compactLayoutRendersExportActionSanitizesSuggestedFilenameAndExports() {
        val container = createTestContainer()
        AppContainerHolder.setForTesting(container)

        val payload = ByteArray(70 * 1024) { idx -> ((idx * 7 + 3) and 0xFF).toByte() }
        val expectedSha = sha256Hex(payload)
        val record = seedInstalledModel(
            container = container,
            id = "Gemma 4 (Local)",
            displayName = "Gemma 4 Local Import",
            payload = payload,
            sha256 = expectedSha,
        )
        val sourceFile = File(record.filePath)
        val outputFile = File(cacheDir, "compact-exported.litertlm")

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("models_compact_layout").assertIsDisplayed()

            composeRule.onNodeWithTag("models_export_button_${record.id}")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            composeRule.waitForIdle()

            var requestCode = -1
            scenario.onActivity { activity ->
                val started = shadowOf(activity).nextStartedActivityForResult
                assertNotNull(started)
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, started.intent.action)
                assertEquals("application/octet-stream", started.intent.type)
                assertEquals("Gemma_4_Local.litertlm", started.intent.getStringExtra(Intent.EXTRA_TITLE))
                requestCode = started.requestCode
            }

            val resultIntent = Intent().setData(Uri.fromFile(outputFile))
            scenario.onActivity { activity ->
                assertTrue(
                    activity.activityResultRegistry.dispatchResult(
                        requestCode,
                        Activity.RESULT_OK,
                        resultIntent,
                    ),
                )
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithText("Exported '${record.displayName}'", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            assertTrue(outputFile.exists())
            assertArrayEquals(payload, outputFile.readBytes())
            assertTrue(sourceFile.exists())
            assertArrayEquals(payload, sourceFile.readBytes())
        }
    }

    private fun createTestContainer(
        safOutputStreamSink: SafOutputStreamSink = AndroidSafOutputStreamSink(context),
    ): AppContainer = AppContainer.createForTesting(
        context = context,
        filesDir = filesDir,
        cacheDir = cacheDir,
        inferenceEngine = FakeInferenceEngine(FakeInferenceConfig()),
        memoryMonitor = FixedMemoryMonitor(totalRamMb = 12_288L, availableRamMb = 6_400L),
        hfTokenStore = InMemoryHfTokenStore(),
        safOutputStreamSink = safOutputStreamSink,
        mainDispatcher = Dispatchers.Main.immediate,
    )

    private fun seedInstalledModel(
        container: AppContainer,
        id: String,
        displayName: String,
        payload: ByteArray,
        sha256: String,
    ): InstalledModelRecord {
        val safeName = ModelPathSanitizer.sanitizeIdentifier(id)
        val modelFile = File(container.modelsDir, "$safeName${ModelPathSanitizer.MODEL_FILE_EXTENSION}")
        modelFile.writeBytes(payload)
        val record = InstalledModelRecord(
            id = id,
            displayName = displayName,
            filePath = modelFile.absolutePath,
            fileSizeBytes = payload.size.toLong(),
            sha256 = sha256,
            source = ModelSource.LOCAL_IMPORT,
            installedAtEpochMs = 1_700_000_000_000L,
        )
        runBlocking {
            container.installedModelsRepository.upsert(record)
        }
        return record
    }

    private fun sha256Hex(bytes: ByteArray): String =
        ModelFileUtils.digestToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private class FixedMemoryMonitor(
        private val totalRamMb: Long,
        private val availableRamMb: Long,
    ) : DeviceMemoryMonitor {
        override fun deviceTotalRamMb(): Long = totalRamMb
        override fun deviceAvailableRamMb(): Long = availableRamMb
        override fun currentProcessMemoryMb(): Long = 512L
    }

    private class InMemoryHfTokenStore : HfTokenStore {
        private var token: String? = null
        override fun saveToken(token: String) {
            this.token = token.trim().ifEmpty { null }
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
