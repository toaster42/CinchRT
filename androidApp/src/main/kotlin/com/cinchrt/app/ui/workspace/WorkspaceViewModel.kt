package com.cinchrt.app.ui.workspace

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cinchrt.app.termux.TermuxCommandBridge
import com.cinchrt.app.workspace.CommandHistoryEntry
import com.cinchrt.app.workspace.CommandHistoryStore
import com.cinchrt.app.workspace.GitTokenStore
import com.cinchrt.app.workspace.WorkspaceFileSystemResolver
import com.cinchrt.app.workspace.WorkspacesRepository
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
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.time.Instant
import java.util.UUID

enum class WorkspaceInspectorTab(
    val label: String,
    val testTag: String,
) {
    FILES_AND_SEARCH("Files & Search", "workspace_tab_files"),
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
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

class WorkspaceViewModel(
    private val appContext: Context,
    private val commandExecutor: CommandExecutor,
    private val workspacesRepository: WorkspacesRepository,
    private val commandHistoryStore: CommandHistoryStore,
    private val gitTokenStore: GitTokenStore,
    private val workspaceFileSystemResolver: WorkspaceFileSystemResolver,
    private val gitWorkflowService: GitWorkflowService,
    private val toolRegistry: ToolRegistry,
) : ViewModel() {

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
    ) { local, workspaces, activeWorkspace, allHistory ->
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
        ),
    )

    init {
        viewModelScope.launch {
            val status = checkTermuxInternal()
            val active = workspacesRepository.activeWorkspace.value
            if (active != null && (active.safTreeUri != null || status.status == TermuxReadinessStatus.READY)) {
                loadFilesInternal(active, "", reportErrors = false)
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
            val status = if (commandExecutor is TermuxCommandBridge) {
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
                            executablePath = TermuxCommandBridge.TERMUX_ECHO_EXECUTABLE,
                            arguments = listOf(TermuxCommandBridge.VERIFY_PROBE_ARG),
                            workingDir = TermuxCommandBridge.TERMUX_HOME_DIR,
                            background = true,
                            timeoutMs = TermuxCommandBridge.VERIFY_TIMEOUT_MS,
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
                localState.update {
                    it.copy(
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
                        errorMessage = null,
                        statusMessage = active?.let { ws -> "Switched to '${ws.displayName}'." },
                    )
                }
                if (active != null) {
                    loadFilesInternal(active, "", reportErrors = true)
                    if (!active.termuxPath.isNullOrBlank()) {
                        refreshGitStatusInternal(active, reportErrors = false)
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
            localState.update {
                it.copy(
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
                    statusMessage = removed?.let { ws -> "Removed '${ws.displayName}'." },
                    errorMessage = null,
                )
            }
            if (nextActive != null && nextActive.safTreeUri != null) {
                loadFilesInternal(nextActive, "", reportErrors = false)
            }
        }
    }

    fun openSafFolder(uri: Uri, displayName: String? = null) {
        persistSafTreePermission(uri)
        val uriString = uri.toString()
        val resolvedName = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolveSafDisplayName(uri)
        val nowUtc = Instant.now().toString()
        val existing = workspacesRepository.workspaces.value
            .firstOrNull { it.backing == WorkspaceBacking.SAF_TREE && it.safTreeUri == uriString }
        val record = if (existing != null) {
            existing.copy(
                displayName = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: existing.displayName,
                lastOpenedAtUtc = nowUtc,
            )
        } else {
            WorkspaceRecord(
                id = "saf-${UUID.randomUUID()}",
                displayName = resolvedName,
                backing = WorkspaceBacking.SAF_TREE,
                safTreeUri = uriString,
                createdAtUtc = nowUtc,
                lastOpenedAtUtc = nowUtc,
            )
        }

        viewModelScope.launch {
            workspacesRepository.upsert(record, setActive = true)
            localState.update {
                it.copy(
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
                    statusMessage = "Opened local folder '${record.displayName}'.",
                    errorMessage = null,
                )
            }
            loadFilesInternal(record, "", reportErrors = true)
        }
    }

    fun linkSafTreeToActiveWorkspace(uri: Uri) {
        val active = workspacesRepository.activeWorkspace.value
        if (active == null) {
            localState.update {
                it.copy(errorMessage = "Select a workspace before linking a SAF folder.")
            }
            return
        }
        persistSafTreePermission(uri)
        val updated = active.copy(
            safTreeUri = uri.toString(),
            lastOpenedAtUtc = Instant.now().toString(),
        )
        viewModelScope.launch {
            workspacesRepository.upsert(updated, setActive = true)
            localState.update {
                it.copy(
                    statusMessage = "Linked SAF folder to '${updated.displayName}'.",
                    errorMessage = null,
                )
            }
            loadFilesInternal(updated, "", reportErrors = true)
        }
    }

    fun saveGitToken(token: String) {
        if (token.trim().isEmpty()) {
            clearGitToken()
            return
        }
        try {
            gitTokenStore.saveToken(token)
            localState.update {
                it.copy(
                    hasGitToken = safeHasToken(),
                    maskedGitToken = safeMaskedToken(),
                    statusMessage = "Git HTTPS PAT encrypted and saved in Android Keystore.",
                    errorMessage = null,
                )
            }
        } catch (e: IllegalArgumentException) {
            handleTokenSaveFailure(e, token, "Git token must contain only printable non-whitespace ASCII characters.")
        } catch (e: GeneralSecurityException) {
            handleTokenSaveFailure(e, token, "Android Keystore failed to encrypt the Git token.")
        } catch (e: ProviderException) {
            handleTokenSaveFailure(e, token, "Android Keystore provider error saving the Git token.")
        }
    }

    fun clearGitToken() {
        try {
            gitTokenStore.clearToken()
            localState.update {
                it.copy(
                    hasGitToken = false,
                    maskedGitToken = null,
                    statusMessage = "Git HTTPS PAT cleared from Keystore.",
                    errorMessage = null,
                )
            }
        } catch (e: GeneralSecurityException) {
            localState.update {
                it.copy(errorMessage = e.message?.takeIf { msg -> msg.isNotBlank() } ?: "Failed to clear Git token.")
            }
        } catch (e: ProviderException) {
            localState.update {
                it.copy(errorMessage = e.message?.takeIf { msg -> msg.isNotBlank() } ?: "Failed to clear Git token.")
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
                    localState.update {
                        it.copy(
                            isCloning = false,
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
                            statusMessage = "Cloned repository into $targetDir.",
                            errorMessage = null,
                        )
                    }
                    refreshGitStatusInternal(record, reportErrors = false)
                    loadFilesInternal(record, "", reportErrors = false)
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
        viewModelScope.launch {
            refreshGitStatusInternal(active, reportErrors = true)
        }
    }

    fun loadGitDiff(staged: Boolean = false) {
        val termuxPath = workspacesRepository.activeWorkspace.value?.termuxPath?.takeIf { it.isNotBlank() }
        if (termuxPath == null) {
            localState.update {
                it.copy(errorMessage = "Git diff requires an active Termux POSIX workspace.")
            }
            return
        }
        localState.update { it.copy(isGitBusy = true, errorMessage = null) }
        viewModelScope.launch {
            gitWorkflowService.diff(workspaceDir = termuxPath, staged = staged).fold(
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
        localState.update { it.copy(isGitBusy = true, errorMessage = null, statusMessage = null) }
        viewModelScope.launch {
            gitWorkflowService.switchBranch(
                workspaceDir = termuxPath,
                branchName = trimmedName,
                create = create,
            ).fold(
                onSuccess = {
                    localState.update {
                        it.copy(
                            isGitBusy = false,
                            statusMessage = "Switched to branch '$trimmedName'.",
                            errorMessage = null,
                        )
                    }
                    refreshGitStatusInternal(active, reportErrors = false)
                    loadFilesInternal(active, localState.value.currentBrowsePath, reportErrors = false)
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
        localState.update { it.copy(isGitBusy = true, errorMessage = null, statusMessage = null) }
        viewModelScope.launch {
            gitWorkflowService.stageAndCommit(
                workspaceDir = termuxPath,
                message = message,
            ).fold(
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
                    refreshGitStatusInternal(active, reportErrors = false)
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
        viewModelScope.launch {
            loadFilesInternal(active, relativePath, reportErrors = true)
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
        viewModelScope.launch {
            val result = toolRegistry.invoke(
                toolName = ReadFileTool.TOOL_NAME,
                arguments = buildJsonObject {
                    put("path", relativePath)
                    put("startLine", startLine)
                    put("endLine", endLine)
                },
            )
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

            if (execResult.internalErrorCode == TermuxCommandBridge.TERMUX_ERR_EXTERNAL_APPS_DISABLED) {
                checkTermuxInternal()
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
                if (active != null && !active.termuxPath.isNullOrBlank()) {
                    refreshGitStatusInternal(active, reportErrors = false)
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
    ) {
        val termuxPath = workspace.termuxPath?.takeIf { it.isNotBlank() } ?: return
        localState.update { it.copy(isGitBusy = true) }
        val statusResult = gitWorkflowService.status(termuxPath)
        val branchesResult = gitWorkflowService.listBranches(termuxPath)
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
    ) {
        val normalizedPath = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = rawRelativePath,
            allowRoot = true,
        ).getOrElse { err ->
            if (reportErrors) {
                localState.update {
                    it.copy(errorMessage = redact(err.message ?: "Invalid workspace path."))
                }
            }
            return
        }

        localState.update { it.copy(isLoadingFiles = true) }
        val fs = workspaceFileSystemResolver.resolve(workspace).getOrElse { err ->
            localState.update {
                it.copy(
                    isLoadingFiles = false,
                    errorMessage = if (reportErrors) redact(err.message ?: "Unable to open workspace.") else it.errorMessage,
                )
            }
            return
        }

        fs.listFiles(
            relativePath = normalizedPath,
            maxDepth = WorkspaceDefaults.DEFAULT_MAX_DEPTH,
            includeHidden = false,
        ).fold(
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

    private fun persistSafTreePermission(uri: Uri) {
        val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(uri, rwFlags)
        }.onFailure {
            runCatching {
                appContext.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
    }

    private fun resolveSafDisplayName(uri: Uri): String {
        val docName = runCatching { DocumentFile.fromTreeUri(appContext, uri)?.name }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (docName != null) return docName
        val segment = uri.lastPathSegment
            ?.substringAfterLast(':')
            ?.substringAfterLast('/')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return segment ?: "Local Folder"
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
        return redact(sanitized).ifBlank { fallback }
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
    ): WorkspaceUiState = WorkspaceUiState(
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
        statusMessage = local.statusMessage,
        errorMessage = local.errorMessage,
    )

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
