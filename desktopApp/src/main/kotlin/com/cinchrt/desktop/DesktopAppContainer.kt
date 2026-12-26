package com.cinchrt.desktop

import com.cinchrt.app.mcp.CompositeMcpClientTransport
import com.cinchrt.app.mcp.McpServersRepository
import com.cinchrt.app.mcp.OkHttpMcpHttpTransport
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.models.ModelDownloadController
import com.cinchrt.app.models.ModelFileTransfer
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.runtime.GpuAcceleratorSetupController
import com.cinchrt.app.runtime.LiteRtLmBackendEngineFactory
import com.cinchrt.app.runtime.LiteRtLmClient
import com.cinchrt.app.runtime.LiteRtLmInferenceEngine
import com.cinchrt.app.runtime.NoOpGpuAcceleratorSetupController
import com.cinchrt.app.storage.BenchmarkHistoryStore
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.app.tools.CustomToolsRepository
import com.cinchrt.app.tools.DynamicToolRegistryManager
import com.cinchrt.app.tools.OkHttpCustomWebhookExecutor
import com.cinchrt.app.tools.TermuxCustomShellExecutor
import com.cinchrt.app.tools.ToolSecretStore
import com.cinchrt.app.ui.benchmark.BenchmarkViewModel
import com.cinchrt.app.ui.chat.ChatViewModel
import com.cinchrt.app.ui.models.ModelsViewModel
import com.cinchrt.app.ui.tools.ToolsManagementViewModel
import com.cinchrt.app.ui.workspace.WorkspaceViewModel
import com.cinchrt.app.web.OkHttpWebPageFetcher
import com.cinchrt.app.web.OkHttpWebSearchProvider
import com.cinchrt.app.web.WebSearchTokenStore
import com.cinchrt.app.workspace.CommandHistoryStore
import com.cinchrt.app.workspace.DocumentOutputWriter
import com.cinchrt.app.workspace.GitTokenStore
import com.cinchrt.app.workspace.WorkspaceFileSystemResolver
import com.cinchrt.app.workspace.WorkspaceFolderBridge
import com.cinchrt.app.workspace.WorkspacesRepository
import com.cinchrt.desktop.execution.DesktopExecutionDefaults
import com.cinchrt.desktop.execution.ProcessBuilderCommandExecutor
import com.cinchrt.desktop.mcp.ProcessBuilderStdioMcpTransport
import com.cinchrt.desktop.models.DesktopModelDownloadManager
import com.cinchrt.desktop.models.DesktopModelFileTransfer
import com.cinchrt.desktop.runtime.DesktopDeviceMemoryMonitor
import com.cinchrt.desktop.runtime.DesktopGpuAcceleratorSetupController
import com.cinchrt.desktop.runtime.DesktopLiteRtLmClient
import com.cinchrt.desktop.runtime.WindowsDxcDownloader
import com.cinchrt.desktop.runtime.WindowsDxcPreloader
import com.cinchrt.desktop.storage.DesktopEncryptedSecretVault
import com.cinchrt.desktop.storage.DesktopGitTokenStore
import com.cinchrt.desktop.storage.DesktopHfTokenStore
import com.cinchrt.desktop.storage.DesktopToolSecretStore
import com.cinchrt.desktop.storage.DesktopWebSearchTokenStore
import com.cinchrt.desktop.tools.DesktopCustomShellExecutor
import com.cinchrt.desktop.web.DesktopConnectivityProvider
import com.cinchrt.desktop.workspace.DesktopDocumentOutputWriter
import com.cinchrt.desktop.workspace.DesktopWorkspaceFileSystemResolver
import com.cinchrt.desktop.workspace.DesktopWorkspaceFolderBridge
import com.cinchrt.shared.benchmark.BenchmarkRunner
import com.cinchrt.shared.benchmark.ToolCallProbeSuite
import com.cinchrt.shared.catalog.CatalogLoader
import com.cinchrt.shared.chat.ChatSessionController
import com.cinchrt.shared.customtools.CustomShellExecutor
import com.cinchrt.shared.customtools.CustomWebhookExecutor
import com.cinchrt.shared.engine.InferenceEngine
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.git.GitWorkflowService
import com.cinchrt.shared.mcp.McpClientTransport
import com.cinchrt.shared.model.ModelCatalogEntry
import com.cinchrt.shared.model.RamCompatibilityClassifier
import com.cinchrt.shared.tools.CoreCodingTools
import com.cinchrt.shared.tools.ToolRegistry
import com.cinchrt.shared.web.NetworkConnectivityProvider
import com.cinchrt.shared.web.WebPageFetcher
import com.cinchrt.shared.web.WebSearchProvider
import com.cinchrt.shared.web.WebTools
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bundle of all 5 Desktop Compose ViewModels instantiated by [DesktopViewModelFactory].
 */
