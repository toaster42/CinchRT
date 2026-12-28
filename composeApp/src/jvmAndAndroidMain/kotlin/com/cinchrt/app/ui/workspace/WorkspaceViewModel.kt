package com.cinchrt.app.ui.workspace

import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cinchrt.app.workspace.CommandHistoryEntry
import com.cinchrt.app.workspace.CommandHistoryStore
import com.cinchrt.app.workspace.GitTokenStore
import com.cinchrt.app.workspace.TermuxBridgeConstants
import com.cinchrt.app.workspace.VerifiableCommandExecutor
import com.cinchrt.app.workspace.WorkspaceFileSystemResolver
import com.cinchrt.app.workspace.WorkspaceFolderBridge
import com.cinchrt.app.workspace.WorkspacesRepository
import com.cinchrt.shared.editor.EditorStateManager
import com.cinchrt.shared.editor.EditorTabState
import com.cinchrt.shared.editor.EditorWorkspaceState
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.git.GitStatusSnapshot
import com.cinchrt.shared.git.GitWorkflowService
import com.cinchrt.shared.tools.ApplyPatchTool
import com.cinchrt.shared.tools.ReadFileTool
import com.cinchrt.shared.tools.RunCommandTool
import com.cinchrt.shared.tools.SearchFilesTool
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolRegistry
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceDefaults
import com.cinchrt.shared.workspace.WorkspaceFileEntry
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.lang.ref.WeakReference
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

enum class WorkspaceInspectorTab(
    val label: String,
    val testTag: String,
) {
    FILES_AND_SEARCH("Files & Search", "workspace_tab_files"),
    EDITOR("Editor", "workspace_tab_editor"),
    PATCH_TOOL("Patch Tool", "workspace_tab_patch"),
    TERMUX_RUNNER("Termux Runner", "workspace_tab_runner"),
}

