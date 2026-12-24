package com.cinchrt.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.cinchrt.app.mcp.McpServersRepository
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.models.ModelDownloadController
import com.cinchrt.app.models.ModelExportResult
import com.cinchrt.app.models.ModelFileTransfer
import com.cinchrt.app.models.ModelStorageUsage
import com.cinchrt.app.models.SecretTokenValidator
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.storage.BenchmarkHistoryStore
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.app.tools.CustomToolsRepository
import com.cinchrt.app.tools.DynamicToolRegistryManager
import com.cinchrt.app.tools.ToolSecretStore
import com.cinchrt.app.ui.benchmark.BenchmarkViewModel
import com.cinchrt.app.ui.chat.ChatViewModel
import com.cinchrt.app.ui.models.ModelsViewModel
import com.cinchrt.app.ui.models.formatBytes
import com.cinchrt.app.ui.navigation.CinchRtApp
import com.cinchrt.app.ui.platform.LocalPlatformUiActions
import com.cinchrt.app.ui.platform.PlatformUiActions
import com.cinchrt.app.ui.theme.CinchRtTheme
import com.cinchrt.app.ui.tools.ToolsManagementViewModel
import com.cinchrt.app.ui.workspace.WorkspaceViewModel
import com.cinchrt.app.web.WebSearchTokenStore
import com.cinchrt.app.workspace.CommandHistoryStore
import com.cinchrt.app.workspace.DocumentOutputWriter
import com.cinchrt.app.workspace.GitTokenStore
import com.cinchrt.app.workspace.WorkspaceFileSystemResolver
import com.cinchrt.app.workspace.WorkspaceFolderBridge
import com.cinchrt.app.workspace.WorkspacesRepository
import com.cinchrt.shared.benchmark.BenchmarkReport
import com.cinchrt.shared.benchmark.BenchmarkRunner
import com.cinchrt.shared.benchmark.BenchmarkStatus
import com.cinchrt.shared.benchmark.BenchmarkSummary
import com.cinchrt.shared.catalog.CatalogLoader
import com.cinchrt.shared.chat.ChatSessionController
import com.cinchrt.shared.customtools.CustomShellExecutor
import com.cinchrt.shared.customtools.CustomToolBackend
import com.cinchrt.shared.customtools.CustomToolDefinition
import com.cinchrt.shared.customtools.CustomWebhookExecutor
import com.cinchrt.shared.customtools.CustomWebhookResponse
import com.cinchrt.shared.customtools.RenderedShellCommand
import com.cinchrt.shared.customtools.RenderedWebhookRequest
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.git.GitWorkflowService
import com.cinchrt.shared.mcp.McpClientTransport
import com.cinchrt.shared.mcp.McpDiscoveredTool
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpToolCallOutput
import com.cinchrt.shared.model.DownloadProgress
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelCatalogEntry
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.model.RamCompatibilityClassifier
import com.cinchrt.shared.tools.CoreCodingTools
import com.cinchrt.shared.tools.ToolRegistry
import com.cinchrt.shared.web.NetworkConnectivityProvider
import com.cinchrt.shared.workspace.JvmLocalWorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ComposeAppDesktopUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var tempRoot: File
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var appScope: CoroutineScope
    private lateinit var testActions: RecordingDesktopPlatformUiActions
    private lateinit var harness: DesktopUiTestHarness

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        tempRoot = Files.createTempDirectory("cinchrt-composeapp-desktop-test").toFile()
        filesDir = File(tempRoot, "files").apply { mkdirs() }
        cacheDir = File(tempRoot, "cache").apply { mkdirs() }
        appScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        testActions = RecordingDesktopPlatformUiActions()
        harness = DesktopUiTestHarness(
            filesDir = filesDir,
            cacheDir = cacheDir,
            scope = appScope,
        )
    }

    @After
    fun tearDown() {
        appScope.cancel()
        Dispatchers.resetMain()
        tempRoot.deleteRecursively()
    }

    @Test
    fun expandedDesktopLayout_rendersAllFourDestinationsAndToolsModal() {
        composeRule.setContent {
            DesktopTestHost(
                widthDp = 1280,
                heightDp = 800,
                platformUiActions = testActions,
            ) {
                CinchRtApp(
                    modelsViewModel = harness.modelsViewModel,
                    chatViewModel = harness.chatViewModel,
                    benchmarkViewModel = harness.benchmarkViewModel,
                    workspaceViewModel = harness.workspaceViewModel,
                    toolsManagementViewModel = harness.toolsManagementViewModel,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("shell_expanded").assertIsDisplayed()
        composeRule.onNodeWithTag("models_expanded_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("models_slim_toolbar").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("CinchRT • Models")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithText("Device & Model Storage")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithText("Curated Coding Catalog").assertIsDisplayed()

        // Switch to Chat: global top bar hidden, slim toolbar shown, inspector collapsed by default
        composeRule.onNodeWithTag("nav_chat").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_expanded_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_slim_toolbar").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_telemetry_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_composer_input").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_model_pill").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithTag("chat_runtime_inspector")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithText("CinchRT • Chat")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Open inspector via composer model pill, verify Workspace stays visible, toggle closed via pill, then reopen
        composeRule.onNodeWithTag("chat_model_pill").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_runtime_inspector").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_workspace_badge").assertIsDisplayed()
        composeRule.onNodeWithText("Runtime Config").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_model_pill").performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithTag("chat_runtime_inspector")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithTag("chat_toggle_config_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_runtime_inspector").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_open_tools_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("tools_modal").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("tools_modal").assertIsDisplayed()
        composeRule.onNodeWithTag("tools_modal_expanded").assertIsDisplayed()

        composeRule.onNodeWithTag("tools_tab_mcp").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("mcp_add_server_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("mcp_transport_TERMUX_STDIO").assertIsDisplayed()
        composeRule.onNodeWithText("Local Stdio").assertIsDisplayed()

        composeRule.onNodeWithTag("tools_tab_custom").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Author Custom Tools").assertIsDisplayed()

        composeRule.onNodeWithTag("tools_tab_builtin").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tools_modal_close_button").performClick()
        composeRule.waitForIdle()

        // Switch to Benchmark: global top bar hidden, slim toolbar shown, controls drawer closed by default
        composeRule.onNodeWithTag("nav_benchmark").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("benchmark_expanded_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("benchmark_slim_toolbar").assertIsDisplayed()
        composeRule.onNodeWithText("Side-by-Side Comparison").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("CinchRT • Benchmark")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithTag("benchmark_controls_drawer")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithTag("benchmark_toggle_controls_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("benchmark_controls_drawer").assertIsDisplayed()
        composeRule.onNodeWithText("Hardware Benchmark Runner").assertIsDisplayed()
        composeRule.onNodeWithTag("run_benchmark_button").assertIsDisplayed()

        // Switch to Workspace (Desktop mode hides Termux banner and keeps Manage/Setup in sheet)
        composeRule.onNodeWithTag("nav_workspace").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_expanded_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_slim_toolbar").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_selector_pill").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_manage_button").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("CinchRT • Workspace")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(composeRule.onAllNodesWithText("Termux Not Installed").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithTag("workspace_tab_files").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_tab_patch").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_tab_runner").assertIsDisplayed()
        composeRule.onNodeWithText("Shell Runner").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithTag("workspace_manage_sheet")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithTag("workspace_manage_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_open_saf_button").assertIsDisplayed()
        composeRule.onNodeWithText("Open Local Folder").assertIsDisplayed()
    }

    @Test
    fun compactLayout_rendersSinglePaneAndSwitchesAllFourDestinations() {
        composeRule.setContent {
            DesktopTestHost(
                widthDp = 412,
                heightDp = 915,
                platformUiActions = testActions,
            ) {
                CinchRtApp(
                    modelsViewModel = harness.modelsViewModel,
                    chatViewModel = harness.chatViewModel,
                    benchmarkViewModel = harness.benchmarkViewModel,
                    workspaceViewModel = harness.workspaceViewModel,
                    toolsManagementViewModel = harness.toolsManagementViewModel,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("shell_compact").assertIsDisplayed()
        composeRule.onNodeWithTag("models_compact_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("models_slim_toolbar").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("Device & Model Storage")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithText("CinchRT • Models")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        composeRule.onNodeWithTag("nav_chat").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_compact_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_slim_toolbar").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_telemetry_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_model_pill").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_composer_input").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_send_button").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("CinchRT • Chat")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        composeRule.onNodeWithTag("nav_benchmark").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("benchmark_compact_layout").assertIsDisplayed()
        composeRule.onNodeWithTag("benchmark_slim_toolbar").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("CinchRT • Benchmark")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithTag("benchmark_controls_sheet")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithTag("benchmark_toggle_controls_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("benchmark_controls_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("run_benchmark_button").assertIsDisplayed()
        composeRule.onNodeWithText("Done").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("nav_workspace").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_slim_toolbar").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_selector_pill").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_manage_button").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_tab_files").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_compact_layout").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("CinchRT • Workspace")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithTag("workspace_manage_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("workspace_open_saf_button").assertIsDisplayed()
        composeRule.onNodeWithText("Open Local Folder").assertIsDisplayed()
    }

    @Test
    fun platformUiActions_pickerCallbacksRouteToViewModelsWithoutAndroidDependencies() {
        val sampleFile = File(tempRoot, "demo-model.litertlm").apply {
            writeText("fake-litertlm-payload")
        }
        val workspaceDir = File(tempRoot, "sample-project").apply { mkdirs() }
        File(workspaceDir, "README.md").writeText("# Desktop Demo")

        testActions.nextOpenFile = sampleFile.absolutePath to sampleFile.name
        testActions.nextDirectory = workspaceDir.absolutePath to workspaceDir.name

        composeRule.setContent {
            DesktopTestHost(
                widthDp = 1280,
                heightDp = 800,
                platformUiActions = testActions,
            ) {
                CinchRtApp(
                    modelsViewModel = harness.modelsViewModel,
                    chatViewModel = harness.chatViewModel,
                    benchmarkViewModel = harness.benchmarkViewModel,
                    workspaceViewModel = harness.workspaceViewModel,
                    toolsManagementViewModel = harness.toolsManagementViewModel,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("saf_import_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, harness.installedModelsRepository.models.value.size)
        composeRule.onNodeWithText("Local File Import", substring = true).assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("Local SAF Import", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        composeRule.onNodeWithTag("nav_workspace").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_manage_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_open_saf_button").performClick()
        composeRule.waitForIdle()
        assertEquals(
            workspaceDir.absolutePath,
            harness.workspacesRepository.activeWorkspace.value?.termuxPath,
        )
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

    @Test
    fun benchmarkDesktopActions_copyJsonAndSaveViaDocumentOutputWriter() {
        val report = BenchmarkReport(
            schemaVersion = 1,
            runId = "run-desktop-ui-1",
            timestampUtc = "2026-12-08T00:00:00Z",
            deviceModel = "Desktop JVM (Test)",
            deviceTotalRamMb = 16_384L,
            modelId = "gemma-4-e2b-it-int4",
            requestedBackend = HardwareBackend.CPU,
            status = BenchmarkStatus.PASSED,
            summary = BenchmarkSummary(
                promptCount = 3,
                avgTtftMs = 18.5,
                avgPrefillTokensPerSec = 120.0,
                avgDecodeTokensPerSec = 32.5,
                totalDurationMs = 450L,
                peakMemoryMb = 1400L,
                activeBackend = HardwareBackend.CPU,
                toolProbePassedCount = 3,
                toolProbeTotalCount = 3,
            ),
        )
        runBlocking {
            harness.benchmarkHistoryStore.saveReport(report)
        }
        val exportOutFile = File(cacheDir, "desktop-exported-report.json")
        testActions.nextCreateFile = exportOutFile.absolutePath

        // Verify cross-module public helpers & methods remain accessible.
        assertTrue(formatBytes(1024L).endsWith("KB"))
        val dummyModel = InstalledModelRecord(
            id = "dummy",
            displayName = "Dummy",
            filePath = exportOutFile.absolutePath,
            fileSizeBytes = 1024L,
            sha256 = "abc",
            source = ModelSource.LOCAL_IMPORT,
            installedAtEpochMs = 1L,
        )
        harness.chatViewModel.requiresHighRamConfirmation(dummyModel, 16_384L)
        harness.benchmarkViewModel.requiresHighRamConfirmation(dummyModel, 16_384L)

        composeRule.setContent {
            DesktopTestHost(
                widthDp = 1280,
                heightDp = 800,
                platformUiActions = testActions,
            ) {
                CinchRtApp(
                    modelsViewModel = harness.modelsViewModel,
                    chatViewModel = harness.chatViewModel,
                    benchmarkViewModel = harness.benchmarkViewModel,
                    workspaceViewModel = harness.workspaceViewModel,
                    toolsManagementViewModel = harness.toolsManagementViewModel,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_benchmark").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("benchmark_kpi_grid").assertIsDisplayed()
        composeRule.onNodeWithText("Latest Result • gemma-4-e2b-it-int4").assertIsDisplayed()

        // Seeding a matching installed model replaces the raw modelId with friendly displayName.
        runBlocking {
            harness.installedModelsRepository.upsert(
                InstalledModelRecord(
                    id = "gemma-4-e2b-it-int4",
                    displayName = "Gemma 4 E2B Desktop Friendly",
                    filePath = exportOutFile.absolutePath,
                    fileSizeBytes = 1024L,
                    sha256 = "abc",
                    source = ModelSource.LOCAL_IMPORT,
                    installedAtEpochMs = 2L,
                ),
            )
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Latest Result • Gemma 4 E2B Desktop Friendly")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithText("Latest Result • Gemma 4 E2B Desktop Friendly").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("gemma-4-e2b-it-int4", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        composeRule.onNodeWithTag("export_share_json_button").performScrollTo()
        composeRule.onNodeWithText("Copy JSON").assertIsDisplayed()
        composeRule.onNodeWithTag("export_share_json_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            testActions.copiedEntries.any { it.second.contains("run-desktop-ui-1") }
        }

        composeRule.onNodeWithTag("export_save_saf_button").performScrollTo()
        composeRule.onNodeWithText("Save JSON").assertIsDisplayed()
        composeRule.onNodeWithTag("export_save_saf_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            exportOutFile.exists() &&
                exportOutFile.length() > 0L &&
                composeRule.onAllNodesWithText("Saved JSON report (run-desktop-ui-1).")
                    .fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(exportOutFile.readText().contains("run-desktop-ui-1"))
        composeRule.onNodeWithText("Saved JSON report (run-desktop-ui-1).").assertIsDisplayed()
    }
}

@Composable
private fun DesktopTestHost(
    widthDp: Int,
    heightDp: Int,
    platformUiActions: PlatformUiActions,
    content: @Composable () -> Unit,
) {
    val windowInfo = object : WindowInfo {
        override val isWindowFocused: Boolean = true
        override val containerSize: IntSize = IntSize(widthDp, heightDp)
    }
    CompositionLocalProvider(
        LocalDensity provides Density(1f),
        LocalWindowInfo provides windowInfo,
        LocalPlatformUiActions provides platformUiActions,
    ) {
        CinchRtTheme {
            Box(modifier = Modifier.size(widthDp.dp, heightDp.dp)) {
                content()
            }
        }
    }
}

private class RecordingDesktopPlatformUiActions : PlatformUiActions {
    var nextOpenFile: Pair<String?, String?> = null to null
    var nextCreateFile: String? = null
    var nextDirectory: Pair<String?, String?> = null to null
    val copiedEntries = mutableListOf<Pair<String, String>>()

    override fun copyToClipboard(label: String, text: String) {
        copiedEntries += label to text
    }

    override fun openExternalUrl(url: String): Boolean = false

    override fun shareFile(
        filePath: String,
        mimeType: String,
        subject: String,
        chooserTitle: String,
    ): Result<Unit> = Result.failure(UnsupportedOperationException("Desktop share unsupported"))

    override val supportsTermuxSetup: Boolean = false
    override val supportsBenchmarkShare: Boolean = false

    @Composable
    override fun rememberOpenFilePicker(
        onResult: (sourceRef: String?, displayName: String?) -> Unit,
    ): () -> Unit = {
        onResult(nextOpenFile.first, nextOpenFile.second)
    }

    @Composable
    override fun rememberCreateFilePicker(
        mimeType: String,
        onResult: (destinationRef: String?) -> Unit,
    ): (suggestedFileName: String) -> Unit = {
        onResult(nextCreateFile)
    }

    @Composable
    override fun rememberDirectoryPicker(
        onResult: (folderRef: String?, displayName: String?) -> Unit,
    ): () -> Unit = {
        onResult(nextDirectory.first, nextDirectory.second)
    }

    @Composable
    override fun rememberPermissionRequester(
        onResult: (granted: Boolean) -> Unit,
    ): (permission: String) -> Unit = {
        onResult(true)
    }
}

private class DesktopUiTestHarness(
    filesDir: File,
    cacheDir: File,
    scope: CoroutineScope,
) {
    val installedModelsRepository = InstalledModelsRepository(filesDir)
    val benchmarkHistoryStore = BenchmarkHistoryStore(filesDir)
    val workspacesRepository = WorkspacesRepository(filesDir)
    val mcpServersRepository = McpServersRepository(filesDir)
    val customToolsRepository = CustomToolsRepository(filesDir)

    private val memoryMonitor = object : DeviceMemoryMonitor {
        override fun deviceTotalRamMb(): Long = 16_384L
        override fun deviceAvailableRamMb(): Long = 8_192L
        override fun currentProcessMemoryMb(): Long = 256L
    }

    private val hfTokenStore = object : HfTokenStore {
        private var token: String? = null
        override fun saveToken(token: String) {
            this.token = SecretTokenValidator.normalizeOrNull(token)
        }
        override fun getToken(): String? = token
        override fun clearToken() { token = null }
        override fun hasToken(): Boolean = token != null
        override fun redactSecrets(text: String): String =
            SecretTokenValidator.redactSecrets(text, listOfNotNull(token))
    }

    private val gitTokenStore = object : GitTokenStore {
        private var token: String? = null
        override fun saveToken(token: String) {
            this.token = SecretTokenValidator.normalizeOrNull(token)
        }
        override fun getToken(): String? = token
        override fun clearToken() { token = null }
        override fun hasToken(): Boolean = token != null
        override fun redactSecrets(text: String): String =
            SecretTokenValidator.redactSecrets(text, listOfNotNull(token))
    }

    private val webSearchTokenStore = object : WebSearchTokenStore {
        private var token: String? = null
        override fun saveToken(token: String) {
            this.token = SecretTokenValidator.normalizeOrNull(token)
        }
        override fun getToken(): String? = token
        override fun clearToken() { token = null }
        override fun hasToken(): Boolean = token != null
        override fun redactSecrets(text: String): String =
            SecretTokenValidator.redactSecrets(text, listOfNotNull(token))
    }

    private val toolSecretStore = object : ToolSecretStore {
        private val secrets = mutableMapOf<String, String>()
        override fun saveSecret(secretId: String, value: String) {
            secrets[secretId] = SecretTokenValidator.normalizeOrNull(value)
                ?: error("Blank secret")
        }
        override fun getSecret(secretId: String): String? = secrets[secretId]
        override fun clearSecret(secretId: String) { secrets.remove(secretId) }
        override fun hasSecret(secretId: String): Boolean = secrets.containsKey(secretId)
        override fun maskedSecret(secretId: String): String? =
            SecretTokenValidator.maskSecret(secrets[secretId])
        override fun redactSecrets(text: String): String =
            SecretTokenValidator.redactSecrets(text, secrets.values)
    }

    private val downloadController = object : ModelDownloadController {
        private val _downloadStates = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
        override val downloadStates: StateFlow<Map<String, DownloadProgress>> = _downloadStates.asStateFlow()
        override val installedModels: StateFlow<List<InstalledModelRecord>> = installedModelsRepository.models
        override fun enqueueDownload(entry: ModelCatalogEntry) = Unit
        override fun pauseDownload(modelId: String) = Unit
        override fun resumeDownload(entry: ModelCatalogEntry) = Unit
        override fun cancelDownload(modelId: String) = Unit
        override suspend fun deleteInstalledModel(modelId: String): Boolean =
            installedModelsRepository.remove(modelId) != null
        override fun cleanupPartialDownloads(): Int = 0
        override fun calculateDiskUsage(): ModelStorageUsage = ModelStorageUsage(0L, 0L, 1_000_000_000L)
    }

    private val modelFileTransfer = object : ModelFileTransfer {
        override suspend fun importModel(
            sourceRef: String,
            displayNameHint: String?,
        ): Result<InstalledModelRecord> = runCatching {
            val file = File(sourceRef)
            val record = InstalledModelRecord(
                id = "local-${UUID.randomUUID().toString().take(8)}",
                displayName = displayNameHint ?: file.nameWithoutExtension,
                filePath = file.absolutePath,
                fileSizeBytes = file.length().coerceAtLeast(1L),
                sha256 = "0123456789abcdef",
                source = ModelSource.LOCAL_IMPORT,
                installedAtEpochMs = System.currentTimeMillis(),
            )
            installedModelsRepository.upsert(record)
            record
        }

        override suspend fun exportModel(
            record: InstalledModelRecord,
            destinationRef: String,
            onProgress: (com.cinchrt.app.models.ModelExportProgress) -> Unit,
        ): Result<ModelExportResult> = Result.success(
            ModelExportResult(modelId = record.id, bytesWritten = record.fileSizeBytes, sha256 = record.sha256),
        )
    }

    private val commandExecutor = object : CommandExecutor {
        override suspend fun checkEnvironment(): TermuxEnvironmentStatus = TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.READY,
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            externalAppsConfirmed = true,
            diagnosticMessage = "Host shell ready.",
        )

        override suspend fun execute(request: CommandRequest): CommandExecutionResult =
            CommandExecutionResult(exitCode = 0, stdout = "ok\n", stderr = "")
    }

    private val workspaceFileSystemResolver = WorkspaceFileSystemResolver { workspace ->
        val path = workspace.termuxPath ?: return@WorkspaceFileSystemResolver Result.failure(
            IllegalArgumentException("No local path configured"),
        )
        Result.success(JvmLocalWorkspaceFileSystem(File(path)))
    }

    private val workspaceFolderBridge = object : WorkspaceFolderBridge {
        override fun resolveFolderDisplayName(folderRef: String): String =
            File(folderRef).name.ifBlank { "Local Folder" }

        override fun createFolderRecord(folderRef: String, displayName: String?): WorkspaceRecord =
            WorkspaceRecord(
                id = "local-${UUID.randomUUID().toString().take(8)}",
                displayName = displayName?.takeIf { it.isNotBlank() } ?: resolveFolderDisplayName(folderRef),
                backing = WorkspaceBacking.TERMUX_POSIX,
                termuxPath = folderRef,
                createdAtUtc = "2026-12-08T00:00:00Z",
                lastOpenedAtUtc = "2026-12-08T00:00:00Z",
            )
    }

    private val gitWorkflowService = GitWorkflowService(executor = commandExecutor)
    private val commandHistoryStore = CommandHistoryStore(filesDir = filesDir)
    private val connectivityProvider = NetworkConnectivityProvider { true }

    private val mcpTransport = object : McpClientTransport {
        override suspend fun listTools(server: McpServerConfig): Result<List<McpDiscoveredTool>> =
            Result.success(emptyList())
        override suspend fun callTool(
            server: McpServerConfig,
            remoteToolName: String,
            arguments: JsonObject,
        ): Result<McpToolCallOutput> = Result.success(McpToolCallOutput(text = "ok"))
    }

    private val customShellExecutor = object : CustomShellExecutor {
        override suspend fun execute(
            tool: CustomToolDefinition,
            backend: CustomToolBackend.TermuxShell,
            rendered: RenderedShellCommand,
        ): Result<CommandExecutionResult> =
            Result.success(CommandExecutionResult(exitCode = 0, stdout = "ok", stderr = ""))
    }

    private val customWebhookExecutor = object : CustomWebhookExecutor {
        override suspend fun execute(
            tool: CustomToolDefinition,
            backend: CustomToolBackend.HttpsWebhook,
            rendered: RenderedWebhookRequest,
        ): Result<CustomWebhookResponse> =
            Result.success(CustomWebhookResponse(statusCode = 200, body = "{}"))
    }

    private val toolRegistry: ToolRegistry = CoreCodingTools.createRegistry(
        fileSystemProvider = {
            workspacesRepository.activeWorkspace.value?.let { workspaceFileSystemResolver.resolve(it).getOrNull() }
        },
        commandExecutor = commandExecutor,
        gitWorkflowService = gitWorkflowService,
        termuxDirProvider = { workspacesRepository.activeWorkspace.value?.termuxPath },
    )

    private val dynamicToolRegistryManager = DynamicToolRegistryManager(
        builtInTools = toolRegistry.listTools(),
        mcpServersFlow = mcpServersRepository.servers,
        customToolsFlow = customToolsRepository.tools,
        mcpTransport = mcpTransport,
        customShellExecutor = customShellExecutor,
        customWebhookExecutor = customWebhookExecutor,
        connectivityProvider = connectivityProvider,
        scope = scope,
    )

    private val fakeEngine = FakeInferenceEngine(
        FakeInferenceConfig(defaultTokens = listOf("Hello", " from", " Desktop", ".")),
    )

    private val chatSessionController = ChatSessionController(
        engine = fakeEngine,
        scope = scope,
        toolRegistryProvider = { dynamicToolRegistryManager.currentRegistry() },
        connectivityProvider = connectivityProvider,
    )

    private val benchmarkRunner = BenchmarkRunner(engine = fakeEngine)

    val modelsViewModel = ModelsViewModel(
        catalogEntries = CatalogLoader.loadDefault(),
        ramClassifier = RamCompatibilityClassifier,
        memoryMonitor = memoryMonitor,
        hfTokenStore = hfTokenStore,
        installedModelsRepository = installedModelsRepository,
        modelDownloadController = downloadController,
        modelFileTransfer = modelFileTransfer,
    )

    val chatViewModel = ChatViewModel(
        chatSessionController = chatSessionController,
        installedModelsRepository = installedModelsRepository,
        memoryMonitor = memoryMonitor,
        ramClassifier = RamCompatibilityClassifier,
        cacheDir = cacheDir,
        webSearchTokenStore = webSearchTokenStore,
        connectivityProvider = connectivityProvider,
        workspacesRepository = workspacesRepository,
        activeExternalToolCountFlow = dynamicToolRegistryManager.activeExternalToolCount,
    )

    val benchmarkViewModel = BenchmarkViewModel(
        benchmarkRunner = benchmarkRunner,
        benchmarkHistoryStore = benchmarkHistoryStore,
        installedModelsRepository = installedModelsRepository,
        memoryMonitor = memoryMonitor,
        chatSessionController = chatSessionController,
        cacheDir = cacheDir,
        deviceModelName = "Desktop JVM (Test)",
        documentOutputWriter = DocumentOutputWriter { dest, bytes ->
            runCatching { File(dest).writeBytes(bytes) }
        },
    )

    val workspaceViewModel = WorkspaceViewModel(
        commandExecutor = commandExecutor,
        workspacesRepository = workspacesRepository,
        commandHistoryStore = commandHistoryStore,
        gitTokenStore = gitTokenStore,
        workspaceFileSystemResolver = workspaceFileSystemResolver,
        workspaceFolderBridge = workspaceFolderBridge,
        gitWorkflowService = gitWorkflowService,
        toolRegistry = toolRegistry,
    )

    val toolsManagementViewModel = ToolsManagementViewModel(
        builtInTools = toolRegistry.listTools(),
        mcpServersRepository = mcpServersRepository,
        customToolsRepository = customToolsRepository,
        mcpTransport = mcpTransport,
        toolSecretStore = toolSecretStore,
        customShellExecutor = customShellExecutor,
        customWebhookExecutor = customWebhookExecutor,
        connectivityProvider = connectivityProvider,
        dynamicToolRegistryManager = dynamicToolRegistryManager,
    )
}
