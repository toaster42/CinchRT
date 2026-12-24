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
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.models.ModelDownloadController
import com.cinchrt.app.models.ModelExportProgress
import com.cinchrt.app.models.ModelFileTransfer
import com.cinchrt.app.models.ModelStorageUsage
import com.cinchrt.app.models.SecretTokenValidator
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.runtime.GpuAcceleratorSetupController
import com.cinchrt.app.runtime.GpuAcceleratorSetupState
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.app.ui.chat.ChatScreen
import com.cinchrt.app.ui.chat.ChatViewModel
import com.cinchrt.app.ui.models.ModelsScreen
import com.cinchrt.app.ui.models.ModelsViewModel
import com.cinchrt.app.ui.models.formatBytes
import com.cinchrt.app.ui.platform.DefaultNoOpPlatformUiActions
import com.cinchrt.app.ui.platform.LocalPlatformUiActions
import com.cinchrt.app.ui.platform.PlatformUiActions
import com.cinchrt.app.ui.theme.CinchRtTheme
import com.cinchrt.app.ui.workspace.WorkspaceScreen
import com.cinchrt.app.ui.workspace.WorkspaceViewModel
import com.cinchrt.app.workspace.CommandHistoryStore
import com.cinchrt.app.workspace.GitTokenStore
import com.cinchrt.app.workspace.WorkspaceFileSystemResolver
import com.cinchrt.app.workspace.WorkspaceFolderBridge
import com.cinchrt.app.workspace.WorkspacesRepository
import com.cinchrt.shared.catalog.CatalogLoader
import com.cinchrt.shared.chat.ChatSessionController
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.git.GitWorkflowService
import com.cinchrt.shared.model.DownloadProgress
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelCatalogEntry
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.model.RamCompatibilityClassifier
import com.cinchrt.shared.tools.CoreCodingTools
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
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GpuAcceleratorSetupBannerTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var tempRoot: File
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var appScope: CoroutineScope
    private lateinit var gpuController: FakeGpuAcceleratorSetupController

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        tempRoot = Files.createTempDirectory("cinchrt-gpu-banner-test").toFile()
        filesDir = File(tempRoot, "files").apply { mkdirs() }
        cacheDir = File(tempRoot, "cache").apply { mkdirs() }
        appScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        gpuController = FakeGpuAcceleratorSetupController(GpuAcceleratorSetupState.NotApplicable)
    }

    @After
    fun tearDown() {
        appScope.cancel()
        Dispatchers.resetMain()
        tempRoot.deleteRecursively()
    }

    @Test
    fun modelsScreen_expandedAndCompact_renderAllGpuSetupBannerStatesAndActions() {
        val modelsViewModel = createModelsViewModel()

        // Expanded layout
        composeRule.setContent {
            BannerTestHost(widthDp = 1280, heightDp = 800) {
                ModelsScreen(
                    viewModel = modelsViewModel,
                    isExpanded = true,
                    onOpenModelInChat = {},
                )
            }
        }
        verifyAllBannerStates()

        // Compact layout
        gpuController.setState(GpuAcceleratorSetupState.NotApplicable)
        composeRule.setContent {
            BannerTestHost(widthDp = 412, heightDp = 915) {
                ModelsScreen(
                    viewModel = modelsViewModel,
                    isExpanded = false,
                    onOpenModelInChat = {},
                )
            }
        }
        verifyAllBannerStates()
    }

    @Test
    fun chatScreen_expandedAndCompact_renderAllGpuSetupBannerStatesAndActions() {
        val chatViewModel = createChatViewModel()

        // Expanded layout
        composeRule.setContent {
            BannerTestHost(widthDp = 1280, heightDp = 800) {
                ChatScreen(
                    viewModel = chatViewModel,
                    isExpanded = true,
                )
            }
        }
        verifyAllBannerStates(expectReadyBannerVisible = false)

        // Compact layout
        gpuController.setState(GpuAcceleratorSetupState.NotApplicable)
        composeRule.setContent {
            BannerTestHost(widthDp = 412, heightDp = 915) {
                ChatScreen(
                    viewModel = chatViewModel,
                    isExpanded = false,
                )
            }
        }
        verifyAllBannerStates(expectReadyBannerVisible = false)
    }

    @Test
    fun desktopCopyPolish_modelsAndWorkspaceDisplayDesktopLabels() {
        val installedRepo = InstalledModelsRepository(filesDir)
        val modelFile = File(tempRoot, "imported.litertlm").apply { writeText("payload") }
        runBlocking {
            installedRepo.upsert(
                InstalledModelRecord(
                    id = "local-demo",
                    displayName = "Imported Demo Model",
                    filePath = modelFile.absolutePath,
                    fileSizeBytes = 2048L,
                    sha256 = "abcdef0123456789",
                    source = ModelSource.LOCAL_IMPORT,
                    installedAtEpochMs = 1L,
                ),
            )
        }
        val modelsViewModel = createModelsViewModel(installedRepo = installedRepo)

        composeRule.setContent {
            BannerTestHost(
                widthDp = 1280,
                heightDp = 800,
                platformUiActions = DefaultNoOpPlatformUiActions,
            ) {
                ModelsScreen(
                    viewModel = modelsViewModel,
                    isExpanded = true,
                    onOpenModelInChat = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Local File Import", substring = true).assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("Local SAF Import", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        val workspacesRepo = WorkspacesRepository(filesDir)
        val workspaceDir = File(tempRoot, "desktop-project").apply { mkdirs() }
        runBlocking {
            workspacesRepo.upsert(
                WorkspaceRecord(
                    id = "ws-desktop-1",
                    displayName = "My Project",
                    backing = WorkspaceBacking.TERMUX_POSIX,
                    termuxPath = workspaceDir.absolutePath,
                    createdAtUtc = "2026-12-09T00:00:00Z",
                    lastOpenedAtUtc = "2026-12-09T00:00:00Z",
                ),
            )
        }
        val workspaceViewModel = createWorkspaceViewModel(workspacesRepo)

        composeRule.setContent {
            BannerTestHost(
                widthDp = 1280,
                heightDp = 800,
                platformUiActions = DefaultNoOpPlatformUiActions,
            ) {
                WorkspaceScreen(
                    viewModel = workspaceViewModel,
                    isExpanded = true,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_manage_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()
        composeRule.onNodeWithText("My Project (Local Folder)").assertIsDisplayed()
        composeRule.onNodeWithText("Local Folder").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("TERMUX_POSIX", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    @Test
    fun desktopCopyPolish_workspaceEmptyGitGuidanceAvoidsTermuxAndSafWording() {
        val workspacesRepo = WorkspacesRepository(filesDir)
        runBlocking {
            workspacesRepo.upsert(
                WorkspaceRecord(
                    id = "ws-no-path",
                    displayName = "No Path Folder",
                    backing = WorkspaceBacking.SAF_TREE,
                    safTreeUri = "file:///tmp/demo",
                    createdAtUtc = "2026-12-09T00:00:00Z",
                    lastOpenedAtUtc = "2026-12-09T00:00:00Z",
                ),
            )
        }
        val workspaceViewModel = createWorkspaceViewModel(workspacesRepo)

        composeRule.setContent {
            BannerTestHost(
                widthDp = 1280,
                heightDp = 800,
                platformUiActions = DefaultNoOpPlatformUiActions,
            ) {
                WorkspaceScreen(
                    viewModel = workspaceViewModel,
                    isExpanded = true,
                )
            }
        }

        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithText("SAF-only", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithText("Termux", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithText("local folder workspaces", substring = true).assertIsDisplayed()
    }

    private fun verifyAllBannerStates(expectReadyBannerVisible: Boolean = true) {
        val startCountBefore = gpuController.startDownloadCalls
        val cancelCountBefore = gpuController.cancelDownloadCalls

        // 1. NotApplicable -> zero nodes
        gpuController.setState(GpuAcceleratorSetupState.NotApplicable)
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithTag("gpu_dxc_setup_banner")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // 2. Missing -> displays title, license notice, and download button
        gpuController.setState(GpuAcceleratorSetupState.Missing(estimatedDownloadMb = 31))
        composeRule.waitForIdle()
        if (composeRule.onAllNodesWithTag("models_expanded_layout").fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithTag("models_expanded_layout").performScrollToIndex(0)
            composeRule.waitForIdle()
        } else if (composeRule.onAllNodesWithTag("models_compact_layout").fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithTag("models_compact_layout").performScrollToIndex(0)
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag("gpu_dxc_setup_banner").assertIsDisplayed()
        composeRule.onNodeWithText("Windows GPU Acceleration").assertIsDisplayed()
        composeRule.onNodeWithText("LICENSE-MS.txt", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("LICENSE-LLVM.txt", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("gpu_dxc_download_button").assertIsDisplayed()
        composeRule.onNodeWithText("Enable Windows GPU (Download DXC ~31 MB)").assertIsDisplayed()
        composeRule.onNodeWithTag("gpu_dxc_download_button").performClick()
        assertEquals(startCountBefore + 1, gpuController.startDownloadCalls)

        // 3. Downloading (determinate) -> displays progress text and cancel button
        val bytesDone = 8L * 1024L * 1024L
        val totalBytes = 32L * 1024L * 1024L
        gpuController.setState(GpuAcceleratorSetupState.Downloading(bytesDone, totalBytes))
        composeRule.waitForIdle()
        composeRule.onNodeWithText(
            "${formatBytes(bytesDone)} / ${formatBytes(totalBytes)}",
            substring = true,
        ).assertIsDisplayed()
        composeRule.onNodeWithTag("gpu_dxc_cancel_button").assertIsDisplayed()
        composeRule.onNodeWithTag("gpu_dxc_cancel_button").performClick()
        assertEquals(cancelCountBefore + 1, gpuController.cancelDownloadCalls)

        // 4. Verifying -> displays checksum message and cancel button
        gpuController.setState(GpuAcceleratorSetupState.Verifying)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Verifying DXC SHA-256 checksum…").assertIsDisplayed()
        composeRule.onNodeWithTag("gpu_dxc_cancel_button").assertIsDisplayed()

        // 5. Extracting -> displays extracting message
        gpuController.setState(GpuAcceleratorSetupState.Extracting)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Extracting DXC runtime & licenses…").assertIsDisplayed()

        // 6. Ready -> visible on Models; hidden on Chat per SPEC-010 AC-7
        val readyDir = "C:\\Users\\demo\\AppData\\Local\\CinchRT\\native\\windows-x64"
        gpuController.setState(GpuAcceleratorSetupState.Ready(readyDir))
        composeRule.waitForIdle()
        if (expectReadyBannerVisible) {
            composeRule.onNodeWithText("Windows GPU Ready").assertIsDisplayed()
            composeRule.onNodeWithText(readyDir, substring = true).assertIsDisplayed()
            composeRule.onNodeWithText("LICENSE-MS.txt", substring = true).assertIsDisplayed()
            composeRule.onNodeWithText("LICENSE-LLVM.txt", substring = true).assertIsDisplayed()
        } else {
            assertTrue(
                composeRule.onAllNodesWithTag("gpu_dxc_setup_banner")
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )
        }

        // 7. Error -> displays message and Retry Download button
        gpuController.setState(GpuAcceleratorSetupState.Error("Checksum verification failed"))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Checksum verification failed").assertIsDisplayed()
        composeRule.onNodeWithTag("gpu_dxc_download_button").assertIsDisplayed()
        composeRule.onNodeWithText("Retry Download").assertIsDisplayed()
        composeRule.onNodeWithTag("gpu_dxc_download_button").performClick()
        assertEquals(startCountBefore + 2, gpuController.startDownloadCalls)
    }

    private fun createModelsViewModel(
        installedRepo: InstalledModelsRepository = InstalledModelsRepository(filesDir),
    ): ModelsViewModel {
        val hfTokenStore = object : HfTokenStore {
            private var token: String? = null
            override fun saveToken(token: String) {
                this.token = SecretTokenValidator.normalizeOrNull(token)
            }
            override fun getToken(): String? = token
            override fun clearToken() { token = null }
            override fun hasToken(): Boolean = token != null
            override fun redactSecrets(text: String): String = text
        }
        val downloadController = object : ModelDownloadController {
            private val _downloadStates = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
            override val downloadStates: StateFlow<Map<String, DownloadProgress>> = _downloadStates.asStateFlow()
            override val installedModels: StateFlow<List<InstalledModelRecord>> = installedRepo.models
            override fun enqueueDownload(entry: ModelCatalogEntry) = Unit
            override fun pauseDownload(modelId: String) = Unit
            override fun resumeDownload(entry: ModelCatalogEntry) = Unit
            override fun cancelDownload(modelId: String) = Unit
            override suspend fun deleteInstalledModel(modelId: String): Boolean =
                installedRepo.remove(modelId) != null
            override fun cleanupPartialDownloads(): Int = 0
            override fun calculateDiskUsage(): ModelStorageUsage = ModelStorageUsage(0L, 0L, 1_000_000_000L)
        }
        val modelFileTransfer = object : ModelFileTransfer {
            override suspend fun importModel(
                sourceRef: String,
                displayNameHint: String?,
            ): Result<InstalledModelRecord> = Result.failure(UnsupportedOperationException())

            override suspend fun exportModel(
                record: InstalledModelRecord,
                destinationRef: String,
                onProgress: (ModelExportProgress) -> Unit,
            ): Result<com.cinchrt.app.models.ModelExportResult> =
                Result.failure(UnsupportedOperationException())
        }
        return ModelsViewModel(
            catalogEntries = CatalogLoader.loadDefault(),
            ramClassifier = RamCompatibilityClassifier,
            memoryMonitor = FixedMemoryMonitor,
            hfTokenStore = hfTokenStore,
            installedModelsRepository = installedRepo,
            modelDownloadController = downloadController,
            modelFileTransfer = modelFileTransfer,
            gpuAcceleratorSetupController = gpuController,
        )
    }

    private fun createChatViewModel(): ChatViewModel {
        val installedRepo = InstalledModelsRepository(filesDir)
        val fakeEngine = FakeInferenceEngine(FakeInferenceConfig(defaultTokens = listOf("ok")))
        val chatSessionController = ChatSessionController(
            engine = fakeEngine,
            scope = appScope,
        )
        return ChatViewModel(
            chatSessionController = chatSessionController,
            installedModelsRepository = installedRepo,
            memoryMonitor = FixedMemoryMonitor,
            ramClassifier = RamCompatibilityClassifier,
            cacheDir = cacheDir,
            gpuAcceleratorSetupController = gpuController,
        )
    }

    private fun createWorkspaceViewModel(
        workspacesRepo: WorkspacesRepository,
    ): WorkspaceViewModel {
        val commandExecutor = object : CommandExecutor {
            override suspend fun checkEnvironment(): TermuxEnvironmentStatus = TermuxEnvironmentStatus(
                status = TermuxReadinessStatus.READY,
                termuxInstalled = true,
                runCommandPermissionGranted = true,
                externalAppsConfirmed = true,
                diagnosticMessage = "Host shell ready.",
            )

            override suspend fun execute(request: CommandRequest): CommandExecutionResult =
                CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
        }
        val gitTokenStore = object : GitTokenStore {
            override fun saveToken(token: String) = Unit
            override fun getToken(): String? = null
            override fun clearToken() = Unit
            override fun hasToken(): Boolean = false
            override fun redactSecrets(text: String): String = text
        }
        val resolver = WorkspaceFileSystemResolver { workspace ->
            val path = workspace.termuxPath
                ?: return@WorkspaceFileSystemResolver Result.failure(IllegalArgumentException("No path"))
            Result.success(JvmLocalWorkspaceFileSystem(File(path)))
        }
        val bridge = object : WorkspaceFolderBridge {
            override fun resolveFolderDisplayName(folderRef: String): String =
                File(folderRef).name.ifBlank { "Local Folder" }

            override fun createFolderRecord(folderRef: String, displayName: String?): WorkspaceRecord =
                WorkspaceRecord(
                    id = "ws-created",
                    displayName = displayName ?: resolveFolderDisplayName(folderRef),
                    backing = WorkspaceBacking.TERMUX_POSIX,
                    termuxPath = folderRef,
                    createdAtUtc = "2026-12-09T00:00:00Z",
                    lastOpenedAtUtc = "2026-12-09T00:00:00Z",
                )
        }
        val gitWorkflowService = GitWorkflowService(executor = commandExecutor)
        val toolRegistry = CoreCodingTools.createRegistry(
            fileSystemProvider = {
                workspacesRepo.activeWorkspace.value?.let { resolver.resolve(it).getOrNull() }
            },
            commandExecutor = commandExecutor,
            gitWorkflowService = gitWorkflowService,
            termuxDirProvider = { workspacesRepo.activeWorkspace.value?.termuxPath },
        )
        return WorkspaceViewModel(
            commandExecutor = commandExecutor,
            workspacesRepository = workspacesRepo,
            commandHistoryStore = CommandHistoryStore(filesDir = filesDir),
            gitTokenStore = gitTokenStore,
            workspaceFileSystemResolver = resolver,
            workspaceFolderBridge = bridge,
            gitWorkflowService = gitWorkflowService,
            toolRegistry = toolRegistry,
        )
    }

    private object FixedMemoryMonitor : DeviceMemoryMonitor {
        override fun deviceTotalRamMb(): Long = 16_384L
        override fun deviceAvailableRamMb(): Long = 8_192L
        override fun currentProcessMemoryMb(): Long = 256L
    }

    private class FakeGpuAcceleratorSetupController(
        initialState: GpuAcceleratorSetupState,
    ) : GpuAcceleratorSetupController {
        private val _state = MutableStateFlow(initialState)
        override val state: StateFlow<GpuAcceleratorSetupState> = _state.asStateFlow()

        var refreshCalls: Int = 0
            private set
        var startDownloadCalls: Int = 0
            private set
        var cancelDownloadCalls: Int = 0
            private set

        fun setState(newState: GpuAcceleratorSetupState) {
            _state.value = newState
        }

        override fun refreshStatus() {
            refreshCalls += 1
        }

        override fun startDownload() {
            startDownloadCalls += 1
        }

        override fun cancelDownload() {
            cancelDownloadCalls += 1
        }
    }
}

@Composable
private fun BannerTestHost(
    widthDp: Int,
    heightDp: Int,
    platformUiActions: PlatformUiActions = DefaultNoOpPlatformUiActions,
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