data class DesktopViewModels(
    val modelsViewModel: ModelsViewModel,
    val chatViewModel: ChatViewModel,
    val benchmarkViewModel: BenchmarkViewModel,
    val workspaceViewModel: WorkspaceViewModel,
    val toolsManagementViewModel: ToolsManagementViewModel,
)

/**
 * Factory creating Desktop ViewModels wired to a [DesktopAppContainer].
 */
class DesktopViewModelFactory(
    private val container: DesktopAppContainer,
) {
    fun createModelsViewModel(): ModelsViewModel = ModelsViewModel(
        chat = container.chatSessionController,
        catalogEntries = container.catalogEntries,
        ramClassifier = container.ramCompatibilityClassifier,
        memoryMonitor = container.memoryMonitor,
        hfTokenStore = container.hfTokenStore,
        installedModelsRepository = container.installedModelsRepository,
        modelDownloadController = container.modelDownloadController,
        modelFileTransfer = container.modelFileTransfer,
        gpuAcceleratorSetupController = container.gpuAcceleratorSetupController,
    )

    fun createChatViewModel(): ChatViewModel = ChatViewModel(
        chatSessionController = container.chatSessionController,
        installedModelsRepository = container.installedModelsRepository,
        memoryMonitor = container.memoryMonitor,
        ramClassifier = container.ramCompatibilityClassifier,
        cacheDir = container.cacheDir,
        webSearchTokenStore = container.webSearchTokenStore,
        connectivityProvider = container.connectivityProvider,
        workspacesRepository = container.workspacesRepository,
        activeExternalToolCountFlow = container.dynamicToolRegistryManager.activeExternalToolCount,
        gpuAcceleratorSetupController = container.gpuAcceleratorSetupController,
    )

    fun createBenchmarkViewModel(): BenchmarkViewModel = BenchmarkViewModel(
        benchmarkRunner = container.benchmarkRunner,
        benchmarkHistoryStore = container.benchmarkHistoryStore,
        installedModelsRepository = container.installedModelsRepository,
        memoryMonitor = container.memoryMonitor,
        chatSessionController = container.chatSessionController,
        cacheDir = container.cacheDir,
        deviceModelName = container.deviceModelName,
        ramClassifier = container.ramCompatibilityClassifier,
        documentOutputWriter = container.documentOutputWriter,
    )

    fun createWorkspaceViewModel(): WorkspaceViewModel = WorkspaceViewModel(
        commandExecutor = container.commandExecutor,
        workspacesRepository = container.workspacesRepository,
        commandHistoryStore = container.commandHistoryStore,
        gitTokenStore = container.gitTokenStore,
        workspaceFileSystemResolver = container.workspaceFileSystemResolver,
        workspaceFolderBridge = container.workspaceFolderBridge,
        gitWorkflowService = container.gitWorkflowService,
        toolRegistry = container.toolRegistry,
    )

    fun createToolsManagementViewModel(): ToolsManagementViewModel = ToolsManagementViewModel(
        builtInTools = container.toolRegistry.listTools(),
        mcpServersRepository = container.mcpServersRepository,
        customToolsRepository = container.customToolsRepository,
        mcpTransport = container.mcpTransport,
        toolSecretStore = container.toolSecretStore,
        customShellExecutor = container.customShellExecutor,
        customWebhookExecutor = container.customWebhookExecutor,
        connectivityProvider = container.connectivityProvider,
        dynamicToolRegistryManager = container.dynamicToolRegistryManager,
    )

    fun createAll(): DesktopViewModels = DesktopViewModels(
        modelsViewModel = createModelsViewModel(),
        chatViewModel = createChatViewModel(),
        benchmarkViewModel = createBenchmarkViewModel(),
        workspaceViewModel = createWorkspaceViewModel(),
        toolsManagementViewModel = createToolsManagementViewModel(),
    )
}

