package com.cinchrt.desktop

import com.cinchrt.app.runtime.GpuAcceleratorSetupController
import com.cinchrt.app.runtime.GpuAcceleratorSetupState
import com.cinchrt.app.runtime.NoOpGpuAcceleratorSetupController
import com.cinchrt.desktop.execution.ProcessBuilderCommandExecutor
import com.cinchrt.desktop.models.DesktopModelDownloadManager
import com.cinchrt.desktop.models.DesktopModelFileTransfer
import com.cinchrt.desktop.runtime.DesktopDeviceMemoryMonitor
import com.cinchrt.desktop.runtime.DesktopGpuAcceleratorSetupController
import com.cinchrt.desktop.runtime.DesktopLiteRtLmClient
import com.cinchrt.desktop.storage.DesktopEncryptedSecretVault
import com.cinchrt.desktop.tools.DesktopCustomShellExecutor
import com.cinchrt.desktop.web.DesktopConnectivityProvider
import com.cinchrt.desktop.workspace.DesktopDocumentOutputWriter
import com.cinchrt.desktop.workspace.DesktopWorkspaceFileSystemResolver
import com.cinchrt.desktop.workspace.DesktopWorkspaceFolderBridge
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.engine.InferenceEngine
import com.cinchrt.shared.engine.TokenStreamEvent
import com.cinchrt.shared.mcp.McpClientTransport
import com.cinchrt.shared.mcp.McpDiscoveredTool
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpToolCallOutput
import com.cinchrt.shared.mcp.McpTransportType
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.DownloadStatus
import com.cinchrt.shared.model.FallbackAttempt
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.model.ModelCatalogEntry
import com.cinchrt.shared.model.ModelTier
import com.cinchrt.shared.tools.ListFilesTool
import com.cinchrt.shared.tools.RunCommandTool
import com.cinchrt.shared.web.NetworkConnectivityProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopAppContainerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `resolveDefaultConfigDir and resolveDefaultCacheDir follow OS conventions and overrides`() {
        val winLocal = DesktopAppContainer.resolveDefaultConfigDir(
            osName = "Windows 11",
            envProvider = { key ->
                when (key) {
                    "LOCALAPPDATA" -> "C:/Users/dev/AppData/Local"
                    "APPDATA" -> "C:/Users/dev/AppData/Roaming"
                    else -> null
                }
            },
            sysPropProvider = { null },
            userHome = "C:/Users/dev",
        )
        assertEquals(File("C:/Users/dev/AppData/Local", "CinchRT"), winLocal)

        val winAppDataFallback = DesktopAppContainer.resolveDefaultConfigDir(
            osName = "Windows 11",
            envProvider = { key -> if (key == "APPDATA") "C:/Users/dev/AppData/Roaming" else null },
            sysPropProvider = { null },
            userHome = "C:/Users/dev",
        )
        assertEquals(File("C:/Users/dev/AppData/Roaming", "CinchRT"), winAppDataFallback)

        val macConfig = DesktopAppContainer.resolveDefaultConfigDir(
            osName = "Mac OS X",
            envProvider = { null },
            sysPropProvider = { null },
            userHome = "/Users/dev",
        )
        assertEquals(File("/Users/dev", "Library/Application Support/CinchRT"), macConfig)

        val linuxXdg = DesktopAppContainer.resolveDefaultConfigDir(
            osName = "Linux",
            envProvider = { key -> if (key == "XDG_CONFIG_HOME") "/tmp/xdg-cfg" else null },
            sysPropProvider = { null },
            userHome = "/home/dev",
        )
        assertEquals(File("/tmp/xdg-cfg", "cinchrt"), linuxXdg)

        val linuxDefault = DesktopAppContainer.resolveDefaultConfigDir(
            osName = "Linux",
            envProvider = { null },
            sysPropProvider = { null },
            userHome = "/home/dev",
        )
        assertEquals(File("/home/dev", ".config/cinchrt"), linuxDefault)

        val envOverride = DesktopAppContainer.resolveDefaultConfigDir(
            osName = "Linux",
            envProvider = { key -> if (key == DesktopAppContainer.ENV_CONFIG_DIR) "/opt/cinchrt-env" else null },
            sysPropProvider = { null },
            userHome = "/home/dev",
        )
        assertEquals(File("/opt/cinchrt-env"), envOverride)

        val propOverride = DesktopAppContainer.resolveDefaultConfigDir(
            osName = "Linux",
            envProvider = { "/opt/cinchrt-env" },
            sysPropProvider = { key -> if (key == DesktopAppContainer.SYS_PROP_CONFIG_DIR) "/opt/cinchrt-prop" else null },
            userHome = "/home/dev",
        )
        assertEquals(File("/opt/cinchrt-prop"), propOverride)

        val macCache = DesktopAppContainer.resolveDefaultCacheDir(
            appConfigDir = macConfig,
            osName = "Mac OS X",
            envProvider = { null },
            sysPropProvider = { null },
            userHome = "/Users/dev",
        )
        assertEquals(File("/Users/dev", "Library/Caches/CinchRT"), macCache)
    }

    @Test
    fun `createProduction wires all Desktop services and all five ViewModels cleanly`() = runBlocking {
        val configDir = tempFolder.newFolder("prod-config")
        val cacheDir = tempFolder.newFolder("prod-cache")

        val container = DesktopAppContainer.createProduction(
            appConfigDir = configDir,
            cacheDir = cacheDir,
        )

        try {
            assertTrue(container.liteRtLmClient is DesktopLiteRtLmClient)
            assertTrue(container.gpuAcceleratorSetupController is DesktopGpuAcceleratorSetupController)
            assertTrue(container.memoryMonitor is DesktopDeviceMemoryMonitor)
            assertTrue(container.secretVault is DesktopEncryptedSecretVault)
            assertTrue(container.modelDownloadController is DesktopModelDownloadManager)
            assertTrue(container.modelFileTransfer is DesktopModelFileTransfer)
            assertTrue(container.commandExecutor is ProcessBuilderCommandExecutor)
            assertTrue(container.workspaceFileSystemResolver is DesktopWorkspaceFileSystemResolver)
            assertTrue(container.workspaceFolderBridge is DesktopWorkspaceFolderBridge)
            assertTrue(container.documentOutputWriter is DesktopDocumentOutputWriter)
            assertTrue(container.connectivityProvider is DesktopConnectivityProvider)
            assertTrue(container.customShellExecutor is DesktopCustomShellExecutor)
            assertTrue(container.appScope.isActive)

            val viewModels = container.viewModelFactory.createAll()
            assertNotNull(viewModels.modelsViewModel)
            assertNotNull(viewModels.chatViewModel)
            assertNotNull(viewModels.benchmarkViewModel)
            assertNotNull(viewModels.workspaceViewModel)
            assertNotNull(viewModels.toolsManagementViewModel)

            assertTrue(viewModels.modelsViewModel.uiState.value.catalogItems.isNotEmpty())
            assertTrue(viewModels.toolsManagementViewModel.uiState.value.builtInTools.isNotEmpty())
        } finally {
            container.shutdown()
        }
        assertFalse(container.appScope.isActive)
    }

    @Test
    fun `createForTesting wires active workspace tools and MCP registry into DynamicToolRegistryManager`() = runBlocking {
        val configDir = tempFolder.newFolder("test-config")
        val cacheDir = tempFolder.newFolder("test-cache")
        val workspaceDir = tempFolder.newFolder("sample-ws")
        File(workspaceDir, "README.md").writeText("# Workspace Root")

        val fakeEngine = FakeInferenceEngine(FakeInferenceConfig(defaultTokens = listOf("ok")))
        val fakeMcpTransport = object : McpClientTransport {
            override suspend fun listTools(server: McpServerConfig): Result<List<McpDiscoveredTool>> =
                Result.success(
                    listOf(
                        McpDiscoveredTool(
                            remoteName = "ping",
                            description = "Ping test tool",
                        ),
                    ),
                )

            override suspend fun callTool(
                server: McpServerConfig,
                remoteToolName: String,
                arguments: JsonObject,
            ): Result<McpToolCallOutput> = Result.success(McpToolCallOutput(text = "pong"))
        }

        val container = DesktopAppContainer.createForTesting(
            appConfigDir = configDir,
            cacheDir = cacheDir,
            inferenceEngine = fakeEngine,
            connectivityProvider = NetworkConnectivityProvider { true },
            mcpTransport = fakeMcpTransport,
            mainDispatcher = Dispatchers.Unconfined,
        )

        try {
            assertEquals(NoOpGpuAcceleratorSetupController, container.gpuAcceleratorSetupController)
            val record = container.workspaceFolderBridge.createFolderRecord(
                folderRef = workspaceDir.absolutePath,
                displayName = "Sample Workspace",
            )
            container.workspacesRepository.upsert(record, setActive = true)

            val listFilesTool = requireNotNull(container.toolRegistry.getTool(ListFilesTool.TOOL_NAME)) {
                "Expected ${ListFilesTool.TOOL_NAME} tool to be registered"
            }
            val listResult = listFilesTool.execute(buildJsonObject { })
            assertTrue("Expected list_files to succeed: ${listResult.output}", listResult.success)
            assertTrue(listResult.output.contains("README.md"))

            val runCommandTool = container.toolRegistry.getTool(RunCommandTool.TOOL_NAME)
            assertNotNull(runCommandTool)

            container.mcpServersRepository.upsert(
                McpServerConfig(
                    id = "srv-1",
                    name = "Local Mock",
                    slug = "local_mock",
                    transportType = McpTransportType.TERMUX_STDIO,
                    stdioCommand = "echo",
                    enabled = true,
                    cachedTools = listOf(McpDiscoveredTool(remoteName = "ping", description = "Ping")),
                ),
            )
            delay(50L)
            assertEquals(1, container.dynamicToolRegistryManager.activeExternalToolCount.value)
            val dynamicRegistry = container.dynamicToolRegistryManager.currentRegistry()
            assertNotNull(dynamicRegistry.getTool(ListFilesTool.TOOL_NAME))
            val mcpPingTool = requireNotNull(dynamicRegistry.getTool("mcp__local_mock__ping")) {
                "Expected mcp__local_mock__ping tool to be registered"
            }
            val pingResult = mcpPingTool.execute(buildJsonObject { })
            assertTrue("Expected mcp__local_mock__ping to succeed: ${pingResult.output}", pingResult.success)
            assertEquals("pong", pingResult.output)
        } finally {
            container.shutdown()
        }
    }

    @Test
    fun `shutdown unloads active InferenceEngine cancels active downloads and cancels appScope idempotently`() = runBlocking {
        val configDir = tempFolder.newFolder("shutdown-config")
        val cacheDir = tempFolder.newFolder("shutdown-cache")
        val fakeEngine = FakeInferenceEngine()
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("A".repeat(4096))
                .throttleBody(16, 100, TimeUnit.MILLISECONDS),
        )
        server.start()

        val container = DesktopAppContainer.createForTesting(
            appConfigDir = configDir,
            cacheDir = cacheDir,
            inferenceEngine = fakeEngine,
            mainDispatcher = Dispatchers.Unconfined,
        )

        try {
            val loadResult = fakeEngine.load(
                EngineLoadRequest(
                    modelId = "dummy-model",
                    modelPath = File(configDir, "dummy.litertlm").absolutePath,
                    cacheDir = cacheDir.absolutePath,
                    backendPolicy = BackendPolicy.Strict(HardwareBackend.CPU),
                ),
            )
            assertTrue(loadResult.isSuccess)
            assertEquals(HardwareBackend.CPU, fakeEngine.activeBackend)

            val downloadEntry = ModelCatalogEntry(
                id = "test-slow-model",
                displayName = "Test Slow Model",
                parameterCountLabel = "2B",
                quantization = "INT4",
                fileSizeBytes = 4096L,
                estimatedRamMb = 512,
                sha256 = "0".repeat(64),
                downloadUrl = server.url("/slow.litertlm").toString(),
                requiresHfToken = false,
                tier = ModelTier.PRIMARY_MOBILE,
                supportedBackends = listOf(HardwareBackend.CPU),
                description = "Slow download for shutdown test",
            )
            container.modelDownloadController.enqueueDownload(downloadEntry)
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline) {
                val status = container.modelDownloadController.downloadStates.value[downloadEntry.id]?.status
                if (status == DownloadStatus.DOWNLOADING || status == DownloadStatus.QUEUED) break
                delay(20L)
            }
            assertTrue(container.appScope.isActive)

            container.shutdown()
            // Repeated shutdown / close must be idempotent.
            container.shutdown()
            container.close()

            assertNull(fakeEngine.activeBackend)
            assertFalse(container.appScope.isActive)
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun `DesktopPlatformUiActions handles clipboard url validation share rejection and messages`() {
        val copied = mutableListOf<String>()
        val openedUrls = mutableListOf<String>()
        val actions = DesktopPlatformUiActions(
            clipboardWriter = { text -> copied += text },
            urlOpener = { url ->
                openedUrls += url
                true
            },
            uiInvoker = { it() },
        )

        assertFalse(actions.supportsTermuxSetup)
        assertFalse(actions.supportsBenchmarkShare)
        assertEquals("Saved JSON report (run-42).", actions.benchmarkSavedMessage("run-42"))
        assertEquals("Git PAT encrypted and saved.", actions.secretSavedMessage("Git PAT"))

        actions.copyToClipboard("label", "hello-desktop")
        assertEquals(listOf("hello-desktop"), copied)

        assertTrue(actions.openExternalUrl("https://huggingface.co/google"))
        assertEquals(listOf("https://huggingface.co/google"), openedUrls)
        assertFalse(actions.openExternalUrl("file:///etc/passwd"))
        assertFalse(actions.openExternalUrl("javascript:alert(1)"))
        assertFalse(actions.openExternalUrl("   "))

        val shareResult = actions.shareFile("/tmp/report.json", "application/json", "subject", "title")
        assertTrue(shareResult.isFailure)
        assertTrue(shareResult.exceptionOrNull() is UnsupportedOperationException)
    }

    @Test
    fun `shutdown bounds hung unload with timeout and still cancels appScope`() = runBlocking {
        val configDir = tempFolder.newFolder("hung-unload-config")
        val cacheDir = tempFolder.newFolder("hung-unload-cache")
        val unloadStarted = CompletableDeferred<Unit>()
        val neverCompletes = CompletableDeferred<Unit>()
        val hungEngine = object : InferenceEngine {
            override val activeBackend: HardwareBackend? = HardwareBackend.CPU
            override val fallbackHistory: List<FallbackAttempt> = emptyList()
            override suspend fun load(request: EngineLoadRequest): Result<HardwareBackend> =
                Result.success(HardwareBackend.CPU)
            override fun generateStream(prompt: String, config: GenerationConfig): Flow<TokenStreamEvent> =
                emptyFlow()
            override suspend fun unload() {
                unloadStarted.complete(Unit)
                neverCompletes.await()
            }
        }

        val container = DesktopAppContainer.createForTesting(
            appConfigDir = configDir,
            cacheDir = cacheDir,
            inferenceEngine = hungEngine,
            mainDispatcher = Dispatchers.Unconfined,
            shutdownUnloadTimeoutMs = 150L,
        )

        val startMs = System.currentTimeMillis()
        container.shutdown()
        val elapsedMs = System.currentTimeMillis() - startMs

        assertTrue(unloadStarted.isCompleted)
        assertFalse(container.appScope.isActive)
        assertTrue("Expected bounded shutdown timeout, took ${elapsedMs}ms", elapsedMs < 3_000L)
    }

    @Test
    fun `shutdown cancels custom gpuAcceleratorSetupController before cancelling appScope`() = runBlocking {
        val configDir = tempFolder.newFolder("gpu-cancel-config")
        val cacheDir = tempFolder.newFolder("gpu-cancel-cache")
        var cancelInvoked = false
        val fakeController = object : GpuAcceleratorSetupController {
            override val state: StateFlow<GpuAcceleratorSetupState> =
                MutableStateFlow(GpuAcceleratorSetupState.Downloading(10L, 100L))
            override fun refreshStatus() = Unit
            override fun startDownload() = Unit
            override fun cancelDownload() {
                cancelInvoked = true
            }
        }

        val container = DesktopAppContainer.createForTesting(
            appConfigDir = configDir,
            cacheDir = cacheDir,
            inferenceEngine = FakeInferenceEngine(),
            mainDispatcher = Dispatchers.Unconfined,
            gpuAcceleratorSetupController = fakeController,
        )

        assertEquals(fakeController, container.gpuAcceleratorSetupController)
        container.shutdown()
        assertTrue(cancelInvoked)
        assertFalse(container.appScope.isActive)
    }

    @Test
    fun `viewModelFactory wires gpuAcceleratorSetupController into ModelsViewModel and ChatViewModel`() = runBlocking {
        val configDir = tempFolder.newFolder("vm-gpu-config")
        val cacheDir = tempFolder.newFolder("vm-gpu-cache")
        val fakeState = MutableStateFlow<GpuAcceleratorSetupState>(
            GpuAcceleratorSetupState.Missing(estimatedDownloadMb = 31),
        )
        val fakeController = object : GpuAcceleratorSetupController {
            override val state: StateFlow<GpuAcceleratorSetupState> = fakeState
            override fun refreshStatus() = Unit
            override fun startDownload() = Unit
            override fun cancelDownload() = Unit
        }

        val container = DesktopAppContainer.createForTesting(
            appConfigDir = configDir,
            cacheDir = cacheDir,
            inferenceEngine = FakeInferenceEngine(),
            mainDispatcher = Dispatchers.Unconfined,
            gpuAcceleratorSetupController = fakeController,
        )

        try {
            val modelsViewModel = container.viewModelFactory.createModelsViewModel()
            val chatViewModel = container.viewModelFactory.createChatViewModel()

            assertEquals(
                GpuAcceleratorSetupState.Missing(estimatedDownloadMb = 31),
                modelsViewModel.uiState.value.gpuSetupState,
            )
            assertEquals(
                GpuAcceleratorSetupState.Missing(estimatedDownloadMb = 31),
                chatViewModel.uiState.value.gpuSetupState,
            )

            val readyState = GpuAcceleratorSetupState.Ready(
                directoryPath = File(configDir, "native/windows-x64").absolutePath,
            )
            fakeState.value = readyState

            assertEquals(readyState, modelsViewModel.uiState.value.gpuSetupState)
            assertEquals(readyState, chatViewModel.uiState.value.gpuSetupState)
        } finally {
            container.shutdown()
        }
    }
}
