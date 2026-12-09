package com.cinchrt.app.ui.workspace

import com.cinchrt.app.models.SecretTokenValidator
import com.cinchrt.app.workspace.CommandHistoryStore
import com.cinchrt.app.workspace.GitTokenStore
import com.cinchrt.app.workspace.WorkspaceFileSystemResolver
import com.cinchrt.app.workspace.WorkspaceFolderBridge
import com.cinchrt.app.workspace.WorkspacesRepository
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.git.GitWorkflowService
import com.cinchrt.shared.tools.CoreCodingTools
import com.cinchrt.shared.workspace.JvmLocalWorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceViewModelGitTokenTest {

    private lateinit var tempRoot: File

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        tempRoot = Files.createTempDirectory("cinchrt-workspace-vm-token-test").toFile()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        tempRoot.deleteRecursively()
    }

    @Test
    fun saveGitToken_savesValidTokenAndClearsOnBlank() {
        val store = FakeGitTokenStore()
        val viewModel = createViewModel(store)

        viewModel.saveGitToken(
            token = "  ghp_validPatToken9876  ",
            savedMessage = "Saved Git PAT.",
            storageErrorMessage = "Unable to encrypt Git HTTPS PAT.",
        )

        val savedState = viewModel.uiState.value
        assertTrue(savedState.hasGitToken)
        assertEquals("ghp••••••9876", savedState.maskedGitToken)
        assertEquals("Saved Git PAT.", savedState.statusMessage)
        assertNull(savedState.errorMessage)
        assertEquals("ghp_validPatToken9876", store.getToken())

        viewModel.saveGitToken("   ")
        val clearedState = viewModel.uiState.value
        assertFalse(clearedState.hasGitToken)
        assertNull(clearedState.maskedGitToken)
        assertEquals("Cleared stored Git HTTPS PAT.", clearedState.statusMessage)
        assertNull(clearedState.errorMessage)
    }

    @Test
    fun saveGitToken_handlesValidationErrorsAndRedactsSegmentedSecrets() {
        val store = FakeGitTokenStore(initialToken = "ghp_existingValidToken999")
        val viewModel = createViewModel(store)

        viewModel.saveGitToken("Bearer customNonGitSegment99")

        val state = viewModel.uiState.value
        assertTrue(state.hasGitToken)
        assertNull(state.statusMessage)
        val err = state.errorMessage
        assertNotNull(err)
        assertEquals("Git token must contain only printable non-whitespace ASCII characters.", err)
        assertFalse(err.contains("customNonGitSegment99"))

        val leakingValidationStore = FakeGitTokenStore(
            saveError = IllegalArgumentException("Invalid segment customNonGitSegment99"),
        )
        val leakingVm = createViewModel(leakingValidationStore)
        leakingVm.saveGitToken("Bearer customNonGitSegment99")
        val leakingErr = leakingVm.uiState.value.errorMessage
        assertNotNull(leakingErr)
        assertFalse(leakingErr.contains("customNonGitSegment99"))
        assertTrue(leakingErr.contains("[REDACTED]"))
    }

    @Test
    fun saveGitToken_catchesIoSecurityAndIllegalStateExceptionsAndRedactsSecrets() {
        val exceptions = listOf(
            IOException("Permission denied writing vault for ghp_secretIoLeak1234"),
            SecurityException("OS denied access for ghp_secretSecLeak1234"),
            IllegalStateException("Vault locked while storing ghp_secretStateLeak1234"),
            GeneralSecurityException("Cipher failure for ghp_secretGseLeak1234"),
            ProviderException("Provider failure for ghp_secretProvLeak1234"),
        )

        for ((index, failure) in exceptions.withIndex()) {
            val secret = when (index) {
                0 -> "ghp_secretIoLeak1234"
                1 -> "ghp_secretSecLeak1234"
                2 -> "ghp_secretStateLeak1234"
                3 -> "ghp_secretGseLeak1234"
                else -> "ghp_secretProvLeak1234"
            }
            val store = FakeGitTokenStore(saveError = failure)
            val viewModel = createViewModel(store)

            viewModel.saveGitToken(
                token = secret,
                storageErrorMessage = "Unable to encrypt Git HTTPS PAT.",
            )

            val state = viewModel.uiState.value
            assertFalse(state.hasGitToken)
            assertNull(state.statusMessage)
            val err = state.errorMessage
            assertNotNull(err, "Expected errorMessage for ${failure::class.simpleName}")
            assertFalse(err.contains(secret), "Secret leaked in errorMessage for ${failure::class.simpleName}: $err")
            assertTrue(err.contains("[REDACTED]"), "Expected redaction marker for ${failure::class.simpleName}: $err")
        }
    }

    @Test
    fun saveGitToken_fallsBackToStorageErrorMessageWhenMessageBlankOrRedactionThrows() {
        val blankIoStore = FakeGitTokenStore(saveError = IOException("   "))
        val blankIoVm = createViewModel(blankIoStore)
        blankIoVm.saveGitToken(
            token = "ghp_validPatToken1111",
            storageErrorMessage = "Unable to encrypt Git HTTPS PAT.",
        )
        assertEquals("Unable to encrypt Git HTTPS PAT.", blankIoVm.uiState.value.errorMessage)
        assertNull(blankIoVm.uiState.value.statusMessage)

        val throwingRedactStore = FakeGitTokenStore(
            saveError = IOException("Disk error involving stored_secret_value"),
            redactError = IOException("Cannot read vault during redaction"),
        )
        val throwingRedactVm = createViewModel(throwingRedactStore)
        throwingRedactVm.saveGitToken(
            token = "ghp_validPatToken2222",
            storageErrorMessage = "Unable to encrypt Git HTTPS PAT.",
        )
        assertEquals("Unable to encrypt Git HTTPS PAT.", throwingRedactVm.uiState.value.errorMessage)
        assertFalse(throwingRedactVm.uiState.value.errorMessage.orEmpty().contains("stored_secret_value"))
    }

    @Test
    fun clearGitToken_catchesIoSecurityAndIllegalStateExceptionsPreservesStateAndRedactsSecrets() {
        val exceptions = listOf(
            IOException("Failed deleting git_token.enc with ghp_existingSecret1111"),
            SecurityException("Read-only dir deleting ghp_existingSecret1111"),
            IllegalStateException("Keyring unavailable for ghp_existingSecret1111"),
            GeneralSecurityException("Keystore error for ghp_existingSecret1111"),
            ProviderException("Provider error for ghp_existingSecret1111"),
        )

        for (failure in exceptions) {
            val store = FakeGitTokenStore(
                initialToken = "ghp_existingSecret1111",
                clearError = failure,
            )
            val viewModel = createViewModel(store)

            viewModel.saveGitToken(
                token = "ghp_existingSecret1111",
                savedMessage = "Saved.",
            )
            assertEquals("Saved.", viewModel.uiState.value.statusMessage)

            viewModel.clearGitToken()

            val state = viewModel.uiState.value
            assertTrue(state.hasGitToken)
            assertEquals("ghp••••••1111", state.maskedGitToken)
            assertNull(state.statusMessage, "Expected statusMessage cleared on clear failure")
            val err = state.errorMessage
            assertNotNull(err, "Expected errorMessage for ${failure::class.simpleName}")
            assertFalse(err.contains("ghp_existingSecret1111"), "Secret leaked for ${failure::class.simpleName}: $err")
            assertTrue(err.contains("[REDACTED]"), "Expected redaction marker for ${failure::class.simpleName}: $err")
        }
    }

    @Test
    fun clearGitToken_fallsBackWhenErrorMessageBlankOrRedactionThrows() {
        val blankClearStore = FakeGitTokenStore(
            initialToken = "ghp_existingSecret2222",
            clearError = IOException(""),
        )
        val blankClearVm = createViewModel(blankClearStore)
        blankClearVm.clearGitToken()
        assertEquals("Failed to clear Git token.", blankClearVm.uiState.value.errorMessage)

        val throwingRedactStore = FakeGitTokenStore(
            initialToken = "ghp_existingSecret3333",
            clearError = IOException("Delete failed for custom_leaked_token"),
            redactError = IOException("Redaction failed"),
        )
        val throwingRedactVm = createViewModel(throwingRedactStore)
        throwingRedactVm.clearGitToken()
        assertEquals("Failed to clear Git token.", throwingRedactVm.uiState.value.errorMessage)
        assertFalse(throwingRedactVm.uiState.value.errorMessage.orEmpty().contains("custom_leaked_token"))
    }

    private fun createViewModel(gitTokenStore: GitTokenStore): WorkspaceViewModel {
        val filesDir = File(tempRoot, "files-${System.nanoTime()}").apply { mkdirs() }
        val commandExecutor = object : CommandExecutor {
            override suspend fun checkEnvironment(): TermuxEnvironmentStatus = TermuxEnvironmentStatus(
                status = TermuxReadinessStatus.READY,
                termuxInstalled = true,
                runCommandPermissionGranted = true,
                externalAppsConfirmed = true,
                diagnosticMessage = "Ready",
            )

            override suspend fun execute(request: CommandRequest): CommandExecutionResult =
                CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
        }
        val workspacesRepository = WorkspacesRepository(filesDir = filesDir)
        val commandHistoryStore = CommandHistoryStore(filesDir = filesDir)
        val workspaceFileSystemResolver = WorkspaceFileSystemResolver { workspace ->
            val path = workspace.termuxPath ?: return@WorkspaceFileSystemResolver Result.failure(
                IllegalArgumentException("Missing path"),
            )
            Result.success(JvmLocalWorkspaceFileSystem(File(path)))
        }
        val workspaceFolderBridge = object : WorkspaceFolderBridge {
            override fun resolveFolderDisplayName(folderRef: String): String =
                File(folderRef).name.ifBlank { "Workspace" }

            override fun createFolderRecord(folderRef: String, displayName: String?): WorkspaceRecord =
                WorkspaceRecord(
                    id = "ws-test",
                    displayName = displayName ?: "Workspace",
                    backing = WorkspaceBacking.TERMUX_POSIX,
                    termuxPath = folderRef,
                    createdAtUtc = "2026-12-08T00:00:00Z",
                    lastOpenedAtUtc = "2026-12-08T00:00:00Z",
                )
        }
        val gitWorkflowService = GitWorkflowService(executor = commandExecutor)
        val toolRegistry = CoreCodingTools.createRegistry(
            fileSystemProvider = { null },
            commandExecutor = commandExecutor,
            gitWorkflowService = gitWorkflowService,
            termuxDirProvider = { null },
        )
        return WorkspaceViewModel(
            commandExecutor = commandExecutor,
            workspacesRepository = workspacesRepository,
            commandHistoryStore = commandHistoryStore,
            gitTokenStore = gitTokenStore,
            workspaceFileSystemResolver = workspaceFileSystemResolver,
            workspaceFolderBridge = workspaceFolderBridge,
            gitWorkflowService = gitWorkflowService,
            toolRegistry = toolRegistry,
        )
    }

    private class FakeGitTokenStore(
        initialToken: String? = null,
        private val saveError: Throwable? = null,
        private val clearError: Throwable? = null,
        private val redactError: Throwable? = null,
    ) : GitTokenStore {
        private var token: String? = initialToken

        override fun saveToken(token: String) {
            saveError?.let { throw it }
            val normalized = SecretTokenValidator.normalizeOrNull(
                token,
                "Git token must contain only printable non-whitespace ASCII characters.",
            )
            if (normalized == null) {
                clearToken()
            } else {
                this.token = normalized
            }
        }

        override fun getToken(): String? = token

        override fun clearToken() {
            clearError?.let { throw it }
            token = null
        }

        override fun hasToken(): Boolean = token != null

        override fun redactSecrets(text: String): String {
            redactError?.let { throw it }
            return SecretTokenValidator.redactSecrets(text, listOfNotNull(token))
        }
    }
}
