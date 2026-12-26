package com.cinchrt.app.ui

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.AppContainer
import com.cinchrt.app.AppContainerHolder
import com.cinchrt.app.MainActivity
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.models.SafSourceMetadata
import com.cinchrt.app.models.SafStreamSource
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.ui.benchmark.BenchmarkViewModel
import com.cinchrt.app.ui.models.ModelsViewModel
import com.cinchrt.shared.benchmark.BenchmarkReportJson
import com.cinchrt.shared.benchmark.BenchmarkStatus
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.model.HardwareBackend
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.model.ModelTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w840dp-h900dp")
class ChatAndBenchmarkUiTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var fakeEngine: FakeInferenceEngine
    private lateinit var tokenStore: InMemoryHfTokenStore
    private lateinit var safSource: MutableFakeSafSource
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")
        tokenStore = InMemoryHfTokenStore()
        safSource = MutableFakeSafSource()

        fakeEngine = FakeInferenceEngine(
            FakeInferenceConfig(
                defaultTokens = listOf("fun ", "sum()", " = 42"),
                promptMatcher = { prompt ->
                    when {
                        prompt.contains("\"read_file\"") -> listOf(
                            """{"tool":"read_file","arguments":{"path":"src/Main.kt","startLine":1,"endLine":50}}""",
                        )
                        prompt.contains("\"apply_patch\"") -> listOf(
                            """{"tool":"apply_patch","arguments":{"path":"src/Calculator.kt","patch":"--- a\n+++ b","dryRun":true}}""",
                        )
                        prompt.contains("\"run_command\"") -> listOf(
                            """{"tool":"run_command","arguments":{"command":"./gradlew test","workingDir":"."}}""",
                        )
                        else -> null
                    }
                },
                ttftMs = 18L,
                perTokenDelayMs = 4L,
                peakMemoryMb = 1850L,
                peakMemoryByBackend = mapOf(
                    HardwareBackend.NPU to 1640L,
                    HardwareBackend.GPU to 1640L,
                    HardwareBackend.CPU to 2048L,
                ),
            ),
        )

        container = AppContainer.createForTesting(
            context = context,
            filesDir = filesDir,
            cacheDir = cacheDir,
            inferenceEngine = fakeEngine,
            chatApi = com.cinchrt.app.chat.HttpChatClient(object : com.cinchrt.app.chat.ProtectedConnectionStore {
                private var record: String? = null
                override fun read() = record
                override fun write(encoded: String?) { record = encoded }
            }),
            memoryMonitor = FixedMemoryMonitor(totalRamMb = 12_288L, availableRamMb = 6_400L),
            hfTokenStore = tokenStore,
            safStreamSource = safSource,
            mainDispatcher = Dispatchers.Main.immediate,
        )
        AppContainerHolder.setForTesting(container)
    }

    @After
    fun tearDown() {
        AppContainerHolder.reset()
    }

    @Test
    fun expandedApiWithoutLocalModel() = apiWithoutModel()

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun compactApiWithoutLocalModel() = apiWithoutModel()

    private fun apiWithoutModel() {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.start()
            server.enqueue(okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"remote reply\"}}]}\n\ndata: [DONE]\n\n"))
            ActivityScenario.launch(MainActivity::class.java).use {
                composeRule.onNodeWithTag("nav_chat").performClick()
                composeRule.onNodeWithTag("api_settings").performClick()
                composeRule.onNodeWithTag("api_root").performTextInput("http://localhost:${server.port}/v1")
                composeRule.onNodeWithTag("api_model").performTextInput("fixture-model")
                composeRule.onNodeWithText("Save").performScrollTo().performClick()
                composeRule.onNodeWithText("API").performClick()
                composeRule.onNodeWithText("Cancel").performClick()
                assertEquals(0, server.requestCount)
                composeRule.onNodeWithText("API").performClick()
                composeRule.onNodeWithText("Use API").performClick()
                composeRule.onNodeWithTag("api_destination").assertIsDisplayed()
                composeRule.onNodeWithText("fixture-model", substring = true).assertIsDisplayed()
                composeRule.onNodeWithTag("chat_agent_chip").assertDoesNotExist()
                composeRule.onNodeWithTag("chat_composer_input").performTextInput("hello")
                composeRule.onNodeWithTag("chat_send_button").performClick()
                waitForMainLooperCondition { container.chatSessionController.uiState.value.messages.lastOrNull()?.text == "remote reply" }
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test
    fun chatStreamsTokensAndDisplaysAutoFallbackTelemetryBanner() {
        seedInstalledModel(
            id = "qwen-2.5-coder-3b-int4",
            displayName = "Qwen 2.5 Coder 3B (INT4)",
            estimatedRamMb = 3200,
        )
        fakeEngine.failBackend(
            backend = HardwareBackend.GPU,
            errorCode = "GPU_UNSUPPORTED",
            message = "GPU delegate unavailable on test device",
        )
        fakeEngine.scriptResponse("Write sum", listOf("fun ", "sum()", " = 42"))

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("chat_toggle_config_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_runtime_inspector").assertIsDisplayed()
            composeRule.onNodeWithText("Auto").assertIsDisplayed()

            composeRule.onNodeWithTag("chat_load_model_button").performClick()
            waitForMainLooperCondition {
                fakeEngine.activeBackend == HardwareBackend.NPU
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_toggle_config_button").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("chat_fallback_banner").assertIsDisplayed()
            composeRule.onNodeWithText("GPU -> NPU: GPU delegate unavailable on test device", substring = true)
                .assertIsDisplayed()

            composeRule.onNodeWithTag("chat_composer_input").performTextInput("Write sum")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("fun sum() = 42").fetchSemanticsNodes().isNotEmpty()
            }

            composeRule.onAllNodesWithText("TTFT 18ms", substring = true)
                .onFirst()
                .assertIsDisplayed()
            composeRule.onAllNodesWithText("1640 MB", substring = true)
                .onFirst()
                .assertIsDisplayed()
        }
    }

    @Test
    fun chatShowsHighRamConfirmationBeforeLoadingExperimentalModel() {
        seedInstalledModel(
            id = "gemma-4-26b-a4b-it-int4",
            displayName = "Gemma 4 26B A4B IT (INT4)",
            estimatedRamMb = 15360,
            tier = ModelTier.EXPERIMENTAL_HIGH_RAM,
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("chat_empty_load_model_button").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithText("High-RAM Warning").assertIsDisplayed()
            assertNull(fakeEngine.activeBackend)

            composeRule.onNodeWithTag("high_ram_confirm_button").performClick()
            waitForMainLooperCondition {
                fakeEngine.activeBackend == HardwareBackend.GPU
            }
            composeRule.waitForIdle()
            assertEquals(HardwareBackend.GPU, fakeEngine.activeBackend)
        }
    }

    @Test
    fun benchmarkStrictDiagnosticComparisonAndSchemaVersionedJsonExport() {
        seedInstalledModel(
            id = "qwen-2.5-coder-3b-int4",
            displayName = "Qwen 2.5 Coder 3B (INT4)",
            estimatedRamMb = 3200,
        )
        fakeEngine.failBackend(
            backend = HardwareBackend.NPU,
            errorCode = "NPU_UNAVAILABLE",
            message = "Strict NPU delegate missing",
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_benchmark").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("benchmark_toggle_controls_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("benchmark_controls_drawer").assertIsDisplayed()

            // 1. Strict NPU fails cleanly without silent fallback.
            composeRule.onNodeWithTag("benchmark_backend_NPU").performClick()
            composeRule.onNodeWithTag("run_benchmark_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("BACKEND_UNAVAILABLE: NPU (Strict)")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.onNodeWithTag("benchmark_diagnostic_card").assertIsDisplayed()
            composeRule.onAllNodesWithText("Strict NPU delegate missing", substring = true)
                .onFirst()
                .assertIsDisplayed()

            // 2. Strict GPU succeeds with 3/3 tool-call probes.
            composeRule.onNodeWithTag("benchmark_backend_GPU").performClick()
            composeRule.onNodeWithTag("run_benchmark_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("3/3 passed").fetchSemanticsNodes().isNotEmpty()
            }

            // 3. Strict CPU succeeds and populates side-by-side comparison.
            composeRule.onNodeWithTag("benchmark_backend_CPU").performClick()
            composeRule.onNodeWithTag("run_benchmark_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Run A • CPU").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("benchmark_kpi_grid").assertIsDisplayed()
            composeRule.onNodeWithText("Latest Result • Qwen 2.5 Coder 3B (INT4)").assertIsDisplayed()
            composeRule.onNodeWithTag("benchmark_comparison_card").assertIsDisplayed()
            composeRule.onNodeWithText("Run A • CPU").assertIsDisplayed()
            composeRule.onNodeWithText("Run B • GPU").assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText("qwen-2.5-coder-3b-int4", substring = true)
                    .fetchSemanticsNodes()
                    .size,
            )

            // 4. Share JSON generates schemaVersion=1 export under cacheDir/exports/.
            composeRule.onNodeWithTag("export_share_json_button")
                .performScrollTo()
                .performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                File(cacheDir, BenchmarkViewModel.EXPORTS_DIR_NAME)
                    .listFiles()
                    ?.isNotEmpty() == true
            }

            val exportedFiles = File(cacheDir, BenchmarkViewModel.EXPORTS_DIR_NAME).listFiles().orEmpty()
            assertEquals(1, exportedFiles.size)
            val rawJson = exportedFiles.single().readText()
            val decoded = BenchmarkReportJson.decode(rawJson)
            assertEquals(1, decoded.schemaVersion)
            assertEquals(BenchmarkStatus.PASSED, decoded.status)
            assertEquals(HardwareBackend.CPU, decoded.requestedBackend)
            assertEquals(3, decoded.toolCallProbes.size)
            assertTrue(decoded.toolCallProbes.all { it.passed })
        }
    }

    @Test
    fun benchmarkDisplaysFriendlyModelNameForImportedModelAndFallsBackWhenUninstalled() {
        val rawImportedId = "imported_1796000000_demo"
        val friendlyName = "Demo Imported Coder"
        val modelFile = File(container.modelsDir, "$rawImportedId.litertlm").apply {
            parentFile?.mkdirs()
            writeText("fake-imported-litertlm-model")
        }
        runBlocking {
            container.installedModelsRepository.upsert(
                InstalledModelRecord(
                    id = rawImportedId,
                    displayName = friendlyName,
                    filePath = modelFile.absolutePath,
                    fileSizeBytes = modelFile.length(),
                    sha256 = "0".repeat(64),
                    source = ModelSource.LOCAL_IMPORT,
                    installedAtEpochMs = 1_796_000_000_000L,
                    estimatedRamMb = 2048,
                ),
            )
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_benchmark").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("benchmark_toggle_controls_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("benchmark_backend_CPU").performClick()
            composeRule.onNodeWithTag("run_benchmark_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("3/3 passed").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("benchmark_toggle_controls_button").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("benchmark_kpi_grid").assertIsDisplayed()
            composeRule.onNodeWithText("Latest Result • $friendlyName")
                .performScrollTo()
                .assertIsDisplayed()
            assertTrue(
                composeRule.onAllNodesWithText(friendlyName, substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty(),
            )
            assertEquals(
                0,
                composeRule.onAllNodesWithText(rawImportedId, substring = true)
                    .fetchSemanticsNodes()
                    .size,
            )

            // When the imported model is later uninstalled, UI falls back cleanly to report.modelId.
            runBlocking {
                container.installedModelsRepository.remove(rawImportedId)
            }
            waitForMainLooperCondition {
                composeRule.onAllNodesWithText("Latest Result • $rawImportedId")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.onNodeWithText("Latest Result • $rawImportedId")
                .performScrollTo()
                .assertIsDisplayed()
        }
    }

    @Test
    fun modelsModalSavesClearsMaskedHfTokenAndSafImportSurfacesValidationErrors() {
        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()

            // Save HF PAT via modal and verify masked preview + token store state.
            composeRule.onNodeWithTag("hf_token_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("hf_token_input").performTextInput("hf_superSecretToken1234")
            composeRule.onNodeWithTag("hf_token_save_button").performClick()
            composeRule.waitForIdle()

            assertTrue(tokenStore.hasToken())
            assertEquals("hf_superSecretToken1234", tokenStore.getToken())
            composeRule.onNodeWithText("HF Token (Saved)").assertIsDisplayed()

            // Re-open modal and verify plaintext token is never shown, only masked token.
            composeRule.onNodeWithTag("hf_token_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Current token: hf_••••••1234").assertIsDisplayed()
            composeRule.onNodeWithTag("hf_token_clear_button").performClick()
            composeRule.waitForIdle()
            assertFalse(tokenStore.hasToken())
        }

        // Verify SAF import validation error & valid import via ModelsViewModel.
        val modelsViewModel = ModelsViewModel(
            catalogEntries = container.catalogEntries,
            ramClassifier = container.ramCompatibilityClassifier,
            memoryMonitor = container.memoryMonitor,
            hfTokenStore = tokenStore,
            installedModelsRepository = container.installedModelsRepository,
            modelDownloadController = container.modelDownloadManager,
            modelFileTransfer = container.modelFileTransfer,
        )

        safSource.nextMetadata = SafSourceMetadata("unsupported.gguf", 100L)
        safSource.nextBytes = byteArrayOf(1, 2, 3)
        modelsViewModel.importLocalModel("content://test/unsupported.gguf")
        waitForMainLooperCondition {
            modelsViewModel.uiState.value.errorMessage?.contains(".litertlm") == true
        }

        safSource.nextMetadata = SafSourceMetadata("local-coder.litertlm", 64L)
        safSource.nextBytes = "litertlm-local-test-payload".toByteArray()
        modelsViewModel.importLocalModel("content://test/local-coder.litertlm")
        waitForMainLooperCondition {
            container.installedModelsRepository.models.value.isNotEmpty()
        }
        assertEquals(1, container.installedModelsRepository.models.value.size)
        assertEquals(ModelSource.LOCAL_IMPORT, container.installedModelsRepository.models.value.single().source)
    }

    @Test
    fun chatStopGenerationCancelsActiveStreamAndPreservesPartialOutput() {
        seedInstalledModel(
            id = "qwen-2.5-coder-3b-int4",
            displayName = "Qwen 2.5 Coder 3B (INT4)",
            estimatedRamMb = 3200,
        )
        fakeEngine.config = fakeEngine.config.copy(
            defaultTokens = listOf("Partial", " token", " three", " four", " five", " six"),
            ttftMs = 10L,
            perTokenDelayMs = 200L,
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("chat_empty_load_model_button").performClick()
            waitForMainLooperCondition {
                fakeEngine.activeBackend == HardwareBackend.GPU
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("chat_composer_input").performTextInput("Stream slowly")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Partial", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.onNodeWithTag("chat_stop_button").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Stopped").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("Stopped").assertIsDisplayed()
        }
    }

    private fun waitForMainLooperCondition(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("Condition was not satisfied within ${timeoutMs}ms")
            }
            Thread.sleep(10)
        }
    }

    private fun seedInstalledModel(
        id: String,
        displayName: String,
        estimatedRamMb: Int,
        tier: ModelTier = ModelTier.PRIMARY_MOBILE,
    ) {
        val modelFile = File(container.modelsDir, "$id.litertlm").apply {
            parentFile?.mkdirs()
            writeText("fake-litertlm-model-data")
        }
        runBlocking {
            container.installedModelsRepository.upsert(
                InstalledModelRecord(
                    id = id,
                    displayName = displayName,
                    filePath = modelFile.absolutePath,
                    fileSizeBytes = modelFile.length(),
                    sha256 = "0".repeat(64),
                    source = ModelSource.CATALOG_DOWNLOAD,
                    installedAtEpochMs = 1_700_000_000_000L,
                    estimatedRamMb = estimatedRamMb,
                    tier = tier,
                ),
            )
        }
    }

    private class FixedMemoryMonitor(
        private val totalRamMb: Long,
        private val availableRamMb: Long,
    ) : DeviceMemoryMonitor {
        override fun deviceTotalRamMb(): Long = totalRamMb
        override fun deviceAvailableRamMb(): Long = availableRamMb
        override fun currentProcessMemoryMb(): Long = 512L
    }

    private class InMemoryHfTokenStore : HfTokenStore {
        private var token: String? = null
        override fun saveToken(token: String) {
            this.token = token.trim().ifEmpty { null }
        }
        override fun getToken(): String? = token
        override fun clearToken() {
            token = null
        }
        override fun hasToken(): Boolean = token != null
        override fun redactSecrets(text: String): String =
            token?.let { text.replace(it, "[REDACTED]") } ?: text
    }

    private class MutableFakeSafSource : SafStreamSource {
        var nextMetadata: SafSourceMetadata? = null
        var nextBytes: ByteArray = ByteArray(0)
        override fun readMetadata(uri: Uri): SafSourceMetadata? = nextMetadata
        override fun openInputStream(uri: Uri): InputStream = ByteArrayInputStream(nextBytes)
    }
}
