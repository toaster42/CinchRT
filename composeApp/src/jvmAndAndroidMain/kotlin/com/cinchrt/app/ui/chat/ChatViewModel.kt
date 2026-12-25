package com.cinchrt.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.runtime.GpuAcceleratorSetupController
import com.cinchrt.app.runtime.GpuAcceleratorSetupState
import com.cinchrt.app.runtime.NoOpGpuAcceleratorSetupController
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.app.web.WebSearchTokenStore
import com.cinchrt.app.workspace.WorkspacesRepository
import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.chat.ChatSessionController
import com.cinchrt.shared.chat.ChatTurn
import com.cinchrt.shared.engine.EngineLoadRequest
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.model.BackendPolicy
import com.cinchrt.shared.model.FallbackAttempt
import com.cinchrt.shared.model.GenerationTelemetry
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelTier
import com.cinchrt.shared.model.RamCompatibilityClassifier
import com.cinchrt.shared.web.NetworkConnectivityProvider
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

sealed interface ChatBackendMode {
    data object Auto : ChatBackendMode
    data class Pinned(val backend: HardwareBackend) : ChatBackendMode

    fun toPolicy(): BackendPolicy = when (this) {
        Auto -> BackendPolicy.Auto()
        is Pinned -> BackendPolicy.Strict(backend)
    }

    fun label(): String = when (this) {
        Auto -> "Auto (GPU -> NPU -> CPU)"
        is Pinned -> "${backend.name} (Pinned)"
    }
}

data class ChatScreenUiState(
    val composerText: String = "",
    val apiActive: Boolean = false,
    val connection: com.cinchrt.shared.chat.ApiConnection? = null,
    val installedModels: List<InstalledModelRecord> = emptyList(),
    val selectedModelId: String? = null,
    val loadedModelId: String? = null,
    val backendMode: ChatBackendMode = ChatBackendMode.Auto,
    val activeBackend: HardwareBackend? = null,
    val fallbackHistory: List<FallbackAttempt> = emptyList(),
    val messages: List<ChatTurn> = emptyList(),
    val isGenerating: Boolean = false,
    val isLoadingModel: Boolean = false,
    val generationConfig: GenerationConfig = GenerationConfig(),
    val latestTelemetry: GenerationTelemetry? = null,
    val errorMessage: String? = null,
    val deviceTotalRamMb: Long = 0L,
    val pendingHighRamModel: InstalledModelRecord? = null,
    val agentModeEnabled: Boolean = false,
    val hitlApprovalMode: HitlApprovalMode = HitlApprovalMode.AUTO_READ_GATE_MUTATING,
    val pendingApprovalCallId: String? = null,
    val activeWorkspaceName: String? = null,
    val isOnline: Boolean = false,
    val hasWebSearchApiKey: Boolean = false,
    val maskedWebSearchApiKey: String? = null,
    val statusMessage: String? = null,
    val activeExternalToolCount: Int = 0,
    val gpuSetupState: GpuAcceleratorSetupState = GpuAcceleratorSetupState.NotApplicable,
) {
    val selectedModel: InstalledModelRecord?
        get() = installedModels.firstOrNull { it.id == selectedModelId }
}

private data class ChatLocalControlsState(
    val selectedModelId: String? = null,
    val backendMode: ChatBackendMode = ChatBackendMode.Auto,
    val deviceTotalRamMb: Long = 0L,
    val pendingHighRamModel: InstalledModelRecord? = null,
    val localErrorMessage: String? = null,
    val isOnline: Boolean = false,
    val hasWebSearchApiKey: Boolean = false,
    val maskedWebSearchApiKey: String? = null,
    val statusMessage: String? = null,
)

