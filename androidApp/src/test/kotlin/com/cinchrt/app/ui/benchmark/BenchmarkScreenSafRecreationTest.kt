package com.cinchrt.app.ui.benchmark

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.AppContainer
import com.cinchrt.app.AppContainerHolder
import com.cinchrt.app.MainActivity
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.shared.benchmark.BenchmarkReport
import com.cinchrt.shared.benchmark.BenchmarkReportJson
import com.cinchrt.shared.benchmark.BenchmarkStatus
import com.cinchrt.shared.benchmark.BenchmarkSummary
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.model.HardwareBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w840dp-h900dp")
class BenchmarkScreenSafRecreationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")

        container = AppContainer.createForTesting(
            context = context,
            filesDir = filesDir,
            cacheDir = cacheDir,
            inferenceEngine = FakeInferenceEngine(FakeInferenceConfig()),
            memoryMonitor = FixedMemoryMonitor(totalRamMb = 12_288L, availableRamMb = 6_400L),
            hfTokenStore = InMemoryHfTokenStore(),
            mainDispatcher = Dispatchers.Main.immediate,
        )
        AppContainerHolder.setForTesting(container)
    }

    @After
    fun tearDown() {
        AppContainerHolder.reset()
    }

    @Test
    fun safExportPersistsPendingRunAcrossFoldUnfoldRecreation() {
        val report = sampleReport(
            runId = "run-saf-fold-1",
            modelId = "qwen-2.5-coder-3b-int4",
            backend = HardwareBackend.GPU,
        )
        runBlocking {
            container.benchmarkHistoryStore.saveReport(report)
        }

        val outputFile = File(cacheDir, "saf-recreated-latest.json")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_benchmark").performClick()
            composeRule.waitForIdle()

            // Fallback to modelId renders cleanly when installedModels does not contain report.modelId.
            composeRule.onNodeWithText("Latest Result • qwen-2.5-coder-3b-int4").assertIsDisplayed()
            composeRule.onNodeWithTag("benchmark_kpi_grid").assertIsDisplayed()

            composeRule.onNodeWithTag("export_save_saf_button")
                .performScrollTo()
                .performClick()
            composeRule.waitForIdle()

            var requestCode = -1
            scenario.onActivity { activity ->
                val started = shadowOf(activity).nextStartedActivityForResult
                assertNotNull(started)
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, started.intent.action)
                requestCode = started.requestCode
            }

            // Simulate Pixel Fold fold/unfold configuration change while SAF picker is open.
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
                outputFile.exists() && outputFile.length() > 0L
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Saved JSON report (${report.runId}) via SAF.")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            composeRule.onNodeWithText("Saved JSON report (${report.runId}) via SAF.")
                .assertIsDisplayed()

            val decoded = BenchmarkReportJson.decode(outputFile.readText(Charsets.UTF_8))
            assertEquals(report.runId, decoded.runId)
            assertEquals(report.modelId, decoded.modelId)
            assertEquals(report.requestedBackend, decoded.requestedBackend)
        }
    }

    @Test
    fun historicalRunSafExportPersistsTargetRunAcrossRecreation() {
        val olderReport = sampleReport(
            runId = "run-older-saf",
            modelId = "gemma-4-e2b-it-int4",
            backend = HardwareBackend.CPU,
        )
        val newerReport = sampleReport(
            runId = "run-newer-saf",
            modelId = "qwen-2.5-coder-3b-int4",
            backend = HardwareBackend.GPU,
        )
        runBlocking {
            container.benchmarkHistoryStore.saveReport(olderReport)
            container.benchmarkHistoryStore.saveReport(newerReport)
        }

        val outputFile = File(cacheDir, "saf-recreated-history.json")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_benchmark").performClick()
            composeRule.waitForIdle()

            // Scroll full-width results LazyColumn down to the older historical run card before clicking Save.
            composeRule.onNode(hasScrollToNodeAction())
                .performScrollToNode(hasText("gemma-4-e2b-it-int4 • CPU (PASSED)"))
            composeRule.waitForIdle()

            // Trigger SAF save on the older historical run card (last "Save" button in history).
            composeRule.onAllNodesWithText("Save")
                .onLast()
                .performScrollTo()
                .performClick()
            composeRule.waitForIdle()

            var requestCode = -1
            scenario.onActivity { activity ->
                val started = shadowOf(activity).nextStartedActivityForResult
                assertNotNull(started)
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, started.intent.action)
                requestCode = started.requestCode
            }

            scenario.recreate()
            composeRule.waitForIdle()

            val resultIntent = Intent().setData(Uri.fromFile(outputFile))
            scenario.onActivity { recreatedActivity ->
                assertTrue(
                    recreatedActivity.activityResultRegistry.dispatchResult(
                        requestCode,
                        Activity.RESULT_OK,
                        resultIntent,
                    ),
                )
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                outputFile.exists() && outputFile.length() > 0L
            }
            val decoded = BenchmarkReportJson.decode(outputFile.readText(Charsets.UTF_8))
            assertEquals(olderReport.runId, decoded.runId)
        }
    }

    @Test
    fun safExportCancellationAfterRecreationClearsPendingStateCleanly() {
        val report = sampleReport(
            runId = "run-saf-cancel",
            modelId = "qwen-2.5-coder-3b-int4",
            backend = HardwareBackend.CPU,
        )
        runBlocking {
            container.benchmarkHistoryStore.saveReport(report)
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_benchmark").performClick()
            composeRule.waitForIdle()

            // Fallback to modelId renders cleanly when installedModels does not contain report.modelId.
            composeRule.onNodeWithText("Latest Result • qwen-2.5-coder-3b-int4").assertIsDisplayed()
            composeRule.onNodeWithTag("benchmark_kpi_grid").assertIsDisplayed()

            composeRule.onNodeWithTag("export_save_saf_button")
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
            composeRule.waitForIdle()

            assertFalse(
                composeRule.onAllNodesWithText("Saved JSON report", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty(),
            )
            assertFalse(
                composeRule.onAllNodesWithText("no longer available", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty(),
            )
        }
    }

    private fun sampleReport(
        runId: String,
        modelId: String,
        backend: HardwareBackend,
    ): BenchmarkReport = BenchmarkReport(
        schemaVersion = 1,
        runId = runId,
        timestampUtc = "2026-11-26T12:00:00Z",
        deviceModel = "Pixel Fold",
        deviceTotalRamMb = 12_288L,
        modelId = modelId,
        requestedBackend = backend,
        status = BenchmarkStatus.PASSED,
        summary = BenchmarkSummary(
            promptCount = 1,
            avgTtftMs = 18.0,
            avgPrefillTokensPerSec = 120.0,
            avgDecodeTokensPerSec = 24.5,
            totalDurationMs = 450L,
            peakMemoryMb = 1640L,
            activeBackend = backend,
            toolProbePassedCount = 3,
            toolProbeTotalCount = 3,
        ),
    )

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
