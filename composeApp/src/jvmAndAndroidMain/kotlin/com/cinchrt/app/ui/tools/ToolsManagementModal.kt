package com.cinchrt.app.ui.tools

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.core.layout.WindowSizeClass
import com.cinchrt.app.ui.platform.LocalPlatformUiActions
import com.cinchrt.shared.agent.ToolRiskTier
import com.cinchrt.shared.customtools.CustomHttpMethod
import com.cinchrt.shared.customtools.CustomToolBackend
import com.cinchrt.shared.customtools.CustomToolDefinition
import com.cinchrt.shared.customtools.CustomToolParamType
import com.cinchrt.shared.customtools.CustomToolParameter
import com.cinchrt.shared.mcp.McpDiscoveredTool
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpToolNaming
import com.cinchrt.shared.mcp.McpToolPolicy
import com.cinchrt.shared.mcp.McpTransportType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.text.DateFormat
import java.util.Date

enum class ToolsManagementTab(
    val label: String,
    val testTag: String,
) {
    BUILT_IN("Built-in", "tools_tab_builtin"),
    MCP_SERVERS("MCP Servers", "tools_tab_mcp"),
    CUSTOM_TOOLS("Custom Tools", "tools_tab_custom"),
}

private enum class CustomBackendKind(val label: String) {
    TERMUX_SHELL("Termux Shell"),
    HTTPS_WEBHOOK("HTTPS Webhook"),
}

private data class EditableCustomParam(
    val name: String = "",
    val type: CustomToolParamType = CustomToolParamType.STRING,
    val description: String = "",
    val required: Boolean = true,
    val defaultValue: String = "",
    val enumValuesCsv: String = "",
)

