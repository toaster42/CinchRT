package com.cinchrt.app.ui.models

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.models.AndroidModelFileTransfer
import com.cinchrt.app.models.AndroidSafOutputStreamSink
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.models.ModelDownloadManager
import com.cinchrt.app.models.ModelFileUtils
import com.cinchrt.app.models.SafModelExporter
import com.cinchrt.app.models.SafModelImporter
import com.cinchrt.app.models.SafSourceMetadata
import com.cinchrt.app.models.SafStreamSource
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.app.ui.platform.LocalPlatformUiActions
import com.cinchrt.app.ui.rememberAndroidPlatformUiActions
import com.cinchrt.shared.catalog.CatalogLoader
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelPathSanitizer
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.model.RamCompatibilityClassifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import java.security.MessageDigest

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w840dp-h900dp")
class ModelsScreenExportCallbackTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var modelsDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")
        modelsDir = File(filesDir, "models").apply { mkdirs() }
    }

    @Test
    fun createDocumentResultDelegatesDirectlyWhenUiStateHasNotEmittedInstalledModel() {
        val repo = InstalledModelsRepository(filesDir)
        val payload = ByteArray(96 * 1024) { idx -> ((idx * 13 + 7) and 0xFF).toByte() }
        val record = seedInstalledModel(
            repo = repo,
            id = "stale-uistate-export-model",
            displayName = "Stale UiState Export Model",
            payload = payload,
        )
        val outputFile = File(cacheDir, "stale-uistate-exported.litertlm")

        var launchedRequestCode: Int? = null
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                launchedRequestCode = requestCode
            }
        }
        val registryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }

        val initialViewModel = createViewModel(repo)
        var activeViewModel by mutableStateOf(initialViewModel)
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides registryOwner,
                    LocalPlatformUiActions provides rememberAndroidPlatformUiActions(),
                ) {
                    ModelsScreen(
                        viewModel = activeViewModel,
                        isExpanded = true,
                        onOpenModelInChat = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("models_export_button_${record.id}")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        val requestCode = launchedRequestCode
        assertNotNull(requestCode)

        val testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        try {
            val recreatedViewModel = createViewModel(repo)
            assertTrue(recreatedViewModel.uiState.value.installedModels.isEmpty())
            activeViewModel = recreatedViewModel

            restorationTester.emulateSavedInstanceStateRestore()
            composeRule.waitForIdle()

            // uiState still has not emitted the installed list yet, while repository.getById has it.
            assertTrue(recreatedViewModel.uiState.value.installedModels.isEmpty())

            val dispatched = registry.dispatchResult(
                requestCode!!,
                Activity.RESULT_OK,
                Intent().setData(Uri.fromFile(outputFile)),
            )
            assertTrue(dispatched)

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                testDispatcher.scheduler.advanceUntilIdle()
                shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithText("Exported '${record.displayName}'", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            composeRule.onNodeWithText("Exported '${record.displayName}'", substring = true)
                .assertIsDisplayed()
            assertTrue(outputFile.exists())
            assertArrayEquals(payload, outputFile.readBytes())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun createDocumentResultSurfacesUnavailableErrorWhenModelRemovedFromRepository() {
        val repo = InstalledModelsRepository(filesDir)
        val payload = "removed-before-callback".toByteArray()
        val record = seedInstalledModel(
            repo = repo,
            id = "removed-before-callback-model",
            displayName = "Removed Before Callback Model",
            payload = payload,
        )
        val outputFile = File(cacheDir, "removed-should-not-exist.litertlm")

        var launchedRequestCode: Int? = null
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                launchedRequestCode = requestCode
            }
        }
        val registryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }

        val viewModel = createViewModel(repo)
        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides registryOwner,
                    LocalPlatformUiActions provides rememberAndroidPlatformUiActions(),
                ) {
                    ModelsScreen(
                        viewModel = viewModel,
                        isExpanded = true,
                        onOpenModelInChat = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("models_export_button_${record.id}")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        val requestCode = launchedRequestCode
        assertNotNull(requestCode)

        runBlocking {
            repo.remove(record.id)
        }
        composeRule.waitForIdle()

        val dispatched = registry.dispatchResult(
            requestCode!!,
            Activity.RESULT_OK,
            Intent().setData(Uri.fromFile(outputFile)),
        )
        assertTrue(dispatched)

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.onAllNodesWithText(
                "Model '${record.id}' is no longer available for export.",
                substring = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithText(
            "Model '${record.id}' is no longer available for export.",
            substring = true,
        ).assertIsDisplayed()
        assertFalse(outputFile.exists())
    }

    private fun createViewModel(repo: InstalledModelsRepository): ModelsViewModel {
        val store = InMemoryHfTokenStore()
        val downloadManager = ModelDownloadManager(
            context = context,
            installedModelsRepository = repo,
            hfTokenStore = store,
            modelsDir = modelsDir,
        )
        val safImporter = SafModelImporter(
            modelsDir = modelsDir,
            streamSource = EmptySafSource(),
            installedModelsRepository = repo,
        )
        val safExporter = SafModelExporter(
            modelsDir = modelsDir,
            outputStreamSink = AndroidSafOutputStreamSink(context),
        )
        return ModelsViewModel(
            catalogEntries = CatalogLoader.loadDefault(),
            ramClassifier = RamCompatibilityClassifier,
            memoryMonitor = FixedMemoryMonitor(totalRamMb = 12_288L, availableRamMb = 6_400L),
            hfTokenStore = store,
            installedModelsRepository = repo,
            modelDownloadController = downloadManager,
            modelFileTransfer = AndroidModelFileTransfer(safImporter, safExporter),
        )
    }

    private fun seedInstalledModel(
        repo: InstalledModelsRepository,
        id: String,
        displayName: String,
        payload: ByteArray,
    ): InstalledModelRecord {
        val safeName = ModelPathSanitizer.sanitizeIdentifier(id)
        val modelFile = File(modelsDir, "$safeName${ModelPathSanitizer.MODEL_FILE_EXTENSION}")
        modelFile.writeBytes(payload)
        val sha256 = ModelFileUtils.digestToHex(MessageDigest.getInstance("SHA-256").digest(payload))
        val record = InstalledModelRecord(
            id = id,
            displayName = displayName,
            filePath = modelFile.absolutePath,
            fileSizeBytes = payload.size.toLong(),
            sha256 = sha256,
            source = ModelSource.LOCAL_IMPORT,
            installedAtEpochMs = 1_700_000_000_000L,
        )
        runBlocking {
            repo.upsert(record)
        }
        return record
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

    private class EmptySafSource : SafStreamSource {
        override fun readMetadata(uri: Uri): SafSourceMetadata? = null
        override fun openInputStream(uri: Uri): InputStream = ByteArrayInputStream(ByteArray(0))
    }
}
