package com.cinchrt.app.ui.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cinchrt.app.ui.editor.CodeEditorPane
import com.cinchrt.app.ui.editor.NewFileDialog
import com.cinchrt.app.ui.platform.LocalPlatformUiActions
import com.cinchrt.app.workspace.CommandHistoryEntry
import com.cinchrt.app.workspace.TermuxBridgeConstants
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.git.GitStatusSnapshot
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceFileEntry
import com.cinchrt.shared.workspace.WorkspaceRecord

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceScreen(
    viewModel: WorkspaceViewModel,
    isExpanded: Boolean,
    modifier: Modifier = Modifier,
    onOpenToolsModal: () -> Unit = {},
    onAskChatFromEditor: ((String) -> Unit)? = null,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val platformUiActions = LocalPlatformUiActions.current
    val supportsTermuxSetup = platformUiActions.supportsTermuxSetup

    var showCloneDialog by rememberSaveable { mutableStateOf(false) }
    var showGitPatDialog by rememberSaveable { mutableStateOf(false) }
    var showCommitDialog by rememberSaveable { mutableStateOf(false) }
    var showBranchDialog by rememberSaveable { mutableStateOf(false) }
    var showNewFileDialog by rememberSaveable { mutableStateOf(false) }
    var setupCommandCopied by rememberSaveable { mutableStateOf(false) }

    val launchRunCommandPermission = platformUiActions.rememberPermissionRequester { granted ->
        viewModel.onRunCommandPermissionResult(granted)
    }

    val launchOpenFolderPicker = platformUiActions.rememberDirectoryPicker { folderRef, displayName ->
        if (folderRef != null) {
            viewModel.openSafFolder(folderRef, displayName)
        }
    }

    val launchLinkFolderPicker = platformUiActions.rememberDirectoryPicker { folderRef, _ ->
        if (folderRef != null) {
            viewModel.linkSafTreeToActiveWorkspace(folderRef)
        }
    }

    if (showCloneDialog) {
        CloneRepositoryDialog(
            hasGitToken = uiState.hasGitToken,
            supportsTermuxSetup = supportsTermuxSetup,
            onClone = { url, name, usePat ->
                viewModel.cloneRepository(repoUrl = url, repoName = name, usePat = usePat)
                showCloneDialog = false
            },
            onDismiss = { showCloneDialog = false },
        )
    }

    if (showGitPatDialog) {
        GitPatModalDialog(
            hasToken = uiState.hasGitToken,
            maskedToken = uiState.maskedGitToken,
            supportsTermuxSetup = supportsTermuxSetup,
            onSaveToken = { token ->
                viewModel.saveGitToken(
                    token = token,
                    savedMessage = platformUiActions.secretSavedMessage("Git HTTPS PAT"),
                    storageErrorMessage = platformUiActions.secretStorageErrorMessage("Git HTTPS PAT"),
                )
                showGitPatDialog = false
            },
            onClearToken = {
                viewModel.clearGitToken()
                showGitPatDialog = false
            },
            onDismiss = { showGitPatDialog = false },
        )
    }

    if (showCommitDialog) {
        CommitChangesDialog(
            onCommit = { message ->
                viewModel.commitChanges(message)
                showCommitDialog = false
            },
            onDismiss = { showCommitDialog = false },
        )
    }

    if (showBranchDialog) {
        BranchSwitchDialog(
            currentBranch = uiState.gitStatus?.branch.orEmpty(),
            branches = uiState.branches,
            onSwitchOrCreate = { name, create ->
                viewModel.switchOrCreateBranch(name = name, create = create)
                showBranchDialog = false
            },
            onDismiss = { showBranchDialog = false },
        )
    }

    if (showNewFileDialog) {
        NewFileDialog(
            initialDirectory = uiState.currentBrowsePath,
            onCreateFile = { path ->
                viewModel.createNewFileInEditor(path)
                showNewFileDialog = false
            },
            onDismiss = { showNewFileDialog = false },
        )
    }

    val onCopySetupCommand: () -> Unit = {
        platformUiActions.copyToClipboard(
            label = "Termux Setup Command",
            text = TermuxBridgeConstants.ALLOW_EXTERNAL_APPS_SETUP_COMMAND,
        )
        setupCommandCopied = true
    }

    val onGrantRunCommandPermission: () -> Unit = {
        launchRunCommandPermission(TermuxBridgeConstants.PERMISSION_RUN_COMMAND)
    }

    if (isExpanded) {
        Row(
            modifier = modifier
                .fillMaxSize()
                .testTag("workspace_expanded_layout")
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            LazyColumn(
                modifier = Modifier
                    .weight(0.42f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                item {
                    WorkspaceStatusBanners(
                        statusMessage = uiState.statusMessage,
                        errorMessage = uiState.errorMessage,
                        onDismiss = viewModel::clearMessages,
                    )
                }
                if (supportsTermuxSetup) {
                    item {
                        TermuxHealthBannerCard(
                            status = uiState.termuxStatus,
                            isChecking = uiState.isCheckingTermux,
                            setupCommandCopied = setupCommandCopied,
                            onRefresh = viewModel::refreshTermuxHealth,
                            onVerifyBridge = viewModel::verifyTermuxBridge,
                            onGrantPermission = onGrantRunCommandPermission,
                            onCopySetupCommand = onCopySetupCommand,
                        )
                    }
                }
                item {
                    WorkspaceSelectorAndActionsCard(
                        workspaces = uiState.workspaces,
                        activeWorkspace = uiState.activeWorkspace,
                        hasGitToken = uiState.hasGitToken,
                        isCloning = uiState.isCloning,
                        supportsTermuxSetup = supportsTermuxSetup,
                        onSelectWorkspace = viewModel::selectWorkspace,
                        onRemoveWorkspace = viewModel::removeWorkspace,
                        onOpenSafFolder = launchOpenFolderPicker,
                        onLinkSafFolder = launchLinkFolderPicker,
                        onOpenCloneDialog = { showCloneDialog = true },
                        onOpenGitPatDialog = { showGitPatDialog = true },
                        onOpenToolsModal = onOpenToolsModal,
                    )
                }
                if (uiState.selectedInspectorTab == WorkspaceInspectorTab.EDITOR) {
                    item {
                        WorkspaceFilesCard(
                            uiState = uiState,
                            selectedPath = uiState.editorState.activeTabPath,
                            onRefreshFiles = { viewModel.loadFiles() },
                            onNavigateUp = viewModel::navigateUpDirectory,
                            onOpenDirectory = { path -> viewModel.loadFiles(path) },
                            onFileClick = { path ->
                                viewModel.openFileInEditor(path, switchToEditorTab = true)
                            },
                            onNewFileClick = { showNewFileDialog = true },
                        )
                    }
                }
                item {
                    GitWorkflowCard(
                        activeWorkspace = uiState.activeWorkspace,
                        supportsTermuxSetup = supportsTermuxSetup,
                        isGitBusy = uiState.isGitBusy,
                        gitStatus = uiState.gitStatus,
                        gitDiffOutput = uiState.gitDiffOutput,
                        gitDiffStaged = uiState.gitDiffStaged,
                        onRefreshStatus = viewModel::refreshGitStatus,
                        onLoadDiff = viewModel::loadGitDiff,
                        onOpenBranchDialog = { showBranchDialog = true },
                        onOpenCommitDialog = { showCommitDialog = true },
                    )
                }
            }

            Column(
                modifier = Modifier
                    .weight(0.58f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                InspectorTabRow(
                    selectedTab = uiState.selectedInspectorTab,
                    onSelectTab = viewModel::selectInspectorTab,
                )
                if (uiState.selectedInspectorTab == WorkspaceInspectorTab.EDITOR) {
                    InspectorTabBody(
                        uiState = uiState,
                        viewModel = viewModel,
                        isExpanded = true,
                        onNewFileClick = { showNewFileDialog = true },
                        onAskChatFromEditor = onAskChatFromEditor,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        InspectorTabBody(
                            uiState = uiState,
                            viewModel = viewModel,
                            isExpanded = true,
                            onNewFileClick = { showNewFileDialog = true },
                            onAskChatFromEditor = onAskChatFromEditor,
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                    }
                }
            }
        }
    } else {
        LazyColumn(
            modifier = modifier
                .fillMaxSize()
                .testTag("workspace_compact_layout"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                WorkspaceStatusBanners(
                    statusMessage = uiState.statusMessage,
                    errorMessage = uiState.errorMessage,
                    onDismiss = viewModel::clearMessages,
                )
            }
            if (supportsTermuxSetup) {
                item {
                    TermuxHealthBannerCard(
                        status = uiState.termuxStatus,
                        isChecking = uiState.isCheckingTermux,
                        setupCommandCopied = setupCommandCopied,
                        onRefresh = viewModel::refreshTermuxHealth,
                        onVerifyBridge = viewModel::verifyTermuxBridge,
                        onGrantPermission = onGrantRunCommandPermission,
                        onCopySetupCommand = onCopySetupCommand,
                    )
                }
            }
            item {
                WorkspaceSelectorAndActionsCard(
                    workspaces = uiState.workspaces,
                    activeWorkspace = uiState.activeWorkspace,
                    hasGitToken = uiState.hasGitToken,
                    isCloning = uiState.isCloning,
                    supportsTermuxSetup = supportsTermuxSetup,
                    onSelectWorkspace = viewModel::selectWorkspace,
                    onRemoveWorkspace = viewModel::removeWorkspace,
                    onOpenSafFolder = launchOpenFolderPicker,
                    onLinkSafFolder = launchLinkFolderPicker,
                    onOpenCloneDialog = { showCloneDialog = true },
                    onOpenGitPatDialog = { showGitPatDialog = true },
                    onOpenToolsModal = onOpenToolsModal,
                )
            }
            item {
                GitWorkflowCard(
                    activeWorkspace = uiState.activeWorkspace,
                    supportsTermuxSetup = supportsTermuxSetup,
                    isGitBusy = uiState.isGitBusy,
                    gitStatus = uiState.gitStatus,
                    gitDiffOutput = uiState.gitDiffOutput,
                    gitDiffStaged = uiState.gitDiffStaged,
                    onRefreshStatus = viewModel::refreshGitStatus,
                    onLoadDiff = viewModel::loadGitDiff,
                    onOpenBranchDialog = { showBranchDialog = true },
                    onOpenCommitDialog = { showCommitDialog = true },
                )
            }
            item {
                InspectorTabRow(
                    selectedTab = uiState.selectedInspectorTab,
                    onSelectTab = viewModel::selectInspectorTab,
                )
            }
            item {
                InspectorTabBody(
                    uiState = uiState,
                    viewModel = viewModel,
                    isExpanded = false,
                    onNewFileClick = { showNewFileDialog = true },
                    onAskChatFromEditor = onAskChatFromEditor,
                )
            }
        }
    }
}

@Composable
private fun WorkspaceStatusBanners(
    statusMessage: String?,
    errorMessage: String?,
    onDismiss: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!statusMessage.isNullOrBlank()) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismiss) {
                        Text("Dismiss")
                    }
                }
            }
        }
        if (!errorMessage.isNullOrBlank()) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Dismiss")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TermuxHealthBannerCard(
    status: TermuxEnvironmentStatus?,
    isChecking: Boolean,
    setupCommandCopied: Boolean,
    onRefresh: () -> Unit,
    onVerifyBridge: () -> Unit,
    onGrantPermission: () -> Unit,
    onCopySetupCommand: () -> Unit,
) {
    val readiness = status?.status
    val containerColor = when (readiness) {
        TermuxReadinessStatus.READY -> MaterialTheme.colorScheme.secondaryContainer
        TermuxReadinessStatus.TERMUX_NOT_INSTALLED,
        TermuxReadinessStatus.PERMISSION_DENIED,
        TermuxReadinessStatus.EXTERNAL_APPS_DISABLED -> MaterialTheme.colorScheme.tertiaryContainer
        null -> MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = when (readiness) {
        TermuxReadinessStatus.READY -> MaterialTheme.colorScheme.onSecondaryContainer
        TermuxReadinessStatus.TERMUX_NOT_INSTALLED,
        TermuxReadinessStatus.PERMISSION_DENIED,
        TermuxReadinessStatus.EXTERNAL_APPS_DISABLED -> MaterialTheme.colorScheme.onTertiaryContainer
        null -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("workspace_health_banner"),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = if (readiness == TermuxReadinessStatus.READY) {
                            Icons.Outlined.CheckCircle
                        } else {
                            Icons.Outlined.WarningAmber
                        },
                        contentDescription = null,
                        tint = contentColor,
                    )
                    Text(
                        text = when (readiness) {
                            TermuxReadinessStatus.READY ->
                                if (status.externalAppsConfirmed) "Termux Bridge Verified" else "Termux Bridge Ready"
                            TermuxReadinessStatus.TERMUX_NOT_INSTALLED -> "Termux Not Installed"
                            TermuxReadinessStatus.PERMISSION_DENIED -> "RUN_COMMAND Permission Required"
                            TermuxReadinessStatus.EXTERNAL_APPS_DISABLED -> "External Apps Disabled in Termux"
                            null -> "Checking Termux Bridge..."
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                    )
                }
                IconButton(onClick = onRefresh) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = "Refresh Termux status",
                        tint = contentColor,
                    )
                }
            }

            if (isChecking) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (status != null) {
                Text(
                    text = status.diagnosticMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor,
                )
            }

            if (readiness == TermuxReadinessStatus.EXTERNAL_APPS_DISABLED) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Text(
                        text = TermuxBridgeConstants.ALLOW_EXTERNAL_APPS_SETUP_COMMAND,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(10.dp),
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (readiness == TermuxReadinessStatus.PERMISSION_DENIED) {
                    Button(
                        onClick = onGrantPermission,
                        modifier = Modifier.testTag("workspace_grant_permission_button"),
                    ) {
                        Text("Grant Permission")
                    }
                }
                if (readiness == TermuxReadinessStatus.EXTERNAL_APPS_DISABLED) {
                    Button(
                        onClick = onCopySetupCommand,
                        modifier = Modifier.testTag("workspace_copy_setup_button"),
                    ) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(if (setupCommandCopied) "Copied Setup Command" else "Copy Setup Command")
                    }
                }
                if (readiness == TermuxReadinessStatus.READY ||
                    readiness == TermuxReadinessStatus.EXTERNAL_APPS_DISABLED
                ) {
                    FilledTonalButton(
                        onClick = onVerifyBridge,
                        enabled = !isChecking,
                        modifier = Modifier.testTag("workspace_verify_termux_button"),
                    ) {
                        Text("Verify Bridge")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun WorkspaceSelectorAndActionsCard(
    workspaces: List<WorkspaceRecord>,
    activeWorkspace: WorkspaceRecord?,
    hasGitToken: Boolean,
    isCloning: Boolean,
    supportsTermuxSetup: Boolean,
    onSelectWorkspace: (String) -> Unit,
    onRemoveWorkspace: (String) -> Unit,
    onOpenSafFolder: () -> Unit,
    onLinkSafFolder: () -> Unit,
    onOpenCloneDialog: () -> Unit,
    onOpenGitPatDialog: () -> Unit,
    onOpenToolsModal: () -> Unit,
) {
    var selectorExpanded by remember { mutableStateOf(false) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Workspaces (${workspaces.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onOpenSafFolder,
                    modifier = Modifier.testTag("workspace_open_saf_button"),
                ) {
                    Icon(Icons.Outlined.FolderOpen, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (supportsTermuxSetup) "Open Local Folder (SAF)" else "Open Local Folder")
                }
                FilledTonalButton(
                    onClick = onOpenCloneDialog,
                    enabled = !isCloning,
                    modifier = Modifier.testTag("workspace_clone_repo_button"),
                ) {
                    Text(if (isCloning) "Cloning..." else "Clone Git Repo")
                }
                OutlinedButton(
                    onClick = onOpenGitPatDialog,
                    modifier = Modifier.testTag("workspace_git_pat_button"),
                ) {
                    Icon(Icons.Outlined.Key, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (hasGitToken) "Git PAT Saved" else "Git PAT")
                }
                OutlinedButton(
                    onClick = onOpenToolsModal,
                    modifier = Modifier.testTag("workspace_open_tools_button"),
                ) {
                    Icon(Icons.Outlined.Build, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Tools & MCP")
                }
            }

            if (isCloning) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (activeWorkspace == null) {
                Text(
                    text = if (supportsTermuxSetup) {
                        "No active workspace. Open a device folder via SAF or clone a Git repository into Termux."
                    } else {
                        "No active workspace. Open a local folder or clone a Git repository."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val backingLabel = workspaceBackingLabel(activeWorkspace.backing, supportsTermuxSetup)
                ExposedDropdownMenuBox(
                    expanded = selectorExpanded,
                    onExpandedChange = { selectorExpanded = it },
                ) {
                    OutlinedTextField(
                        value = "${activeWorkspace.displayName} ($backingLabel)",
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Active Workspace") },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = selectorExpanded)
                        },
                        modifier = Modifier
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth(),
                    )
                    ExposedDropdownMenu(
                        expanded = selectorExpanded,
                        onDismissRequest = { selectorExpanded = false },
                    ) {
                        workspaces.forEach { ws ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(ws.displayName, fontWeight = FontWeight.Medium)
                                        Text(
                                            text = ws.termuxPath ?: ws.safTreeUri.orEmpty(),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                                onClick = {
                                    selectorExpanded = false
                                    onSelectWorkspace(ws.id)
                                },
                            )
                        }
                    }
                }

                val locationText = activeWorkspace.termuxPath ?: activeWorkspace.safTreeUri.orEmpty()
                Text(
                    text = locationText,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AssistChip(
                        onClick = {},
                        label = { Text(backingLabel) },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            labelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                    )
                    if (supportsTermuxSetup &&
                        activeWorkspace.backing == WorkspaceBacking.TERMUX_POSIX &&
                        activeWorkspace.safTreeUri == null
                    ) {
                        OutlinedButton(
                            onClick = onLinkSafFolder,
                            modifier = Modifier.testTag("workspace_link_saf_button"),
                        ) {
                            Text("Link SAF Tree")
                        }
                    }
                    TextButton(
                        onClick = { onRemoveWorkspace(activeWorkspace.id) },
                        modifier = Modifier.testTag("workspace_remove_button"),
                    ) {
                        Icon(Icons.Outlined.Delete, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Remove")
                    }
                }
            }
        }
    }
}

private fun workspaceBackingLabel(
    backing: WorkspaceBacking,
    supportsTermuxSetup: Boolean,
): String = if (!supportsTermuxSetup && backing == WorkspaceBacking.TERMUX_POSIX) {
    "Local Folder"
} else {
    backing.name
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GitWorkflowCard(
    activeWorkspace: WorkspaceRecord?,
    supportsTermuxSetup: Boolean,
    isGitBusy: Boolean,
    gitStatus: GitStatusSnapshot?,
    gitDiffOutput: String?,
    gitDiffStaged: Boolean,
    onRefreshStatus: () -> Unit,
    onLoadDiff: (Boolean) -> Unit,
    onOpenBranchDialog: () -> Unit,
    onOpenCommitDialog: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("workspace_git_status_card"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.AccountTree, contentDescription = null)
                    Text(
                        text = "Git Workflow",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (gitStatus != null) {
                    AssistChip(
                        onClick = {},
                        label = {
                            val tracking = if (gitStatus.ahead > 0 || gitStatus.behind > 0) {
                                " (+${gitStatus.ahead}/-${gitStatus.behind})"
                            } else {
                                ""
                            }
                            Text("${gitStatus.branch.ifBlank { "HEAD" }}$tracking")
                        },
                    )
                }
            }

            if (isGitBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            val hasTermuxPath = !activeWorkspace?.termuxPath.isNullOrBlank()
            if (!hasTermuxPath) {
                Text(
                    text = if (activeWorkspace == null) {
                        if (supportsTermuxSetup) {
                            "Select or clone a Termux workspace to inspect Git status, diffs, branches, and commits."
                        } else {
                            "Select a local folder or clone a Git repository to inspect Git status, diffs, branches, and commits."
                        }
                    } else {
                        if (supportsTermuxSetup) {
                            "Git workflows are available for Termux POSIX workspaces. SAF-only folders support file browsing, search, and patching."
                        } else {
                            "Git workflows are available for local folder workspaces with a filesystem path."
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onRefreshStatus,
                    enabled = !isGitBusy,
                    modifier = Modifier.testTag("workspace_git_refresh_button"),
                ) {
                    Text("Git Status")
                }
                OutlinedButton(
                    onClick = { onLoadDiff(false) },
                    enabled = !isGitBusy,
                    modifier = Modifier.testTag("workspace_git_diff_button"),
                ) {
                    Text("Unstaged Diff")
                }
                OutlinedButton(
                    onClick = { onLoadDiff(true) },
                    enabled = !isGitBusy,
                    modifier = Modifier.testTag("workspace_git_staged_diff_button"),
                ) {
                    Text("Staged Diff")
                }
                OutlinedButton(
                    onClick = onOpenBranchDialog,
                    enabled = !isGitBusy,
                    modifier = Modifier.testTag("workspace_git_branch_button"),
                ) {
                    Text("Branch")
                }
                Button(
                    onClick = onOpenCommitDialog,
                    enabled = !isGitBusy,
                    modifier = Modifier.testTag("workspace_git_commit_button"),
                ) {
                    Text("Commit")
                }
            }

            if (gitStatus != null) {
                val isClean = gitStatus.staged.isEmpty() &&
                    gitStatus.unstaged.isEmpty() &&
                    gitStatus.untracked.isEmpty()
                if (isClean) {
                    Text(
                        text = "Working tree clean on '${gitStatus.branch.ifBlank { "HEAD" }}'.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                } else {
                    Text(
                        text = "Staged: ${gitStatus.staged.size} • Unstaged: ${gitStatus.unstaged.size} • Untracked: ${gitStatus.untracked.size}",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    val summaryLines = buildList {
                        gitStatus.staged.forEach { add("S ${it.indexStatus}${it.workTreeStatus} ${it.path}") }
                        gitStatus.unstaged.forEach { add("M ${it.indexStatus}${it.workTreeStatus} ${it.path}") }
                        gitStatus.untracked.forEach { add("?? $it") }
                    }
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Text(
                            text = summaryLines.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                        )
                    }
                }
            }

            if (gitDiffOutput != null) {
                Text(
                    text = if (gitDiffStaged) "Staged Diff" else "Unstaged Diff",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(
                        text = gitDiffOutput.ifBlank { "(no changes)" },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(10.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InspectorTabRow(
    selectedTab: WorkspaceInspectorTab,
    onSelectTab: (WorkspaceInspectorTab) -> Unit,
) {
    val supportsTermuxSetup = LocalPlatformUiActions.current.supportsTermuxSetup
    PrimaryTabRow(selectedTabIndex = selectedTab.ordinal) {
        WorkspaceInspectorTab.entries.forEach { tab ->
            val labelText = if (tab == WorkspaceInspectorTab.TERMUX_RUNNER && !supportsTermuxSetup) {
                "Shell Runner"
            } else {
                tab.label
            }
            Tab(
                selected = selectedTab == tab,
                onClick = { onSelectTab(tab) },
                text = {
                    Text(
                        text = labelText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                },
                modifier = Modifier.testTag(tab.testTag),
            )
        }
    }
}

@Composable
private fun InspectorTabBody(
    uiState: WorkspaceUiState,
    viewModel: WorkspaceViewModel,
    isExpanded: Boolean,
    onNewFileClick: () -> Unit,
    onAskChatFromEditor: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    when (uiState.selectedInspectorTab) {
        WorkspaceInspectorTab.FILES_AND_SEARCH -> FilesAndSearchPanel(
            uiState = uiState,
            onRefreshFiles = { viewModel.loadFiles() },
            onNavigateUp = viewModel::navigateUpDirectory,
            onOpenDirectory = { path -> viewModel.loadFiles(path) },
            onFileClick = { path ->
                viewModel.openFileFromExplorer(path, switchToEditor = !isExpanded)
            },
            onOpenFileInEditor = { path ->
                viewModel.openFileInEditor(path, switchToEditorTab = true)
            },
            onNewFileClick = onNewFileClick,
            onOpenInPatchTool = viewModel::openSelectedFileInPatchTool,
            onSearchQueryChange = viewModel::updateSearchQuery,
            onToggleRegex = viewModel::setSearchRegex,
            onSearch = viewModel::searchWorkspace,
        )

        WorkspaceInspectorTab.EDITOR -> CodeEditorPane(
            editorState = uiState.editorState,
            onSelectTab = viewModel::selectEditorTab,
            onRequestCloseTab = viewModel::requestCloseEditorTab,
            onContentChange = viewModel::updateEditorContent,
            onCursorLineChange = viewModel::updateEditorCursorLine,
            onSave = viewModel::saveActiveEditorFile,
            onUndo = viewModel::undoEditor,
            onRedo = viewModel::redoEditor,
            onToggleFind = { viewModel.toggleEditorFind() },
            onFindQueryChange = { query -> viewModel.updateEditorFindQuery(query) },
            onFindMatchCaseChange = { matchCase ->
                viewModel.updateEditorFindQuery(uiState.editorState.findState.query, matchCase)
            },
            onReplacementChange = viewModel::updateEditorReplacement,
            onFindNext = viewModel::findNextInEditor,
            onFindPrevious = viewModel::findPreviousInEditor,
            onReplaceCurrent = viewModel::replaceCurrentInEditor,
            onReplaceAll = viewModel::replaceAllInEditor,
            onGoToLine = viewModel::goToLineInEditor,
            onReload = viewModel::reloadActiveEditorFile,
            onAskChat = {
                viewModel.buildAskChatPromptForActiveTab()?.let { prompt ->
                    onAskChatFromEditor?.invoke(prompt)
                }
            },
            onNewFileClick = onNewFileClick,
            onConfirmDiscardClose = viewModel::confirmDiscardCloseEditorTab,
            onCancelDiscardClose = viewModel::cancelCloseEditorTab,
            isCompactEmbedded = !isExpanded,
            cursorJumpOffset = uiState.editorJumpOffset,
            cursorJumpTick = uiState.editorJumpTick,
            cursorJumpTabPath = uiState.editorJumpTabPath,
            onConsumeCursorJump = viewModel::consumeEditorCursorJump,
            modifier = modifier,
        )

        WorkspaceInspectorTab.PATCH_TOOL -> PatchToolPanel(
            uiState = uiState,
            onTargetPathChange = viewModel::updatePatchTargetPath,
            onPatchTextChange = viewModel::updatePatchText,
            onDryRun = viewModel::previewPatch,
            onApply = viewModel::applyPatch,
        )

        WorkspaceInspectorTab.TERMUX_RUNNER -> TermuxRunnerPanel(
            uiState = uiState,
            onCommandChange = viewModel::updateCommandInput,
            onWorkingDirChange = viewModel::updateCommandWorkingDir,
            onTimeoutChange = viewModel::updateCommandTimeoutSec,
            onRunCommand = viewModel::runCommand,
            onSelectHistoryEntry = viewModel::selectHistoryEntry,
            onClearHistory = viewModel::clearCommandHistory,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilesAndSearchPanel(
    uiState: WorkspaceUiState,
    onRefreshFiles: () -> Unit,
    onNavigateUp: () -> Unit,
    onOpenDirectory: (String) -> Unit,
    onFileClick: (String) -> Unit,
    onOpenFileInEditor: (String) -> Unit,
    onNewFileClick: () -> Unit,
    onOpenInPatchTool: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleRegex: (Boolean) -> Unit,
    onSearch: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Search Workspace",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedTextField(
                    value = uiState.searchQuery,
                    onValueChange = onSearchQueryChange,
                    label = { Text("Query (literal or regex)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("workspace_search_input"),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = uiState.searchIsRegex,
                        onClick = { onToggleRegex(!uiState.searchIsRegex) },
                        label = { Text("Regex") },
                        modifier = Modifier.testTag("workspace_search_regex_chip"),
                    )
                    Button(
                        onClick = onSearch,
                        enabled = !uiState.isSearching && uiState.searchQuery.isNotBlank(),
                        modifier = Modifier.testTag("workspace_search_button"),
                    ) {
                        Icon(Icons.Outlined.Search, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(if (uiState.isSearching) "Searching..." else "Search")
                    }
                }
                if (uiState.searchResultsOutput != null) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.testTag("workspace_search_results"),
                    ) {
                        Text(
                            text = uiState.searchResultsOutput,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(10.dp),
                        )
                    }
                }
            }
        }

        WorkspaceFilesCard(
            uiState = uiState,
            selectedPath = uiState.selectedFilePath,
            onRefreshFiles = onRefreshFiles,
            onNavigateUp = onNavigateUp,
            onOpenDirectory = onOpenDirectory,
            onFileClick = onFileClick,
            onNewFileClick = onNewFileClick,
        )

        if (uiState.selectedFilePath != null && uiState.selectedFileContent != null) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("workspace_file_viewer"),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = uiState.selectedFilePath,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            val totalLines = uiState.selectedFileMetadata["totalLines"] ?: "?"
                            val returnedLines = uiState.selectedFileMetadata["returnedLines"] ?: "?"
                            val truncated = uiState.selectedFileMetadata["truncated"] == "true"
                            Text(
                                text = "Lines: $returnedLines / $totalLines" + if (truncated) " (truncated)" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            OutlinedButton(
                                onClick = { onOpenFileInEditor(uiState.selectedFilePath) },
                                modifier = Modifier.testTag("workspace_viewer_open_in_editor_button"),
                            ) {
                                Text("Open in Editor")
                            }
                            FilledTonalButton(onClick = onOpenInPatchTool) {
                                Text("Patch File")
                            }
                        }
                    }
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Text(
                            text = uiState.selectedFileContent.ifEmpty { "(empty file)" },
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(10.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceFilesCard(
    uiState: WorkspaceUiState,
    selectedPath: String?,
    onRefreshFiles: () -> Unit,
    onNavigateUp: () -> Unit,
    onOpenDirectory: (String) -> Unit,
    onFileClick: (String) -> Unit,
    onNewFileClick: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Files: /${uiState.currentBrowsePath}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = onNewFileClick,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("workspace_new_file_button"),
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("New File")
                    }
                    if (uiState.currentBrowsePath.isNotEmpty()) {
                        IconButton(onClick = onNavigateUp) {
                            Icon(Icons.Outlined.ArrowUpward, contentDescription = "Up directory")
                        }
                    }
                    IconButton(
                        onClick = onRefreshFiles,
                        modifier = Modifier.testTag("workspace_files_refresh_button"),
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh files")
                    }
                }
            }

            if (uiState.isLoadingFiles) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (uiState.files.isEmpty()) {
                Text(
                    text = if (uiState.activeWorkspace == null) {
                        "No workspace active."
                    } else {
                        "No entries loaded. Tap refresh or open a workspace folder."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val visibleFiles = uiState.files.take(MAX_VISIBLE_FILE_ROWS)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    visibleFiles.forEach { entry ->
                        WorkspaceFileRow(
                            entry = entry,
                            isSelected = selectedPath == entry.relativePath,
                            onClick = {
                                if (entry.isDirectory) {
                                    onOpenDirectory(entry.relativePath)
                                } else {
                                    onFileClick(entry.relativePath)
                                }
                            },
                        )
                    }
                    if (uiState.files.size > MAX_VISIBLE_FILE_ROWS) {
                        Text(
                            text = "Showing first $MAX_VISIBLE_FILE_ROWS of ${uiState.files.size} entries.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceFileRow(
    entry: WorkspaceFileEntry,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (isSelected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        },
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (entry.isDirectory) Icons.Outlined.Folder else Icons.Outlined.Description,
                contentDescription = null,
                tint = if (entry.isDirectory) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Text(
                text = if (entry.isDirectory) "${entry.relativePath}/" else entry.relativePath,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f),
            )
            if (!entry.isDirectory) {
                Text(
                    text = "${entry.sizeBytes} B",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PatchToolPanel(
    uiState: WorkspaceUiState,
    onTargetPathChange: (String) -> Unit,
    onPatchTextChange: (String) -> Unit,
    onDryRun: () -> Unit,
    onApply: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Unified Diff Patch Tool",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            OutlinedTextField(
                value = uiState.patchTargetPath,
                onValueChange = onTargetPathChange,
                label = { Text("Target relative path (e.g. src/Main.kt)") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("workspace_patch_path_input"),
            )
            OutlinedTextField(
                value = uiState.patchText,
                onValueChange = onPatchTextChange,
                label = { Text("Unified diff patch (@@ -a,b +c,d @@)") },
                minLines = 5,
                maxLines = 14,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("workspace_patch_text_input"),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onDryRun,
                    enabled = !uiState.isApplyingPatch,
                    modifier = Modifier.testTag("workspace_patch_dry_run_button"),
                ) {
                    Text("Dry-Run Preview")
                }
                Button(
                    onClick = onApply,
                    enabled = !uiState.isApplyingPatch,
                    modifier = Modifier.testTag("workspace_patch_apply_button"),
                ) {
                    Text("Apply Patch")
                }
            }
            if (uiState.isApplyingPatch) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            uiState.patchPreviewResult?.let { result ->
                PatchResultCard(result = result)
            }
        }
    }
}

@Composable
private fun PatchResultCard(result: ToolExecutionResult) {
    val containerColor = if (result.success) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.errorContainer
    }
    val contentColor = if (result.success) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onErrorContainer
    }
    Surface(
        shape = MaterialTheme.shapes.small,
        color = containerColor,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("workspace_patch_result"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = result.output,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = contentColor,
            )
            if (result.success) {
                val dryRun = result.metadata["dryRun"] == "true"
                val applied = result.metadata["applied"] == "true"
                val hunks = result.metadata["hunksApplied"] ?: "0"
                val added = result.metadata["linesAdded"] ?: "0"
                val removed = result.metadata["linesRemoved"] ?: "0"
                Text(
                    text = "dryRun=$dryRun • applied=$applied • hunks=$hunks • +$added/-$removed",
                    style = MaterialTheme.typography.labelSmall,
                    color = contentColor,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TermuxRunnerPanel(
    uiState: WorkspaceUiState,
    onCommandChange: (String) -> Unit,
    onWorkingDirChange: (String) -> Unit,
    onTimeoutChange: (Int) -> Unit,
    onRunCommand: () -> Unit,
    onSelectHistoryEntry: (CommandHistoryEntry) -> Unit,
    onClearHistory: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val supportsTermuxSetup = LocalPlatformUiActions.current.supportsTermuxSetup
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.Terminal, contentDescription = null)
                    Text(
                        text = if (supportsTermuxSetup) "Termux Command Runner" else "Shell Command Runner",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                OutlinedTextField(
                    value = uiState.commandInput,
                    onValueChange = onCommandChange,
                    label = {
                        Text(
                            if (supportsTermuxSetup) {
                                "Shell command (runs in active Termux workspace)"
                            } else {
                                "Shell command (runs in active workspace)"
                            },
                        )
                    },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("workspace_command_input"),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = uiState.commandWorkingDir,
                        onValueChange = onWorkingDirChange,
                        label = { Text("Working dir") },
                        singleLine = true,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("workspace_command_workdir_input"),
                    )
                    OutlinedTextField(
                        value = uiState.commandTimeoutSec.toString(),
                        onValueChange = { raw ->
                            val parsed = raw.filter { it.isDigit() }.toIntOrNull()
                            if (parsed != null) {
                                onTimeoutChange(parsed)
                            }
                        },
                        label = { Text("Timeout (s)") },
                        singleLine = true,
                        modifier = Modifier
                            .width(120.dp)
                            .testTag("workspace_command_timeout_input"),
                    )
                }

                Button(
                    onClick = onRunCommand,
                    enabled = !uiState.isRunningCommand,
                    modifier = Modifier.testTag("workspace_run_command_button"),
                ) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (uiState.isRunningCommand) "Running..." else "Run Command")
                }

                if (uiState.isRunningCommand) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                uiState.lastCommandResult?.let { result ->
                    CommandOutputCard(result = result)
                }
            }
        }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("workspace_command_history"),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Recent Command History (${uiState.commandHistory.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (uiState.commandHistory.isNotEmpty()) {
                        TextButton(onClick = onClearHistory) {
                            Text("Clear")
                        }
                    }
                }
                if (uiState.commandHistory.isEmpty()) {
                    Text(
                        text = "No commands executed in this workspace yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    uiState.commandHistory.take(MAX_VISIBLE_HISTORY_ROWS).forEach { entry ->
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectHistoryEntry(entry) },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = entry.commandSummary,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = "dir: ${entry.workingDir} • ${entry.result.durationMs}ms",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                AssistChip(
                                    onClick = {},
                                    label = { Text("exit ${entry.result.exitCode}") },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CommandOutputCard(result: CommandExecutionResult) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("workspace_command_output"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AssistChip(
                onClick = {},
                label = { Text("Exit: ${result.exitCode}") },
                colors = AssistChipDefaults.assistChipColors(
                    containerColor = if (result.succeeded) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    },
                ),
            )
            AssistChip(
                onClick = {},
                label = { Text("${result.durationMs} ms") },
            )
            if (result.timedOut) {
                AssistChip(
                    onClick = {},
                    label = { Text("TIMED OUT") },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                    ),
                )
            }
            if (result.stdoutTruncated || result.stderrTruncated) {
                AssistChip(
                    onClick = {},
                    label = {
                        Text(
                            "Truncated (stdout ${result.stdout.length}/${result.stdoutOriginalLength}, " +
                                "stderr ${result.stderr.length}/${result.stderrOriginalLength})",
                        )
                    },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    ),
                )
            }
        }

        if (result.stdout.isNotEmpty()) {
            Text(
                text = "stdout",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Text(
                    text = result.stdout,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(10.dp),
                )
            }
        }

        if (result.stderr.isNotEmpty()) {
            Text(
                text = "stderr",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.error,
            )
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
            ) {
                Text(
                    text = result.stderr,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(10.dp),
                )
            }
        }
    }
}

@Composable
private fun CloneRepositoryDialog(
    hasGitToken: Boolean,
    supportsTermuxSetup: Boolean,
    onClone: (url: String, name: String, usePat: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var repoUrl by rememberSaveable { mutableStateOf("") }
    var repoName by rememberSaveable { mutableStateOf("") }
    var usePat by rememberSaveable { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Clone Git Repository") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (supportsTermuxSetup) {
                        "Clones into Termux ~/cinchrt-workspaces/<slug> using non-shell git arguments."
                    } else {
                        "Clones into your local workspaces directory using non-shell git arguments."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = repoUrl,
                    onValueChange = { repoUrl = it },
                    label = { Text("Repository URL (https://, ssh://, git@...)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("workspace_clone_url_input"),
                )
                OutlinedTextField(
                    value = repoName,
                    onValueChange = { repoName = it },
                    label = { Text("Workspace folder slug (optional)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("workspace_clone_name_input"),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = usePat,
                        onCheckedChange = { usePat = it },
                        enabled = hasGitToken,
                        modifier = Modifier.testTag("workspace_clone_use_pat_toggle"),
                    )
                    Text(
                        text = if (hasGitToken) {
                            "Use stored Git HTTPS PAT"
                        } else {
                            "Use stored Git HTTPS PAT (save PAT first)"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onClone(repoUrl, repoName, usePat) },
                enabled = repoUrl.isNotBlank(),
                modifier = Modifier.testTag("workspace_clone_confirm_button"),
            ) {
                Text("Clone")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun GitPatModalDialog(
    hasToken: Boolean,
    maskedToken: String?,
    supportsTermuxSetup: Boolean,
    onSaveToken: (String) -> Unit,
    onClearToken: () -> Unit,
    onDismiss: () -> Unit,
) {
    var tokenInput by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Git HTTPS Personal Access Token") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (supportsTermuxSetup) {
                        "Optional PAT for cloning private HTTPS repositories. Encrypted with Android Keystore (AES-GCM), passed only via http.extraHeader for https:// clones, and redacted from all logs and errors."
                    } else {
                        "Optional PAT for cloning private HTTPS repositories. Encrypted at rest (AES-256-GCM), passed only via http.extraHeader for https:// clones, and redacted from all logs and errors."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                if (hasToken && maskedToken != null) {
                    Text(
                        text = "Current token: $maskedToken",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    label = { Text(if (hasToken) "Replace Git PAT" else "Git HTTPS PAT") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("workspace_git_pat_input"),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSaveToken(tokenInput) },
                enabled = tokenInput.isNotBlank(),
                modifier = Modifier.testTag("workspace_git_pat_save_button"),
            ) {
                Text("Save Token")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasToken) {
                    TextButton(
                        onClick = onClearToken,
                        modifier = Modifier.testTag("workspace_git_pat_clear_button"),
                    ) {
                        Text("Clear")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Close")
                }
            }
        },
    )
}

@Composable
private fun CommitChangesDialog(
    onCommit: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var message by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Stage & Commit Locally") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Stages all workspace changes (git add -A) and commits locally. Remote push remains manual.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it },
                    label = { Text("Commit message") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("workspace_commit_message_input"),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onCommit(message) },
                enabled = message.isNotBlank(),
                modifier = Modifier.testTag("workspace_commit_confirm_button"),
            ) {
                Text("Commit")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BranchSwitchDialog(
    currentBranch: String,
    branches: List<String>,
    onSwitchOrCreate: (name: String, create: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var branchName by rememberSaveable { mutableStateOf("") }
    var createNew by rememberSaveable { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Switch or Create Branch") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (branches.isNotEmpty()) {
                    Text(
                        text = "Local branches:",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        branches.forEach { branch ->
                            FilterChip(
                                selected = branch == currentBranch || branch == branchName,
                                onClick = {
                                    branchName = branch
                                    createNew = false
                                },
                                label = { Text(branch) },
                            )
                        }
                    }
                    HorizontalDivider()
                }
                OutlinedTextField(
                    value = branchName,
                    onValueChange = { branchName = it },
                    label = { Text("Branch name") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("workspace_branch_name_input"),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Create new branch (-b)",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Switch(
                        checked = createNew,
                        onCheckedChange = { createNew = it },
                        modifier = Modifier.testTag("workspace_branch_create_toggle"),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSwitchOrCreate(branchName, createNew) },
                enabled = branchName.isNotBlank(),
                modifier = Modifier.testTag("workspace_branch_confirm_button"),
            ) {
                Text(if (createNew) "Create & Switch" else "Switch")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

private const val MAX_VISIBLE_FILE_ROWS = 200
private const val MAX_VISIBLE_HISTORY_ROWS = 15
