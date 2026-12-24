package com.cinchrt.app.ui.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cinchrt.app.workspace.TermuxBridgeConstants
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceRecord

@Composable
internal fun WorkspaceSlimToolbar(
    uiState: WorkspaceUiState,
    onSelectWorkspace: (String) -> Unit,
    onOpenManageSheet: () -> Unit,
    onOpenToolsModal: () -> Unit,
    onRefreshWorkspace: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectorMenuExpanded by remember { mutableStateOf(false) }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = modifier
            .fillMaxWidth()
            .testTag("workspace_slim_toolbar"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 10.dp),
            ) {
                val condensed = maxWidth < 640.dp
                val showManageLabel = maxWidth >= 380.dp
                val activeName = uiState.activeWorkspace?.displayName?.takeIf { it.isNotBlank() }
                    ?: "No Workspace"

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.CenterStart),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // Left slot: Brand / Active Workspace Dropdown Pill
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (!condensed) {
                            Text(
                                text = "CinchRT",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                            Text(
                                text = "/",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                maxLines = 1,
                            )
                        }

                        Box(modifier = Modifier.weight(1f, fill = false)) {
                            Surface(
                                onClick = { selectorMenuExpanded = true },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .widthIn(min = 72.dp)
                                    .heightIn(min = 34.dp)
                                    .testTag("workspace_selector_pill"),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.FolderOpen,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = activeName,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Icon(
                                        imageVector = Icons.Outlined.ExpandMore,
                                        contentDescription = "Switch workspace",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }

                            DropdownMenu(
                                expanded = selectorMenuExpanded,
                                onDismissRequest = { selectorMenuExpanded = false },
                            ) {
                                uiState.workspaces.forEach { ws ->
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(
                                                    text = ws.displayName,
                                                    fontWeight = if (ws.id == uiState.activeWorkspace?.id) {
                                                        FontWeight.Bold
                                                    } else {
                                                        FontWeight.Medium
                                                    },
                                                )
                                                val pathText = ws.termuxPath ?: ws.safTreeUri.orEmpty()
                                                if (pathText.isNotBlank()) {
                                                    Text(
                                                        text = pathText,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        },
                                        onClick = {
                                            selectorMenuExpanded = false
                                            onSelectWorkspace(ws.id)
                                        },
                                    )
                                }
                                if (uiState.workspaces.isNotEmpty()) {
                                    HorizontalDivider()
                                }
                                DropdownMenuItem(
                                    text = { Text("Manage / Setup…") },
                                    onClick = {
                                        selectorMenuExpanded = false
                                        onOpenManageSheet()
                                    },
                                )
                            }
                        }
                    }

                    // Right slot: Manage, Tools & MCP, Refresh
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (showManageLabel) {
                            OutlinedButton(
                                onClick = onOpenManageSheet,
                                shape = CircleShape,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier
                                    .height(34.dp)
                                    .testTag("workspace_manage_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Tune,
                                    contentDescription = "Manage workspace and setup",
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Manage",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                )
                            }
                        } else {
                            IconButton(
                                onClick = onOpenManageSheet,
                                modifier = Modifier
                                    .size(36.dp)
                                    .testTag("workspace_manage_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Tune,
                                    contentDescription = "Manage workspace and setup",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        IconButton(
                            onClick = onOpenToolsModal,
                            modifier = Modifier
                                .size(36.dp)
                                .testTag("workspace_open_tools_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Build,
                                contentDescription = "Tools & MCP",
                                modifier = Modifier.size(18.dp),
                            )
                        }

                        IconButton(
                            onClick = onRefreshWorkspace,
                            modifier = Modifier
                                .size(36.dp)
                                .testTag("workspace_toolbar_refresh_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = "Refresh workspace",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceManageSheet(
    uiState: WorkspaceUiState,
    supportsTermuxSetup: Boolean,
    setupCommandCopied: Boolean,
    onDismiss: () -> Unit,
    onClearMessages: () -> Unit,
    onRefreshTermux: () -> Unit,
    onVerifyTermuxBridge: () -> Unit,
    onGrantTermuxPermission: () -> Unit,
    onCopyTermuxSetupCommand: () -> Unit,
    onSelectWorkspace: (String) -> Unit,
    onRemoveWorkspace: (String) -> Unit,
    onOpenSafFolder: () -> Unit,
    onLinkSafFolder: () -> Unit,
    onOpenCloneDialog: () -> Unit,
    onOpenGitPatDialog: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.testTag("workspace_manage_sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Workspace & Setup",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                TextButton(onClick = onDismiss) {
                    Text("Done")
                }
            }
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(top = 12.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!uiState.statusMessage.isNullOrBlank() || !uiState.errorMessage.isNullOrBlank()) {
                    WorkspaceStatusBanners(
                        statusMessage = uiState.statusMessage,
                        errorMessage = uiState.errorMessage,
                        onDismiss = onClearMessages,
                    )
                }
                if (supportsTermuxSetup) {
                    TermuxHealthBannerCard(
                        status = uiState.termuxStatus,
                        isChecking = uiState.isCheckingTermux,
                        setupCommandCopied = setupCommandCopied,
                        onRefresh = onRefreshTermux,
                        onVerifyBridge = onVerifyTermuxBridge,
                        onGrantPermission = onGrantTermuxPermission,
                        onCopySetupCommand = onCopyTermuxSetupCommand,
                    )
                }
                WorkspaceSelectorAndActionsCard(
                    workspaces = uiState.workspaces,
                    activeWorkspace = uiState.activeWorkspace,
                    hasGitToken = uiState.hasGitToken,
                    isCloning = uiState.isCloning,
                    supportsTermuxSetup = supportsTermuxSetup,
                    onSelectWorkspace = onSelectWorkspace,
                    onRemoveWorkspace = onRemoveWorkspace,
                    onOpenSafFolder = onOpenSafFolder,
                    onLinkSafFolder = onLinkSafFolder,
                    onOpenCloneDialog = onOpenCloneDialog,
                    onOpenGitPatDialog = onOpenGitPatDialog,
                )
            }
        }
    }
}

@Composable
internal fun WorkspaceStatusBanners(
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
internal fun TermuxHealthBannerCard(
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
internal fun WorkspaceSelectorAndActionsCard(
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
) {
    var selectorExpanded by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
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

internal fun workspaceBackingLabel(
    backing: WorkspaceBacking,
    supportsTermuxSetup: Boolean,
): String = if (!supportsTermuxSetup && backing == WorkspaceBacking.TERMUX_POSIX) {
    "Local Folder"
} else {
    backing.name
}
