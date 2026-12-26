package com.cinchrt.app

import android.content.Context
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.work.WorkManager
import com.cinchrt.app.mcp.CompositeMcpClientTransport
import com.cinchrt.app.mcp.McpServersRepository
import com.cinchrt.app.mcp.OkHttpMcpHttpTransport
import com.cinchrt.app.mcp.TermuxStdioMcpTransport
import com.cinchrt.app.models.AndroidModelFileTransfer
import com.cinchrt.app.models.AndroidSafOutputStreamSink
import com.cinchrt.app.models.AndroidSafStreamSource
import com.cinchrt.app.models.HfAuthClient
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.models.KeystoreHfTokenStore
import com.cinchrt.app.models.ModelDownloadManager
import com.cinchrt.app.models.ModelDownloadWorker
import com.cinchrt.app.models.ModelFileTransfer
import com.cinchrt.app.models.SafModelExporter
import com.cinchrt.app.models.SafModelImporter
import com.cinchrt.app.models.SafOutputStreamSink
import com.cinchrt.app.models.SafStreamSource
import com.cinchrt.app.runtime.AndroidDeviceMemoryMonitor
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.runtime.LiteRtLmBackendEngineFactory
import com.cinchrt.app.runtime.LiteRtLmInferenceEngine
import com.cinchrt.app.runtime.SdkLiteRtLmClient
import com.cinchrt.app.storage.BenchmarkHistoryStore
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.app.termux.TermuxCommandBridge
import com.cinchrt.app.tools.CustomToolsRepository
import com.cinchrt.app.tools.DynamicToolRegistryManager
import com.cinchrt.app.tools.KeystoreToolSecretStore
import com.cinchrt.app.tools.OkHttpCustomWebhookExecutor
import com.cinchrt.app.tools.TermuxCustomShellExecutor
import com.cinchrt.app.tools.ToolSecretStore
import com.cinchrt.app.ui.benchmark.BenchmarkViewModel
import com.cinchrt.app.ui.chat.ChatViewModel
import com.cinchrt.app.ui.models.ModelsViewModel
import com.cinchrt.app.ui.tools.ToolsManagementViewModel
import com.cinchrt.app.ui.workspace.WorkspaceViewModel
import com.cinchrt.app.web.AndroidConnectivityProvider
import com.cinchrt.app.web.KeystoreWebSearchTokenStore
import com.cinchrt.app.web.OkHttpWebPageFetcher
import com.cinchrt.app.web.OkHttpWebSearchProvider
import com.cinchrt.app.web.WebSearchTokenStore
import com.cinchrt.app.workspace.AndroidDocumentOutputWriter
import com.cinchrt.app.workspace.AndroidSafTreeRootProvider
import com.cinchrt.app.workspace.AndroidWorkspaceFileSystemResolver
import com.cinchrt.app.workspace.AndroidWorkspaceFolderBridge
import com.cinchrt.app.workspace.CommandHistoryStore
import com.cinchrt.app.workspace.DocumentOutputWriter
import com.cinchrt.app.workspace.GitTokenStore
import com.cinchrt.app.workspace.KeystoreGitTokenStore
import com.cinchrt.app.workspace.SafTreeRootProvider
import com.cinchrt.app.workspace.WorkspaceFileSystemResolver
import com.cinchrt.app.workspace.WorkspaceFolderBridge
import com.cinchrt.app.workspace.WorkspacesRepository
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
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * Manual dependency injection container holding CinchRT's application-scoped services,
 * repositories, runtime engine, and ViewModel factory.
 */
