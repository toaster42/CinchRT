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
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.cinchrt.app.runtime.GpuAcceleratorSetupController
import com.cinchrt.app.runtime.GpuAcceleratorSetupState
import com.cinchrt.app.ui.models.formatBytes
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
        composeRule.onNodeWithTag("models_slim_toolbar").assertIsDisplayed()
        composeRule.onNodeWithTag("saf_import_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            container.installedModelsRepository.models.value.isNotEmpty()
        }
        assertEquals(1, container.installedModelsRepository.models.value.size)

        // 2. Chat tab: inspector collapsed by default; open via model pill, load model, and stream response.
        composeRule.onNodeWithTag("nav_chat").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_expanded_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_slim_toolbar").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithTag("chat_runtime_inspector")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithTag("chat_model_pill").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_runtime_inspector").assertIsDisplayed()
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

        // 3. ToolsManagementModal: open from Chat inspector & inspect Built-in, MCP, Custom Tools tabs.
        composeRule.onNodeWithTag("chat_open_tools_button").performScrollTo().performClick()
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

        // 4. Benchmark tab: verify slim toolbar, closed-by-default drawer, KPI grid, Copy JSON & Save JSON.
        composeRule.onNodeWithTag("nav_benchmark").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("benchmark_expanded_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("benchmark_slim_toolbar").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithTag("benchmark_controls_drawer")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithTag("benchmark_kpi_grid").assertIsDisplayed()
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

        // 5. Workspace tab: verify slim toolbar, manage sheet, open local directory, open editor, run host shell command.
        composeRule.onNodeWithTag("nav_workspace").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_expanded_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_slim_toolbar").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_selector_pill").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_manage_button").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Termux Not Installed").fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithTag("workspace_manage_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()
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

    @Test
    fun desktopRoot_dxcBannerFlow_rendersMissingProgressReadyAndHidesWhenNotApplicable() {
        val dxcConfigDir = tempFolder.newFolder("dxc-ui-config")
        val dxcCacheDir = tempFolder.newFolder("dxc-ui-cache")
        val dxcController = TestGpuAcceleratorSetupController(
            initialState = GpuAcceleratorSetupState.Missing(estimatedDownloadMb = 31),
        )
        val dxcContainer = DesktopAppContainer.createForTesting(
            appConfigDir = dxcConfigDir,
            cacheDir = dxcCacheDir,
            inferenceEngine = fakeEngine,
            connectivityProvider = NetworkConnectivityProvider { true },
            mainDispatcher = Dispatchers.Unconfined,
            gpuAcceleratorSetupController = dxcController,
        )

        try {
            val dxcViewModels = dxcContainer.viewModelFactory.createAll()
            launchDesktopRoot(dxcViewModels)
            composeRule.waitForIdle()

            // Models tab: Missing -> click download -> Downloading/Cancel -> Ready
            composeRule.onNodeWithTag("models_expanded_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("gpu_dxc_setup_banner").assertIsDisplayed()
            composeRule.onNodeWithTag("gpu_dxc_download_button").assertIsDisplayed()
            composeRule.onNodeWithTag("gpu_dxc_download_button").performClick()
            assertEquals(1, dxcController.startDownloadCalls)

            val bytesDone = 8L * 1024L * 1024L
            val totalBytes = 32L * 1024L * 1024L
            dxcController.setState(GpuAcceleratorSetupState.Downloading(bytesDone, totalBytes))
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("gpu_dxc_setup_banner").assertIsDisplayed()
            composeRule.onNodeWithText(
                "${formatBytes(bytesDone)} / ${formatBytes(totalBytes)}",
                substring = true,
            ).assertIsDisplayed()
            composeRule.onNodeWithTag("gpu_dxc_cancel_button").assertIsDisplayed()
            composeRule.onNodeWithTag("gpu_dxc_cancel_button").performClick()
            assertEquals(1, dxcController.cancelDownloadCalls)

            val readyDir = File(dxcConfigDir, "native/windows-x64").absolutePath
            dxcController.setState(GpuAcceleratorSetupState.Ready(readyDir))
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Windows GPU Ready").assertIsDisplayed()

            // Navigate to Chat tab: Ready banner is hidden on Chat (stays visible on Models).
            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_expanded_layout").assertIsDisplayed()
            assertTrue(
                composeRule.onAllNodesWithTag("gpu_dxc_setup_banner")
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )

            // Actionable Missing / Error states DO appear on Chat.
            dxcController.setState(GpuAcceleratorSetupState.Missing(estimatedDownloadMb = 31))
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("gpu_dxc_setup_banner").assertIsDisplayed()
            composeRule.onNodeWithTag("gpu_dxc_download_button").assertIsDisplayed()

            // NotApplicable: banner disappears from both Chat and Models
            dxcController.setState(GpuAcceleratorSetupState.NotApplicable)
            composeRule.waitForIdle()
            assertTrue(
                composeRule.onAllNodesWithTag("gpu_dxc_setup_banner")
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )

            composeRule.onNodeWithTag("nav_models").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("models_expanded_layout").assertIsDisplayed()
            assertTrue(
                composeRule.onAllNodesWithTag("gpu_dxc_setup_banner")
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )
        } finally {
            runBlocking { dxcContainer.shutdown() }
        }
    }

    @Test
    fun desktopRoot_copyPolish_displaysLocalFileImportAndLocalFolderWithoutAndroidTerms() {
        val importModelFile = File(tempFolder.root, "desktop-copy-polish.litertlm").apply {
            writeText("fake-desktop-litertlm-model-payload")
        }
        val projectDir = tempFolder.newFolder("desktop-copy-project").apply {
            File(this, "main.kt").writeText("fun main() = Unit")
        }

        nextOpenFile = importModelFile.absolutePath to importModelFile.name
        nextDirectory = projectDir.absolutePath to projectDir.name

        launchDesktopRoot(viewModels)
        composeRule.waitForIdle()

        // Models tab: import local model -> "Local File Import" shown, no "Local SAF Import"
        composeRule.onNodeWithTag("saf_import_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            container.installedModelsRepository.models.value.isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Local File Import", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("Local SAF Import", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Workspace tab: open local folder -> "Local Folder" shown, no "TERMUX_POSIX"
        composeRule.onNodeWithTag("nav_workspace").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_manage_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_open_saf_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            container.workspacesRepository.activeWorkspace.value != null
        }
        if (composeRule.onAllNodesWithTag("workspace_manage_sheet").fetchSemanticsNodes().isEmpty()) {
            composeRule.onNodeWithTag("workspace_manage_button").performClick()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()
        composeRule.onNodeWithText("Local Folder").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("TERMUX_POSIX", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    private fun launchDesktopRoot(targetViewModels: DesktopViewModels) {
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
                        viewModels = targetViewModels,
                        platformUiActions = platformUiActions,
                    )
                }
            }
        }
    }

    private class TestGpuAcceleratorSetupController(
        initialState: GpuAcceleratorSetupState,
    ) : GpuAcceleratorSetupController {
        private val _state = MutableStateFlow(initialState)
        override val state: StateFlow<GpuAcceleratorSetupState> = _state.asStateFlow()

        var startDownloadCalls: Int = 0
            private set
        var cancelDownloadCalls: Int = 0
            private set

        fun setState(newState: GpuAcceleratorSetupState) {
            _state.value = newState
        }

        override fun refreshStatus() = Unit

        override fun startDownload() {
            startDownloadCalls += 1
        }

        override fun cancelDownload() {
            cancelDownloadCalls += 1
        }
    }
}