/**
 * Application-scoped dependency injection container for CinchRT Compose Desktop.
 */
class DesktopAppContainer internal constructor(
    val appConfigDir: File,
    val cacheDir: File,
    val modelsDir: File,
    val windowsDxcPreloader: WindowsDxcPreloader,
    val gpuAcceleratorSetupController: GpuAcceleratorSetupController,
    val liteRtLmClient: LiteRtLmClient?,
    val catalogLoader: CatalogLoader,
    val catalogEntries: List<ModelCatalogEntry>,
    val ramCompatibilityClassifier: RamCompatibilityClassifier,
    val memoryMonitor: DeviceMemoryMonitor,
    val secretVault: DesktopEncryptedSecretVault,
    val hfTokenStore: HfTokenStore,
    val installedModelsRepository: InstalledModelsRepository,
    val benchmarkHistoryStore: BenchmarkHistoryStore,
    val modelDownloadManager: DesktopModelDownloadManager?,
    val modelDownloadController: ModelDownloadController,
    val modelFileTransfer: ModelFileTransfer,
    val inferenceEngine: InferenceEngine,
    val toolCallProbeSuite: ToolCallProbeSuite,
    val chatSessionController: ChatSessionController,
    val benchmarkRunner: BenchmarkRunner,
    val commandExecutor: CommandExecutor,
    val workspacesRepository: WorkspacesRepository,
    val commandHistoryStore: CommandHistoryStore,
    val gitTokenStore: GitTokenStore,
    val workspaceFileSystemResolver: WorkspaceFileSystemResolver,
    val workspaceFolderBridge: WorkspaceFolderBridge,
    val documentOutputWriter: DocumentOutputWriter,
    val gitWorkflowService: GitWorkflowService,
    val connectivityProvider: NetworkConnectivityProvider,
    val webSearchTokenStore: WebSearchTokenStore,
    val webSearchProvider: WebSearchProvider,
    val webPageFetcher: WebPageFetcher,
    val toolSecretStore: ToolSecretStore,
    val mcpServersRepository: McpServersRepository,
    val customToolsRepository: CustomToolsRepository,
    val mcpTransport: McpClientTransport,
    val customShellExecutor: CustomShellExecutor,
    val customWebhookExecutor: CustomWebhookExecutor,
    val dynamicToolRegistryManager: DynamicToolRegistryManager,
    val toolRegistry: ToolRegistry,
    val deviceModelName: String,
    val appScope: CoroutineScope,
    private val shutdownUnloadTimeoutMs: Long = DEFAULT_SHUTDOWN_UNLOAD_TIMEOUT_MS,
) : Closeable {

    private val shutdownExecuted = AtomicBoolean(false)

    val viewModelFactory: DesktopViewModelFactory by lazy {
        DesktopViewModelFactory(this)
    }

    /**
     * Deterministically stops in-flight downloads, stops active chat/agent generation, unloads any
     * active [InferenceEngine] within a bounded timeout, and cancels [appScope]. Idempotent across
     * repeated calls.
     */
    suspend fun shutdown() {
        if (!shutdownExecuted.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            runCatching { gpuAcceleratorSetupController.cancelDownload() }
            runCatching { modelDownloadManager?.shutdown() }
            runCatching { chatSessionController.stopGeneration() }
            runCatching {
                withTimeoutOrNull(shutdownUnloadTimeoutMs) {
                    chatSessionController.unloadModel()
                }
            }
            runCatching { appScope.cancel() }
        }
    }

    override fun close() {
        runBlocking { shutdown() }
    }

    companion object {
        const val ENV_CONFIG_DIR = "CINCHRT_CONFIG_DIR"
        const val SYS_PROP_CONFIG_DIR = "cinchrt.config.dir"
        const val ENV_CACHE_DIR = "CINCHRT_CACHE_DIR"
        const val SYS_PROP_CACHE_DIR = "cinchrt.cache.dir"
        const val MODELS_DIR_NAME = "models"
        const val DEFAULT_SHUTDOWN_UNLOAD_TIMEOUT_MS = 5_000L

        fun resolveDefaultConfigDir(
            osName: String = System.getProperty("os.name", ""),
            envProvider: (String) -> String? = System::getenv,
            sysPropProvider: (String) -> String? = System::getProperty,
            userHome: String = System.getProperty("user.home", "."),
        ): File {
            sysPropProvider(SYS_PROP_CONFIG_DIR)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { return File(it) }

            envProvider(ENV_CONFIG_DIR)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { return File(it) }

            val trimmedOs = osName.trim()
            if (trimmedOs.startsWith("Windows", ignoreCase = true)) {
                val localAppData = envProvider("LOCALAPPDATA")?.trim()?.takeIf { it.isNotEmpty() }
                val appData = envProvider("APPDATA")?.trim()?.takeIf { it.isNotEmpty() }
                val base = localAppData ?: appData
                if (base != null) {
                    return File(base, "CinchRT")
                }
                return File(userHome, "AppData/Local/CinchRT")
            }

            return DesktopExecutionDefaults.defaultAppConfigDir(
                osName = osName,
                envProvider = envProvider,
                userHome = userHome,
            )
        }

        fun resolveDefaultCacheDir(
            appConfigDir: File = resolveDefaultConfigDir(),
            osName: String = System.getProperty("os.name", ""),
            envProvider: (String) -> String? = System::getenv,
            sysPropProvider: (String) -> String? = System::getProperty,
            userHome: String = System.getProperty("user.home", "."),
        ): File {
            sysPropProvider(SYS_PROP_CACHE_DIR)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { return File(it) }

            envProvider(ENV_CACHE_DIR)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { return File(it) }

            val trimmedOs = osName.trim()
            return when {
                trimmedOs.startsWith("Windows", ignoreCase = true) -> {
                    val localAppData = envProvider("LOCALAPPDATA")?.trim()?.takeIf { it.isNotEmpty() }
                    if (localAppData != null) {
                        File(File(localAppData, "CinchRT"), "cache")
                    } else {
                        File(appConfigDir, "cache")
                    }
                }
                trimmedOs.startsWith("Mac", ignoreCase = true) -> {
                    File(userHome, "Library/Caches/CinchRT")
                }
                else -> {
                    val xdgCache = envProvider("XDG_CACHE_HOME")?.trim()?.takeIf { it.isNotEmpty() }
                    if (xdgCache != null) {
                        File(xdgCache, "cinchrt")
                    } else {
                        File(userHome, ".cache/cinchrt")
                    }
                }
            }
        }

        fun createProduction(
            appConfigDir: File = resolveDefaultConfigDir(),
            cacheDir: File = resolveDefaultCacheDir(appConfigDir),
        ): DesktopAppContainer {
            appConfigDir.mkdirs()
            cacheDir.mkdirs()
            val modelsDir = File(appConfigDir, MODELS_DIR_NAME).apply { mkdirs() }

            val windowsDxcPreloader = WindowsDxcPreloader(appConfigDir = appConfigDir)
            val liteRtLmClient = DesktopLiteRtLmClient(windowsDxcPreloader = windowsDxcPreloader)
            val memoryMonitor = DesktopDeviceMemoryMonitor()
            val engineFactory = LiteRtLmBackendEngineFactory(
                client = liteRtLmClient,
                memoryMonitor = memoryMonitor,
                ioDispatcher = Dispatchers.IO,
            )
            val inferenceEngine = LiteRtLmInferenceEngine(factory = engineFactory)

            return assemble(
                appConfigDir = appConfigDir,
                cacheDir = cacheDir,
                modelsDir = modelsDir,
                windowsDxcPreloader = windowsDxcPreloader,
                liteRtLmClient = liteRtLmClient,
                inferenceEngine = inferenceEngine,
                memoryMonitor = memoryMonitor,
                deviceModelName = resolveDeviceModelName(),
                mainDispatcher = Dispatchers.Main.immediate,
            )
        }

        internal fun createForTesting(
            appConfigDir: File,
            cacheDir: File,
            inferenceEngine: InferenceEngine,
            memoryMonitor: DeviceMemoryMonitor = DesktopDeviceMemoryMonitor(),
            secretVault: DesktopEncryptedSecretVault = DesktopEncryptedSecretVault(appConfigDir),
            hfTokenStore: HfTokenStore = DesktopHfTokenStore(secretVault),
            gitTokenStore: GitTokenStore = DesktopGitTokenStore(secretVault),
            webSearchTokenStore: WebSearchTokenStore = DesktopWebSearchTokenStore(secretVault),
            toolSecretStore: ToolSecretStore = DesktopToolSecretStore(secretVault),
            modelDownloadController: ModelDownloadController? = null,
            modelFileTransfer: ModelFileTransfer? = null,
            commandExecutor: CommandExecutor? = null,
            workspaceFileSystemResolver: WorkspaceFileSystemResolver = DesktopWorkspaceFileSystemResolver(),
            workspaceFolderBridge: WorkspaceFolderBridge = DesktopWorkspaceFolderBridge(),
            documentOutputWriter: DocumentOutputWriter = DesktopDocumentOutputWriter(),
            connectivityProvider: NetworkConnectivityProvider = DesktopConnectivityProvider(),
            webSearchProvider: WebSearchProvider = OkHttpWebSearchProvider(webSearchTokenStore),
            webPageFetcher: WebPageFetcher = OkHttpWebPageFetcher(),
            mcpTransport: McpClientTransport? = null,
            customShellExecutor: CustomShellExecutor? = null,
            customWebhookExecutor: CustomWebhookExecutor? = null,
            benchmarkRunner: BenchmarkRunner = BenchmarkRunner(engine = inferenceEngine),
            catalogEntries: List<ModelCatalogEntry> = CatalogLoader.loadDefault(),
            deviceModelName: String = "Desktop JVM (Test)",
            mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
            shutdownUnloadTimeoutMs: Long = DEFAULT_SHUTDOWN_UNLOAD_TIMEOUT_MS,
            gpuAcceleratorSetupController: GpuAcceleratorSetupController = NoOpGpuAcceleratorSetupController,
        ): DesktopAppContainer {
            appConfigDir.mkdirs()
            cacheDir.mkdirs()
            val modelsDir = File(appConfigDir, MODELS_DIR_NAME).apply { mkdirs() }
            val windowsDxcPreloader = WindowsDxcPreloader(appConfigDir = appConfigDir)

            return assemble(
                appConfigDir = appConfigDir,
                cacheDir = cacheDir,
                modelsDir = modelsDir,
                windowsDxcPreloader = windowsDxcPreloader,
                gpuAcceleratorSetupControllerOverride = gpuAcceleratorSetupController,
                liteRtLmClient = null,
                inferenceEngine = inferenceEngine,
                memoryMonitor = memoryMonitor,
                secretVault = secretVault,
                hfTokenStore = hfTokenStore,
                gitTokenStore = gitTokenStore,
                webSearchTokenStore = webSearchTokenStore,
                toolSecretStore = toolSecretStore,
                modelDownloadControllerOverride = modelDownloadController,
                modelFileTransferOverride = modelFileTransfer,
                commandExecutorOverride = commandExecutor,
                workspaceFileSystemResolver = workspaceFileSystemResolver,
                workspaceFolderBridge = workspaceFolderBridge,
                documentOutputWriter = documentOutputWriter,
                connectivityProvider = connectivityProvider,
                webSearchProvider = webSearchProvider,
                webPageFetcher = webPageFetcher,
                mcpTransportOverride = mcpTransport,
                customShellExecutorOverride = customShellExecutor,
                customWebhookExecutorOverride = customWebhookExecutor,
                benchmarkRunner = benchmarkRunner,
                catalogEntries = catalogEntries,
                deviceModelName = deviceModelName,
                mainDispatcher = mainDispatcher,
                shutdownUnloadTimeoutMs = shutdownUnloadTimeoutMs,
            )
        }

        private fun assemble(
            appConfigDir: File,
            cacheDir: File,
            modelsDir: File,
            windowsDxcPreloader: WindowsDxcPreloader,
            gpuAcceleratorSetupControllerOverride: GpuAcceleratorSetupController? = null,
            liteRtLmClient: LiteRtLmClient?,
            inferenceEngine: InferenceEngine,
            memoryMonitor: DeviceMemoryMonitor,
            secretVault: DesktopEncryptedSecretVault = DesktopEncryptedSecretVault(appConfigDir),
            hfTokenStore: HfTokenStore = DesktopHfTokenStore(secretVault),
            gitTokenStore: GitTokenStore = DesktopGitTokenStore(secretVault),
            webSearchTokenStore: WebSearchTokenStore = DesktopWebSearchTokenStore(secretVault),
            toolSecretStore: ToolSecretStore = DesktopToolSecretStore(secretVault),
            modelDownloadControllerOverride: ModelDownloadController? = null,
            modelFileTransferOverride: ModelFileTransfer? = null,
            commandExecutorOverride: CommandExecutor? = null,
            workspaceFileSystemResolver: WorkspaceFileSystemResolver = DesktopWorkspaceFileSystemResolver(),
            workspaceFolderBridge: WorkspaceFolderBridge = DesktopWorkspaceFolderBridge(),
            documentOutputWriter: DocumentOutputWriter = DesktopDocumentOutputWriter(),
            connectivityProvider: NetworkConnectivityProvider = DesktopConnectivityProvider(),
            webSearchProvider: WebSearchProvider = OkHttpWebSearchProvider(webSearchTokenStore),
            webPageFetcher: WebPageFetcher = OkHttpWebPageFetcher(),
            mcpTransportOverride: McpClientTransport? = null,
            customShellExecutorOverride: CustomShellExecutor? = null,
            customWebhookExecutorOverride: CustomWebhookExecutor? = null,
            benchmarkRunner: BenchmarkRunner = BenchmarkRunner(engine = inferenceEngine),
            catalogEntries: List<ModelCatalogEntry> = CatalogLoader.loadDefault(),
            deviceModelName: String,
            mainDispatcher: CoroutineDispatcher,
            shutdownUnloadTimeoutMs: Long = DEFAULT_SHUTDOWN_UNLOAD_TIMEOUT_MS,
        ): DesktopAppContainer {
            val appScope = CoroutineScope(SupervisorJob() + mainDispatcher)
            val gpuAcceleratorSetupController = gpuAcceleratorSetupControllerOverride ?: run {
                val downloader = WindowsDxcDownloader(
                    appConfigDir = appConfigDir,
                    windowsDxcPreloader = windowsDxcPreloader,
                )
                DesktopGpuAcceleratorSetupController(
                    downloader = downloader,
                    preloader = windowsDxcPreloader,
                    scope = appScope,
                )
            }
            val installedModelsRepository = InstalledModelsRepository(appConfigDir)
            val benchmarkHistoryStore = BenchmarkHistoryStore(appConfigDir)
            val workspacesRepository = WorkspacesRepository(appConfigDir)
            val mcpServersRepository = McpServersRepository(appConfigDir)
            val customToolsRepository = CustomToolsRepository(appConfigDir)

            val combinedRedactor: (String) -> String = { text ->
                toolSecretStore.redactSecrets(
                    webSearchTokenStore.redactSecrets(
                        gitTokenStore.redactSecrets(
                            hfTokenStore.redactSecrets(text),
                        ),
                    ),
                )
            }

            val defaultDownloadManager = if (modelDownloadControllerOverride == null) {
                DesktopModelDownloadManager(
                    installedModelsRepository = installedModelsRepository,
                    hfTokenStore = hfTokenStore,
                    modelsDir = modelsDir,
                    scope = appScope,
                )
            } else {
                null
            }
            val modelDownloadController = modelDownloadControllerOverride ?: defaultDownloadManager!!
            val modelFileTransfer = modelFileTransferOverride ?: DesktopModelFileTransfer(
                modelsDir = modelsDir,
                installedModelsRepository = installedModelsRepository,
            )

            val commandExecutor = commandExecutorOverride ?: ProcessBuilderCommandExecutor(
                secretRedactor = combinedRedactor,
            )
            val commandHistoryStore = CommandHistoryStore(
                filesDir = appConfigDir,
                secretRedactor = combinedRedactor,
            )
            val gitWorkflowService = GitWorkflowService(
                executor = commandExecutor,
                gitExecutablePath = DesktopExecutionDefaults.defaultGitExecutable(),
                workspacesBaseDir = DesktopExecutionDefaults.defaultWorkspacesBaseDir(appConfigDir),
                secretRedactor = combinedRedactor,
            )

            val workspaceDirProvider: () -> String? = {
                workspacesRepository.activeWorkspace.value?.termuxPath?.takeIf { it.isNotBlank() }
            }

            val toolRegistry = createCombinedToolRegistry(
                workspacesRepository = workspacesRepository,
                workspaceFileSystemResolver = workspaceFileSystemResolver,
                commandExecutor = commandExecutor,
                gitWorkflowService = gitWorkflowService,
                workspaceDirProvider = workspaceDirProvider,
                secretRedactor = combinedRedactor,
                connectivityProvider = connectivityProvider,
                webSearchProvider = webSearchProvider,
                webPageFetcher = webPageFetcher,
            )

            val mcpTransport = mcpTransportOverride ?: CompositeMcpClientTransport(
                httpTransport = OkHttpMcpHttpTransport(secretStore = toolSecretStore),
                stdioTransport = ProcessBuilderStdioMcpTransport(
                    workspaceDirProvider = workspaceDirProvider,
                    secretRedactor = combinedRedactor,
                ),
            )

            val customShellExecutor = customShellExecutorOverride ?: when (commandExecutor) {
                is ProcessBuilderCommandExecutor -> DesktopCustomShellExecutor(
                    commandExecutor = commandExecutor,
                    workspaceDirProvider = workspaceDirProvider,
                    secretRedactor = combinedRedactor,
                )
                else -> TermuxCustomShellExecutor(
                    commandExecutor = commandExecutor,
                    termuxDirProvider = workspaceDirProvider,
                    shellExecutablePath = DesktopExecutionDefaults.defaultShellExecutable(),
                    secretRedactor = combinedRedactor,
                )
            }

            val customWebhookExecutor = customWebhookExecutorOverride
                ?: OkHttpCustomWebhookExecutor(secretStore = toolSecretStore)

            val dynamicToolRegistryManager = DynamicToolRegistryManager(
                builtInTools = toolRegistry.listTools(),
                mcpServersFlow = mcpServersRepository.servers,
                customToolsFlow = customToolsRepository.tools,
                mcpTransport = mcpTransport,
                customShellExecutor = customShellExecutor,
                customWebhookExecutor = customWebhookExecutor,
                connectivityProvider = connectivityProvider,
                scope = appScope,
            )

            val chatSessionController = ChatSessionController(
                api = com.cinchrt.app.chat.HttpChatClient(com.cinchrt.desktop.storage.DesktopConnectionStore(secretVault)),
                engine = inferenceEngine,
                scope = appScope,
                toolRegistryProvider = { dynamicToolRegistryManager.currentRegistry() },
                connectivityProvider = connectivityProvider,
                activeWorkspace = workspacesRepository.activeWorkspace,
                workspaceContextProvider = {
                    workspacesRepository.activeWorkspace.value?.let { "${it.displayName} (${it.backing.name})" }
                },
            )

            return DesktopAppContainer(
                appConfigDir = appConfigDir,
                cacheDir = cacheDir,
                modelsDir = modelsDir,
                windowsDxcPreloader = windowsDxcPreloader,
                gpuAcceleratorSetupController = gpuAcceleratorSetupController,
                liteRtLmClient = liteRtLmClient,
                catalogLoader = CatalogLoader,
                catalogEntries = catalogEntries,
                ramCompatibilityClassifier = RamCompatibilityClassifier,
                memoryMonitor = memoryMonitor,
                secretVault = secretVault,
                hfTokenStore = hfTokenStore,
                installedModelsRepository = installedModelsRepository,
                benchmarkHistoryStore = benchmarkHistoryStore,
                modelDownloadManager = defaultDownloadManager,
                modelDownloadController = modelDownloadController,
                modelFileTransfer = modelFileTransfer,
                inferenceEngine = inferenceEngine,
                toolCallProbeSuite = ToolCallProbeSuite,
                chatSessionController = chatSessionController,
                benchmarkRunner = benchmarkRunner,
                commandExecutor = commandExecutor,
                workspacesRepository = workspacesRepository,
                commandHistoryStore = commandHistoryStore,
                gitTokenStore = gitTokenStore,
                workspaceFileSystemResolver = workspaceFileSystemResolver,
                workspaceFolderBridge = workspaceFolderBridge,
                documentOutputWriter = documentOutputWriter,
                gitWorkflowService = gitWorkflowService,
                connectivityProvider = connectivityProvider,
                webSearchTokenStore = webSearchTokenStore,
                webSearchProvider = webSearchProvider,
                webPageFetcher = webPageFetcher,
                toolSecretStore = toolSecretStore,
                mcpServersRepository = mcpServersRepository,
                customToolsRepository = customToolsRepository,
                mcpTransport = mcpTransport,
                customShellExecutor = customShellExecutor,
                customWebhookExecutor = customWebhookExecutor,
                dynamicToolRegistryManager = dynamicToolRegistryManager,
                toolRegistry = toolRegistry,
                deviceModelName = deviceModelName,
                appScope = appScope,
                shutdownUnloadTimeoutMs = shutdownUnloadTimeoutMs,
            )
        }

        private fun createCombinedToolRegistry(
            workspacesRepository: WorkspacesRepository,
            workspaceFileSystemResolver: WorkspaceFileSystemResolver,
            commandExecutor: CommandExecutor,
            gitWorkflowService: GitWorkflowService,
            workspaceDirProvider: () -> String?,
            secretRedactor: (String) -> String,
            connectivityProvider: NetworkConnectivityProvider,
            webSearchProvider: WebSearchProvider,
            webPageFetcher: WebPageFetcher,
        ): ToolRegistry {
            val coreRegistry = CoreCodingTools.createRegistry(
                fileSystemProvider = {
                    workspacesRepository.activeWorkspace.value?.let { workspace ->
                        workspaceFileSystemResolver.resolve(workspace).getOrNull()
                    }
                },
                commandExecutor = commandExecutor,
                gitWorkflowService = gitWorkflowService,
                termuxDirProvider = workspaceDirProvider,
                shellExecutablePath = DesktopExecutionDefaults.defaultShellExecutable(),
                secretRedactor = secretRedactor,
            )
            val coreTools = coreRegistry.listToolNames().mapNotNull { coreRegistry.getTool(it) }
            val webTools = WebTools.createTools(
                connectivityProvider = connectivityProvider,
                searchProvider = webSearchProvider,
                pageFetcher = webPageFetcher,
            )
            return ToolRegistry(coreTools + webTools)
        }

        private fun resolveDeviceModelName(): String {
            val osName = System.getProperty("os.name", "Desktop").trim().ifEmpty { "Desktop" }
            val osArch = System.getProperty("os.arch", "JVM").trim().ifEmpty { "JVM" }
            return "Desktop ($osName / $osArch)"
        }
    }
}