class AppContainer internal constructor(
    val appContext: Context,
    val filesDir: File,
    val cacheDir: File,
    val modelsDir: File,
    val catalogLoader: CatalogLoader,
    val catalogEntries: List<ModelCatalogEntry>,
    val ramCompatibilityClassifier: RamCompatibilityClassifier,
    val memoryMonitor: DeviceMemoryMonitor,
    val hfTokenStore: HfTokenStore,
    val installedModelsRepository: InstalledModelsRepository,
    val benchmarkHistoryStore: BenchmarkHistoryStore,
    val modelDownloadManager: ModelDownloadManager,
    val safModelImporter: SafModelImporter,
    val safModelExporter: SafModelExporter,
    val modelFileTransfer: ModelFileTransfer,
    val inferenceEngine: InferenceEngine,
    val toolCallProbeSuite: ToolCallProbeSuite,
    val chatSessionController: ChatSessionController,
    val benchmarkRunner: BenchmarkRunner,
    val commandExecutor: CommandExecutor,
    val workspacesRepository: WorkspacesRepository,
    val commandHistoryStore: CommandHistoryStore,
    val gitTokenStore: GitTokenStore,
    val safTreeRootProvider: SafTreeRootProvider,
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
) {
    val viewModelFactory: ViewModelProvider.Factory by lazy {
        CinchRtViewModelFactory(this)
    }

    companion object {
        fun createProduction(context: Context): AppContainer {
            val appContext = context.applicationContext ?: context
            val filesDir = appContext.filesDir
            val cacheDir = appContext.cacheDir
            val modelsDir = File(filesDir, ModelDownloadWorker.MODELS_DIR_NAME).apply { mkdirs() }
            val catalogLoader = CatalogLoader
            val catalogEntries = catalogLoader.loadDefault()
            val ramClassifier = RamCompatibilityClassifier
            val memoryMonitor = AndroidDeviceMemoryMonitor(appContext)
            val hfTokenStore = KeystoreHfTokenStore(appContext)
            val installedModelsRepository = InstalledModelsRepository(filesDir)
            val benchmarkHistoryStore = BenchmarkHistoryStore(filesDir)
            val modelDownloadManager = ModelDownloadManager(
                context = appContext,
                installedModelsRepository = installedModelsRepository,
                hfTokenStore = hfTokenStore,
                modelsDir = modelsDir,
            )
            val safModelImporter = SafModelImporter(
                context = appContext,
                modelsDir = modelsDir,
                installedModelsRepository = installedModelsRepository,
            )
            val safModelExporter = SafModelExporter(
                context = appContext,
                modelsDir = modelsDir,
            )
            val modelFileTransfer = AndroidModelFileTransfer(
                safModelImporter = safModelImporter,
                safModelExporter = safModelExporter,
            )
            val inferenceEngine = LiteRtLmInferenceEngine(
                factory = LiteRtLmBackendEngineFactory(
                    client = SdkLiteRtLmClient(appContext),
                    memoryMonitor = memoryMonitor,
                    ioDispatcher = Dispatchers.IO,
                ),
            )
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val benchmarkRunner = BenchmarkRunner(engine = inferenceEngine)
            val commandExecutor = TermuxCommandBridge(appContext)
            val workspacesRepository = WorkspacesRepository(filesDir)
            val gitTokenStore = KeystoreGitTokenStore(appContext)
            val webSearchTokenStore = KeystoreWebSearchTokenStore(appContext)
            val toolSecretStore = KeystoreToolSecretStore(appContext)
            val mcpServersRepository = McpServersRepository(filesDir)
            val customToolsRepository = CustomToolsRepository(filesDir)
            val combinedRedactor: (String) -> String = { text ->
                toolSecretStore.redactSecrets(
                    webSearchTokenStore.redactSecrets(gitTokenStore.redactSecrets(text)),
                )
            }
            val commandHistoryStore = CommandHistoryStore(
                filesDir = filesDir,
                secretRedactor = combinedRedactor,
            )
            val safTreeRootProvider = AndroidSafTreeRootProvider(appContext)
            val workspaceFileSystemResolver = AndroidWorkspaceFileSystemResolver(
                safRootProvider = safTreeRootProvider,
                commandExecutor = commandExecutor,
                ioDispatcher = Dispatchers.IO,
            )
            val workspaceFolderBridge = AndroidWorkspaceFolderBridge(appContext)
            val documentOutputWriter = AndroidDocumentOutputWriter(appContext)
            val gitWorkflowService = GitWorkflowService(
                executor = commandExecutor,
                secretRedactor = combinedRedactor,
            )
            val connectivityProvider = AndroidConnectivityProvider(appContext)
            val webSearchProvider = OkHttpWebSearchProvider(webSearchTokenStore)
            val webPageFetcher = OkHttpWebPageFetcher()
            val toolRegistry = createCombinedToolRegistry(
                workspacesRepository = workspacesRepository,
                workspaceFileSystemResolver = workspaceFileSystemResolver,
                commandExecutor = commandExecutor,
                gitWorkflowService = gitWorkflowService,
                secretRedactor = combinedRedactor,
                connectivityProvider = connectivityProvider,
                webSearchProvider = webSearchProvider,
                webPageFetcher = webPageFetcher,
            )
            val termuxDirProvider: () -> String? = {
                workspacesRepository.activeWorkspace.value?.termuxPath?.takeIf { it.isNotBlank() }
            }
            val mcpTransport: McpClientTransport = CompositeMcpClientTransport(
                httpTransport = OkHttpMcpHttpTransport(secretStore = toolSecretStore),
                stdioTransport = TermuxStdioMcpTransport(
                    executor = commandExecutor,
                    termuxDirProvider = termuxDirProvider,
                    secretRedactor = combinedRedactor,
                ),
            )
            val customShellExecutor: CustomShellExecutor = TermuxCustomShellExecutor(
                commandExecutor = commandExecutor,
                termuxDirProvider = termuxDirProvider,
                secretRedactor = combinedRedactor,
            )
            val customWebhookExecutor: CustomWebhookExecutor = OkHttpCustomWebhookExecutor(
                secretStore = toolSecretStore,
            )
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
            val chatSessionController = createChatSessionController(
                context = appContext,
                engine = inferenceEngine,
                scope = appScope,
                dynamicToolRegistryManager = dynamicToolRegistryManager,
                connectivityProvider = connectivityProvider,
                workspacesRepository = workspacesRepository,
            )

            return AppContainer(
                appContext = appContext,
                filesDir = filesDir,
                cacheDir = cacheDir,
                modelsDir = modelsDir,
                catalogLoader = catalogLoader,
                catalogEntries = catalogEntries,
                ramCompatibilityClassifier = ramClassifier,
                memoryMonitor = memoryMonitor,
                hfTokenStore = hfTokenStore,
                installedModelsRepository = installedModelsRepository,
                benchmarkHistoryStore = benchmarkHistoryStore,
                modelDownloadManager = modelDownloadManager,
                safModelImporter = safModelImporter,
                safModelExporter = safModelExporter,
                modelFileTransfer = modelFileTransfer,
                inferenceEngine = inferenceEngine,
                toolCallProbeSuite = ToolCallProbeSuite,
                chatSessionController = chatSessionController,
                benchmarkRunner = benchmarkRunner,
                commandExecutor = commandExecutor,
                workspacesRepository = workspacesRepository,
                commandHistoryStore = commandHistoryStore,
                gitTokenStore = gitTokenStore,
                safTreeRootProvider = safTreeRootProvider,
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
                deviceModelName = resolveDeviceModelName(),
                appScope = appScope,
            )
        }

        @VisibleForTesting
        internal fun createForTesting(
            context: Context,
            filesDir: File,
            cacheDir: File,
            inferenceEngine: InferenceEngine,
            memoryMonitor: DeviceMemoryMonitor = AndroidDeviceMemoryMonitor(context),
            hfTokenStore: HfTokenStore = KeystoreHfTokenStore(context),
            safStreamSource: SafStreamSource = AndroidSafStreamSource(context),
            safOutputStreamSink: SafOutputStreamSink = AndroidSafOutputStreamSink(context),
            workManager: WorkManager = WorkManager.getInstance(context.applicationContext ?: context),
            catalogEntries: List<ModelCatalogEntry> = CatalogLoader.loadDefault(),
            deviceModelName: String = "Pixel Fold (Test)",
            mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
            benchmarkRunner: BenchmarkRunner = BenchmarkRunner(engine = inferenceEngine),
            commandExecutor: CommandExecutor = TermuxCommandBridge(context),
            gitTokenStore: GitTokenStore = KeystoreGitTokenStore(context),
            safTreeRootProvider: SafTreeRootProvider = AndroidSafTreeRootProvider(context),
            connectivityProvider: NetworkConnectivityProvider = AndroidConnectivityProvider(context),
            webSearchTokenStore: WebSearchTokenStore = KeystoreWebSearchTokenStore(context),
            webSearchProvider: WebSearchProvider = OkHttpWebSearchProvider(webSearchTokenStore),
            webPageFetcher: WebPageFetcher = OkHttpWebPageFetcher(),
            toolSecretStore: ToolSecretStore = KeystoreToolSecretStore(context),
            mcpTransport: McpClientTransport? = null,
            customShellExecutor: CustomShellExecutor? = null,
            customWebhookExecutor: CustomWebhookExecutor? = null,
            modelFileTransfer: ModelFileTransfer? = null,
            workspaceFolderBridge: WorkspaceFolderBridge? = null,
            documentOutputWriter: DocumentOutputWriter? = null,
            chatApi: com.cinchrt.shared.chat.ChatCompletionClient? = null,
        ): AppContainer {
            val appContext = context.applicationContext ?: context
            filesDir.mkdirs()
            cacheDir.mkdirs()
            val modelsDir = File(filesDir, ModelDownloadWorker.MODELS_DIR_NAME).apply { mkdirs() }
            val installedModelsRepository = InstalledModelsRepository(filesDir)
            val benchmarkHistoryStore = BenchmarkHistoryStore(filesDir)
            val modelDownloadManager = ModelDownloadManager(
                context = appContext,
                installedModelsRepository = installedModelsRepository,
                hfTokenStore = hfTokenStore,
                modelsDir = modelsDir,
                workManager = workManager,
                hfAuthClient = HfAuthClient(hfTokenStore),
            )
            val safModelImporter = SafModelImporter(
                modelsDir = modelsDir,
                streamSource = safStreamSource,
                installedModelsRepository = installedModelsRepository,
            )
            val safModelExporter = SafModelExporter(
                modelsDir = modelsDir,
                outputStreamSink = safOutputStreamSink,
            )
            val resolvedModelFileTransfer = modelFileTransfer ?: AndroidModelFileTransfer(
                safModelImporter = safModelImporter,
                safModelExporter = safModelExporter,
            )
            val appScope = CoroutineScope(SupervisorJob() + mainDispatcher)
            val workspacesRepository = WorkspacesRepository(filesDir)
            val mcpServersRepository = McpServersRepository(filesDir)
            val customToolsRepository = CustomToolsRepository(filesDir)
            val combinedRedactor: (String) -> String = { text ->
                toolSecretStore.redactSecrets(
                    webSearchTokenStore.redactSecrets(gitTokenStore.redactSecrets(text)),
                )
            }
            val commandHistoryStore = CommandHistoryStore(
                filesDir = filesDir,
                secretRedactor = combinedRedactor,
            )
            val workspaceFileSystemResolver = AndroidWorkspaceFileSystemResolver(
                safRootProvider = safTreeRootProvider,
                commandExecutor = commandExecutor,
                ioDispatcher = Dispatchers.IO,
            )
            val resolvedWorkspaceFolderBridge = workspaceFolderBridge
                ?: AndroidWorkspaceFolderBridge(appContext)
            val resolvedDocumentOutputWriter = documentOutputWriter
                ?: AndroidDocumentOutputWriter(appContext)
            val gitWorkflowService = GitWorkflowService(
                executor = commandExecutor,
                secretRedactor = combinedRedactor,
            )
            val toolRegistry = createCombinedToolRegistry(
                workspacesRepository = workspacesRepository,
                workspaceFileSystemResolver = workspaceFileSystemResolver,
                commandExecutor = commandExecutor,
                gitWorkflowService = gitWorkflowService,
                secretRedactor = combinedRedactor,
                connectivityProvider = connectivityProvider,
                webSearchProvider = webSearchProvider,
                webPageFetcher = webPageFetcher,
            )
            val termuxDirProvider: () -> String? = {
                workspacesRepository.activeWorkspace.value?.termuxPath?.takeIf { it.isNotBlank() }
            }
            val resolvedMcpTransport: McpClientTransport = mcpTransport ?: CompositeMcpClientTransport(
                httpTransport = OkHttpMcpHttpTransport(secretStore = toolSecretStore),
                stdioTransport = TermuxStdioMcpTransport(
                    executor = commandExecutor,
                    termuxDirProvider = termuxDirProvider,
                    secretRedactor = combinedRedactor,
                ),
            )
            val resolvedCustomShellExecutor: CustomShellExecutor = customShellExecutor
                ?: TermuxCustomShellExecutor(
                    commandExecutor = commandExecutor,
                    termuxDirProvider = termuxDirProvider,
                    secretRedactor = combinedRedactor,
                )
            val resolvedCustomWebhookExecutor: CustomWebhookExecutor = customWebhookExecutor
                ?: OkHttpCustomWebhookExecutor(secretStore = toolSecretStore)
            val dynamicToolRegistryManager = DynamicToolRegistryManager(
                builtInTools = toolRegistry.listTools(),
                mcpServersFlow = mcpServersRepository.servers,
                customToolsFlow = customToolsRepository.tools,
                mcpTransport = resolvedMcpTransport,
                customShellExecutor = resolvedCustomShellExecutor,
                customWebhookExecutor = resolvedCustomWebhookExecutor,
                connectivityProvider = connectivityProvider,
                scope = appScope,
            )
            val chatSessionController = createChatSessionController(
                chatApi = chatApi,
                context = appContext,
                engine = inferenceEngine,
                scope = appScope,
                dynamicToolRegistryManager = dynamicToolRegistryManager,
                connectivityProvider = connectivityProvider,
                workspacesRepository = workspacesRepository,
            )

            return AppContainer(
                appContext = appContext,
                filesDir = filesDir,
                cacheDir = cacheDir,
                modelsDir = modelsDir,
                catalogLoader = CatalogLoader,
                catalogEntries = catalogEntries,
                ramCompatibilityClassifier = RamCompatibilityClassifier,
                memoryMonitor = memoryMonitor,
                hfTokenStore = hfTokenStore,
                installedModelsRepository = installedModelsRepository,
                benchmarkHistoryStore = benchmarkHistoryStore,
                modelDownloadManager = modelDownloadManager,
                safModelImporter = safModelImporter,
                safModelExporter = safModelExporter,
                modelFileTransfer = resolvedModelFileTransfer,
                inferenceEngine = inferenceEngine,
                toolCallProbeSuite = ToolCallProbeSuite,
                chatSessionController = chatSessionController,
                benchmarkRunner = benchmarkRunner,
                commandExecutor = commandExecutor,
                workspacesRepository = workspacesRepository,
                commandHistoryStore = commandHistoryStore,
                gitTokenStore = gitTokenStore,
                safTreeRootProvider = safTreeRootProvider,
                workspaceFileSystemResolver = workspaceFileSystemResolver,
                workspaceFolderBridge = resolvedWorkspaceFolderBridge,
                documentOutputWriter = resolvedDocumentOutputWriter,
                gitWorkflowService = gitWorkflowService,
                connectivityProvider = connectivityProvider,
                webSearchTokenStore = webSearchTokenStore,
                webSearchProvider = webSearchProvider,
                webPageFetcher = webPageFetcher,
                toolSecretStore = toolSecretStore,
                mcpServersRepository = mcpServersRepository,
                customToolsRepository = customToolsRepository,
                mcpTransport = resolvedMcpTransport,
                customShellExecutor = resolvedCustomShellExecutor,
                customWebhookExecutor = resolvedCustomWebhookExecutor,
                dynamicToolRegistryManager = dynamicToolRegistryManager,
                toolRegistry = toolRegistry,
                deviceModelName = deviceModelName,
                appScope = appScope,
            )
        }

        private fun createCombinedToolRegistry(
            workspacesRepository: WorkspacesRepository,
            workspaceFileSystemResolver: WorkspaceFileSystemResolver,
            commandExecutor: CommandExecutor,
            gitWorkflowService: GitWorkflowService,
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
                termuxDirProvider = {
                    workspacesRepository.activeWorkspace.value?.termuxPath?.takeIf { it.isNotBlank() }
                },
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

        private fun createChatSessionController(
            chatApi: com.cinchrt.shared.chat.ChatCompletionClient? = null,
            context: Context,
            engine: InferenceEngine,
            scope: CoroutineScope,
            dynamicToolRegistryManager: DynamicToolRegistryManager,
            connectivityProvider: NetworkConnectivityProvider,
            workspacesRepository: WorkspacesRepository,
        ): ChatSessionController = ChatSessionController(
            api = chatApi ?: com.cinchrt.app.chat.HttpChatClient(
                com.cinchrt.app.chat.AndroidConnectionStore(context),
                com.cinchrt.app.chat.AndroidLanTransport,
            ),
            engine = engine,
            scope = scope,
            toolRegistryProvider = { dynamicToolRegistryManager.currentRegistry() },
            connectivityProvider = connectivityProvider,
            activeWorkspace = workspacesRepository.activeWorkspace,
            workspaceContextProvider = {
                workspacesRepository.activeWorkspace.value?.let { "${it.displayName} (${it.backing.name})" }
            },
        )

        private fun resolveDeviceModelName(): String {
            val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
            val model = Build.MODEL?.trim().orEmpty()
            return when {
                manufacturer.isBlank() && model.isBlank() -> "Android Device"
                model.startsWith(manufacturer, ignoreCase = true) -> model
                manufacturer.isBlank() -> model
                else -> "$manufacturer $model"
            }
        }
    }
}

/**
 * Application-scoped singleton holder so ViewModels and active session/download/benchmark state
 * survive fold/unfold configuration changes cleanly, while allowing isolated test overrides.
 */
object AppContainerHolder {
    @Volatile
    private var instance: AppContainer? = null

    @Volatile
    private var testFactory: ((Context) -> AppContainer)? = null

    fun get(context: Context): AppContainer {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: run {
                val appContext = context.applicationContext ?: context
                val created = testFactory?.invoke(appContext)
                    ?: AppContainer.createProduction(appContext)
                instance = created
                created
            }
        }
    }

    @VisibleForTesting
    internal fun setTestFactory(factory: ((Context) -> AppContainer)?) {
        synchronized(this) {
            testFactory = factory
            instance = null
        }
    }

    @VisibleForTesting
    internal fun setForTesting(container: AppContainer?) {
        synchronized(this) {
            testFactory = null
            instance = container
        }
    }

    @VisibleForTesting
    internal fun reset() {
        synchronized(this) {
            testFactory = null
            instance = null
        }
    }
}