data class WorkspaceUiState(
    val termuxStatus: TermuxEnvironmentStatus? = null,
    val isCheckingTermux: Boolean = false,
    val workspaces: List<WorkspaceRecord> = emptyList(),
    val activeWorkspace: WorkspaceRecord? = null,
    val hasGitToken: Boolean = false,
    val maskedGitToken: String? = null,
    val isCloning: Boolean = false,
    val isGitBusy: Boolean = false,
    val gitStatus: GitStatusSnapshot? = null,
    val branches: List<String> = emptyList(),
    val gitDiffOutput: String? = null,
    val gitDiffStaged: Boolean = false,
    val selectedInspectorTab: WorkspaceInspectorTab = WorkspaceInspectorTab.FILES_AND_SEARCH,
    val currentBrowsePath: String = "",
    val files: List<WorkspaceFileEntry> = emptyList(),
    val isLoadingFiles: Boolean = false,
    val selectedFilePath: String? = null,
    val selectedFileContent: String? = null,
    val selectedFileMetadata: Map<String, String> = emptyMap(),
    val searchQuery: String = "",
    val searchIsRegex: Boolean = false,
    val searchResultsOutput: String? = null,
    val isSearching: Boolean = false,
    val patchTargetPath: String = "",
    val patchText: String = "",
    val patchPreviewResult: ToolExecutionResult? = null,
    val isApplyingPatch: Boolean = false,
    val commandInput: String = "",
    val commandWorkingDir: String = ".",
    val commandTimeoutSec: Int = RunCommandTool.DEFAULT_TIMEOUT_SEC,
    val isRunningCommand: Boolean = false,
    val lastCommandResult: CommandExecutionResult? = null,
    val commandHistory: List<CommandHistoryEntry> = emptyList(),
    val editorState: EditorWorkspaceState = EditorWorkspaceState(),
    val editorJumpTabPath: String? = null,
    val editorJumpOffset: Int? = null,
    val editorJumpTick: Int = 0,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

private data class WorkspaceLocalState(
    val termuxStatus: TermuxEnvironmentStatus? = null,
    val isCheckingTermux: Boolean = false,
    val hasGitToken: Boolean = false,
    val maskedGitToken: String? = null,
    val isCloning: Boolean = false,
    val isGitBusy: Boolean = false,
    val gitStatus: GitStatusSnapshot? = null,
    val branches: List<String> = emptyList(),
    val gitDiffOutput: String? = null,
    val gitDiffStaged: Boolean = false,
    val selectedInspectorTab: WorkspaceInspectorTab = WorkspaceInspectorTab.FILES_AND_SEARCH,
    val currentBrowsePath: String = "",
    val files: List<WorkspaceFileEntry> = emptyList(),
    val isLoadingFiles: Boolean = false,
    val selectedFilePath: String? = null,
    val selectedFileContent: String? = null,
    val selectedFileMetadata: Map<String, String> = emptyMap(),
    val searchQuery: String = "",
    val searchIsRegex: Boolean = false,
    val searchResultsOutput: String? = null,
    val isSearching: Boolean = false,
    val patchTargetPath: String = "",
    val patchText: String = "",
    val patchPreviewResult: ToolExecutionResult? = null,
    val isApplyingPatch: Boolean = false,
    val commandInput: String = "",
    val commandWorkingDir: String = ".",
    val commandTimeoutSec: Int = RunCommandTool.DEFAULT_TIMEOUT_SEC,
    val isRunningCommand: Boolean = false,
    val lastCommandResult: CommandExecutionResult? = null,
    val editorJumpTabPath: String? = null,
    val editorJumpOffset: Int? = null,
    val editorJumpTick: Int = 0,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

class WorkspaceViewModel(
    private val commandExecutor: CommandExecutor,
    private val workspacesRepository: WorkspacesRepository,
    private val commandHistoryStore: CommandHistoryStore,
    private val gitTokenStore: GitTokenStore,
    private val workspaceFileSystemResolver: WorkspaceFileSystemResolver,
    private val workspaceFolderBridge: WorkspaceFolderBridge,
    private val gitWorkflowService: GitWorkflowService,
    private val toolRegistry: ToolRegistry,
) : ViewModel() {

    private val editorStateManager = EditorStateManager()
    private val workspaceSessionEpoch = AtomicLong(0L)

    private val localState = MutableStateFlow(
        WorkspaceLocalState(
            hasGitToken = safeHasToken(),
            maskedGitToken = safeMaskedToken(),
        ),
    )

    val uiState: StateFlow<WorkspaceUiState> = combine(
        localState,
        workspacesRepository.workspaces,
        workspacesRepository.activeWorkspace,
        commandHistoryStore.history,
        editorStateManager.state,
    ) { local, workspaces, activeWorkspace, allHistory, editorState ->
        val activeHistory = if (activeWorkspace == null) {
            emptyList()
        } else {
            allHistory.filter { it.workspaceId == activeWorkspace.id }
        }
        buildUiState(
            local = local,
            workspaces = workspaces,
            activeWorkspace = activeWorkspace,
            activeHistory = activeHistory,
            editorState = editorState,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = buildUiState(
            local = localState.value,
            workspaces = workspacesRepository.workspaces.value,
            activeWorkspace = workspacesRepository.activeWorkspace.value,
            activeHistory = workspacesRepository.activeWorkspace.value?.let { ws ->
                commandHistoryStore.historyForWorkspace(ws.id)
            }.orEmpty(),
            editorState = editorStateManager.state.value,
        ),
    )

    init {
        viewModelScope.launch {
            val status = checkTermuxInternal()
            val active = workspacesRepository.activeWorkspace.value
            val expectedEpoch = workspaceSessionEpoch.get()
            if (active != null && (active.safTreeUri != null || status.status == TermuxReadinessStatus.READY)) {
                loadFilesInternal(active, "", reportErrors = false, expectedEpoch = expectedEpoch)
            }
        }
    }

    fun refreshTermuxHealth() {
        viewModelScope.launch {
            checkTermuxInternal()
        }
    }

    fun verifyTermuxBridge() {
        viewModelScope.launch {
            localState.update {
                it.copy(
                    isCheckingTermux = true,
                    errorMessage = null,
                )
            }
            val status = if (commandExecutor is VerifiableCommandExecutor) {
                commandExecutor.verifyBridge()
            } else {
                val precheck = commandExecutor.checkEnvironment()
                if (precheck.status == TermuxReadinessStatus.TERMUX_NOT_INSTALLED ||
                    precheck.status == TermuxReadinessStatus.PERMISSION_DENIED
                ) {
                    precheck
                } else {
                    commandExecutor.execute(
                        CommandRequest(
                            executablePath = TermuxBridgeConstants.TERMUX_ECHO_EXECUTABLE,
                            arguments = listOf(TermuxBridgeConstants.VERIFY_PROBE_ARG),
                            workingDir = TermuxBridgeConstants.TERMUX_HOME_DIR,
                            background = true,
                            timeoutMs = TermuxBridgeConstants.VERIFY_TIMEOUT_MS,
                            label = "termux-bridge-verify",
                        ),
                    )
                    commandExecutor.checkEnvironment()
                }
            }
            localState.update {
                it.copy(
                    termuxStatus = status,
                    isCheckingTermux = false,
                    statusMessage = if (status.status == TermuxReadinessStatus.READY) {
                        status.diagnosticMessage
                    } else {
                        null
                    },
                    errorMessage = if (status.status != TermuxReadinessStatus.READY) {
                        status.diagnosticMessage
                    } else {
                        null
                    },
                )
            }
        }
    }

    fun onRunCommandPermissionResult(granted: Boolean) {
        viewModelScope.launch {
            val status = checkTermuxInternal()
            if (!granted && status.status == TermuxReadinessStatus.PERMISSION_DENIED) {
                localState.update {
                    it.copy(
                        statusMessage = null,
                        errorMessage = "RUN_COMMAND permission was denied. Grant it in Android App Settings to execute Termux commands.",
                    )
                }
            } else if (granted && status.status == TermuxReadinessStatus.READY) {
                localState.update {
                    it.copy(
                        statusMessage = "Termux RUN_COMMAND permission granted.",
                        errorMessage = null,
                    )
                }
            }
        }
    }

    fun selectWorkspace(workspaceId: String) {
        viewModelScope.launch {
            runCatching {
                workspacesRepository.setActive(workspaceId)
            }.onSuccess {
                val active = workspacesRepository.activeWorkspace.value
                val currentEpoch = resetWorkspaceSessionState(
                    statusMessage = active?.let { ws -> "Switched to '${ws.displayName}'." },
                )
                if (active != null) {
                    loadFilesInternal(active, "", reportErrors = true, expectedEpoch = currentEpoch)
                    if (!active.termuxPath.isNullOrBlank() && isWorkspaceSessionValid(active.id, currentEpoch)) {
                        refreshGitStatusInternal(active, reportErrors = false, expectedEpoch = currentEpoch)
                    }
                }
            }.onFailure { err ->
                localState.update {
                    it.copy(errorMessage = redact(err.message ?: "Failed to switch workspace."))
                }
            }
        }
    }

    fun removeWorkspace(workspaceId: String) {
        viewModelScope.launch {
            val removed = workspacesRepository.remove(workspaceId)
            val nextActive = workspacesRepository.activeWorkspace.value
            val currentEpoch = resetWorkspaceSessionState(
                statusMessage = removed?.let { ws -> "Removed '${ws.displayName}'." },
            )
            if (nextActive != null && nextActive.safTreeUri != null) {
                loadFilesInternal(nextActive, "", reportErrors = false, expectedEpoch = currentEpoch)
            }
        }
    }

    fun openSafFolder(folderRef: String, displayName: String? = null) {
        workspaceFolderBridge.persistFolderPermission(folderRef)
        val candidateRecord = workspaceFolderBridge.createFolderRecord(folderRef, displayName)
        val existing = workspacesRepository.workspaces.value.firstOrNull { ws ->
            (candidateRecord.backing == WorkspaceBacking.SAF_TREE &&
                ws.backing == WorkspaceBacking.SAF_TREE &&
                ws.safTreeUri == candidateRecord.safTreeUri) ||
                (candidateRecord.backing == WorkspaceBacking.TERMUX_POSIX &&
                    ws.backing == WorkspaceBacking.TERMUX_POSIX &&
                    ws.termuxPath == candidateRecord.termuxPath)
        }
        val record = if (existing != null) {
            existing.copy(
                displayName = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: existing.displayName,
                lastOpenedAtUtc = candidateRecord.lastOpenedAtUtc,
            )
        } else {
            candidateRecord
        }

        viewModelScope.launch {
            workspacesRepository.upsert(record, setActive = true)
            val currentEpoch = resetWorkspaceSessionState(
                statusMessage = "Opened local folder '${record.displayName}'.",
            )
            loadFilesInternal(record, "", reportErrors = true, expectedEpoch = currentEpoch)
            if (!record.termuxPath.isNullOrBlank() && isWorkspaceSessionValid(record.id, currentEpoch)) {
                refreshGitStatusInternal(record, reportErrors = false, expectedEpoch = currentEpoch)
            }
        }
    }

    fun linkSafTreeToActiveWorkspace(folderRef: String) {
        val active = workspacesRepository.activeWorkspace.value
        if (active == null) {
            localState.update {
                it.copy(errorMessage = "Select a workspace before linking a SAF folder.")
            }
            return
        }
        workspaceFolderBridge.persistFolderPermission(folderRef)
        val updated = active.copy(
            safTreeUri = folderRef,
            lastOpenedAtUtc = Instant.now().toString(),
        )
        val expectedEpoch = workspaceSessionEpoch.get()
        viewModelScope.launch {
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            workspacesRepository.upsert(updated, setActive = true)
            if (!isWorkspaceSessionValid(updated.id, expectedEpoch)) return@launch
            localState.update {
                it.copy(
                    statusMessage = "Linked SAF folder to '${updated.displayName}'.",
                    errorMessage = null,
                )
            }
            loadFilesInternal(updated, "", reportErrors = true, expectedEpoch = expectedEpoch)
        }
    }

    fun saveGitToken(
        token: String,
        savedMessage: String = "Git HTTPS PAT encrypted and saved.",
        storageErrorMessage: String = "Failed to encrypt the Git token.",
    ) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            clearGitToken()
            return
        }
        runGitTokenMutation(
            attemptedToken = trimmed,
            validationFallback = "Git token must contain only printable non-whitespace ASCII characters.",
            storageFallback = storageErrorMessage,
            successMessage = savedMessage,
        ) {
            gitTokenStore.saveToken(trimmed)
        }
    }

    fun clearGitToken() {
        runGitTokenMutation(
            attemptedToken = "",
            validationFallback = "Failed to clear Git token.",
            storageFallback = "Failed to clear Git token.",
            successMessage = "Cleared stored Git HTTPS PAT.",
        ) {
            gitTokenStore.clearToken()
        }
    }

    private fun runGitTokenMutation(
        attemptedToken: String,
        validationFallback: String,
        storageFallback: String,
        successMessage: String,
        mutation: () -> Unit,
    ) {
        try {
            mutation()
            localState.update {
                it.copy(
                    hasGitToken = safeHasToken(),
                    maskedGitToken = safeMaskedToken(),
                    statusMessage = successMessage,
                    errorMessage = null,
                )
            }
        } catch (e: Exception) {
            when (e) {
                is IllegalArgumentException -> handleTokenSaveFailure(e, attemptedToken, validationFallback)
                is GeneralSecurityException,
                is ProviderException,
                is IllegalStateException,
                is SecurityException,
                is IOException -> handleTokenSaveFailure(e, attemptedToken, storageFallback)
                else -> throw e
            }
        }
    }

    fun cloneRepository(
        repoUrl: String,
        repoName: String = "",
        usePat: Boolean = false,
    ) {
        if (localState.value.isCloning) return
        val trimmedUrl = repoUrl.trim()
        val slugCandidate = repoName.trim().ifEmpty { deriveSlugFromUrl(trimmedUrl) }
        val slug = WorkspacePathConfiner.sanitizeWorkspaceSlug(slugCandidate).getOrElse { err ->
            localState.update {
                it.copy(errorMessage = redact(err.message ?: "Invalid workspace folder name."))
            }
            return
        }

        val pat = if (usePat) {
            val stored = runCatching { gitTokenStore.getToken() }.getOrNull()
            if (stored.isNullOrBlank()) {
                localState.update {
                    it.copy(errorMessage = "No stored Git HTTPS PAT found. Save a PAT first or disable 'Use stored Git PAT'.")
                }
                return
            }
            stored
        } else {
            null
        }

        localState.update {
            it.copy(
                isCloning = true,
                statusMessage = null,
                errorMessage = null,
            )
        }

        viewModelScope.launch {
            val cloneResult = gitWorkflowService.cloneRepository(
                repoUrl = trimmedUrl,
                targetSlug = slug,
                httpsPat = pat,
            )
            cloneResult.fold(
                onSuccess = { targetDir ->
                    val nowUtc = Instant.now().toString()
                    val existing = workspacesRepository.workspaces.value
                        .firstOrNull { it.termuxPath == targetDir }
                    val record = if (existing != null) {
                        existing.copy(
                            displayName = repoName.trim().ifEmpty { existing.displayName },
                            remoteUrl = trimmedUrl,
                            lastOpenedAtUtc = nowUtc,
                        )
                    } else {
                        WorkspaceRecord(
                            id = "termux-$slug-${UUID.randomUUID().toString().take(8)}",
                            displayName = repoName.trim().ifEmpty { slug },
                            backing = WorkspaceBacking.TERMUX_POSIX,
                            termuxPath = targetDir,
                            remoteUrl = trimmedUrl,
                            createdAtUtc = nowUtc,
                            lastOpenedAtUtc = nowUtc,
                        )
                    }
                    workspacesRepository.upsert(record, setActive = true)
                    val currentEpoch = resetWorkspaceSessionState(
                        statusMessage = "Cloned repository into $targetDir.",
                        clearCloning = true,
                    )
                    refreshGitStatusInternal(record, reportErrors = false, expectedEpoch = currentEpoch)
                    if (isWorkspaceSessionValid(record.id, currentEpoch)) {
                        loadFilesInternal(record, "", reportErrors = false, expectedEpoch = currentEpoch)
                    }
                },
                onFailure = { err ->
                    localState.update {
                        it.copy(
                            isCloning = false,
                            errorMessage = redact(err.message ?: "Git clone failed."),
                        )
                    }
                },
            )
        }
    }

    fun refreshGitStatus() {
        val active = workspacesRepository.activeWorkspace.value
        val termuxPath = active?.termuxPath?.takeIf { it.isNotBlank() }
        if (termuxPath == null) {
            localState.update {
                it.copy(errorMessage = "Git status requires an active Termux POSIX workspace.")
            }
            return
        }
        val expectedEpoch = workspaceSessionEpoch.get()
        viewModelScope.launch {
            refreshGitStatusInternal(active, reportErrors = true, expectedEpoch = expectedEpoch)
        }
    }

    fun loadGitDiff(staged: Boolean = false) {
        val active = workspacesRepository.activeWorkspace.value
        val termuxPath = active?.termuxPath?.takeIf { it.isNotBlank() }
        if (termuxPath == null) {
            localState.update {
                it.copy(errorMessage = "Git diff requires an active Termux POSIX workspace.")
            }
            return
        }
        val expectedEpoch = workspaceSessionEpoch.get()
        localState.update { it.copy(isGitBusy = true, errorMessage = null) }
        viewModelScope.launch {
            val diffResult = gitWorkflowService.diff(workspaceDir = termuxPath, staged = staged)
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            diffResult.fold(
                onSuccess = { diffText ->
                    localState.update {
                        it.copy(
                            isGitBusy = false,
                            gitDiffOutput = redact(diffText),
                            gitDiffStaged = staged,
                            errorMessage = null,
                        )
                    }
                },
                onFailure = { err ->
                    localState.update {
                        it.copy(
                            isGitBusy = false,
                            errorMessage = redact(err.message ?: "Failed to load git diff."),
                        )
                    }
                },
            )
        }
    }

    fun switchOrCreateBranch(name: String, create: Boolean) {
        val active = workspacesRepository.activeWorkspace.value
        val termuxPath = active?.termuxPath?.takeIf { it.isNotBlank() }
        if (termuxPath == null) {
            localState.update {
                it.copy(errorMessage = "Branch operations require an active Termux POSIX workspace.")
            }
            return
        }
        val trimmedName = name.trim()
        val expectedEpoch = workspaceSessionEpoch.get()
        localState.update { it.copy(isGitBusy = true, errorMessage = null, statusMessage = null) }
        viewModelScope.launch {
            val switchResult = gitWorkflowService.switchBranch(
                workspaceDir = termuxPath,
                branchName = trimmedName,
                create = create,
            )
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            switchResult.fold(
                onSuccess = {
                    localState.update {
                        it.copy(
                            isGitBusy = false,
                            statusMessage = "Switched to branch '$trimmedName'.",
                            errorMessage = null,
                        )
                    }
                    refreshGitStatusInternal(active, reportErrors = false, expectedEpoch = expectedEpoch)
                    if (isWorkspaceSessionValid(active.id, expectedEpoch)) {
                        loadFilesInternal(
                            workspace = active,
                            rawRelativePath = localState.value.currentBrowsePath,
                            reportErrors = false,
                            expectedEpoch = expectedEpoch,
                        )
                    }
                },
                onFailure = { err ->
                    localState.update {
                        it.copy(
                            isGitBusy = false,
                            errorMessage = redact(err.message ?: "Failed to switch branch."),
                        )
                    }
                },
            )
        }
    }

    fun commitChanges(message: String) {
        val active = workspacesRepository.activeWorkspace.value
        val termuxPath = active?.termuxPath?.takeIf { it.isNotBlank() }
        if (termuxPath == null) {
            localState.update {
                it.copy(errorMessage = "Local commits require an active Termux POSIX workspace.")
            }
            return
        }
        val expectedEpoch = workspaceSessionEpoch.get()
        localState.update { it.copy(isGitBusy = true, errorMessage = null, statusMessage = null) }
        viewModelScope.launch {
            val commitResult = gitWorkflowService.stageAndCommit(
                workspaceDir = termuxPath,
                message = message,
            )
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            commitResult.fold(
                onSuccess = { commitOut ->
                    val safeSummary = redact(commitOut).ifBlank { "Committed changes locally." }
                    localState.update {
                        it.copy(
                            isGitBusy = false,
                            gitDiffOutput = null,
                            statusMessage = safeSummary,
                            errorMessage = null,
                        )
                    }
                    refreshGitStatusInternal(active, reportErrors = false, expectedEpoch = expectedEpoch)
                },
                onFailure = { err ->
                    localState.update {
                        it.copy(
                            isGitBusy = false,
                            errorMessage = redact(err.message ?: "Git commit failed."),
                        )
                    }
                },
            )
        }
    }

    fun selectInspectorTab(tab: WorkspaceInspectorTab) {
        if (tab != WorkspaceInspectorTab.EDITOR) selectionOwner = null
        localState.update { it.copy(selectedInspectorTab = tab) }
    }

    fun loadFiles(relativePath: String = localState.value.currentBrowsePath) {
        val active = workspacesRepository.activeWorkspace.value
        if (active == null) {
            localState.update {
                it.copy(errorMessage = "Open a local SAF folder or clone a Git repo first.")
            }
            return
        }
        val expectedEpoch = workspaceSessionEpoch.get()
        viewModelScope.launch {
            loadFilesInternal(active, relativePath, reportErrors = true, expectedEpoch = expectedEpoch)
        }
    }

    fun navigateUpDirectory() {
        val current = localState.value.currentBrowsePath
        if (current.isEmpty()) return
        val parent = if (current.contains('/')) {
            current.substringBeforeLast('/')
        } else {
            ""
        }
        loadFiles(parent)
    }

    fun readFile(
        relativePath: String,
        startLine: Int = 1,
        endLine: Int = ReadFileTool.MAX_LINE_SPAN,
    ) {
        val activeId = workspacesRepository.activeWorkspace.value?.id
        val expectedEpoch = workspaceSessionEpoch.get()
        viewModelScope.launch {
            val result = toolRegistry.invoke(
                toolName = ReadFileTool.TOOL_NAME,
                arguments = buildJsonObject {
                    put("path", relativePath)
                    put("startLine", startLine)
                    put("endLine", endLine)
                },
            )
            if (!isSameWorkspaceSession(activeId, expectedEpoch)) return@launch
            if (result.success) {
                val resolvedPath = result.metadata["path"] ?: relativePath
                localState.update { state ->
                    state.copy(
                        selectedFilePath = resolvedPath,
                        selectedFileContent = result.output,
                        selectedFileMetadata = result.metadata,
                        patchTargetPath = state.patchTargetPath.ifBlank { resolvedPath },
                        errorMessage = null,
                    )
                }
            } else {
                localState.update {
                    it.copy(errorMessage = redact(result.output))
                }
            }
        }
    }

    fun openSelectedFileInPatchTool() {
        val path = localState.value.selectedFilePath ?: return
        localState.update {
            it.copy(
                patchTargetPath = path,
                selectedInspectorTab = WorkspaceInspectorTab.PATCH_TOOL,
            )
        }
    }

    fun openFileFromExplorer(relativePath: String, switchToEditor: Boolean) {
        if (switchToEditor) {
            openFileInEditor(relativePath, switchToEditorTab = true)
        } else {
            readFile(relativePath)
            openFileInEditor(relativePath, switchToEditorTab = false)
        }
    }

    fun openFileInEditor(
        relativePath: String,
        targetLine: Int? = null,
        switchToEditorTab: Boolean = true,
    ) {
        val active = workspacesRepository.activeWorkspace.value
        if (active == null) {
            localState.update {
                it.copy(
                    selectedInspectorTab = if (switchToEditorTab) WorkspaceInspectorTab.EDITOR else it.selectedInspectorTab,
                    errorMessage = "Open a local SAF folder or clone a Git repo first.",
                )
            }
            return
        }

        val normalizedPath = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = relativePath,
            allowRoot = false,
        ).getOrElse { err ->
            localState.update {
                it.copy(
                    selectedInspectorTab = if (switchToEditorTab) WorkspaceInspectorTab.EDITOR else it.selectedInspectorTab,
                    errorMessage = redact(err.message ?: "Invalid workspace file path."),
                )
            }
            return
        }

        val expectedEpoch = workspaceSessionEpoch.get()
        if (switchToEditorTab) {
            localState.update { it.copy(selectedInspectorTab = WorkspaceInspectorTab.EDITOR) }
        }

        viewModelScope.launch {
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            val fs = workspaceFileSystemResolver.resolve(active).getOrElse { err ->
                if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
                localState.update {
                    it.copy(errorMessage = redact(err.message ?: "Unable to open workspace."))
                }
                return@launch
            }
            val bytesResult = fs.readFileBytes(
                relativePath = normalizedPath,
                maxBytes = WorkspaceDefaults.DEFAULT_MAX_READ_BYTES,
            )
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            val bytes = bytesResult.getOrElse { err ->
                localState.update {
                    it.copy(errorMessage = redact(err.message ?: "Failed to read '$normalizedPath'."))
                }
                return@launch
            }

            editorStateManager.openFile(
                relativePath = normalizedPath,
                rawBytes = bytes,
                targetLine = targetLine,
            ).fold(
                onSuccess = {
                    val jumpOffset = targetLine?.let { line -> editorStateManager.goToLine(line) }
                    localState.update { state ->
                        state.copy(
                            selectedInspectorTab = if (switchToEditorTab) WorkspaceInspectorTab.EDITOR else state.selectedInspectorTab,
                            editorJumpTabPath = if (jumpOffset != null) normalizedPath else null,
                            editorJumpOffset = jumpOffset,
                            editorJumpTick = if (jumpOffset != null) state.editorJumpTick + 1 else state.editorJumpTick,
                            patchTargetPath = state.patchTargetPath.ifBlank { normalizedPath },
                            errorMessage = null,
                        )
                    }
                },
                onFailure = { err ->
                    localState.update {
                        it.copy(errorMessage = redact(err.message ?: "Unable to open '$normalizedPath' in editor."))
                    }
                },
            )
        }
    }

    fun selectEditorTab(relativePath: String) {
        val nextState = editorStateManager.selectTab(relativePath)
        clearJumpIfTabChanged(nextState)
    }

    fun requestCloseEditorTab(relativePath: String) {
        val nextState = editorStateManager.requestCloseTab(relativePath)
        clearJumpIfTabChanged(nextState)
    }

    fun confirmDiscardCloseEditorTab() {
        val nextState = editorStateManager.confirmDiscardCloseTab()
        clearJumpIfTabChanged(nextState)
    }

    fun cancelCloseEditorTab() {
        editorStateManager.cancelCloseTab()
    }

    fun updateEditorContent(content: String) {
        editorStateManager.updateActiveContent(content)
    }

    // Only the current immutable tab snapshot can restore a selection. A reopened
    // path or replaced buffer has a different identity, even for identical text.
    private var selectionOwner: WeakReference<EditorTabState>? = null
    private var editorSelection = TextRange.Zero

    internal fun selectionFor(tab: EditorTabState): TextRange? =
        editorSelection.takeIf { selectionOwner?.get() === tab && editorStateManager.state.value.activeTab === tab }

    internal fun rememberSelection(tab: EditorTabState, selection: TextRange) {
        if (localState.value.selectedInspectorTab != WorkspaceInspectorTab.EDITOR ||
            editorStateManager.state.value.activeTab !== tab
        ) return
        if (selectionOwner?.get() !== tab) selectionOwner = WeakReference(tab)
        editorSelection = selection
    }

    fun updateEditorCursorLine(line: Int) {
        editorStateManager.updateCursorLine(line)
    }

    fun undoEditor() {
        editorStateManager.undo()
    }

    fun redoEditor() {
        editorStateManager.redo()
    }

    fun toggleEditorFind(visible: Boolean? = null) {
        editorStateManager.toggleFind(visible)
    }

    fun updateEditorFindQuery(
        query: String,
        matchCase: Boolean = editorStateManager.state.value.findState.matchCase,
    ) {
        editorStateManager.updateFindQuery(query, matchCase)
    }

    fun updateEditorReplacement(replacement: String) {
        editorStateManager.updateReplacement(replacement)
    }

    fun findNextInEditor() {
        emitJumpForActiveMatch(editorStateManager.findNext())
    }

    fun findPreviousInEditor() {
        emitJumpForActiveMatch(editorStateManager.findPrevious())
    }

    fun replaceCurrentInEditor() {
        editorStateManager.replaceCurrent()
    }

    fun replaceAllInEditor() {
        editorStateManager.replaceAll()
    }

    fun goToLineInEditor(line: Int) {
        val activeTab = editorStateManager.state.value.activeTab ?: return
        val offset = editorStateManager.goToLine(line)
        localState.update {
            it.copy(
                editorJumpTabPath = activeTab.relativePath,
                editorJumpOffset = offset,
                editorJumpTick = it.editorJumpTick + 1,
            )
        }
    }

    fun consumeEditorCursorJump(tick: Int) {
        if (tick <= 0) return
        localState.update { state ->
            if (state.editorJumpTick == tick &&
                (state.editorJumpOffset != null || state.editorJumpTabPath != null)
            ) {
                state.copy(
                    editorJumpTabPath = null,
                    editorJumpOffset = null,
                )
            } else {
                state
            }
        }
    }

    fun buildAskChatPromptForActiveTab(): String? {
        val activeTab = editorStateManager.state.value.activeTab ?: return null
        return editorStateManager.buildAskChatPrompt(activeTab)
    }

    fun saveActiveEditorFile() {
        val tab = editorStateManager.state.value.activeTab ?: return
        if (tab.isSaving) return
        val active = workspacesRepository.activeWorkspace.value
        if (active == null) {
            localState.update {
                it.copy(errorMessage = "Open a local SAF folder or clone a Git repo first.")
            }
            return
        }
        val normalizedPath = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = tab.relativePath,
            allowRoot = false,
        ).getOrElse { err ->
            localState.update {
                it.copy(errorMessage = redact(err.message ?: "Invalid workspace file path."))
            }
            return
        }

        val expectedEpoch = workspaceSessionEpoch.get()
        val contentSnapshot = tab.content
        editorStateManager.markSaving(normalizedPath, true)
        viewModelScope.launch {
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            val fs = workspaceFileSystemResolver.resolve(active).getOrElse { err ->
                if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
                editorStateManager.markSaving(normalizedPath, false)
                localState.update {
                    it.copy(errorMessage = redact(err.message ?: "Unable to open workspace."))
                }
                return@launch
            }

            val writeResult = fs.writeFileBytes(normalizedPath, contentSnapshot.encodeToByteArray())
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            writeResult.fold(
                onSuccess = {
                    editorStateManager.markSaved(
                        relativePath = normalizedPath,
                        savedContent = contentSnapshot,
                        savedAtEpochMs = System.currentTimeMillis(),
                    )
                    localState.update {
                        it.copy(
                            statusMessage = "Saved '$normalizedPath'.",
                            errorMessage = null,
                        )
                    }
                    if (localState.value.selectedFilePath == normalizedPath) {
                        readFile(normalizedPath)
                    }
                    loadFilesInternal(
                        workspace = active,
                        rawRelativePath = localState.value.currentBrowsePath,
                        reportErrors = false,
                        expectedEpoch = expectedEpoch,
                    )
                    if (!active.termuxPath.isNullOrBlank() && isWorkspaceSessionValid(active.id, expectedEpoch)) {
                        refreshGitStatusInternal(
                            workspace = active,
                            reportErrors = false,
                            expectedEpoch = expectedEpoch,
                        )
                    }
                },
                onFailure = { err ->
                    editorStateManager.markSaving(normalizedPath, false)
                    localState.update {
                        it.copy(errorMessage = redact(err.message ?: "Failed to save '$normalizedPath'."))
                    }
                },
            )
        }
    }

    fun reloadActiveEditorFile() {
        val tab = editorStateManager.state.value.activeTab ?: return
        val active = workspacesRepository.activeWorkspace.value
        if (active == null) {
            localState.update {
                it.copy(errorMessage = "Open a local SAF folder or clone a Git repo first.")
            }
            return
        }
        val normalizedPath = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = tab.relativePath,
            allowRoot = false,
        ).getOrElse { err ->
            localState.update {
                it.copy(errorMessage = redact(err.message ?: "Invalid workspace file path."))
            }
            return
        }
        val expectedEpoch = workspaceSessionEpoch.get()

        viewModelScope.launch {
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            val fs = workspaceFileSystemResolver.resolve(active).getOrElse { err ->
                if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
                localState.update {
                    it.copy(errorMessage = redact(err.message ?: "Unable to open workspace."))
                }
                return@launch
            }
            val bytesResult = fs.readFileBytes(
                relativePath = normalizedPath,
                maxBytes = WorkspaceDefaults.DEFAULT_MAX_READ_BYTES,
            )
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            val bytes = bytesResult.getOrElse { err ->
                localState.update {
                    it.copy(errorMessage = redact(err.message ?: "Failed to reload '$normalizedPath'."))
                }
                return@launch
            }
            editorStateManager.reloadTab(normalizedPath, bytes).fold(
                onSuccess = {
                    localState.update {
                        it.copy(
                            statusMessage = "Reloaded '$normalizedPath' from disk.",
                            errorMessage = null,
                        )
                    }
                },
                onFailure = { err ->
                    localState.update {
                        it.copy(errorMessage = redact(err.message ?: "Failed to reload '$normalizedPath'."))
                    }
                },
            )
        }
    }

    fun createNewFileInEditor(rawRelativePath: String) {
        val active = workspacesRepository.activeWorkspace.value
        if (active == null) {
            localState.update {
                it.copy(errorMessage = "Open a local SAF folder or clone a Git repo first.")
            }
            return
        }
        val normalizedPath = editorStateManager.validateNewFilePath(rawRelativePath).getOrElse { err ->
            localState.update {
                it.copy(errorMessage = redact(err.message ?: "Invalid file path."))
            }
            return
        }
        val expectedEpoch = workspaceSessionEpoch.get()

        viewModelScope.launch {
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            val fs = workspaceFileSystemResolver.resolve(active).getOrElse { err ->
                if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
                localState.update {
                    it.copy(errorMessage = redact(err.message ?: "Unable to open workspace."))
                }
                return@launch
            }
            val exists = fs.exists(normalizedPath)
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            if (exists) {
                localState.update {
                    it.copy(
                        statusMessage = null,
                        errorMessage = "File '$normalizedPath' already exists.",
                    )
                }
                return@launch
            }
            val writeResult = fs.writeFileBytes(normalizedPath, ByteArray(0))
            if (!isWorkspaceSessionValid(active.id, expectedEpoch)) return@launch
            writeResult.getOrElse { err ->
                localState.update {
                    it.copy(
                        statusMessage = null,
                        errorMessage = redact(err.message ?: "Failed to create '$normalizedPath'."),
                    )
                }
                return@launch
            }
            editorStateManager.openFile(normalizedPath, ByteArray(0)).fold(
                onSuccess = {
                    localState.update {
                        it.copy(
                            selectedInspectorTab = WorkspaceInspectorTab.EDITOR,
                            editorJumpTabPath = null,
                            editorJumpOffset = null,
                            patchTargetPath = it.patchTargetPath.ifBlank { normalizedPath },
                            statusMessage = "Created '$normalizedPath'.",
                            errorMessage = null,
                        )
                    }
                    loadFilesInternal(
                        workspace = active,
                        rawRelativePath = localState.value.currentBrowsePath,
                        reportErrors = false,
                        expectedEpoch = expectedEpoch,
                    )
                    if (!active.termuxPath.isNullOrBlank() && isWorkspaceSessionValid(active.id, expectedEpoch)) {
                        refreshGitStatusInternal(
                            workspace = active,
                            reportErrors = false,
                            expectedEpoch = expectedEpoch,
                        )
                    }
                },
                onFailure = { err ->
                    localState.update {
                        it.copy(errorMessage = redact(err.message ?: "Failed to open '$normalizedPath'."))
                    }
                },
            )
        }
    }

    fun updateSearchQuery(query: String) {
        localState.update { it.copy(searchQuery = query) }
    }

    fun setSearchRegex(isRegex: Boolean) {
        localState.update { it.copy(searchIsRegex = isRegex) }
    }

    fun searchWorkspace() {
        val query = localState.value.searchQuery
        val isRegex = localState.value.searchIsRegex
        val browsePath = localState.value.currentBrowsePath
        val activeId = workspacesRepository.activeWorkspace.value?.id
        val expectedEpoch = workspaceSessionEpoch.get()
        localState.update { it.copy(isSearching = true, errorMessage = null) }
        viewModelScope.launch {
            val result = toolRegistry.invoke(
                toolName = SearchFilesTool.TOOL_NAME,
                arguments = buildJsonObject {
                    put("query", query)
                    put("path", browsePath)
                    put("isRegex", isRegex)
                    put("maxResults", SearchFilesTool.DEFAULT_MAX_RESULTS)
                },
            )
            if (!isSameWorkspaceSession(activeId, expectedEpoch)) {
                localState.update { it.copy(isSearching = false) }
                return@launch
            }
            if (result.success) {
                localState.update {
                    it.copy(
                        isSearching = false,
                        searchResultsOutput = result.output,
                        errorMessage = null,
                    )
                }
            } else {
                localState.update {
                    it.copy(
                        isSearching = false,
                        errorMessage = redact(result.output),
                    )
                }
            }
        }
    }

    fun updatePatchTargetPath(path: String) {
        localState.update { it.copy(patchTargetPath = path) }
    }

    fun updatePatchText(patch: String) {
        localState.update { it.copy(patchText = patch) }
    }

    fun previewPatch() {
        runPatchTool(dryRun = true)
    }

    fun applyPatch() {
        runPatchTool(dryRun = false)
    }

    fun updateCommandInput(command: String) {
        localState.update { it.copy(commandInput = command) }
    }

    fun updateCommandWorkingDir(workingDir: String) {
        localState.update { it.copy(commandWorkingDir = workingDir) }
    }

    fun updateCommandTimeoutSec(timeoutSec: Int) {
        localState.update {
            it.copy(
                commandTimeoutSec = timeoutSec.coerceIn(
                    RunCommandTool.MIN_TIMEOUT_SEC,
                    RunCommandTool.MAX_TIMEOUT_SEC,
                ),
            )
        }
    }

    fun runCommand() {
        if (localState.value.isRunningCommand) return
        val command = localState.value.commandInput
        val workingDir = localState.value.commandWorkingDir.ifBlank { "." }
        val timeoutSec = localState.value.commandTimeoutSec
        val active = workspacesRepository.activeWorkspace.value
        val expectedEpoch = workspaceSessionEpoch.get()

        localState.update {
            it.copy(
                isRunningCommand = true,
                statusMessage = null,
                errorMessage = null,
            )
        }

        viewModelScope.launch {
            val result = toolRegistry.invoke(
                toolName = RunCommandTool.TOOL_NAME,
                arguments = buildJsonObject {
                    put("command", command)
                    put("workingDir", workingDir)
                    put("timeoutSec", timeoutSec)
                },
            )

            val hasExecutionMetadata = result.metadata.containsKey("exitCode")
            if (!hasExecutionMetadata) {
                if (!isSameWorkspaceSession(active?.id, expectedEpoch)) {
                    localState.update { it.copy(isRunningCommand = false) }
                    return@launch
                }
                localState.update {
                    it.copy(
                        isRunningCommand = false,
                        errorMessage = redact(result.output),
                    )
                }
                return@launch
            }

            val execResult = CommandExecutionResult(
                exitCode = result.metadata["exitCode"]?.toIntOrNull() ?: if (result.success) 0 else -1,
                stdout = result.metadata["stdout"].orEmpty(),
                stderr = result.metadata["stderr"].orEmpty(),
                stdoutTruncated = result.metadata["stdoutTruncated"]?.toBooleanStrictOrNull() ?: false,
                stderrTruncated = result.metadata["stderrTruncated"]?.toBooleanStrictOrNull() ?: false,
                stdoutOriginalLength = result.metadata["stdoutOriginalLength"]?.toIntOrNull() ?: 0,
                stderrOriginalLength = result.metadata["stderrOriginalLength"]?.toIntOrNull() ?: 0,
                durationMs = result.metadata["durationMs"]?.toLongOrNull() ?: 0L,
                timedOut = result.metadata["timedOut"]?.toBooleanStrictOrNull() ?: false,
                internalErrorCode = result.metadata["internalErrorCode"]?.toIntOrNull() ?: -1,
                internalErrorMessage = result.metadata["internalErrorMessage"],
            )

            if (active != null) {
                commandHistoryStore.append(
                    CommandHistoryEntry(
                        id = "cmd-${UUID.randomUUID()}",
                        workspaceId = active.id,
                        commandSummary = command,
                        workingDir = result.metadata["workingDir"] ?: workingDir,
                        result = execResult,
                        executedAtUtc = Instant.now().toString(),
                    ),
                )
            }

            if (execResult.internalErrorCode == TermuxBridgeConstants.TERMUX_ERR_EXTERNAL_APPS_DISABLED) {
                checkTermuxInternal()
            }

            if (!isSameWorkspaceSession(active?.id, expectedEpoch)) {
                localState.update { it.copy(isRunningCommand = false) }
                return@launch
            }
            localState.update {
                it.copy(
                    isRunningCommand = false,
                    lastCommandResult = execResult,
                    errorMessage = if (execResult.internalErrorCode != -1) {
                        redact(execResult.internalErrorMessage ?: "Termux bridge error ${execResult.internalErrorCode}")
                    } else {
                        null
                    },
                )
            }
        }
    }

    fun selectHistoryEntry(entry: CommandHistoryEntry) {
        localState.update {
            it.copy(
                commandInput = entry.commandSummary,
                commandWorkingDir = entry.workingDir,
                lastCommandResult = entry.result,
            )
        }
    }

    fun clearCommandHistory() {
        val active = workspacesRepository.activeWorkspace.value ?: return
        viewModelScope.launch {
            commandHistoryStore.clearForWorkspace(active.id)
            localState.update {
                it.copy(statusMessage = "Cleared command history for '${active.displayName}'.")
            }
        }
    }

    fun clearMessages() {
        localState.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    private fun runPatchTool(dryRun: Boolean) {
        if (localState.value.isApplyingPatch) return
        val targetPath = localState.value.patchTargetPath
        val patchText = localState.value.patchText
        val activeId = workspacesRepository.activeWorkspace.value?.id
        val expectedEpoch = workspaceSessionEpoch.get()
        localState.update {
            it.copy(
                isApplyingPatch = true,
                statusMessage = null,
                errorMessage = null,
            )
        }
        viewModelScope.launch {
            val result = toolRegistry.invoke(
                toolName = ApplyPatchTool.TOOL_NAME,
                arguments = buildJsonObject {
                    put("path", targetPath)
                    put("patch", patchText)
                    put("dryRun", dryRun)
                },
            )
            if (!isSameWorkspaceSession(activeId, expectedEpoch)) {
                localState.update { it.copy(isApplyingPatch = false) }
                return@launch
            }
            localState.update {
                it.copy(
                    isApplyingPatch = false,
                    patchPreviewResult = result,
                    statusMessage = if (result.success) result.output else null,
                    errorMessage = if (!result.success) redact(result.output) else null,
                )
            }
            if (result.success && !dryRun) {
                val resolvedPath = result.metadata["path"] ?: targetPath
                val active = workspacesRepository.activeWorkspace.value
                if (localState.value.selectedFilePath == resolvedPath) {
                    readFile(resolvedPath)
                }
                val normalizedResolved = WorkspacePathConfiner
                    .normalizeRelativePath(resolvedPath, allowRoot = false)
                    .getOrNull()
                val openTab = normalizedResolved?.let { path ->
                    editorStateManager.state.value.tabs.firstOrNull { it.relativePath == path }
                }
                if (active != null && openTab != null && !openTab.isDirty) {
                    workspaceFileSystemResolver.resolve(active).getOrNull()?.let { fs ->
                        val freshBytes = fs.readFileBytes(
                            relativePath = openTab.relativePath,
                            maxBytes = WorkspaceDefaults.DEFAULT_MAX_READ_BYTES,
                        ).getOrNull()
                        if (isWorkspaceSessionValid(active.id, expectedEpoch) && freshBytes != null) {
                            editorStateManager.reloadTab(openTab.relativePath, freshBytes)
                        }
                    }
                }
                if (active != null && !active.termuxPath.isNullOrBlank() && isWorkspaceSessionValid(active.id, expectedEpoch)) {
                    refreshGitStatusInternal(active, reportErrors = false, expectedEpoch = expectedEpoch)
                }
            }
        }
    }

    private suspend fun checkTermuxInternal(): TermuxEnvironmentStatus {
        localState.update { it.copy(isCheckingTermux = true) }
        val status = commandExecutor.checkEnvironment()
        localState.update {
            it.copy(
                termuxStatus = status,
                isCheckingTermux = false,
            )
        }
        return status
    }

    private suspend fun refreshGitStatusInternal(
        workspace: WorkspaceRecord,
        reportErrors: Boolean,
        expectedEpoch: Long = workspaceSessionEpoch.get(),
    ) {
        val termuxPath = workspace.termuxPath?.takeIf { it.isNotBlank() } ?: return
        if (!isWorkspaceSessionValid(workspace.id, expectedEpoch)) return
        localState.update { it.copy(isGitBusy = true) }
        val statusResult = gitWorkflowService.status(termuxPath)
        if (!isWorkspaceSessionValid(workspace.id, expectedEpoch)) return
        val branchesResult = gitWorkflowService.listBranches(termuxPath)
        if (!isWorkspaceSessionValid(workspace.id, expectedEpoch)) return
        statusResult.fold(
            onSuccess = { snapshot ->
                val branches = branchesResult.getOrDefault(emptyList())
                localState.update {
                    it.copy(
                        isGitBusy = false,
                        gitStatus = snapshot,
                        branches = branches,
                        errorMessage = if (reportErrors) null else it.errorMessage,
                    )
                }
            },
            onFailure = { err ->
                localState.update {
                    it.copy(
                        isGitBusy = false,
                        errorMessage = if (reportErrors) {
                            redact(err.message ?: "Failed to query git status.")
                        } else {
                            it.errorMessage
                        },
                    )
                }
            },
        )
    }

    private suspend fun loadFilesInternal(
        workspace: WorkspaceRecord,
        rawRelativePath: String,
        reportErrors: Boolean,
        expectedEpoch: Long = workspaceSessionEpoch.get(),
    ) {
        if (!isWorkspaceSessionValid(workspace.id, expectedEpoch)) return
        val normalizedPath = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = rawRelativePath,
            allowRoot = true,
        ).getOrElse { err ->
            if (reportErrors && isWorkspaceSessionValid(workspace.id, expectedEpoch)) {
                localState.update {
                    it.copy(errorMessage = redact(err.message ?: "Invalid workspace path."))
                }
            }
            return
        }

        localState.update { it.copy(isLoadingFiles = true) }
        val fs = workspaceFileSystemResolver.resolve(workspace).getOrElse { err ->
            if (!isWorkspaceSessionValid(workspace.id, expectedEpoch)) return
            localState.update {
                it.copy(
                    isLoadingFiles = false,
                    errorMessage = if (reportErrors) redact(err.message ?: "Unable to open workspace.") else it.errorMessage,
                )
            }
            return
        }

        val listResult = fs.listFiles(
            relativePath = normalizedPath,
            maxDepth = WorkspaceDefaults.DEFAULT_MAX_DEPTH,
            includeHidden = false,
        )
        if (!isWorkspaceSessionValid(workspace.id, expectedEpoch)) return
        listResult.fold(
            onSuccess = { entries ->
                localState.update {
                    it.copy(
                        isLoadingFiles = false,
                        currentBrowsePath = normalizedPath,
                        files = entries,
                        errorMessage = if (reportErrors) null else it.errorMessage,
                    )
                }
            },
            onFailure = { err ->
                localState.update {
                    it.copy(
                        isLoadingFiles = false,
                        errorMessage = if (reportErrors) redact(err.message ?: "Failed to list files.") else it.errorMessage,
                    )
                }
            },
        )
    }

    private fun isWorkspaceSessionValid(
        expectedWorkspaceId: String,
        expectedEpoch: Long,
    ): Boolean =
        workspaceSessionEpoch.get() == expectedEpoch &&
            workspacesRepository.activeWorkspace.value?.id == expectedWorkspaceId

    private fun isSameWorkspaceSession(
        expectedWorkspaceId: String?,
        expectedEpoch: Long,
    ): Boolean =
        workspaceSessionEpoch.get() == expectedEpoch &&
            workspacesRepository.activeWorkspace.value?.id == expectedWorkspaceId

    private fun resetWorkspaceSessionState(
        statusMessage: String?,
        clearCloning: Boolean = false,
    ): Long {
        val nextEpoch = workspaceSessionEpoch.incrementAndGet()
        editorStateManager.clearAll()
        localState.update {
            it.copy(
                isCloning = if (clearCloning) false else it.isCloning,
                isGitBusy = false,
                isLoadingFiles = false,
                currentBrowsePath = "",
                files = emptyList(),
                selectedFilePath = null,
                selectedFileContent = null,
                selectedFileMetadata = emptyMap(),
                searchResultsOutput = null,
                gitStatus = null,
                branches = emptyList(),
                gitDiffOutput = null,
                lastCommandResult = null,
                editorJumpTabPath = null,
                editorJumpOffset = null,
                statusMessage = statusMessage,
                errorMessage = null,
            )
        }
        return nextEpoch
    }

    private fun clearJumpIfTabChanged(editorState: EditorWorkspaceState) {
        val activePath = editorState.activeTab?.relativePath
        if (localState.value.editorJumpTabPath != null && localState.value.editorJumpTabPath != activePath) {
            localState.update {
                it.copy(
                    editorJumpTabPath = null,
                    editorJumpOffset = null,
                )
            }
        }
    }

    private fun emitJumpForActiveMatch(editorState: EditorWorkspaceState) {
        val activeTab = editorState.activeTab ?: return
        val activeMatch = editorState.findState.matchRanges
            .getOrNull(editorState.findState.activeMatchIndex)
            ?: return
        val jumpOffset = activeMatch.first.coerceIn(0, activeTab.content.length)
        localState.update {
            it.copy(
                editorJumpTabPath = activeTab.relativePath,
                editorJumpOffset = jumpOffset,
                editorJumpTick = it.editorJumpTick + 1,
            )
        }
    }

    private fun handleTokenSaveFailure(
        error: Throwable,
        attemptedToken: String,
        fallbackMessage: String,
    ) {
        val redactedError = sanitizeTokenErrorMessage(
            error = error,
            attemptedToken = attemptedToken,
            fallback = fallbackMessage,
        )
        localState.update {
            it.copy(
                hasGitToken = safeHasToken(),
                maskedGitToken = safeMaskedToken(),
                statusMessage = null,
                errorMessage = redactedError,
            )
        }
    }

    private fun sanitizeTokenErrorMessage(
        error: Throwable,
        attemptedToken: String,
        fallback: String,
    ): String {
        val rawMessage = error.message?.takeIf { it.isNotBlank() } ?: return fallback
        var sanitized = rawMessage
        if (shouldRedactSegment(attemptedToken)) {
            sanitized = sanitized.replace(attemptedToken, REDACTED_MARKER)
        }
        if (attemptedToken.isNotEmpty()) {
            for (segment in attemptedToken.split(WHITESPACE_REGEX)) {
                if (shouldRedactSegment(segment)) {
                    sanitized = sanitized.replace(segment, REDACTED_MARKER)
                }
            }
        }
        return try {
            gitTokenStore.redactSecrets(sanitized).ifBlank { fallback }
        } catch (_: Exception) {
            fallback
        }
    }

    private fun safeHasToken(): Boolean = try {
        gitTokenStore.hasToken()
    } catch (_: Exception) {
        false
    }

    private fun safeMaskedToken(): String? = try {
        maskToken(gitTokenStore.getToken())
    } catch (_: Exception) {
        null
    }

    private fun redact(text: String): String = try {
        gitTokenStore.redactSecrets(text)
    } catch (_: Exception) {
        text
    }

    private fun buildUiState(
        local: WorkspaceLocalState,
        workspaces: List<WorkspaceRecord>,
        activeWorkspace: WorkspaceRecord?,
        activeHistory: List<CommandHistoryEntry>,
        editorState: EditorWorkspaceState,
    ): WorkspaceUiState {
        val scopedJumpOffset = if (
            local.editorJumpOffset != null &&
            local.editorJumpTabPath != null &&
            local.editorJumpTabPath == editorState.activeTab?.relativePath
        ) {
            local.editorJumpOffset
        } else {
            null
        }
        val scopedJumpTabPath = if (scopedJumpOffset != null) local.editorJumpTabPath else null
        return WorkspaceUiState(
            termuxStatus = local.termuxStatus,
            isCheckingTermux = local.isCheckingTermux,
            workspaces = workspaces,
            activeWorkspace = activeWorkspace,
            hasGitToken = local.hasGitToken,
            maskedGitToken = local.maskedGitToken,
            isCloning = local.isCloning,
            isGitBusy = local.isGitBusy,
            gitStatus = local.gitStatus,
            branches = local.branches,
            gitDiffOutput = local.gitDiffOutput,
            gitDiffStaged = local.gitDiffStaged,
            selectedInspectorTab = local.selectedInspectorTab,
            currentBrowsePath = local.currentBrowsePath,
            files = local.files,
            isLoadingFiles = local.isLoadingFiles,
            selectedFilePath = local.selectedFilePath,
            selectedFileContent = local.selectedFileContent,
            selectedFileMetadata = local.selectedFileMetadata,
            searchQuery = local.searchQuery,
            searchIsRegex = local.searchIsRegex,
            searchResultsOutput = local.searchResultsOutput,
            isSearching = local.isSearching,
            patchTargetPath = local.patchTargetPath,
            patchText = local.patchText,
            patchPreviewResult = local.patchPreviewResult,
            isApplyingPatch = local.isApplyingPatch,
            commandInput = local.commandInput,
            commandWorkingDir = local.commandWorkingDir,
            commandTimeoutSec = local.commandTimeoutSec,
            isRunningCommand = local.isRunningCommand,
            lastCommandResult = local.lastCommandResult,
            commandHistory = activeHistory,
            editorState = editorState,
            editorJumpTabPath = scopedJumpTabPath,
            editorJumpOffset = scopedJumpOffset,
            editorJumpTick = local.editorJumpTick,
            statusMessage = local.statusMessage,
            errorMessage = local.errorMessage,
        )
    }

    private companion object {
        const val REDACTED_MARKER = "[REDACTED]"
        val WHITESPACE_REGEX = Regex("\\s+")

        fun shouldRedactSegment(segment: String): Boolean =
            segment.length >= 8 || (segment.length >= 4 && segment.any { !it.isLetterOrDigit() })

        fun maskToken(token: String?): String? {
            if (token.isNullOrBlank()) return null
            val trimmed = token.trim()
            return if (trimmed.length <= 8) {
                "••••••••"
            } else {
                "${trimmed.take(3)}••••••${trimmed.takeLast(4)}"
            }
        }

        fun deriveSlugFromUrl(repoUrl: String): String {
            val cleaned = repoUrl.trimEnd('/')
            val tail = when {
                cleaned.contains('/') -> cleaned.substringAfterLast('/')
                cleaned.contains(':') -> cleaned.substringAfterLast(':')
                else -> cleaned
            }
            return tail.removeSuffix(".git").ifBlank { "workspace" }
        }
    }
}
