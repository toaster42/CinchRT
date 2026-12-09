package com.cinchrt.app.ui.models

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.AppContainer
import com.cinchrt.app.AppContainerHolder
import com.cinchrt.app.MainActivity
import com.cinchrt.app.models.AesGcmKeyProvider
import com.cinchrt.app.models.AndroidModelFileTransfer
import com.cinchrt.app.models.AndroidSafOutputStreamSink
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.models.KeystoreHfTokenStore
import com.cinchrt.app.models.ModelDownloadManager
import com.cinchrt.app.models.SafModelExporter
import com.cinchrt.app.models.SafModelImporter
import com.cinchrt.app.models.SafSourceMetadata
import com.cinchrt.app.models.SafStreamSource
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.storage.InstalledModelsRepository
import com.cinchrt.shared.catalog.CatalogLoader
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.model.RamCompatibilityClassifier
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.security.KeyStoreException
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w840dp-h900dp")
class ModelsViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var modelsDir: File
    private lateinit var keyProvider: ControllableKeyProvider
    private lateinit var tokenStore: KeystoreHfTokenStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")
        modelsDir = File(filesDir, "models").apply { mkdirs() }
        keyProvider = ControllableKeyProvider()
        tokenStore = KeystoreHfTokenStore(
            context = context,
            keyAlias = "test_models_vm_hf_pat",
            prefsName = PREFS_NAME,
            keyProvider = keyProvider,
        )
    }

    @After
    fun tearDown() {
        AppContainerHolder.reset()
    }

    @Test
    fun saveHfTokenRejectsBearerAndWhitespaceWithoutCrashingAndPreservesExistingToken() {
        val viewModel = createViewModel(tokenStore)

        viewModel.saveHfToken("Bearer hf_secretLeaked123456")
        shadowOf(Looper.getMainLooper()).idle()

        val afterBearerState = viewModel.uiState.value
        assertFalse(afterBearerState.hasHfToken)
        assertNull(afterBearerState.maskedHfToken)
        assertNull(afterBearerState.statusMessage)
        val afterBearerError = afterBearerState.errorMessage
        assertNotNull(afterBearerError)
        assertFalse(afterBearerError.orEmpty().contains("hf_secretLeaked123456"))
        assertFalse(afterBearerError.orEmpty().contains("Bearer"))

        viewModel.saveHfToken("hf_validExistingToken9999")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(viewModel.uiState.value.hasHfToken)
        assertEquals("hf_••••••9999", viewModel.uiState.value.maskedHfToken)
        assertNull(viewModel.uiState.value.errorMessage)
        assertNotNull(viewModel.uiState.value.statusMessage)

        val invalidTokens = listOf(
            "hf_bad space",
            "hf_bad\nnewline",
            "hf_bad\u0000null",
            "hf_bad_nonascii_\u00e9",
        )
        for (invalid in invalidTokens) {
            viewModel.saveHfToken(invalid)
            shadowOf(Looper.getMainLooper()).idle()

            val state = viewModel.uiState.value
            assertTrue("Existing valid token must be preserved", state.hasHfToken)
            assertEquals("hf_••••••9999", state.maskedHfToken)
            assertEquals("hf_validExistingToken9999", tokenStore.getToken())
            assertNull("Stale statusMessage must be cleared on save error", state.statusMessage)
            val err = state.errorMessage
            assertNotNull(err)
            assertFalse(err.orEmpty().contains("hf_bad"))
            assertFalse(err.orEmpty().contains("hf_validExistingToken9999"))
        }

        viewModel.saveHfToken("hf_recoveredValidToken4321")
        shadowOf(Looper.getMainLooper()).idle()
        val recoveredState = viewModel.uiState.value
        assertTrue(recoveredState.hasHfToken)
        assertEquals("hf_••••••4321", recoveredState.maskedHfToken)
        assertNull(recoveredState.errorMessage)
        assertNotNull(recoveredState.statusMessage)

        viewModel.saveHfToken("   ")
        shadowOf(Looper.getMainLooper()).idle()
        val clearedState = viewModel.uiState.value
        assertFalse(clearedState.hasHfToken)
        assertNull(clearedState.maskedHfToken)
        assertNull(clearedState.errorMessage)
        assertNotNull(clearedState.statusMessage)
    }

    @Test
    fun saveHfTokenHandlesKeystoreAndProviderExceptionsAndRedactsErrors() {
        val viewModel = createViewModel(tokenStore)

        keyProvider.nextSaveError = KeyStoreException(
            "AndroidKeyStore failed while writing hf_secretKeystoreLeak123",
        )
        viewModel.saveHfToken("hf_secretKeystoreLeak123")
        shadowOf(Looper.getMainLooper()).idle()

        val keystoreErrState = viewModel.uiState.value
        assertFalse(keystoreErrState.hasHfToken)
        assertNull(keystoreErrState.statusMessage)
        val keystoreError = keystoreErrState.errorMessage
        assertNotNull(keystoreError)
        assertFalse(keystoreError.orEmpty().contains("hf_secretKeystoreLeak123"))
        assertTrue(keystoreError.orEmpty().contains("[REDACTED]"))

        keyProvider.nextSaveError = ProviderException(
            "Keystore daemon rejected customSecretWithoutPrefix99",
        )
        viewModel.saveHfToken("customSecretWithoutPrefix99")
        shadowOf(Looper.getMainLooper()).idle()

        val providerErrState = viewModel.uiState.value
        assertFalse(providerErrState.hasHfToken)
        assertNull(providerErrState.statusMessage)
        val providerError = providerErrState.errorMessage
        assertNotNull(providerError)
        assertFalse(providerError.orEmpty().contains("customSecretWithoutPrefix99"))
        assertTrue(providerError.orEmpty().contains("[REDACTED]"))

        // Also verify segmented token leaks (e.g. from custom store validation) are redacted.
        val segmentedLeakStore = object : HfTokenStore by tokenStore {
            override fun saveToken(token: String) {
                throw IllegalArgumentException("Invalid segment customNonHfSegment99")
            }
        }
        val segmentedViewModel = createViewModel(segmentedLeakStore)
        segmentedViewModel.saveHfToken("Bearer customNonHfSegment99")
        shadowOf(Looper.getMainLooper()).idle()
        val segmentedError = segmentedViewModel.uiState.value.errorMessage
        assertNotNull(segmentedError)
        assertFalse(segmentedError.orEmpty().contains("customNonHfSegment99"))
        assertTrue(segmentedError.orEmpty().contains("[REDACTED]"))

        // Also verify clearHfToken safely catches KeyStore exceptions without crashing.
        val throwingClearStore = object : HfTokenStore by tokenStore {
            override fun clearToken() {
                throw KeyStoreException("Failed deleting alias for hf_clearSecret99999")
            }
        }
        val viewModelWithClearFailure = createViewModel(throwingClearStore)
        viewModelWithClearFailure.clearHfToken()
        shadowOf(Looper.getMainLooper()).idle()

        val clearErrState = viewModelWithClearFailure.uiState.value
        assertNull(clearErrState.statusMessage)
        val clearError = clearErrState.errorMessage
        assertNotNull(clearError)
        assertFalse(clearError.orEmpty().contains("hf_clearSecret99999"))
        assertTrue(clearError.orEmpty().contains("[REDACTED]"))
    }

    @Test
    fun hfTokenModalDialogSurfacesValidationErrorInsteadOfCrashingMainActivity() {
        val container = AppContainer.createForTesting(
            context = context,
            filesDir = filesDir,
            cacheDir = cacheDir,
            inferenceEngine = FakeInferenceEngine(FakeInferenceConfig(defaultTokens = listOf("ok"))),
            memoryMonitor = FixedMemoryMonitor(totalRamMb = 12_288L, availableRamMb = 6_400L),
            hfTokenStore = tokenStore,
            safStreamSource = EmptySafSource(),
        )
        AppContainerHolder.setForTesting(container)

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("hf_token_button").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("hf_token_input")
                .performTextInput("Bearer hf_uiSecretLeak987654")
            composeRule.onNodeWithTag("hf_token_save_button").performClick()
            composeRule.waitForIdle()

            assertFalse(tokenStore.hasToken())
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText(
                    "printable non-whitespace ASCII",
                    substring = true,
                ).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("printable non-whitespace ASCII", substring = true)
                .assertIsDisplayed()
            assertTrue(
                composeRule.onAllNodesWithText("hf_uiSecretLeak987654", substring = true)
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )
            composeRule.onNodeWithText("HF Token").assertIsDisplayed()
        }
    }

    private fun createViewModel(store: HfTokenStore): ModelsViewModel {
        val repo = InstalledModelsRepository(filesDir)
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

    private class ControllableKeyProvider : AesGcmKeyProvider {
        private val keys = mutableMapOf<String, SecretKey>()
        var nextSaveError: Throwable? = null

        override fun getOrCreateKey(alias: String): SecretKey {
            nextSaveError?.let {
                nextSaveError = null
                throw it
            }
            return keys.getOrPut(alias) {
                val generator = KeyGenerator.getInstance("AES")
                generator.init(256)
                generator.generateKey()
            }
        }

        override fun getKeyOrNull(alias: String): SecretKey? = keys[alias]

        override fun deleteKey(alias: String) {
            keys.remove(alias)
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

    private class EmptySafSource : SafStreamSource {
        override fun readMetadata(uri: Uri): SafSourceMetadata? = null
        override fun openInputStream(uri: Uri): InputStream = ByteArrayInputStream(ByteArray(0))
    }

    private companion object {
        const val PREFS_NAME = "test_models_vm_hf_prefs"
    }
}