/**
 * Adaptive Material 3 modal dialog for inspecting built-in tools, configuring MCP servers,
 * and authoring/testing/importing/exporting Custom Tools without adding a 5th top-level nav tab.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ToolsManagementModal(
    viewModel: ToolsManagementViewModel,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    isExpanded: Boolean = currentWindowAdaptiveInfo().windowSizeClass.isWidthAtLeastBreakpoint(
        WindowSizeClass.WIDTH_DP_EXPANDED_LOWER_BOUND,
    ),
    initialTab: ToolsManagementTab = ToolsManagementTab.BUILT_IN,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var selectedTab by rememberSaveable { mutableStateOf(initialTab) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = modifier
                .fillMaxWidth(if (isExpanded) 0.94f else 0.96f)
                .widthIn(max = 880.dp)
                .fillMaxHeight(0.92f)
                .testTag("tools_modal"),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 4.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag(if (isExpanded) "tools_modal_expanded" else "tools_modal_compact"),
            ) {
                ToolsModalHeader(
                    activeExternalToolCount = uiState.activeExternalToolCount,
                    isOnline = uiState.isOnline,
                    onDismiss = onDismiss,
                )

                ToolsModalBanners(
                    errorMessage = uiState.errorMessage,
                    statusMessage = uiState.statusMessage,
                    lastTestResult = uiState.lastTestResult,
                    onClearMessages = viewModel::clearMessages,
                    onClearTestResult = viewModel::clearTestResult,
                )

                PrimaryTabRow(selectedTabIndex = selectedTab.ordinal) {
                    ToolsManagementTab.entries.forEach { tab ->
                        Tab(
                            selected = selectedTab == tab,
                            onClick = { selectedTab = tab },
                            text = { Text(tab.label) },
                            modifier = Modifier.testTag(tab.testTag),
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    when (selectedTab) {
                        ToolsManagementTab.BUILT_IN -> BuiltInToolsTab(
                            tools = uiState.builtInTools,
                        )

                        ToolsManagementTab.MCP_SERVERS -> McpServersTab(
                            servers = uiState.mcpServers,
                            isBusy = uiState.isBusy,
                            isExpanded = isExpanded,
                            onSaveServer = viewModel::saveMcpServer,
                            onClearSecret = viewModel::clearMcpServerSecret,
                            onDeleteServer = viewModel::deleteMcpServer,
                            onToggleEnabled = viewModel::toggleMcpServerEnabled,
                            onTestAndRefresh = viewModel::testAndRefreshMcpServer,
                            onSetToolPolicy = viewModel::setMcpToolPolicy,
                        )

                        ToolsManagementTab.CUSTOM_TOOLS -> CustomToolsTab(
                            tools = uiState.customTools,
                            exportedBundleJson = uiState.exportedBundleJson,
                            isBusy = uiState.isBusy,
                            isExpanded = isExpanded,
                            onSaveTool = viewModel::saveCustomTool,
                            onClearSecret = viewModel::clearCustomToolSecret,
                            onDeleteTool = viewModel::deleteCustomTool,
                            onToggleEnabled = viewModel::toggleCustomToolEnabled,
                            onSetTrustedReadOnly = viewModel::setCustomToolTrustedReadOnly,
                            onTestRun = viewModel::testRunCustomTool,
                            onExportJson = viewModel::exportCustomToolsJson,
                            onImportJson = viewModel::importCustomToolsJson,
                            onClearExported = viewModel::clearExportedBundle,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ToolsModalHeader(
    activeExternalToolCount: Int,
    isOnline: Boolean,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Tools & MCP",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                StatusPill(
                    text = "$activeExternalToolCount external active",
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                StatusPill(
                    text = if (isOnline) "Online" else "Offline",
                    containerColor = if (isOnline) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.tertiaryContainer
                    },
                    contentColor = if (isOnline) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    },
                )
            }
        }
        IconButton(
            onClick = onDismiss,
            modifier = Modifier.testTag("tools_modal_close_button"),
        ) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = "Close Tools & MCP",
            )
        }
    }
}

@Composable
private fun ToolsModalBanners(
    errorMessage: String?,
    statusMessage: String?,
    lastTestResult: ToolTestResultUi?,
    onClearMessages: () -> Unit,
    onClearTestResult: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (errorMessage != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("tools_error_banner"),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onClearMessages,
                        modifier = Modifier.testTag("tools_error_dismiss_button"),
                    ) {
                        Text("Dismiss")
                    }
                }
            }
        }

        if (statusMessage != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("tools_status_banner"),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onClearMessages,
                        modifier = Modifier.testTag("tools_status_dismiss_button"),
                    ) {
                        Text("Dismiss")
                    }
                }
            }
        }

        if (lastTestResult != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("tools_test_result_card"),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = lastTestResult.title,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        StatusPill(
                            text = if (lastTestResult.success) "PASSED" else "FAILED",
                            containerColor = if (lastTestResult.success) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.errorContainer
                            },
                            contentColor = if (lastTestResult.success) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onErrorContainer
                            },
                        )
                        if (lastTestResult.errorCode != null) {
                            StatusPill(
                                text = lastTestResult.errorCode,
                                containerColor = MaterialTheme.colorScheme.surface,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = onClearTestResult,
                            modifier = Modifier.testTag("tools_test_result_dismiss_button"),
                        ) {
                            Text("Clear")
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 110.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = lastTestResult.output,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BuiltInToolsTab(
    tools: List<BuiltInToolUiItem>,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .testTag("tools_builtin_list"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "${tools.size} built-in coding and web tools. Built-in tools are always registered first and cannot be shadowed.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        tools.forEach { tool ->
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("tools_builtin_item_${tool.name}"),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = tool.name,
                            style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        StatusPill(
                            text = tool.riskTier.name,
                            containerColor = riskTierContainerColor(tool.riskTier),
                            contentColor = riskTierContentColor(tool.riskTier),
                        )
                        if (tool.requiresNetwork) {
                            StatusPill(
                                text = "Network",
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                    Text(
                        text = tool.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (!tool.parameterSchemaSummary.isNullOrBlank()) {
                        Text(
                            text = tool.parameterSchemaSummary,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun McpServersTab(
    servers: List<McpServerUiItem>,
    isBusy: Boolean,
    isExpanded: Boolean,
    onSaveServer: (McpServerConfig, String?, () -> Unit) -> Unit,
    onClearSecret: (String) -> Unit,
    onDeleteServer: (String) -> Unit,
    onToggleEnabled: (String, Boolean) -> Unit,
    onTestAndRefresh: (String) -> Unit,
    onSetToolPolicy: (String, String, Boolean, Boolean) -> Unit,
) {
    var showForm by rememberSaveable { mutableStateOf(false) }
    var editingServerId by rememberSaveable { mutableStateOf<String?>(null) }
    val editingItem = remember(servers, editingServerId) {
        servers.firstOrNull { it.config.id == editingServerId }
    }

    val openNewForm = {
        editingServerId = null
        showForm = true
    }
    val openEditForm: (McpServerConfig) -> Unit = { server ->
        editingServerId = server.id
        showForm = true
    }

    if (isExpanded) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                modifier = Modifier
                    .weight(0.52f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                McpListHeader(onAddClick = openNewForm)
                McpServerListContent(
                    servers = servers,
                    onToggleEnabled = onToggleEnabled,
                    onTestAndRefresh = onTestAndRefresh,
                    onEdit = openEditForm,
                    onDelete = onDeleteServer,
                    onSetToolPolicy = onSetToolPolicy,
                )
            }
            Column(
                modifier = Modifier
                    .weight(0.48f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (showForm) {
                    McpServerForm(
                        initialServer = editingItem?.config,
                        hasExistingSecret = editingItem?.hasSecret == true,
                        maskedExistingSecret = editingItem?.maskedSecret,
                        isBusy = isBusy,
                        onSave = { config, secret ->
                            onSaveServer(config, secret) {
                                showForm = false
                                editingServerId = null
                            }
                        },
                        onClearExistingSecret = {
                            editingItem?.config?.id?.let(onClearSecret)
                        },
                        onCancel = {
                            showForm = false
                            editingServerId = null
                        },
                    )
                } else {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Configure MCP Servers",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Connect Streamable HTTP, Legacy SSE, or stateless Termux stdio servers. Discovered tools are gated by HITL until explicitly trusted.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FilledTonalButton(onClick = openNewForm) {
                                Icon(Icons.Outlined.Add, contentDescription = null)
                                Text(" Add MCP Server")
                            }
                        }
                    }
                }
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            McpListHeader(onAddClick = openNewForm)
            if (showForm) {
                McpServerForm(
                    initialServer = editingItem?.config,
                    hasExistingSecret = editingItem?.hasSecret == true,
                    maskedExistingSecret = editingItem?.maskedSecret,
                    isBusy = isBusy,
                    onSave = { config, secret ->
                        onSaveServer(config, secret) {
                            showForm = false
                            editingServerId = null
                        }
                    },
                    onClearExistingSecret = {
                        editingItem?.config?.id?.let(onClearSecret)
                    },
                    onCancel = {
                        showForm = false
                        editingServerId = null
                    },
                )
            }
            McpServerListContent(
                servers = servers,
                onToggleEnabled = onToggleEnabled,
                onTestAndRefresh = onTestAndRefresh,
                onEdit = openEditForm,
                onDelete = onDeleteServer,
                onSetToolPolicy = onSetToolPolicy,
            )
        }
    }
}

@Composable
private fun McpListHeader(
    onAddClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "Configured MCP Servers",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        FilledTonalButton(
            onClick = onAddClick,
            modifier = Modifier.testTag("mcp_add_server_button"),
        ) {
            Icon(Icons.Outlined.Add, contentDescription = null)
            Text(" Add MCP Server")
        }
    }
}

@Composable
private fun McpServerListContent(
    servers: List<McpServerUiItem>,
    onToggleEnabled: (String, Boolean) -> Unit,
    onTestAndRefresh: (String) -> Unit,
    onEdit: (McpServerConfig) -> Unit,
    onDelete: (String) -> Unit,
    onSetToolPolicy: (String, String, Boolean, Boolean) -> Unit,
) {
    if (servers.isEmpty()) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Text(
                text = "No MCP servers configured yet. Tap \"Add MCP Server\" to connect an HTTPS, localhost, or Termux stdio MCP server.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(14.dp),
            )
        }
        return
    }

    servers.forEach { item ->
        McpServerCard(
            item = item,
            onToggleEnabled = { enabled -> onToggleEnabled(item.config.id, enabled) },
            onTestAndRefresh = { onTestAndRefresh(item.config.id) },
            onEdit = { onEdit(item.config) },
            onDelete = { onDelete(item.config.id) },
            onSetToolPolicy = { remoteName, enabled, trusted ->
                onSetToolPolicy(item.config.id, remoteName, enabled, trusted)
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun McpServerCard(
    item: McpServerUiItem,
    onToggleEnabled: (Boolean) -> Unit,
    onTestAndRefresh: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onSetToolPolicy: (String, Boolean, Boolean) -> Unit,
) {
    val server = item.config
    val qualifiedNames = remember(server.slug, server.cachedTools) {
        McpToolNaming.assignQualifiedNames(server.slug, server.cachedTools)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("mcp_server_card_${server.id}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = server.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "mcp__${server.slug}__*",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = server.enabled,
                    onCheckedChange = onToggleEnabled,
                    modifier = Modifier.testTag("mcp_server_enable_switch_${server.id}"),
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                StatusPill(
                    text = server.transportType.name,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                if (server.allowLocalhostHttp) {
                    StatusPill(
                        text = "Localhost HTTP Opt-In",
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
                if (item.hasSecret) {
                    StatusPill(
                        text = "Secret: ${item.maskedSecret ?: "stored"}",
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }

            val endpointSummary = when (server.transportType) {
                McpTransportType.TERMUX_STDIO ->
                    "${server.stdioCommand.orEmpty()} ${server.stdioArgs.joinToString(" ")} (dir: ${server.stdioWorkingDir})".trim()
                McpTransportType.STREAMABLE_HTTP,
                McpTransportType.LEGACY_SSE -> server.endpointUrl.orEmpty()
            }
            if (endpointSummary.isNotBlank()) {
                Text(
                    text = endpointSummary,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            server.lastSyncEpochMs?.let { epochMs ->
                val formatted = remember(epochMs) {
                    DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(epochMs))
                }
                Text(
                    text = "Synced ${server.cachedTools.size} tool(s) at $formatted",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!server.lastError.isNullOrBlank()) {
                Text(
                    text = "Last sync error: ${server.lastError}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilledTonalButton(
                    onClick = onTestAndRefresh,
                    enabled = !item.isTesting,
                    modifier = Modifier.testTag("mcp_server_test_button_${server.id}"),
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null)
                    Text(if (item.isTesting) " Testing..." else " Test & Refresh")
                }
                OutlinedButton(
                    onClick = onEdit,
                    modifier = Modifier.testTag("mcp_server_edit_button_${server.id}"),
                ) {
                    Icon(Icons.Outlined.Edit, contentDescription = null)
                    Text(" Edit")
                }
                OutlinedButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("mcp_server_delete_button_${server.id}"),
                ) {
                    Icon(Icons.Outlined.Delete, contentDescription = null)
                    Text(" Delete")
                }
            }

            if (server.cachedTools.isNotEmpty()) {
                HorizontalDivider()
                Text(
                    text = "Discovered Tools (${server.cachedTools.size})",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                server.cachedTools.forEach { tool ->
                    val policy = server.toolPolicies[tool.remoteName] ?: McpToolPolicy()
                    McpDiscoveredToolRow(
                        serverId = server.id,
                        tool = tool,
                        qualifiedName = qualifiedNames[tool.remoteName] ?: tool.remoteName,
                        policy = policy,
                        onSetPolicy = { enabled, trusted ->
                            onSetToolPolicy(tool.remoteName, enabled, trusted)
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun McpDiscoveredToolRow(
    serverId: String,
    tool: McpDiscoveredTool,
    qualifiedName: String,
    policy: McpToolPolicy,
    onSetPolicy: (enabled: Boolean, trustedReadOnly: Boolean) -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("mcp_tool_row_${serverId}_${tool.remoteName}"),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = tool.remoteName,
                    style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.CenterVertically),
                )
                if (tool.annotations.readOnlyHint) {
                    Surface(
                        modifier = Modifier.testTag("mcp_tool_readonly_hint_${serverId}_${tool.remoteName}"),
                        shape = MaterialTheme.shapes.extraSmall,
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                    ) {
                        Text(
                            text = "Read-Only Hint",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                if (tool.annotations.destructiveHint) {
                    StatusPill(
                        text = "Destructive Hint",
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
            Text(
                text = qualifiedName,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (tool.description.isNotBlank()) {
                Text(
                    text = tool.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("Enabled", style = MaterialTheme.typography.labelMedium)
                    Switch(
                        checked = policy.enabled,
                        onCheckedChange = { enabled ->
                            onSetPolicy(enabled, policy.trustedReadOnly)
                        },
                        modifier = Modifier.testTag("mcp_tool_enable_switch_${serverId}_${tool.remoteName}"),
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("Trust as Read-Only", style = MaterialTheme.typography.labelMedium)
                    Switch(
                        checked = policy.trustedReadOnly,
                        onCheckedChange = { trusted ->
                            onSetPolicy(policy.enabled, trusted)
                        },
                        modifier = Modifier.testTag("mcp_tool_trust_switch_${serverId}_${tool.remoteName}"),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun McpServerForm(
    initialServer: McpServerConfig?,
    hasExistingSecret: Boolean,
    maskedExistingSecret: String?,
    isBusy: Boolean,
    onSave: (McpServerConfig, String?) -> Unit,
    onClearExistingSecret: () -> Unit,
    onCancel: () -> Unit,
) {
    var name by remember(initialServer?.id) { mutableStateOf(initialServer?.name.orEmpty()) }
    var slug by remember(initialServer?.id) { mutableStateOf(initialServer?.slug.orEmpty()) }
    var transportType by remember(initialServer?.id) {
        mutableStateOf(initialServer?.transportType ?: McpTransportType.STREAMABLE_HTTP)
    }
    var endpointUrl by remember(initialServer?.id) { mutableStateOf(initialServer?.endpointUrl.orEmpty()) }
    var allowLocalhostHttp by remember(initialServer?.id) {
        mutableStateOf(initialServer?.allowLocalhostHttp ?: false)
    }
    var authHeaderName by remember(initialServer?.id) {
        mutableStateOf(initialServer?.authHeaderName ?: "Authorization")
    }
    var authHeaderPrefix by remember(initialServer?.id) {
        mutableStateOf(initialServer?.authHeaderPrefix ?: "Bearer ")
    }
    var authSecretInput by remember(initialServer?.id) { mutableStateOf("") }
    var stdioCommand by remember(initialServer?.id) {
        mutableStateOf(initialServer?.stdioCommand.orEmpty())
    }
    var stdioArgsLines by remember(initialServer?.id) {
        mutableStateOf(initialServer?.stdioArgs?.joinToString("\n").orEmpty())
    }
    var stdioWorkingDir by remember(initialServer?.id) {
        mutableStateOf(initialServer?.stdioWorkingDir ?: ".")
    }
    var timeoutText by remember(initialServer?.id) {
        mutableStateOf((initialServer?.timeoutSec ?: 30).toString())
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("mcp_server_form"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (initialServer == null) "New MCP Server" else "Edit MCP Server",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Server Name") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("mcp_form_name_input"),
            )

            OutlinedTextField(
                value = slug,
                onValueChange = { slug = it },
                label = { Text("Slug (optional)") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("mcp_form_slug_input"),
            )

            Text("Transport", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
            val supportsTermuxSetup = LocalPlatformUiActions.current.supportsTermuxSetup
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                McpTransportType.entries.forEach { type ->
                    val chipLabel = when (type) {
                        McpTransportType.TERMUX_STDIO ->
                            if (supportsTermuxSetup) "Termux Stdio" else "Local Stdio"
                        McpTransportType.STREAMABLE_HTTP -> type.name
                        McpTransportType.LEGACY_SSE -> type.name
                    }
                    FilterChip(
                        selected = transportType == type,
                        onClick = { transportType = type },
                        label = { Text(chipLabel) },
                        modifier = Modifier.testTag("mcp_transport_${type.name}"),
                    )
                }
            }

            if (transportType == McpTransportType.TERMUX_STDIO) {
                OutlinedTextField(
                    value = stdioCommand,
                    onValueChange = { stdioCommand = it },
                    label = { Text("Executable (e.g. python3 or mcp-server)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("mcp_form_stdio_command_input"),
                )
                OutlinedTextField(
                    value = stdioArgsLines,
                    onValueChange = { stdioArgsLines = it },
                    label = { Text("Arguments (one per line)") },
                    minLines = 2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("mcp_form_stdio_args_input"),
                )
                OutlinedTextField(
                    value = stdioWorkingDir,
                    onValueChange = { stdioWorkingDir = it },
                    label = { Text("Workspace Subdirectory") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("mcp_form_stdio_workdir_input"),
                )
            } else {
                OutlinedTextField(
                    value = endpointUrl,
                    onValueChange = { endpointUrl = it },
                    label = { Text("Endpoint URL (https:// or opt-in localhost)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("mcp_form_endpoint_input"),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Allow localhost HTTP", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                        Text(
                            "Opt-in only for 127.0.0.1, localhost, or [::1] with explicit port",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = allowLocalhostHttp,
                        onCheckedChange = { allowLocalhostHttp = it },
                        modifier = Modifier.testTag("mcp_form_allow_localhost_switch"),
                    )
                }
                OutlinedTextField(
                    value = authHeaderName,
                    onValueChange = { authHeaderName = it },
                    label = { Text("Auth Header Name (optional)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("mcp_form_auth_header_input"),
                )
                OutlinedTextField(
                    value = authHeaderPrefix,
                    onValueChange = { authHeaderPrefix = it },
                    label = { Text("Auth Header Prefix") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("mcp_form_auth_prefix_input"),
                )
                OutlinedTextField(
                    value = authSecretInput,
                    onValueChange = { authSecretInput = it },
                    label = {
                        Text(
                            if (hasExistingSecret) {
                                "Keystore Auth Secret (stored: ${maskedExistingSecret ?: "••••"})"
                            } else {
                                "Keystore Auth Secret (optional)"
                            },
                        )
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("mcp_form_auth_secret_input"),
                )
                if (initialServer != null && hasExistingSecret) {
                    TextButton(
                        onClick = onClearExistingSecret,
                        modifier = Modifier.testTag("mcp_form_clear_secret_button"),
                    ) {
                        Text("Clear Stored Secret")
                    }
                }
            }

            OutlinedTextField(
                value = timeoutText,
                onValueChange = { timeoutText = it },
                label = { Text("Timeout (seconds, 1..300)") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("mcp_form_timeout_input"),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.testTag("mcp_form_cancel_button"),
                ) {
                    Text("Cancel")
                }
                Button(
                    enabled = !isBusy,
                    onClick = {
                        val parsedTimeout = timeoutText.trim().toIntOrNull() ?: -1
                        val parsedArgs = stdioArgsLines
                            .lines()
                            .map { it.trimEnd() }
                            .filter { it.isNotEmpty() }
                        val config = McpServerConfig(
                            id = initialServer?.id.orEmpty(),
                            name = name,
                            slug = slug.ifBlank { McpToolNaming.sanitizeServerSlug(name) },
                            transportType = transportType,
                            enabled = initialServer?.enabled ?: true,
                            endpointUrl = endpointUrl.takeIf { transportType != McpTransportType.TERMUX_STDIO },
                            allowLocalhostHttp = allowLocalhostHttp && transportType != McpTransportType.TERMUX_STDIO,
                            authHeaderName = authHeaderName.takeIf { transportType != McpTransportType.TERMUX_STDIO },
                            authHeaderPrefix = authHeaderPrefix,
                            stdioCommand = stdioCommand.takeIf { transportType == McpTransportType.TERMUX_STDIO },
                            stdioArgs = if (transportType == McpTransportType.TERMUX_STDIO) parsedArgs else emptyList(),
                            stdioWorkingDir = stdioWorkingDir.ifBlank { "." },
                            timeoutSec = parsedTimeout,
                            toolPolicies = initialServer?.toolPolicies ?: emptyMap(),
                            cachedTools = initialServer?.cachedTools ?: emptyList(),
                            lastSyncEpochMs = initialServer?.lastSyncEpochMs,
                            lastError = initialServer?.lastError,
                        )
                        onSave(config, authSecretInput.takeIf { it.isNotEmpty() })
                    },
                    modifier = Modifier.testTag("mcp_form_save_button"),
                ) {
                    Text("Save Server")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomToolsTab(
    tools: List<CustomToolUiItem>,
    exportedBundleJson: String?,
    isBusy: Boolean,
    isExpanded: Boolean,
    onSaveTool: (CustomToolDefinition, String?, () -> Unit) -> Unit,
    onClearSecret: (String) -> Unit,
    onDeleteTool: (String) -> Unit,
    onToggleEnabled: (String, Boolean) -> Unit,
    onSetTrustedReadOnly: (String, Boolean) -> Unit,
    onTestRun: (String, JsonObject) -> Unit,
    onExportJson: () -> Unit,
    onImportJson: (String, () -> Unit) -> Unit,
    onClearExported: () -> Unit,
) {
    var showForm by rememberSaveable { mutableStateOf(false) }
    var showBundlePanel by rememberSaveable { mutableStateOf(false) }
    var editingToolId by rememberSaveable { mutableStateOf<String?>(null) }

    val editingItem = remember(tools, editingToolId) {
        tools.firstOrNull { it.definition.id == editingToolId }
    }

    val openNewForm = {
        editingToolId = null
        showBundlePanel = false
        showForm = true
    }
    val openEditForm: (CustomToolDefinition) -> Unit = { def ->
        editingToolId = def.id
        showBundlePanel = false
        showForm = true
    }
    val toggleBundlePanel = {
        showBundlePanel = !showBundlePanel
        if (showBundlePanel) showForm = false
    }

    if (isExpanded) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                modifier = Modifier
                    .weight(0.52f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CustomToolsHeaderActions(
                    onNewToolClick = openNewForm,
                    onImportExportClick = toggleBundlePanel,
                )
                CustomToolsListContent(
                    tools = tools,
                    onToggleEnabled = onToggleEnabled,
                    onSetTrustedReadOnly = onSetTrustedReadOnly,
                    onTestRun = onTestRun,
                    onEdit = openEditForm,
                    onDelete = onDeleteTool,
                )
            }

            Column(
                modifier = Modifier
                    .weight(0.48f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when {
                    showBundlePanel -> CustomBundleImportExportPanel(
                        exportedBundleJson = exportedBundleJson,
                        isBusy = isBusy,
                        onExport = onExportJson,
                        onImport = { raw ->
                            onImportJson(raw) {}
                        },
                        onClose = {
                            onClearExported()
                            showBundlePanel = false
                        },
                    )

                    showForm -> CustomToolForm(
                        initialDefinition = editingItem?.definition,
                        hasExistingSecret = editingItem?.hasSecret == true,
                        maskedExistingSecret = editingItem?.maskedSecret,
                        isBusy = isBusy,
                        onSave = { definition, secret ->
                            onSaveTool(definition, secret) {
                                showForm = false
                                editingToolId = null
                            }
                        },
                        onClearExistingSecret = {
                            editingItem?.definition?.id?.let(onClearSecret)
                        },
                        onCancel = {
                            showForm = false
                            editingToolId = null
                        },
                    )

                    else -> Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Author Custom Tools",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Create typed Termux Shell scripts or HTTPS REST webhooks, run inline tests, or share definitions via secret-stripped JSON bundles.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FilledTonalButton(onClick = openNewForm) {
                                Icon(Icons.Outlined.Add, contentDescription = null)
                                Text(" New Custom Tool")
                            }
                        }
                    }
                }
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CustomToolsHeaderActions(
                onNewToolClick = openNewForm,
                onImportExportClick = toggleBundlePanel,
            )
            if (showBundlePanel) {
                CustomBundleImportExportPanel(
                    exportedBundleJson = exportedBundleJson,
                    isBusy = isBusy,
                    onExport = onExportJson,
                    onImport = { raw ->
                        onImportJson(raw) {}
                    },
                    onClose = {
                        onClearExported()
                        showBundlePanel = false
                    },
                )
            }
            if (showForm) {
                CustomToolForm(
                    initialDefinition = editingItem?.definition,
                    hasExistingSecret = editingItem?.hasSecret == true,
                    maskedExistingSecret = editingItem?.maskedSecret,
                    isBusy = isBusy,
                    onSave = { definition, secret ->
                        onSaveTool(definition, secret) {
                            showForm = false
                            editingToolId = null
                        }
                    },
                    onClearExistingSecret = {
                        editingItem?.definition?.id?.let(onClearSecret)
                    },
                    onCancel = {
                        showForm = false
                        editingToolId = null
                    },
                )
            }
            CustomToolsListContent(
                tools = tools,
                onToggleEnabled = onToggleEnabled,
                onSetTrustedReadOnly = onSetTrustedReadOnly,
                onTestRun = onTestRun,
                onEdit = openEditForm,
                onDelete = onDeleteTool,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomToolsHeaderActions(
    onNewToolClick: () -> Unit,
    onImportExportClick: () -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FilledTonalButton(
            onClick = onNewToolClick,
            modifier = Modifier.testTag("custom_add_tool_button"),
        ) {
            Icon(Icons.Outlined.Add, contentDescription = null)
            Text(" New Custom Tool")
        }
        OutlinedButton(
            onClick = onImportExportClick,
            modifier = Modifier.testTag("custom_import_export_button"),
        ) {
            Text("Import / Export JSON")
        }
    }
}

@Composable
private fun CustomToolsListContent(
    tools: List<CustomToolUiItem>,
    onToggleEnabled: (String, Boolean) -> Unit,
    onSetTrustedReadOnly: (String, Boolean) -> Unit,
    onTestRun: (String, JsonObject) -> Unit,
    onEdit: (CustomToolDefinition) -> Unit,
    onDelete: (String) -> Unit,
) {
    if (tools.isEmpty()) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Text(
                text = "No custom tools defined yet. Tap \"New Custom Tool\" or \"Import / Export JSON\" to get started.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(14.dp),
            )
        }
        return
    }

    tools.forEach { item ->
        CustomToolCard(
            item = item,
            onToggleEnabled = { enabled -> onToggleEnabled(item.definition.id, enabled) },
            onSetTrustedReadOnly = { trusted -> onSetTrustedReadOnly(item.definition.id, trusted) },
            onTestRun = { args -> onTestRun(item.definition.id, args) },
            onEdit = { onEdit(item.definition) },
            onDelete = { onDelete(item.definition.id) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomToolCard(
    item: CustomToolUiItem,
    onToggleEnabled: (Boolean) -> Unit,
    onSetTrustedReadOnly: (Boolean) -> Unit,
    onTestRun: (JsonObject) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val def = item.definition
    val testArgInputs = remember(def.id, def.parameters) {
        mutableStateMapOf<String, String>().apply {
            for (param in def.parameters) {
                put(param.name, param.defaultValue.orEmpty())
            }
        }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("custom_tool_card_${def.id}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = def.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = item.qualifiedName,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = def.enabled,
                    onCheckedChange = onToggleEnabled,
                    modifier = Modifier.testTag("custom_tool_enable_switch_${def.id}"),
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val backendLabel = when (val backend = def.backend) {
                    is CustomToolBackend.TermuxShell -> "Termux Shell"
                    is CustomToolBackend.HttpsWebhook -> "HTTPS Webhook (${backend.method.name})"
                }
                StatusPill(
                    text = backendLabel,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                StatusPill(
                    text = "${def.parameters.size} param(s)",
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (item.hasSecret) {
                    StatusPill(
                        text = "Secret: ${item.maskedSecret ?: "stored"}",
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }

            if (def.description.isNotBlank()) {
                Text(
                    text = def.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Trust as Read-Only",
                    style = MaterialTheme.typography.labelMedium,
                )
                Switch(
                    checked = def.trustedReadOnly,
                    onCheckedChange = onSetTrustedReadOnly,
                    modifier = Modifier.testTag("custom_tool_trust_switch_${def.id}"),
                )
            }

            if (def.parameters.isNotEmpty()) {
                HorizontalDivider()
                Text(
                    text = "Inline Test Arguments",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                def.parameters.forEach { param ->
                    OutlinedTextField(
                        value = testArgInputs[param.name].orEmpty(),
                        onValueChange = { testArgInputs[param.name] = it },
                        label = {
                            val reqSuffix = if (param.required && param.defaultValue == null) " *" else ""
                            Text("${param.name} (${param.type.name})$reqSuffix")
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("custom_tool_test_arg_${def.id}_${param.name}"),
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilledTonalButton(
                    onClick = {
                        onTestRun(buildCustomToolTestArguments(def.parameters, testArgInputs))
                    },
                    enabled = !item.isTesting,
                    modifier = Modifier.testTag("custom_tool_test_button_${def.id}"),
                ) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = null)
                    Text(if (item.isTesting) " Running..." else " Test Run")
                }
                OutlinedButton(
                    onClick = onEdit,
                    modifier = Modifier.testTag("custom_tool_edit_button_${def.id}"),
                ) {
                    Icon(Icons.Outlined.Edit, contentDescription = null)
                    Text(" Edit")
                }
                OutlinedButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("custom_tool_delete_button_${def.id}"),
                ) {
                    Icon(Icons.Outlined.Delete, contentDescription = null)
                    Text(" Delete")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomToolForm(
    initialDefinition: CustomToolDefinition?,
    hasExistingSecret: Boolean,
    maskedExistingSecret: String?,
    isBusy: Boolean,
    onSave: (CustomToolDefinition, String?) -> Unit,
    onClearExistingSecret: () -> Unit,
    onCancel: () -> Unit,
) {
    var name by remember(initialDefinition?.id) { mutableStateOf(initialDefinition?.name.orEmpty()) }
    var description by remember(initialDefinition?.id) { mutableStateOf(initialDefinition?.description.orEmpty()) }
    var backendKind by remember(initialDefinition?.id) {
        mutableStateOf(
            when (initialDefinition?.backend) {
                is CustomToolBackend.HttpsWebhook -> CustomBackendKind.HTTPS_WEBHOOK
                is CustomToolBackend.TermuxShell, null -> CustomBackendKind.TERMUX_SHELL
            },
        )
    }

    var params by remember(initialDefinition?.id) {
        mutableStateOf<List<EditableCustomParam>>(
            initialDefinition?.parameters?.map { param ->
                EditableCustomParam(
                    name = param.name,
                    type = param.type,
                    description = param.description,
                    required = param.required,
                    defaultValue = param.defaultValue.orEmpty(),
                    enumValuesCsv = param.enumValues.joinToString(", "),
                )
            } ?: emptyList(),
        )
    }

    val initialShell = initialDefinition?.backend as? CustomToolBackend.TermuxShell
    var executable by remember(initialDefinition?.id) { mutableStateOf(initialShell?.executable.orEmpty()) }
    var argsLines by remember(initialDefinition?.id) {
        mutableStateOf(initialShell?.argsTemplate?.joinToString("\n").orEmpty())
    }
    var workingDir by remember(initialDefinition?.id) { mutableStateOf(initialShell?.workingDir ?: ".") }

    val initialWebhook = initialDefinition?.backend as? CustomToolBackend.HttpsWebhook
    var urlTemplate by remember(initialDefinition?.id) { mutableStateOf(initialWebhook?.urlTemplate.orEmpty()) }
    var httpMethod by remember(initialDefinition?.id) {
        mutableStateOf(initialWebhook?.method ?: CustomHttpMethod.GET)
    }
    var headersLines by remember(initialDefinition?.id) {
        mutableStateOf(
            initialWebhook?.headers?.entries?.joinToString("\n") { (k, v) -> "$k: $v" }.orEmpty(),
        )
    }
    var authHeaderName by remember(initialDefinition?.id) {
        mutableStateOf(initialWebhook?.authHeaderName.orEmpty())
    }
    var authHeaderPrefix by remember(initialDefinition?.id) {
        mutableStateOf(initialWebhook?.authHeaderPrefix ?: "Bearer ")
    }
    var authSecretInput by remember(initialDefinition?.id) { mutableStateOf("") }
    var bodyTemplateJson by remember(initialDefinition?.id) {
        mutableStateOf(initialWebhook?.bodyTemplateJson.orEmpty())
    }
    var timeoutText by remember(initialDefinition?.id) {
        val defaultTimeout = initialShell?.timeoutSec ?: initialWebhook?.timeoutSec ?: 20
        mutableStateOf(defaultTimeout.toString())
    }
    var maxResponseCharsText by remember(initialDefinition?.id) {
        mutableStateOf((initialWebhook?.maxResponseChars ?: 4000).toString())
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("custom_tool_form"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (initialDefinition == null) "New Custom Tool" else "Edit Custom Tool",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Tool Name") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("custom_form_name_input"),
            )

            OutlinedTextField(
                value = description,
                onValueChange = { description = it },
                label = { Text("Description") },
                minLines = 2,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("custom_form_description_input"),
            )

            Text("Backend", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FilterChip(
                    selected = backendKind == CustomBackendKind.TERMUX_SHELL,
                    onClick = { backendKind = CustomBackendKind.TERMUX_SHELL },
                    label = { Text(CustomBackendKind.TERMUX_SHELL.label) },
                    modifier = Modifier.testTag("custom_backend_termux_chip"),
                )
                FilterChip(
                    selected = backendKind == CustomBackendKind.HTTPS_WEBHOOK,
                    onClick = { backendKind = CustomBackendKind.HTTPS_WEBHOOK },
                    label = { Text(CustomBackendKind.HTTPS_WEBHOOK.label) },
                    modifier = Modifier.testTag("custom_backend_webhook_chip"),
                )
            }

            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Parameters (${params.size})", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                OutlinedButton(
                    onClick = { params = params + EditableCustomParam() },
                    modifier = Modifier.testTag("custom_form_add_param_button"),
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null)
                    Text(" Add Parameter")
                }
            }

            params.forEachIndexed { index, param ->
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_param_row_$index"),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Parameter #${index + 1}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                            IconButton(
                                onClick = {
                                    params = params.toMutableList().apply { removeAt(index) }
                                },
                                modifier = Modifier.testTag("custom_param_remove_$index"),
                            ) {
                                Icon(Icons.Outlined.Delete, contentDescription = "Remove Parameter")
                            }
                        }

                        OutlinedTextField(
                            value = param.name,
                            onValueChange = { updated ->
                                params = params.toMutableList().apply { set(index, param.copy(name = updated)) }
                            },
                            label = { Text("Param Name") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("custom_param_name_$index"),
                        )

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            CustomToolParamType.entries.forEach { pType ->
                                FilterChip(
                                    selected = param.type == pType,
                                    onClick = {
                                        params = params.toMutableList().apply { set(index, param.copy(type = pType)) }
                                    },
                                    label = { Text(pType.name) },
                                    modifier = Modifier.testTag("custom_param_type_${index}_${pType.name}"),
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Required", style = MaterialTheme.typography.labelMedium)
                            Switch(
                                checked = param.required,
                                onCheckedChange = { req ->
                                    params = params.toMutableList().apply { set(index, param.copy(required = req)) }
                                },
                                modifier = Modifier.testTag("custom_param_required_$index"),
                            )
                        }

                        OutlinedTextField(
                            value = param.defaultValue,
                            onValueChange = { updated ->
                                params = params.toMutableList().apply { set(index, param.copy(defaultValue = updated)) }
                            },
                            label = { Text("Default Value (optional)") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("custom_param_default_$index"),
                        )

                        OutlinedTextField(
                            value = param.enumValuesCsv,
                            onValueChange = { updated ->
                                params = params.toMutableList().apply { set(index, param.copy(enumValuesCsv = updated)) }
                            },
                            label = { Text("Enum Values (comma-separated, optional)") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("custom_param_enum_$index"),
                        )

                        OutlinedTextField(
                            value = param.description,
                            onValueChange = { updated ->
                                params = params.toMutableList().apply { set(index, param.copy(description = updated)) }
                            },
                            label = { Text("Parameter Description (optional)") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("custom_param_desc_$index"),
                        )
                    }
                }
            }

            HorizontalDivider()
            if (backendKind == CustomBackendKind.TERMUX_SHELL) {
                OutlinedTextField(
                    value = executable,
                    onValueChange = { executable = it },
                    label = { Text("Executable (e.g. git, rg, python3)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_form_executable_input"),
                )
                OutlinedTextField(
                    value = argsLines,
                    onValueChange = { argsLines = it },
                    label = { Text("Args Template (one per line, supports {{param}})") },
                    minLines = 2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_form_args_input"),
                )
                OutlinedTextField(
                    value = workingDir,
                    onValueChange = { workingDir = it },
                    label = { Text("Working Dir") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_form_workdir_input"),
                )
            } else {
                OutlinedTextField(
                    value = urlTemplate,
                    onValueChange = { urlTemplate = it },
                    label = { Text("HTTPS URL Template (static host, {{param}} in path/query)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_form_url_input"),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CustomHttpMethod.entries.forEach { method ->
                        FilterChip(
                            selected = httpMethod == method,
                            onClick = { httpMethod = method },
                            label = { Text(method.name) },
                            modifier = Modifier.testTag("custom_http_method_${method.name}"),
                        )
                    }
                }
                OutlinedTextField(
                    value = headersLines,
                    onValueChange = { headersLines = it },
                    label = { Text("Headers (Key: Value per line, optional)") },
                    minLines = 2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_form_headers_input"),
                )
                OutlinedTextField(
                    value = authHeaderName,
                    onValueChange = { authHeaderName = it },
                    label = { Text("Auth Header Name (optional, e.g. Authorization)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_form_auth_header_input"),
                )
                OutlinedTextField(
                    value = authHeaderPrefix,
                    onValueChange = { authHeaderPrefix = it },
                    label = { Text("Auth Header Prefix") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_form_auth_prefix_input"),
                )
                OutlinedTextField(
                    value = authSecretInput,
                    onValueChange = { authSecretInput = it },
                    label = {
                        Text(
                            if (hasExistingSecret) {
                                "Keystore Auth Secret (stored: ${maskedExistingSecret ?: "••••"})"
                            } else {
                                "Keystore Auth Secret (optional)"
                            },
                        )
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_form_auth_secret_input"),
                )
                if (initialDefinition != null && hasExistingSecret) {
                    TextButton(
                        onClick = onClearExistingSecret,
                        modifier = Modifier.testTag("custom_form_clear_secret_button"),
                    ) {
                        Text("Clear Stored Secret")
                    }
                }
                OutlinedTextField(
                    value = bodyTemplateJson,
                    onValueChange = { bodyTemplateJson = it },
                    label = { Text("JSON Body Template (optional)") },
                    minLines = 2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_form_body_input"),
                )
                OutlinedTextField(
                    value = maxResponseCharsText,
                    onValueChange = { maxResponseCharsText = it },
                    label = { Text("Max Response Chars") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_form_max_chars_input"),
                )
            }

            OutlinedTextField(
                value = timeoutText,
                onValueChange = { timeoutText = it },
                label = { Text("Timeout (seconds, 1..300)") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("custom_form_timeout_input"),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.testTag("custom_form_cancel_button"),
                ) {
                    Text("Cancel")
                }
                Button(
                    enabled = !isBusy,
                    onClick = {
                        val builtParams = params.map { p ->
                            CustomToolParameter(
                                name = p.name.trim(),
                                type = p.type,
                                description = p.description.trim(),
                                required = p.required,
                                defaultValue = p.defaultValue.takeIf { it.isNotEmpty() },
                                enumValues = p.enumValuesCsv
                                    .split(',')
                                    .map { it.trim() }
                                    .filter { it.isNotEmpty() },
                            )
                        }
                        val timeoutSec = timeoutText.trim().toIntOrNull() ?: -1
                        val backend = when (backendKind) {
                            CustomBackendKind.TERMUX_SHELL -> CustomToolBackend.TermuxShell(
                                executable = executable,
                                argsTemplate = argsLines.lines().map { it.trimEnd() }.filter { it.isNotEmpty() },
                                workingDir = workingDir.ifBlank { "." },
                                timeoutSec = timeoutSec,
                            )

                            CustomBackendKind.HTTPS_WEBHOOK -> CustomToolBackend.HttpsWebhook(
                                urlTemplate = urlTemplate,
                                method = httpMethod,
                                headers = parseHeadersMap(headersLines),
                                authHeaderName = authHeaderName.trim().takeIf { it.isNotEmpty() },
                                authHeaderPrefix = authHeaderPrefix,
                                bodyTemplateJson = bodyTemplateJson.takeIf { it.isNotBlank() },
                                timeoutSec = timeoutSec,
                                maxResponseChars = maxResponseCharsText.trim().toIntOrNull() ?: -1,
                            )
                        }
                        val definition = CustomToolDefinition(
                            id = initialDefinition?.id.orEmpty(),
                            name = name,
                            description = description,
                            enabled = initialDefinition?.enabled ?: true,
                            trustedReadOnly = initialDefinition?.trustedReadOnly ?: false,
                            parameters = builtParams,
                            backend = backend,
                        )
                        onSave(
                            definition,
                            if (backendKind == CustomBackendKind.HTTPS_WEBHOOK) {
                                authSecretInput.takeIf { it.isNotEmpty() }
                            } else {
                                null
                            },
                        )
                    },
                    modifier = Modifier.testTag("custom_form_save_button"),
                ) {
                    Text("Save Custom Tool")
                }
            }
        }
    }
}

@Composable
private fun CustomBundleImportExportPanel(
    exportedBundleJson: String?,
    isBusy: Boolean,
    onExport: () -> Unit,
    onImport: (String) -> Unit,
    onClose: () -> Unit,
) {
    val platformUiActions = LocalPlatformUiActions.current
    var importJsonInput by rememberSaveable { mutableStateOf("") }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("custom_bundle_panel"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Import / Export Custom Tools JSON",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                TextButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("custom_bundle_close_button"),
                ) {
                    Text("Close")
                }
            }

            Text(
                text = "Exports strip all auth headers/secrets. Imported tools always reset Trust as Read-Only to off.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = onExport,
                    modifier = Modifier.testTag("custom_export_json_button"),
                ) {
                    Text("Export JSON")
                }
                if (exportedBundleJson != null) {
                    OutlinedButton(
                        onClick = {
                            platformUiActions.copyToClipboard("CinchRT Custom Tools JSON", exportedBundleJson)
                        },
                    ) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = null)
                        Text(" Copy")
                    }
                }
            }

            if (exportedBundleJson != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 160.dp)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(8.dp),
                    ) {
                        Text(
                            text = exportedBundleJson,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.testTag("custom_exported_json_text"),
                        )
                    }
                }
            }

            HorizontalDivider()

            OutlinedTextField(
                value = importJsonInput,
                onValueChange = { importJsonInput = it },
                label = { Text("Paste Custom Tool Bundle JSON") },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("custom_import_json_input"),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Button(
                    enabled = !isBusy,
                    onClick = { onImport(importJsonInput) },
                    modifier = Modifier.testTag("custom_import_json_button"),
                ) {
                    Text("Import Bundle")
                }
            }
        }
    }
}

@Composable
private fun StatusPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = containerColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun riskTierContainerColor(tier: ToolRiskTier): Color = when (tier) {
    ToolRiskTier.READ_ONLY,
    ToolRiskTier.NETWORK_READ -> MaterialTheme.colorScheme.primaryContainer

    ToolRiskTier.NETWORK_FETCH,
    ToolRiskTier.MUTATING_FILE,
    ToolRiskTier.MCP_EXTERNAL,
    ToolRiskTier.CUSTOM_TOOL -> MaterialTheme.colorScheme.tertiaryContainer

    ToolRiskTier.SHELL_EXEC -> MaterialTheme.colorScheme.errorContainer
}

@Composable
private fun riskTierContentColor(tier: ToolRiskTier): Color = when (tier) {
    ToolRiskTier.READ_ONLY,
    ToolRiskTier.NETWORK_READ -> MaterialTheme.colorScheme.onPrimaryContainer

    ToolRiskTier.NETWORK_FETCH,
    ToolRiskTier.MUTATING_FILE,
    ToolRiskTier.MCP_EXTERNAL,
    ToolRiskTier.CUSTOM_TOOL -> MaterialTheme.colorScheme.onTertiaryContainer

    ToolRiskTier.SHELL_EXEC -> MaterialTheme.colorScheme.onErrorContainer
}

private fun parseHeadersMap(headersLines: String): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    for (rawLine in headersLines.lines()) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        val colonIdx = line.indexOf(':')
        if (colonIdx <= 0) {
            result[line] = ""
        } else {
            val key = line.substring(0, colonIdx).trim()
            val value = line.substring(colonIdx + 1).trim()
            result[key] = value
        }
    }
    return result
}

private fun buildCustomToolTestArguments(
    parameters: List<CustomToolParameter>,
    inputs: Map<String, String>,
): JsonObject = buildJsonObject {
    for (param in parameters) {
        val raw = inputs[param.name].orEmpty()
        if (raw.isEmpty() && (!param.required || param.defaultValue != null)) {
            continue
        }
        val primitive: JsonPrimitive = when (param.type) {
            CustomToolParamType.STRING -> JsonPrimitive(raw)
            CustomToolParamType.INTEGER -> raw.trim().toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(raw)
            CustomToolParamType.NUMBER -> raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.let { JsonPrimitive(it) }
                ?: JsonPrimitive(raw)
            CustomToolParamType.BOOLEAN -> when (raw.trim().lowercase()) {
                "true" -> JsonPrimitive(true)
                "false" -> JsonPrimitive(false)
                else -> JsonPrimitive(raw)
            }
        }
        put(param.name, primitive)
    }
}