class ChatViewModel(
    internal val chatSessionController: ChatSessionController,
    private val installedModelsRepository: InstalledModelsRepository,
    private val memoryMonitor: DeviceMemoryMonitor,
    private val ramClassifier: RamCompatibilityClassifier,
    private val cacheDir: File,
    private val webSearchTokenStore: WebSearchTokenStore? = null,
    private val connectivityProvider: NetworkConnectivityProvider? = null,
    private val workspacesRepository: WorkspacesRepository? = null,
    private val activeExternalToolCountFlow: StateFlow<Int>? = null,
    private val gpuAcceleratorSetupController: GpuAcceleratorSetupController = NoOpGpuAcceleratorSetupController,
) : ViewModel() {

    private val emptyWorkspaceFlow = MutableStateFlow<WorkspaceRecord?>(null)
    private val emptyExternalToolCountFlow = MutableStateFlow(0)
    private val thinkingBudgetLock = Any()
    private val pendingThinkingBudgets = mutableMapOf<String, Int>()
    private var appliedThinkingBudgetModelId: String? = null

    private val localControls = MutableStateFlow(
        ChatLocalControlsState(
            selectedModelId = installedModelsRepository.models.value.firstOrNull()?.id,
            deviceTotalRamMb = memoryMonitor.deviceTotalRamMb(),
            isOnline = safeIsOnline(),
            hasWebSearchApiKey = safeHasWebSearchApiKey(),
            maskedWebSearchApiKey = safeMaskedWebSearchApiKey(),
        ),
    )

    private val sessionAndControlsFlow = combine(
        localControls,
        installedModelsRepository.models,
        chatSessionController.uiState,
    ) { controls, installed, session ->
        Triple(controls, installed, session)
    }

    val uiState: StateFlow<ChatScreenUiState> = combine(
        sessionAndControlsFlow,
        workspacesRepository?.activeWorkspace ?: emptyWorkspaceFlow,
        activeExternalToolCountFlow ?: emptyExternalToolCountFlow,
        gpuAcceleratorSetupController.state,
    ) { (controls, installed, session), activeWorkspace, activeExternalToolCount, gpuSetupState ->
        val effectiveSelectedId = when {
            controls.selectedModelId != null && installed.any { it.id == controls.selectedModelId } ->
                controls.selectedModelId
            session.loadedModelId != null && installed.any { it.id == session.loadedModelId } ->
                session.loadedModelId
            else -> installed.firstOrNull()?.id
        }

        ChatScreenUiState(
            installedModels = installed,
            selectedModelId = effectiveSelectedId,
            loadedModelId = session.loadedModelId,
            backendMode = controls.backendMode,
            activeBackend = session.activeBackend,
            fallbackHistory = session.fallbackHistory,
            messages = session.messages,
            isGenerating = session.isGenerating,
            isLoadingModel = session.isLoadingModel,
            generationConfig = session.generationConfig,
            latestTelemetry = session.latestTelemetry,
            composerText = session.draft,
            apiActive = session.apiActive,
            connection = session.connection,
            errorMessage = if (session.apiActive) session.errorMessage else controls.localErrorMessage ?: session.errorMessage,
            deviceTotalRamMb = controls.deviceTotalRamMb,
            pendingHighRamModel = controls.pendingHighRamModel,
            agentModeEnabled = !session.apiActive && session.agentModeEnabled,
            hitlApprovalMode = session.hitlApprovalMode,
            pendingApprovalCallId = session.pendingApprovalCallId,
            activeWorkspaceName = activeWorkspace?.displayName,
            isOnline = controls.isOnline,
            hasWebSearchApiKey = controls.hasWebSearchApiKey,
            maskedWebSearchApiKey = controls.maskedWebSearchApiKey,
            statusMessage = controls.statusMessage,
            activeExternalToolCount = activeExternalToolCount,
            gpuSetupState = gpuSetupState,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = ChatScreenUiState(
            installedModels = installedModelsRepository.models.value,
            selectedModelId = installedModelsRepository.models.value.firstOrNull()?.id,
            deviceTotalRamMb = localControls.value.deviceTotalRamMb,
            activeWorkspaceName = workspacesRepository?.activeWorkspace?.value?.displayName,
            isOnline = localControls.value.isOnline,
            hasWebSearchApiKey = localControls.value.hasWebSearchApiKey,
            maskedWebSearchApiKey = localControls.value.maskedWebSearchApiKey,
            activeExternalToolCount = activeExternalToolCountFlow?.value ?: 0,
            gpuSetupState = gpuAcceleratorSetupController.state.value,
        ),
    )

    init {
        installedModelsRepository.models.value.firstOrNull()?.let { initialModel ->
            applyThinkingBudgetForModel(initialModel)
        }
    }

    fun selectModel(modelId: String) {
        localControls.update { it.copy(selectedModelId = modelId, localErrorMessage = null) }
        installedModelsRepository.getById(modelId)?.let { applyThinkingBudgetForModel(it) }
    }

    fun openFromModelsTab(model: InstalledModelRecord) {
        if (!chatSessionController.selectRoute(null)) return
        localControls.update { it.copy(selectedModelId = model.id, localErrorMessage = null) }
        applyThinkingBudgetForModel(model)
        requestLoadModel(model)
    }

    fun selectBackendMode(mode: ChatBackendMode) {
        localControls.update { it.copy(backendMode = mode, localErrorMessage = null) }
    }

    fun updateComposerText(text: String, state: ChatScreenUiState = uiState.value) {
        chatSessionController.updateDraft(text, state.connection?.revision.takeIf { state.apiActive })
    }

    fun prefillComposerFromEditor(prompt: String) {
        if (prompt.isBlank()) return
        // A local draft may be edited while approval is pending. A route change may not.
        if (chatSessionController.uiState.value.apiActive && !chatSessionController.selectRoute(null)) return
        val draft = chatSessionController.uiState.value.draft
        chatSessionController.updateDraft(if (draft.isBlank()) prompt else "${draft.trimEnd()}\n\n$prompt", null)
        localControls.update { it.copy(localErrorMessage = null) }
    }

    fun updateTemperature(temperature: Float) {
        val current = chatSessionController.uiState.value.generationConfig
        chatSessionController.updateGenerationConfig(
            current.copy(temperature = temperature.coerceIn(0.0f, 2.0f)),
        )
    }

    fun updateTopK(topK: Int) {
        val current = chatSessionController.uiState.value.generationConfig
        chatSessionController.updateGenerationConfig(
            current.copy(topK = topK.coerceIn(1, 200)),
        )
    }

    fun updateMaxOutputTokens(maxOutputTokens: Int) {
        val current = chatSessionController.uiState.value.generationConfig
        chatSessionController.updateGenerationConfig(
            current.copy(maxOutputTokens = maxOutputTokens.coerceIn(32, GenerationConfig.MAX_MAX_OUTPUT_TOKENS)),
        )
    }

    fun updateEnableThinking(enabled: Boolean) {
        val current = chatSessionController.uiState.value.generationConfig
        chatSessionController.updateGenerationConfig(
            current.copy(enableThinking = enabled),
        )
    }

    fun updateThinkingTokenBudget(budget: Int) {
        val clamped = budget.coerceIn(0, GenerationConfig.MAX_THINKING_TOKEN_BUDGET)
        val current = chatSessionController.uiState.value.generationConfig
        chatSessionController.updateGenerationConfig(
            current.copy(thinkingTokenBudget = clamped),
        )
        val targetModelId = uiState.value.selectedModelId ?: return
        synchronized(thinkingBudgetLock) {
            pendingThinkingBudgets[targetModelId] = clamped
            appliedThinkingBudgetModelId = targetModelId
        }
        viewModelScope.launch {
            installedModelsRepository.updateThinkingTokenBudget(targetModelId, clamped)
        }
    }

    private fun applyThinkingBudgetForModel(model: InstalledModelRecord) {
        val targetBudget = synchronized(thinkingBudgetLock) {
            if (appliedThinkingBudgetModelId == model.id) return
            appliedThinkingBudgetModelId = model.id
            (pendingThinkingBudgets[model.id] ?: model.preferredThinkingTokenBudget)
                ?.coerceIn(0, GenerationConfig.MAX_THINKING_TOKEN_BUDGET)
                ?: GenerationConfig.DEFAULT_THINKING_TOKEN_BUDGET
        }
        val current = chatSessionController.uiState.value.generationConfig
        if (current.thinkingTokenBudget != targetBudget) {
            chatSessionController.updateGenerationConfig(
                current.copy(thinkingTokenBudget = targetBudget),
            )
        }
    }

    fun setAgentMode(enabled: Boolean) {
        chatSessionController.setAgentMode(enabled)
        refreshConnectivity()
    }

    fun setHitlApprovalMode(mode: HitlApprovalMode) {
        chatSessionController.setHitlApprovalMode(mode)
    }

    fun revokeSessionTrust() {
        chatSessionController.setHitlApprovalMode(HitlApprovalMode.AUTO_READ_GATE_MUTATING)
    }

    fun approveToolCall(callId: String) {
        chatSessionController.approveToolCall(callId)
    }

    fun rejectToolCall(callId: String) {
        chatSessionController.rejectToolCall(callId)
    }

    fun refreshConnectivity() {
        localControls.update { it.copy(isOnline = safeIsOnline()) }
    }

    fun saveWebSearchApiKey(
        apiKey: String,
        savedMessage: String = "Brave Search API key encrypted and saved.",
        storageErrorMessage: String = "Unable to encrypt Brave Search API key.",
    ) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            clearWebSearchApiKey()
            return
        }
        val store = webSearchTokenStore
        if (store == null) {
            localControls.update {
                it.copy(
                    statusMessage = null,
                    localErrorMessage = "Web search key store is unavailable.",
                )
            }
            return
        }
        runWebSearchKeyMutation(
            store = store,
            attemptedKey = trimmed,
            validationFallback = "Invalid Brave Search API key format.",
            storageFallback = storageErrorMessage,
            successMessage = savedMessage,
        ) {
            store.saveToken(trimmed)
        }
    }

    fun clearWebSearchApiKey() {
        val store = webSearchTokenStore
        if (store == null) {
            localControls.update {
                it.copy(
                    statusMessage = null,
                    localErrorMessage = "Web search key store is unavailable.",
                )
            }
            return
        }
        runWebSearchKeyMutation(
            store = store,
            attemptedKey = "",
            validationFallback = "Unable to clear stored Brave Search API key.",
            storageFallback = "Unable to clear stored Brave Search API key.",
            successMessage = "Cleared stored Brave Search API key.",
        ) {
            store.clearToken()
        }
    }

    private fun runWebSearchKeyMutation(
        store: WebSearchTokenStore,
        attemptedKey: String,
        validationFallback: String,
        storageFallback: String,
        successMessage: String,
        mutation: () -> Unit,
    ) {
        try {
            mutation()
            localControls.update {
                it.copy(
                    hasWebSearchApiKey = safeHasWebSearchApiKey(),
                    maskedWebSearchApiKey = safeMaskedWebSearchApiKey(),
                    statusMessage = successMessage,
                    localErrorMessage = null,
                )
            }
        } catch (e: Exception) {
            when (e) {
                is IllegalArgumentException -> recordWebSearchKeyError(store, e, attemptedKey, validationFallback)
                is GeneralSecurityException,
                is ProviderException,
                is IllegalStateException,
                is SecurityException,
                is IOException -> recordWebSearchKeyError(store, e, attemptedKey, storageFallback)
                else -> throw e
            }
        }
    }

    private fun recordWebSearchKeyError(
        store: WebSearchTokenStore,
        error: Throwable,
        attemptedKey: String,
        fallback: String,
    ) {
        val redactedError = sanitizeWebSearchKeyError(
            store = store,
            error = error,
            attemptedKey = attemptedKey,
            fallback = fallback,
        )
        localControls.update {
            it.copy(
                hasWebSearchApiKey = safeHasWebSearchApiKey(),
                maskedWebSearchApiKey = safeMaskedWebSearchApiKey(),
                statusMessage = null,
                localErrorMessage = redactedError,
            )
        }
    }

    private fun sanitizeWebSearchKeyError(
        store: WebSearchTokenStore,
        error: Throwable,
        attemptedKey: String,
        fallback: String,
    ): String {
        val rawMessage = error.message?.takeIf { it.isNotBlank() } ?: return fallback
        var sanitized = rawMessage
        if (shouldRedactSegment(attemptedKey)) {
            sanitized = sanitized.replace(attemptedKey, REDACTED_MARKER)
        }
        if (attemptedKey.isNotEmpty()) {
            for (segment in attemptedKey.split(WHITESPACE_REGEX)) {
                if (shouldRedactSegment(segment)) {
                    sanitized = sanitized.replace(segment, REDACTED_MARKER)
                }
            }
        }
        return try {
            store.redactSecrets(sanitized).ifBlank { fallback }
        } catch (_: Exception) {
            fallback
        }
    }

    private fun safeIsOnline(): Boolean = try {
        connectivityProvider?.isOnline() ?: false
    } catch (_: Exception) {
        false
    }

    private fun safeHasWebSearchApiKey(): Boolean = try {
        webSearchTokenStore?.hasToken() ?: false
    } catch (_: Exception) {
        false
    }

    private fun safeMaskedWebSearchApiKey(): String? = try {
        maskKey(webSearchTokenStore?.getToken())
    } catch (_: Exception) {
        null
    }

    fun requestLoadSelectedModel() {
        val state = uiState.value
        val model = state.selectedModel
        if (model == null) {
            localControls.update {
                it.copy(localErrorMessage = "Install or import a .litertlm model before loading.")
            }
            return
        }
        requestLoadModel(model)
    }

    fun requestLoadModel(model: InstalledModelRecord) {
        val totalRamMb = memoryMonitor.deviceTotalRamMb()
        localControls.update { it.copy(deviceTotalRamMb = totalRamMb, localErrorMessage = null) }
        if (requiresHighRamConfirmation(model, totalRamMb)) {
            localControls.update { it.copy(pendingHighRamModel = model) }
            return
        }
        performLoadModel(model)
    }

    fun confirmHighRamLoad() {
        val model = localControls.value.pendingHighRamModel ?: return
        localControls.update { it.copy(pendingHighRamModel = null) }
        performLoadModel(model)
    }

    fun dismissHighRamConfirmation() {
        localControls.update { it.copy(pendingHighRamModel = null) }
    }

    private fun performLoadModel(model: InstalledModelRecord) {
        applyThinkingBudgetForModel(model)
        val policy = localControls.value.backendMode.toPolicy()
        val request = EngineLoadRequest(
            modelId = model.id,
            modelPath = model.filePath,
            cacheDir = cacheDir.absolutePath,
            backendPolicy = policy,
        )
        viewModelScope.launch {
            chatSessionController.loadModel(request)
        }
    }

    fun unloadModel() {
        viewModelScope.launch {
            chatSessionController.unloadModel()
        }
    }

    fun sendMessage(state: ChatScreenUiState = uiState.value) {
        val prompt = state.composerText.trim()
        if (prompt.isEmpty()) return

        if (!state.apiActive && state.loadedModelId == null) {
            localControls.update {
                it.copy(localErrorMessage = "Load an installed model before sending a prompt.")
            }
            return
        }

        val route = state.connection?.revision.takeIf { state.apiActive }
        if (chatSessionController.sendMessage(prompt, route) != null) {
            localControls.update { it.copy(localErrorMessage = null, statusMessage = null) }
        }
    }

    fun stopGeneration() {
        chatSessionController.stopGeneration()
    }

    fun clearMessages() {
        chatSessionController.clearMessages()
        localControls.update { it.copy(localErrorMessage = null, statusMessage = null) }
    }

    fun startGpuSetupDownload() {
        gpuAcceleratorSetupController.startDownload()
    }

    fun cancelGpuSetupDownload() {
        gpuAcceleratorSetupController.cancelDownload()
    }

    fun refreshGpuSetupStatus() {
        gpuAcceleratorSetupController.refreshStatus()
    }

    fun requiresHighRamConfirmation(
        model: InstalledModelRecord,
        deviceTotalRamMb: Long,
    ): Boolean {
        if (model.tier == ModelTier.EXPERIMENTAL_HIGH_RAM) return true
        val estimatedMb = model.estimatedRamMb
            ?: (model.fileSizeBytes / (1024L * 1024L)).toInt().coerceAtLeast(1)
        return ramClassifier.requiresHighRamWarning(
            estimatedRamMb = estimatedMb,
            tier = model.tier,
            deviceTotalRamMb = deviceTotalRamMb,
        )
    }

    private companion object {
        const val REDACTED_MARKER = "[REDACTED]"
        val WHITESPACE_REGEX = Regex("\\s+")

        fun shouldRedactSegment(segment: String): Boolean =
            segment.length >= 8 || (segment.length >= 4 && segment.any { !it.isLetterOrDigit() })

        fun maskKey(key: String?): String? {
            if (key.isNullOrBlank()) return null
            val trimmed = key.trim()
            return if (trimmed.length <= 8) {
                "••••••••"
            } else {
                "${trimmed.take(3)}••••••${trimmed.takeLast(4)}"
            }
        }
    }
}
