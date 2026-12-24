package com.cinchrt.app.ui

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.AppContainer
import com.cinchrt.app.AppContainerHolder
import com.cinchrt.app.MainActivity
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelSource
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdaptiveAppNavigationTest {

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
                defaultTokens = listOf("Hello", " from", " CinchRT", "."),
                ttftMs = 12L,
                perTokenDelayMs = 2L,
                peakMemoryMb = 1420L,
            ),
        )
        container = AppContainer.createForTesting(
            context = context,
            filesDir = filesDir,
            cacheDir = cacheDir,
            inferenceEngine = fakeEngine,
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
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun compactPhone_rendersSinglePaneNavigationAndSwitchesAllDestinations() {
        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("shell_compact").assertIsDisplayed()
            composeRule.onNodeWithTag("models_compact_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("models_slim_toolbar").assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText("CinchRT • Models").fetchSemanticsNodes().size,
            )
            assertEquals(
                0,
                composeRule.onAllNodesWithText("Device & Model Storage").fetchSemanticsNodes().size,
            )
            composeRule.onNodeWithText("Gemma 4 E2B IT (INT4)").assertIsDisplayed()
            composeRule.onAllNodesWithText("Recommended").onFirst().assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText("HF PAT Gated").fetchSemanticsNodes().size,
            )

            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_compact_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_slim_toolbar").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_telemetry_banner").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_model_pill").assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText("CinchRT • Chat").fetchSemanticsNodes().size,
            )

            composeRule.onNodeWithTag("nav_benchmark").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("benchmark_compact_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("benchmark_slim_toolbar").assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText("CinchRT • Benchmark").fetchSemanticsNodes().size,
            )
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("benchmark_controls_sheet").fetchSemanticsNodes().size,
            )
            composeRule.onNodeWithTag("benchmark_toggle_controls_button").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("benchmark_controls_sheet").assertIsDisplayed()
            composeRule.onNodeWithTag("run_benchmark_button").assertIsDisplayed()
            composeRule.onNodeWithText("Done").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_slim_toolbar").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_selector_pill").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_manage_button").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_files").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_editor").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_patch").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_runner").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_compact_layout").assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText("CinchRT • Workspace").fetchSemanticsNodes().size,
            )
            val toolbarBounds = composeRule.onNodeWithTag("workspace_slim_toolbar")
                .fetchSemanticsNode()
                .boundsInRoot
            val tabBounds = composeRule.onNodeWithTag("workspace_tab_files")
                .fetchSemanticsNode()
                .boundsInRoot
            assertTrue(
                "Sub-tabs must sit immediately below workspace_slim_toolbar",
                tabBounds.top >= toolbarBounds.bottom - 1f &&
                    (tabBounds.top - toolbarBounds.bottom) < 24f,
            )
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("workspace_manage_sheet").fetchSemanticsNodes().size,
            )
            composeRule.onNodeWithTag("workspace_manage_button").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_health_banner").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_open_saf_button").assertIsDisplayed()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w840dp-h900dp")
    fun expandedFoldable_rendersDualPaneLayoutsAcrossAllDestinations() {
        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("shell_expanded").assertIsDisplayed()
            composeRule.onNodeWithTag("models_expanded_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("models_slim_toolbar").assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText("CinchRT • Models").fetchSemanticsNodes().size,
            )
            assertEquals(
                0,
                composeRule.onAllNodesWithText("Device & Model Storage").fetchSemanticsNodes().size,
            )
            composeRule.onNodeWithText("Curated Coding Catalog").assertIsDisplayed()
            composeRule.onAllNodesWithText("Recommended").onFirst().assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText("HF PAT Gated").fetchSemanticsNodes().size,
            )

            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_expanded_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_slim_toolbar").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_telemetry_banner").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_composer_input").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_model_pill").assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText("CinchRT • Chat").fetchSemanticsNodes().size,
            )
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("chat_runtime_inspector").fetchSemanticsNodes().size,
            )
            composeRule.onNodeWithTag("chat_toggle_config_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_runtime_inspector").assertIsDisplayed()
            composeRule.onNodeWithText("Runtime Config").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_model_pill").performClick()
            composeRule.waitForIdle()
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("chat_runtime_inspector").fetchSemanticsNodes().size,
            )

            composeRule.onNodeWithTag("nav_benchmark").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("benchmark_expanded_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("benchmark_slim_toolbar").assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText("CinchRT • Benchmark").fetchSemanticsNodes().size,
            )
            composeRule.onNodeWithText("Side-by-Side Comparison").assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("benchmark_controls_drawer").fetchSemanticsNodes().size,
            )
            composeRule.onNodeWithTag("benchmark_toggle_controls_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("benchmark_controls_drawer").assertIsDisplayed()
            composeRule.onNodeWithText("Hardware Benchmark Runner").assertIsDisplayed()
            composeRule.onNodeWithTag("benchmark_toggle_controls_button").performClick()
            composeRule.waitForIdle()
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("benchmark_controls_drawer").fetchSemanticsNodes().size,
            )

            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_expanded_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_slim_toolbar").assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText("CinchRT • Workspace").fetchSemanticsNodes().size,
            )
            composeRule.onNodeWithTag("workspace_tab_files").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_patch").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_runner").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_manage_button").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_health_banner").assertIsDisplayed()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun chatConversationAndActiveDestinationSurviveActivityRecreation() {
        val modelFile = File(container.modelsDir, "qwen-2.5-coder-3b-int4.litertlm").apply {
            parentFile?.mkdirs()
            writeText("fake-litertlm")
        }
        runBlocking {
            container.installedModelsRepository.upsert(
                InstalledModelRecord(
                    id = "qwen-2.5-coder-3b-int4",
                    displayName = "Qwen 2.5 Coder 3B (INT4)",
                    filePath = modelFile.absolutePath,
                    fileSizeBytes = 1024L,
                    sha256 = "0".repeat(64),
                    source = ModelSource.CATALOG_DOWNLOAD,
                    installedAtEpochMs = 1_700_000_000_000L,
                    estimatedRamMb = 3200,
                ),
            )
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("chat_empty_load_model_button").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("GPU", substring = true).fetchSemanticsNodes().isNotEmpty()
            }

            composeRule.onNodeWithTag("chat_composer_input").performTextInput("Explain tailrec")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Hello from CinchRT.").fetchSemanticsNodes().isNotEmpty()
            }

            // Simulate configuration/posture change via Activity recreation.
            scenario.recreate()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("chat_slim_toolbar").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_telemetry_banner").assertIsDisplayed()
            composeRule.onAllNodesWithText("GPU", substring = true).onFirst().assertIsDisplayed()
            composeRule.onNodeWithText("Explain tailrec").assertIsDisplayed()
            composeRule.onNodeWithText("Hello from CinchRT.").assertIsDisplayed()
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