internal class CinchRtViewModelFactory(
    private val container: AppContainer,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = when {
        modelClass.isAssignableFrom(ModelsViewModel::class.java) -> ModelsViewModel(
            chat = container.chatSessionController,
            catalogEntries = container.catalogEntries,
            ramClassifier = container.ramCompatibilityClassifier,
            memoryMonitor = container.memoryMonitor,
            hfTokenStore = container.hfTokenStore,
            installedModelsRepository = container.installedModelsRepository,
            modelDownloadController = container.modelDownloadManager,
            modelFileTransfer = container.modelFileTransfer,
        ) as T

        modelClass.isAssignableFrom(ChatViewModel::class.java) -> ChatViewModel(
            chatSessionController = container.chatSessionController,
            installedModelsRepository = container.installedModelsRepository,
            memoryMonitor = container.memoryMonitor,
            ramClassifier = container.ramCompatibilityClassifier,
            cacheDir = container.cacheDir,
            webSearchTokenStore = container.webSearchTokenStore,
            connectivityProvider = container.connectivityProvider,
            workspacesRepository = container.workspacesRepository,
            activeExternalToolCountFlow = container.dynamicToolRegistryManager.activeExternalToolCount,
        ) as T

        modelClass.isAssignableFrom(BenchmarkViewModel::class.java) -> BenchmarkViewModel(
            benchmarkRunner = container.benchmarkRunner,
            benchmarkHistoryStore = container.benchmarkHistoryStore,
            installedModelsRepository = container.installedModelsRepository,
            memoryMonitor = container.memoryMonitor,
            chatSessionController = container.chatSessionController,
            cacheDir = container.cacheDir,
            deviceModelName = container.deviceModelName,
            documentOutputWriter = container.documentOutputWriter,
        ) as T

        modelClass.isAssignableFrom(WorkspaceViewModel::class.java) -> WorkspaceViewModel(
            commandExecutor = container.commandExecutor,
            workspacesRepository = container.workspacesRepository,
            commandHistoryStore = container.commandHistoryStore,
            gitTokenStore = container.gitTokenStore,
            workspaceFileSystemResolver = container.workspaceFileSystemResolver,
            workspaceFolderBridge = container.workspaceFolderBridge,
            gitWorkflowService = container.gitWorkflowService,
            toolRegistry = container.toolRegistry,
        ) as T

        modelClass.isAssignableFrom(ToolsManagementViewModel::class.java) -> ToolsManagementViewModel(
            builtInTools = container.toolRegistry.listTools(),
            mcpServersRepository = container.mcpServersRepository,
            customToolsRepository = container.customToolsRepository,
            mcpTransport = container.mcpTransport,
            toolSecretStore = container.toolSecretStore,
            customShellExecutor = container.customShellExecutor,
            customWebhookExecutor = container.customWebhookExecutor,
            connectivityProvider = container.connectivityProvider,
            dynamicToolRegistryManager = container.dynamicToolRegistryManager,
        ) as T

        else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
}
