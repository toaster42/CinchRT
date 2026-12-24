package com.cinchrt.app.ui.models

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.AppContainer
import com.cinchrt.app.AppContainerHolder
import com.cinchrt.app.MainActivity
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelPathSanitizer
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w840dp-h900dp")
class AndroidGpuSetupAndLabelsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")
        container = AppContainer.createForTesting(
            context = context,
            filesDir = filesDir,
            cacheDir = cacheDir,
            inferenceEngine = FakeInferenceEngine(FakeInferenceConfig(defaultTokens = listOf("ok"))),
            memoryMonitor = FixedMemoryMonitor(totalRamMb = 12_288L, availableRamMb = 6_400L),
            hfTokenStore = InMemoryHfTokenStore(),
            mainDispatcher = Dispatchers.Main.immediate,
        )
        AppContainerHolder.setForTesting(container)
    }

    @After
    fun tearDown() {
        AppContainerHolder.reset()
    }

    @Test
    fun androidUi_hidesGpuDxcSetupBannerOnModelsAndChat() {
        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("models_expanded_layout").assertIsDisplayed()
            assertTrue(
                composeRule.onAllNodesWithTag("gpu_dxc_setup_banner")
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )

            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_expanded_layout").assertIsDisplayed()
            assertTrue(
                composeRule.onAllNodesWithTag("gpu_dxc_setup_banner")
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )
        }
    }

    @Test
    fun androidUi_preservesLocalSafImportAndTermuxPosixLabels() {
        val modelFile = File(container.modelsDir, "android-local${ModelPathSanitizer.MODEL_FILE_EXTENSION}").apply {
            parentFile?.mkdirs()
            writeText("fake-litertlm")
        }
        runBlocking {
            container.installedModelsRepository.upsert(
                InstalledModelRecord(
                    id = "android-local",
                    displayName = "Android Local Model",
                    filePath = modelFile.absolutePath,
                    fileSizeBytes = modelFile.length(),
                    sha256 = "0123456789abcdef",
                    source = ModelSource.LOCAL_IMPORT,
                    installedAtEpochMs = 1_700_000_000_000L,
                ),
            )
            container.workspacesRepository.upsert(
                WorkspaceRecord(
                    id = "ws-android-termux",
                    displayName = "demo-ws",
                    backing = WorkspaceBacking.TERMUX_POSIX,
                    termuxPath = "/data/data/com.termux/files/home/cinchrt-workspaces/demo-ws",
                    createdAtUtc = "2026-12-09T00:00:00Z",
                    lastOpenedAtUtc = "2026-12-09T00:00:00Z",
                ),
            )
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Local SAF Import", substring = true).assertIsDisplayed()
            assertTrue(
                composeRule.onAllNodesWithText("Local File Import", substring = true)
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )

            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_expanded_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_manage_button").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()
            composeRule.onNodeWithText("demo-ws (TERMUX_POSIX)").assertIsDisplayed()
            composeRule.onNodeWithText("TERMUX_POSIX").assertIsDisplayed()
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
}
