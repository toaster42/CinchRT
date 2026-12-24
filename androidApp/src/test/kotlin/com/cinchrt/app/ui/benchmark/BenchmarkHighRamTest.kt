package com.cinchrt.app.ui.benchmark

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.AppContainer
import com.cinchrt.app.AppContainerHolder
import com.cinchrt.app.MainActivity
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.models.SafSourceMetadata
import com.cinchrt.app.models.SafStreamSource
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.shared.benchmark.BenchmarkStatus
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.model.ModelTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w840dp-h900dp")
class BenchmarkHighRamTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var fakeEngine: FakeInferenceEngine
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")
        fakeEngine = FakeInferenceEngine(
            FakeInferenceConfig(
                defaultTokens = listOf("ok"),
                promptMatcher = { prompt ->
                    when {
                        prompt.contains("\"read_file\"") -> listOf(
                            """{"tool":"read_file","arguments":{"path":"src/Main.kt","startLine":1,"endLine":50}}""",
                        )
                        prompt.contains("\"apply_patch\"") -> listOf(
                            """{"tool":"apply_patch","arguments":{"path":"src/Calculator.kt","patch":"--- a\n+++ b","dryRun":true}}""",
                        )
                        prompt.contains("\"run_command\"") -> listOf(
                            """{"tool":"run_command","arguments":{"command":"./gradlew test","workingDir":"."}}""",
                        )
                        else -> null
                    }
                },
                ttftMs = 10L,
                perTokenDelayMs = 2L,
                peakMemoryMb = 1850L,
            ),
        )
        container = AppContainer.createForTesting(
            context = context,
            filesDir = filesDir,
            cacheDir = cacheDir,
            inferenceEngine = fakeEngine,
            memoryMonitor = FixedMemoryMonitor(totalRamMb = 12_288L, availableRamMb = 6_400L),
            hfTokenStore = InMemoryHfTokenStore(),
            safStreamSource = EmptySafSource(),
            mainDispatcher = Dispatchers.Main.immediate,
        )
        AppContainerHolder.setForTesting(container)
    }

    @After
    fun tearDown() {
        AppContainerHolder.reset()
    }

    @Test
    fun benchmarkShowsHighRamConfirmationBeforeRunningExperimentalModel() {
        seedInstalledModel(
            id = "gemma-4-26b-a4b-it-int4",
            displayName = "Gemma 4 26B A4B IT (INT4)",
            estimatedRamMb = 15360,
            tier = ModelTier.EXPERIMENTAL_HIGH_RAM,
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_benchmark").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("benchmark_toggle_controls_button").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("run_benchmark_button").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithText("High-RAM Warning").assertIsDisplayed()
            assertTrue(
                "Engine must not execute benchmark before High-RAM confirmation",
                container.benchmarkHistoryStore.reports.value.isEmpty(),
            )

            composeRule.onNodeWithTag("high_ram_confirm_button").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithText("3/3 passed").fetchSemanticsNodes().isNotEmpty() &&
                    container.benchmarkHistoryStore.reports.value.isNotEmpty()
            }
            val report = container.benchmarkHistoryStore.reports.value.single()
            assertEquals(BenchmarkStatus.PASSED, report.status)
            assertEquals(HardwareBackend.CPU, report.requestedBackend)
        }
    }

    @Test
    fun benchmarkShowsHighRamConfirmationWhenPrimaryTierModelExceeds75PercentRamAndSupportsCancel() {
        // 75% of 12,288 MB is 9,216 MB; 9,500 MB exceeds 75% even with PRIMARY_MOBILE tier.
        seedInstalledModel(
            id = "large-primary-model",
            displayName = "Large Primary Model",
            estimatedRamMb = 9500,
            tier = ModelTier.PRIMARY_MOBILE,
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_benchmark").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("benchmark_toggle_controls_button").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("run_benchmark_button").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithText("High-RAM Warning").assertIsDisplayed()
            assertTrue(container.benchmarkHistoryStore.reports.value.isEmpty())

            composeRule.onNodeWithText("Cancel").performClick()
            composeRule.waitForIdle()

            assertTrue(
                composeRule.onAllNodesWithText("High-RAM Warning").fetchSemanticsNodes().isEmpty(),
            )
            assertTrue(
                "Dismissing High-RAM warning must not start benchmark",
                container.benchmarkHistoryStore.reports.value.isEmpty(),
            )
        }
    }

    @Test
    fun benchmarkViewModelUsesFileSizeFallbackWhenEstimatedRamIsNull() {
        val tenGbBytes = 10_000L * 1024L * 1024L
        seedInstalledModel(
            id = "imported-large-bundle",
            displayName = "Imported Large Bundle",
            estimatedRamMb = null,
            tier = ModelTier.PRIMARY_MOBILE,
            fileSizeBytesOverride = tenGbBytes,
        )
        val viewModel = BenchmarkViewModel(
            benchmarkRunner = container.benchmarkRunner,
            benchmarkHistoryStore = container.benchmarkHistoryStore,
            installedModelsRepository = container.installedModelsRepository,
            memoryMonitor = container.memoryMonitor,
            chatSessionController = container.chatSessionController,
            cacheDir = cacheDir,
            deviceModelName = "Pixel Fold (Test)",
        )

        viewModel.runBenchmark()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            "Expected pendingHighRamModel when fileSizeBytes implies >75% device RAM",
            "imported-large-bundle",
            viewModel.uiState.value.pendingHighRamModel?.id,
        )
        assertEquals(12_288L, viewModel.uiState.value.deviceTotalRamMb)
        assertTrue(container.benchmarkHistoryStore.reports.value.isEmpty())
        assertEquals(false, viewModel.uiState.value.isRunning)

        viewModel.dismissHighRamConfirmation()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(null, viewModel.uiState.value.pendingHighRamModel)
        assertTrue(container.benchmarkHistoryStore.reports.value.isEmpty())
    }

    @Test
    fun benchmarkRunsImmediatelyWithoutWarningForModelWithin75PercentRam() {
        seedInstalledModel(
            id = "qwen-2.5-coder-3b-int4",
            displayName = "Qwen 2.5 Coder 3B (INT4)",
            estimatedRamMb = 3200,
            tier = ModelTier.PRIMARY_MOBILE,
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_benchmark").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("benchmark_toggle_controls_button").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("run_benchmark_button").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithText("3/3 passed").fetchSemanticsNodes().isNotEmpty() &&
                    container.benchmarkHistoryStore.reports.value.isNotEmpty()
            }

            assertTrue(
                composeRule.onAllNodesWithText("High-RAM Warning").fetchSemanticsNodes().isEmpty(),
            )
            assertEquals(BenchmarkStatus.PASSED, container.benchmarkHistoryStore.reports.value.single().status)
        }
    }

    private fun seedInstalledModel(
        id: String,
        displayName: String,
        estimatedRamMb: Int?,
        tier: ModelTier = ModelTier.PRIMARY_MOBILE,
        fileSizeBytesOverride: Long? = null,
    ) {
        val modelFile = File(container.modelsDir, "$id.litertlm").apply {
            parentFile?.mkdirs()
            writeText("fake-litertlm-model-data")
        }
        runBlocking {
            container.installedModelsRepository.upsert(
                InstalledModelRecord(
                    id = id,
                    displayName = displayName,
                    filePath = modelFile.absolutePath,
                    fileSizeBytes = fileSizeBytesOverride ?: modelFile.length(),
                    sha256 = "0".repeat(64),
                    source = ModelSource.CATALOG_DOWNLOAD,
                    installedAtEpochMs = 1_700_000_000_000L,
                    estimatedRamMb = estimatedRamMb,
                    tier = tier,
                ),
            )
        }
    }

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
            this.token = token
        }
        override fun getToken(): String? = token
        override fun clearToken() {
            token = null
        }
        override fun hasToken(): Boolean = token != null
        override fun redactSecrets(text: String): String = text
    }

    private class EmptySafSource : SafStreamSource {
        override fun readMetadata(uri: Uri): SafSourceMetadata? = null
        override fun openInputStream(uri: Uri): InputStream = ByteArrayInputStream(ByteArray(0))
    }
}
