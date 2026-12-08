package com.cinchrt.desktop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.cinchrt.desktop.CinchRtDesktopRoot
import com.cinchrt.desktop.DesktopAppContainer
import com.cinchrt.desktop.DesktopPlatformUiActions
import com.cinchrt.desktop.DesktopViewModels
import com.cinchrt.desktop.execution.DesktopExecutionDefaults
import com.cinchrt.shared.benchmark.BenchmarkReport
import com.cinchrt.shared.benchmark.BenchmarkStatus
import com.cinchrt.shared.benchmark.BenchmarkSummary
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.web.NetworkConnectivityProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopAppUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var configDir: File
    private lateinit var cacheDir: File
    private lateinit var fakeEngine: FakeInferenceEngine
    private lateinit var container: DesktopAppContainer
    private lateinit var viewModels: DesktopViewModels

    private var nextOpenFile: Pair<String?, String?> = null to null
    private var nextCreateFile: String? = null
    private var nextDirectory: Pair<String?, String?> = null to null
    private val copiedTexts = mutableListOf<String>()
    private lateinit var platformUiActions: DesktopPlatformUiActions

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        configDir = tempFolder.newFolder("ui-config")
        cacheDir = tempFolder.newFolder("ui-cache")
        fakeEngine = FakeInferenceEngine(
            FakeInferenceConfig(
                defaultTokens = listOf("Hello", " from", " Desktop", "!"),
                ttftMs = 0L,
                perTokenDelayMs = 0L,
            ),
        )
        container = DesktopAppContainer.createForTesting(
            appConfigDir = configDir,
            cacheDir = cacheDir,
            inferenceEngine = fakeEngine,
            connectivityProvider = NetworkConnectivityProvider { true },
            mainDispatcher = Dispatchers.Unconfined,
        )
        viewModels = container.viewModelFactory.createAll()
        platformUiActions = DesktopPlatformUiActions(
            clipboardWriter = { copiedTexts += it },
            urlOpener = { true },
            openFilePrompt = { nextOpenFile },
            createFilePrompt = { _, _ -> nextCreateFile },
            directoryPrompt = { nextDirectory },
            uiInvoker = { it() },
        )
    }

    @After
    fun tearDown() {
        runBlocking { container.shutdown() }
        Dispatchers.resetMain()
    }

    @Test
    fun desktopRoot_navigatesAcrossAllTabsStreamsChatOpensWorkspaceEditorRunsShellAndShutsDownCleanly() {
        val importModelFile = File(tempFolder.root, "desktop-demo.litertlm").apply {
            writeText("fake-desktop-litertlm-model-payload")
        }
        val projectDir = tempFolder.newFolder("desktop-project")
        File(projectDir, "README.md").writeText("# Desktop CinchRT")
        File(projectDir, "hello.kt").writeText("fun greet() = \"hi\"")

        val exportReportFile = File(cacheDir, "desktop-benchmark-export.json")
        runBlocking {
            container.benchmarkHistoryStore.saveReport(
                BenchmarkReport(
                    schemaVersion = 1,
                    runId = "run-desktop-container-1",
                    timestampUtc = "2026-12-08T00:00:00Z",
                    deviceModel = container.deviceModelName,
                    deviceTotalRamMb = 16_384L,
                    modelId = "desktop-demo",
                    requestedBackend = HardwareBackend.CPU,
                    status = BenchmarkStatus.PASSED,
                    summary = BenchmarkSummary(
                        promptCount = 3,
                        avgTtftMs = 15.0,
                        avgPrefillTokensPerSec = 150.0,
                        avgDecodeTokensPerSec = 42.0,
                        totalDurationMs = 300L,
                        peakMemoryMb = 1024L,
                        activeBackend = HardwareBackend.CPU,
                        toolProbePassedCount = 3,
                        toolProbeTotalCount = 3,
                    ),
                ),
            )
        }

        nextOpenFile = importModelFile.absolutePath to importModelFile.name
        nextDirectory = projectDir.absolutePath to projectDir.name
        nextCreateFile = exportReportFile.absolutePath

        composeRule.setContent {
            val windowInfo = object : WindowInfo {
                override val isWindowFocused: Boolean = true
                override val containerSize: IntSize = IntSize(1280, 840)
            }
            CompositionLocalProvider(
                LocalDensity provides Density(1f),
                LocalWindowInfo provides windowInfo,
            ) {
                Box(modifier = Modifier.size(1280.dp, 840.dp)) {
                    CinchRtDesktopRoot(
                        viewModels = viewModels,
                        platformUiActions = platformUiActions,
                    )
                }
            }
        }

        composeRule.waitForIdle()

        // 1. Models tab: verify desktop layout & import local .litertlm model via DesktopPlatformUiActions.
        composeRule.onNodeWithTag("shell_expanded").assertIsDisplayed()
        composeRule.onNodeWithTag("models_expanded_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("saf_import_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            container.installedModelsRepository.models.value.isNotEmpty()
        }
        assertEquals(1, container.installedModelsRepository.models.value.size)

        // 2. Chat tab: load model and stream a response using FakeInferenceEngine.
        composeRule.onNodeWithTag("nav_chat").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_expanded_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_load_model_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            fakeEngine.activeBackend != null
        }

        composeRule.onNodeWithTag("chat_composer_input").performTextInput("Hello desktop")
        composeRule.onNodeWithTag("chat_send_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Hello from Desktop!", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Hello from Desktop!", substring = true).assertIsDisplayed()

        // 3. ToolsManagementModal: open from Chat & inspect Built-in, MCP, Custom Tools tabs.
        composeRule.onNodeWithTag("chat_open_tools_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tools_modal").assertIsDisplayed()
        composeRule.onNodeWithTag("tools_tab_mcp").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("mcp_add_server_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Local Stdio").assertIsDisplayed()
        composeRule.onNodeWithTag("tools_tab_custom").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Author Custom Tools").assertIsDisplayed()
        composeRule.onNodeWithTag("tools_modal_close_button").performClick()
        composeRule.waitForIdle()

        // 4. Benchmark tab: verify Desktop Copy JSON & Save JSON via DesktopDocumentOutputWriter.
        composeRule.onNodeWithTag("nav_benchmark").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("benchmark_expanded_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("export_share_json_button").performScrollTo()
        composeRule.onNodeWithTag("export_share_json_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            copiedTexts.any { it.contains("run-desktop-container-1") }
        }
        composeRule.onNodeWithTag("export_save_saf_button").performScrollTo()
        composeRule.onNodeWithTag("export_save_saf_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            exportReportFile.exists() && exportReportFile.length() > 0L
        }
        assertTrue(exportReportFile.readText().contains("run-desktop-container-1"))

        // 5. Workspace tab: verify no Termux Android banner, open local directory, open editor, run host shell command.
        composeRule.onNodeWithTag("nav_workspace").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_expanded_layout").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Termux Not Installed").fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithTag("workspace_open_saf_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("hello.kt").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("hello.kt").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("fun greet()", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("workspace_viewer_open_in_editor_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_pane").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_text_field").assertIsDisplayed()

        composeRule.onNodeWithTag("workspace_tab_runner").performClick()
        composeRule.waitForIdle()
        val echoCmd = if (DesktopExecutionDefaults.isWindows()) "echo desktop-shell-ok" else "echo desktop-shell-ok"
        composeRule.onNodeWithTag("workspace_command_input").performTextInput(echoCmd)
        composeRule.onNodeWithTag("workspace_run_command_button").performClick()
        val shellOutputMatcher = hasText("desktop-shell-ok", substring = true) and
            !hasSetTextAction() and
            !hasText("echo ", substring = true)
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodes(shellOutputMatcher)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(shellOutputMatcher).assertIsDisplayed()

        // 6. Clean shutdown unloads FakeInferenceEngine and cancels appScope.
        runBlocking { container.shutdown() }
        assertNull(fakeEngine.activeBackend)
        assertFalse(container.appScope.isActive)
    }
}
