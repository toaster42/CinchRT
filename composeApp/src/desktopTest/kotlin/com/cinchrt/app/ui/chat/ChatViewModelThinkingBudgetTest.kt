package com.cinchrt.app.ui.chat

import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.chat.ChatSessionController
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.GenerationConfig
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.model.RamCompatibilityClassifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelThinkingBudgetTest {

    private lateinit var tempRoot: File
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var appScope: CoroutineScope

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        tempRoot = Files.createTempDirectory("cinchrt-thinking-budget-test").toFile()
        filesDir = File(tempRoot, "files").apply { mkdirs() }
        cacheDir = File(tempRoot, "cache").apply { mkdirs() }
        appScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        appScope.cancel()
        Dispatchers.resetMain()
        tempRoot.deleteRecursively()
    }

    @Test
    fun thinkingBudget_defaultsTo4096_clampsTo8192_andPersistsPerModelAcrossRestarts() {
        val modelA = sampleModel(id = "model-a", installedAtEpochMs = 2000L)
        val modelB = sampleModel(id = "model-b", installedAtEpochMs = 1000L)
        val modelC = sampleModel(id = "model-c", installedAtEpochMs = 500L)

        val repo1 = InstalledModelsRepository(filesDir)
        runBlocking {
            repo1.upsert(modelA)
            repo1.upsert(modelB)
        }

        val controller1 = ChatSessionController(
            engine = FakeInferenceEngine(FakeInferenceConfig(defaultTokens = listOf("ok"))),
            scope = appScope,
        )
        val vm1 = ChatViewModel(
            chatSessionController = controller1,
            installedModelsRepository = repo1,
            memoryMonitor = FixedMemoryMonitor,
            ramClassifier = RamCompatibilityClassifier,
            cacheDir = cacheDir,
        )

        // Default is 4096 for brand-new models.
        assertEquals(GenerationConfig.DEFAULT_THINKING_TOKEN_BUDGET, vm1.uiState.value.generationConfig.thinkingTokenBudget)
        assertEquals(4096, vm1.uiState.value.generationConfig.thinkingTokenBudget)

        // Slider accepts up to 8192 and clamps above 8192 / below 0.
        vm1.updateThinkingTokenBudget(8192)
        assertEquals(8192, vm1.uiState.value.generationConfig.thinkingTokenBudget)
        vm1.updateThinkingTokenBudget(12000)
        assertEquals(8192, vm1.uiState.value.generationConfig.thinkingTokenBudget)

        // Switch to model B (brand-new -> defaults to 4096), set it to 2048.
        vm1.selectModel(modelB.id)
        assertEquals(4096, vm1.uiState.value.generationConfig.thinkingTokenBudget)
        vm1.updateThinkingTokenBudget(2048)
        assertEquals(2048, vm1.uiState.value.generationConfig.thinkingTokenBudget)

        // Negative clamps to 0; restore 2048 afterward for restart assertion.
        vm1.updateThinkingTokenBudget(-100)
        assertEquals(0, vm1.uiState.value.generationConfig.thinkingTokenBudget)
        vm1.updateThinkingTokenBudget(2048)

        // Switching back to model A restores 8192.
        vm1.selectModel(modelA.id)
        assertEquals(8192, vm1.uiState.value.generationConfig.thinkingTokenBudget)

        // Simulate app restart with fresh repository and ViewModel.
        val repo2 = InstalledModelsRepository(filesDir)
        runBlocking {
            repo2.upsert(modelC) // Brand-new model never tuned yet.
        }
        val controller2 = ChatSessionController(
            engine = FakeInferenceEngine(FakeInferenceConfig(defaultTokens = listOf("ok"))),
            scope = appScope,
        )
        val vm2 = ChatViewModel(
            chatSessionController = controller2,
            installedModelsRepository = repo2,
            memoryMonitor = FixedMemoryMonitor,
            ramClassifier = RamCompatibilityClassifier,
            cacheDir = cacheDir,
        )

        // modelA is selected initially (latest installedAtEpochMs among tuned models -> 8192).
        assertEquals(modelA.id, vm2.uiState.value.selectedModelId)
        assertEquals(8192, vm2.uiState.value.generationConfig.thinkingTokenBudget)

        // modelB restores persisted 2048.
        vm2.selectModel(modelB.id)
        assertEquals(2048, vm2.uiState.value.generationConfig.thinkingTokenBudget)

        // Brand-new modelC falls back to 4096 default.
        vm2.selectModel(modelC.id)
        assertEquals(4096, vm2.uiState.value.generationConfig.thinkingTokenBudget)

        // Loading modelB via openFromModelsTab also restores 2048.
        vm2.openFromModelsTab(repo2.getById(modelB.id)!!)
        assertEquals(2048, vm2.uiState.value.generationConfig.thinkingTokenBudget)
    }

    private fun sampleModel(id: String, installedAtEpochMs: Long): InstalledModelRecord =
        InstalledModelRecord(
            id = id,
            displayName = "Model $id",
            filePath = File(tempRoot, "$id.litertlm").apply { writeText("fake") }.absolutePath,
            fileSizeBytes = 1024L,
            sha256 = "0".repeat(64),
            source = ModelSource.LOCAL_IMPORT,
            installedAtEpochMs = installedAtEpochMs,
        )

    private object FixedMemoryMonitor : DeviceMemoryMonitor {
        override fun deviceTotalRamMb(): Long = 16_384L
        override fun deviceAvailableRamMb(): Long = 12_000L
        override fun currentProcessMemoryMb(): Long = 512L
    }
}
