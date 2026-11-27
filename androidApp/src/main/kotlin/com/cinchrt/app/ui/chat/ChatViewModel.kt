package com.cinchrt.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.storage.InstalledModelsRepository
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

sealed interface ChatBackendMode {
    data object Auto : ChatBackendMode
    data class Pinned(val backend: HardwareBackend) : ChatBackendMode

    fun toPolicy(): BackendPolicy = when (this) {
        Auto -> BackendPolicy.Auto()
        is Pinned -> BackendPolicy.Strict(backend)
    }

    fun label(): String = when (this) {
        Auto -> "Auto (NPU -> GPU -> CPU)"
        is Pinned -> "${backend.name} (Pinned)"
    }
}

data class ChatScreenUiState(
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
    val composerText: String = "",
    val errorMessage: String? = null,
    val deviceTotalRamMb: Long = 0L,
    val pendingHighRamModel: InstalledModelRecord? = null,
) {
    val selectedModel: InstalledModelRecord?
        get() = installedModels.firstOrNull { it.id == selectedModelId }
}

private data class ChatLocalControlsState(
    val selectedModelId: String? = null,
    val backendMode: ChatBackendMode = ChatBackendMode.Auto,
    val composerText: String = "",
    val deviceTotalRamMb: Long = 0L,
    val pendingHighRamModel: InstalledModelRecord? = null,
    val localErrorMessage: String? = null,
)

class ChatViewModel(
    private val chatSessionController: ChatSessionController,
    private val installedModelsRepository: InstalledModelsRepository,
    private val memoryMonitor: DeviceMemoryMonitor,
    private val ramClassifier: RamCompatibilityClassifier,
    private val cacheDir: File,
) : ViewModel() {

    private val localControls = MutableStateFlow(
        ChatLocalControlsState(
            selectedModelId = installedModelsRepository.models.value.firstOrNull()?.id,
            deviceTotalRamMb = memoryMonitor.deviceTotalRamMb(),
        ),
    )

    val uiState: StateFlow<ChatScreenUiState> = combine(
        localControls,
        installedModelsRepository.models,
        chatSessionController.uiState,
    ) { controls, installed, session ->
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
            composerText = controls.composerText,
            errorMessage = controls.localErrorMessage ?: session.errorMessage,
            deviceTotalRamMb = controls.deviceTotalRamMb,
            pendingHighRamModel = controls.pendingHighRamModel,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = ChatScreenUiState(
            installedModels = installedModelsRepository.models.value,
            selectedModelId = installedModelsRepository.models.value.firstOrNull()?.id,
            deviceTotalRamMb = localControls.value.deviceTotalRamMb,
        ),
    )

    fun selectModel(modelId: String) {
        localControls.update { it.copy(selectedModelId = modelId, localErrorMessage = null) }
    }

    fun openFromModelsTab(model: InstalledModelRecord) {
        localControls.update { it.copy(selectedModelId = model.id, localErrorMessage = null) }
        requestLoadModel(model)
    }

    fun selectBackendMode(mode: ChatBackendMode) {
        localControls.update { it.copy(backendMode = mode, localErrorMessage = null) }
    }

    fun updateComposerText(text: String) {
        localControls.update { it.copy(composerText = text) }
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
            current.copy(maxOutputTokens = maxOutputTokens.coerceIn(32, 4096)),
        )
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

    fun sendMessage() {
        val state = uiState.value
        val prompt = state.composerText.trim()
        if (prompt.isEmpty()) return

        if (state.loadedModelId == null) {
            localControls.update {
                it.copy(localErrorMessage = "Load an installed model before sending a prompt.")
            }
            return
        }

        localControls.update { it.copy(composerText = "", localErrorMessage = null) }
        chatSessionController.sendMessage(prompt)
    }

    fun stopGeneration() {
        chatSessionController.stopGeneration()
    }

    fun clearMessages() {
        chatSessionController.clearMessages()
        localControls.update { it.copy(localErrorMessage = null) }
    }

    internal fun requiresHighRamConfirmation(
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
}
