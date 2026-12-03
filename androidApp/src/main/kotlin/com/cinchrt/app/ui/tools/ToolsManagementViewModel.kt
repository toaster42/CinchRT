package com.cinchrt.app.ui.tools

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cinchrt.app.mcp.McpServersRepository
import com.cinchrt.app.tools.CustomToolsRepository
import com.cinchrt.app.tools.DynamicToolRegistryManager
import com.cinchrt.app.tools.ToolSecretIds
import com.cinchrt.app.tools.ToolSecretStore
import com.cinchrt.shared.agent.HitlPolicy
import com.cinchrt.shared.agent.ToolRiskTier
import com.cinchrt.shared.customtools.CustomShellExecutor
import com.cinchrt.shared.customtools.CustomToolAdapter
import com.cinchrt.shared.customtools.CustomToolBackend
import com.cinchrt.shared.customtools.CustomToolBundleCodec
import com.cinchrt.shared.customtools.CustomToolDefinition
import com.cinchrt.shared.customtools.CustomToolNaming
import com.cinchrt.shared.customtools.CustomToolParameterValidator
import com.cinchrt.shared.customtools.CustomWebhookExecutor
import com.cinchrt.shared.customtools.HttpsWebhookRequestRenderer
import com.cinchrt.shared.customtools.TermuxShellCommandRenderer
import com.cinchrt.shared.mcp.McpClientTransport
import com.cinchrt.shared.mcp.McpEndpointValidator
import com.cinchrt.shared.mcp.McpErrorCodes
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpToolNaming
import com.cinchrt.shared.mcp.McpToolPolicy
import com.cinchrt.shared.mcp.McpTransportException
import com.cinchrt.shared.mcp.McpTransportType
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.web.NetworkConnectivityProvider
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.UUID

/**
 * UI representation of a built-in CinchRT [AgentTool] with its HITL risk tier.
 */
data class BuiltInToolUiItem(
    val name: String,
    val description: String,
    val parameterSchemaSummary: String?,
    val riskTier: ToolRiskTier,
    val requiresNetwork: Boolean,
)

/**
 * UI representation of a configured MCP server paired with Keystore secret metadata.
 */
data class McpServerUiItem(
    val config: McpServerConfig,
    val hasSecret: Boolean,
    val maskedSecret: String?,
    val isTesting: Boolean,
)

/**
 * UI representation of a user-defined Custom Tool paired with its registry name and secret metadata.
 */
data class CustomToolUiItem(
    val definition: CustomToolDefinition,
    val qualifiedName: String,
    val hasSecret: Boolean,
    val maskedSecret: String?,
    val isTesting: Boolean,
)

/**
 * Outcome summary from an MCP "Test & Refresh" or Custom Tool "Test Run" action.
 */
data class ToolTestResultUi(
    val title: String,
    val success: Boolean,
    val output: String,
    val errorCode: String? = null,
)

/**
 * Immutable UI state backing [ToolsManagementModal].
 */
data class ToolsManagementUiState(
    val builtInTools: List<BuiltInToolUiItem> = emptyList(),
    val mcpServers: List<McpServerUiItem> = emptyList(),
    val customTools: List<CustomToolUiItem> = emptyList(),
    val activeExternalToolCount: Int = 0,
    val isOnline: Boolean = true,
    val testingMcpServerId: String? = null,
    val testingCustomToolId: String? = null,
    val isBusy: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val lastTestResult: ToolTestResultUi? = null,
    val exportedBundleJson: String? = null,
)

private data class ToolsManagementLocalState(
    val isOnline: Boolean = true,
    val testingMcpServerId: String? = null,
    val testingCustomToolId: String? = null,
    val isBusy: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val lastTestResult: ToolTestResultUi? = null,
    val exportedBundleJson: String? = null,
)

/**
 * ViewModel managing Built-in tool inspection, MCP server configuration/discovery/policies,
 * Custom Tool authoring/test execution/JSON bundle import-export, and Keystore-backed secrets.
 */
class ToolsManagementViewModel(
    builtInTools: List<AgentTool>,
    private val mcpServersRepository: McpServersRepository,
    private val customToolsRepository: CustomToolsRepository,
    private val mcpTransport: McpClientTransport,
    private val toolSecretStore: ToolSecretStore,
    private val customShellExecutor: CustomShellExecutor,
    private val customWebhookExecutor: CustomWebhookExecutor,
    private val connectivityProvider: NetworkConnectivityProvider,
    dynamicToolRegistryManager: DynamicToolRegistryManager,
) : ViewModel() {

    private val builtInItems: List<BuiltInToolUiItem> = builtInTools.map { tool ->
        BuiltInToolUiItem(
            name = tool.name,
            description = tool.description,
            parameterSchemaSummary = tool.parameterSchemaSummary,
            riskTier = HitlPolicy.riskTierFor(tool, tool.name),
            requiresNetwork = tool.requiresNetwork,
        )
    }

    private val localState = MutableStateFlow(
        ToolsManagementLocalState(
            isOnline = safeIsOnline(),
        ),
    )
    private val secretVersion = MutableStateFlow(0)

    val uiState: StateFlow<ToolsManagementUiState> = combine(
        mcpServersRepository.servers,
        customToolsRepository.tools,
        dynamicToolRegistryManager.activeExternalToolCount,
        localState,
        secretVersion,
    ) { servers, customTools, activeExternalCount, local, _ ->
        val mcpItems = servers.map { server ->
            val secretId = ToolSecretIds.mcpServer(server.id)
            McpServerUiItem(
                config = server,
                hasSecret = safeHasSecret(secretId),
                maskedSecret = safeMaskedSecret(secretId),
                isTesting = local.testingMcpServerId == server.id,
            )
        }
        val qualifiedNames = CustomToolNaming.assignQualifiedNames(customTools)
        val customItems = customTools.map { definition ->
            val secretId = ToolSecretIds.customTool(definition.id)
            CustomToolUiItem(
                definition = definition,
                qualifiedName = qualifiedNames[definition.id]
                    ?: CustomToolNaming.qualifiedName(CustomToolNaming.sanitizeToolSlug(definition.name)),
                hasSecret = safeHasSecret(secretId),
                maskedSecret = safeMaskedSecret(secretId),
                isTesting = local.testingCustomToolId == definition.id,
            )
        }

        ToolsManagementUiState(
            builtInTools = builtInItems,
            mcpServers = mcpItems,
            customTools = customItems,
            activeExternalToolCount = activeExternalCount,
            isOnline = local.isOnline,
            testingMcpServerId = local.testingMcpServerId,
            testingCustomToolId = local.testingCustomToolId,
            isBusy = local.isBusy,
            statusMessage = local.statusMessage,
            errorMessage = local.errorMessage,
            lastTestResult = local.lastTestResult,
            exportedBundleJson = local.exportedBundleJson,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = ToolsManagementUiState(
            builtInTools = builtInItems,
            activeExternalToolCount = dynamicToolRegistryManager.activeExternalToolCount.value,
            isOnline = safeIsOnline(),
        ),
    )

    fun refreshConnectivity() {
        localState.update { it.copy(isOnline = safeIsOnline()) }
    }

    fun clearMessages() {
        localState.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    fun clearTestResult() {
        localState.update { it.copy(lastTestResult = null) }
    }

    fun clearExportedBundle() {
        localState.update { it.copy(exportedBundleJson = null) }
    }

    fun saveMcpServer(
        config: McpServerConfig,
        authSecretInput: String? = null,
        onSaved: () -> Unit = {},
    ) {
        viewModelScope.launch {
            localState.update { it.copy(isBusy = true, statusMessage = null, errorMessage = null) }
            try {
                val normalizedConfig = validateAndNormalizeMcpServer(config)
                val secretId = ToolSecretIds.mcpServer(normalizedConfig.id)
                if (!authSecretInput.isNullOrEmpty()) {
                    require(authSecretInput.isNotBlank()) {
                        INVALID_SECRET_MESSAGE
                    }
                    toolSecretStore.saveSecret(secretId, authSecretInput)
                    bumpSecretVersion()
                }
                mcpServersRepository.upsert(normalizedConfig)
                localState.update {
                    it.copy(
                        isBusy = false,
                        isOnline = safeIsOnline(),
                        statusMessage = "Saved MCP server '${normalizedConfig.name}'.",
                        errorMessage = null,
                    )
                }
                onSaved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isRecoverableMutationException(e)) throw e
                val safeMessage = sanitizeErrorMessage(
                    error = e,
                    attemptedSecret = authSecretInput,
                    fallback = "Unable to save MCP server configuration.",
                )
                localState.update {
                    it.copy(
                        isBusy = false,
                        isOnline = safeIsOnline(),
                        statusMessage = null,
                        errorMessage = safeMessage,
                    )
                }
            }
        }
    }

    fun clearMcpServerSecret(serverId: String) {
        try {
            toolSecretStore.clearSecret(ToolSecretIds.mcpServer(serverId))
            bumpSecretVersion()
            localState.update {
                it.copy(
                    statusMessage = "Cleared stored MCP server secret.",
                    errorMessage = null,
                )
            }
        } catch (e: Exception) {
            if (!isRecoverableMutationException(e)) throw e
            localState.update {
                it.copy(
                    statusMessage = null,
                    errorMessage = sanitizeErrorMessage(
                        error = e,
                        attemptedSecret = null,
                        fallback = "Unable to clear MCP server secret.",
                    ),
                )
            }
        }
    }

    fun deleteMcpServer(serverId: String) {
        viewModelScope.launch {
            try {
                val removed = mcpServersRepository.remove(serverId)
                runCatching { toolSecretStore.clearSecret(ToolSecretIds.mcpServer(serverId)) }
                bumpSecretVersion()
                localState.update {
                    it.copy(
                        statusMessage = removed?.let { srv -> "Deleted MCP server '${srv.name}'." }
                            ?: "MCP server removed.",
                        errorMessage = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isRecoverableMutationException(e)) throw e
                localState.update {
                    it.copy(
                        statusMessage = null,
                        errorMessage = sanitizeErrorMessage(
                            error = e,
                            attemptedSecret = null,
                            fallback = "Unable to delete MCP server.",
                        ),
                    )
                }
            }
        }
    }

    fun toggleMcpServerEnabled(serverId: String, enabled: Boolean) {
        viewModelScope.launch {
            try {
                mcpServersRepository.setServerEnabled(serverId, enabled)
                localState.update { it.copy(errorMessage = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isRecoverableMutationException(e)) throw e
                localState.update {
                    it.copy(
                        statusMessage = null,
                        errorMessage = sanitizeErrorMessage(
                            error = e,
                            attemptedSecret = null,
                            fallback = "Unable to update MCP server state.",
                        ),
                    )
                }
            }
        }
    }

    fun testAndRefreshMcpServer(serverId: String) {
        viewModelScope.launch {
            val server = mcpServersRepository.getById(serverId)
            if (server == null) {
                localState.update {
                    it.copy(
                        statusMessage = null,
                        errorMessage = "MCP server '$serverId' was not found.",
                    )
                }
                return@launch
            }

            val online = safeIsOnline()
            localState.update {
                it.copy(
                    isOnline = online,
                    testingMcpServerId = serverId,
                    statusMessage = null,
                    errorMessage = null,
                )
            }

            try {
                if (!online && mcpServerRequiresNetwork(server)) {
                    val offlineMsg = "Device is offline; remote MCP server '${server.name}' requires network connectivity."
                    mcpServersRepository.updateSyncError(serverId, offlineMsg)
                    localState.update {
                        it.copy(
                            testingMcpServerId = null,
                            errorMessage = offlineMsg,
                            lastTestResult = ToolTestResultUi(
                                title = "MCP: ${server.name}",
                                success = false,
                                output = offlineMsg,
                                errorCode = McpErrorCodes.OFFLINE,
                            ),
                        )
                    }
                    return@launch
                }

                val result = mcpTransport.listTools(server)
                result.fold(
                    onSuccess = { discoveredTools ->
                        mcpServersRepository.updateSyncResult(serverId, discoveredTools)
                        val namesPreview = discoveredTools.take(8).joinToString(", ") { it.remoteName }
                        val summary = if (discoveredTools.isEmpty()) {
                            "Connected to '${server.name}', but no tools were advertised."
                        } else {
                            val suffix = if (discoveredTools.size > 8) ", ..." else ""
                            "Discovered ${discoveredTools.size} tool(s): $namesPreview$suffix"
                        }
                        localState.update {
                            it.copy(
                                testingMcpServerId = null,
                                statusMessage = "Synced ${discoveredTools.size} tool(s) from '${server.name}'.",
                                errorMessage = null,
                                lastTestResult = ToolTestResultUi(
                                    title = "MCP: ${server.name}",
                                    success = true,
                                    output = summary,
                                ),
                            )
                        }
                    },
                    onFailure = { error ->
                        val safeError = sanitizeErrorMessage(
                            error = error,
                            attemptedSecret = null,
                            fallback = "Failed to query MCP server '${server.name}'.",
                        )
                        mcpServersRepository.updateSyncError(serverId, safeError)
                        localState.update {
                            it.copy(
                                testingMcpServerId = null,
                                statusMessage = null,
                                errorMessage = safeError,
                                lastTestResult = ToolTestResultUi(
                                    title = "MCP: ${server.name}",
                                    success = false,
                                    output = safeError,
                                    errorCode = (error as? McpTransportException)?.errorCode,
                                ),
                            )
                        }
                    },
                )
            } catch (e: CancellationException) {
                localState.update {
                    if (it.testingMcpServerId == serverId) it.copy(testingMcpServerId = null) else it
                }
                throw e
            } catch (e: Exception) {
                if (!isRecoverableMutationException(e)) {
                    localState.update {
                        if (it.testingMcpServerId == serverId) it.copy(testingMcpServerId = null) else it
                    }
                    throw e
                }
                val safeError = sanitizeErrorMessage(
                    error = e,
                    attemptedSecret = null,
                    fallback = "Failed to query MCP server '${server.name}'.",
                )
                runCatching { mcpServersRepository.updateSyncError(serverId, safeError) }
                localState.update {
                    it.copy(
                        testingMcpServerId = null,
                        statusMessage = null,
                        errorMessage = safeError,
                        lastTestResult = ToolTestResultUi(
                            title = "MCP: ${server.name}",
                            success = false,
                            output = safeError,
                            errorCode = (e as? McpTransportException)?.errorCode,
                        ),
                    )
                }
            }
        }
    }

    fun setMcpToolPolicy(
        serverId: String,
        remoteToolName: String,
        enabled: Boolean,
        trustedReadOnly: Boolean,
    ) {
        viewModelScope.launch {
            try {
                mcpServersRepository.setToolPolicy(
                    serverId = serverId,
                    remoteToolName = remoteToolName,
                    policy = McpToolPolicy(
                        enabled = enabled,
                        trustedReadOnly = trustedReadOnly,
                    ),
                )
                localState.update { it.copy(errorMessage = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isRecoverableMutationException(e)) throw e
                localState.update {
                    it.copy(
                        statusMessage = null,
                        errorMessage = sanitizeErrorMessage(
                            error = e,
                            attemptedSecret = null,
                            fallback = "Unable to update MCP tool policy.",
                        ),
                    )
                }
            }
        }
    }

    fun saveCustomTool(
        definition: CustomToolDefinition,
        authSecretInput: String? = null,
        onSaved: () -> Unit = {},
    ) {
        viewModelScope.launch {
            localState.update { it.copy(isBusy = true, statusMessage = null, errorMessage = null) }
            try {
                val normalized = validateAndNormalizeCustomTool(definition)
                val secretId = ToolSecretIds.customTool(normalized.id)
                if (!authSecretInput.isNullOrEmpty()) {
                    require(authSecretInput.isNotBlank()) {
                        INVALID_SECRET_MESSAGE
                    }
                    toolSecretStore.saveSecret(secretId, authSecretInput)
                    bumpSecretVersion()
                }
                customToolsRepository.upsert(normalized)
                localState.update {
                    it.copy(
                        isBusy = false,
                        isOnline = safeIsOnline(),
                        statusMessage = "Saved custom tool '${normalized.name}'.",
                        errorMessage = null,
                    )
                }
                onSaved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isRecoverableMutationException(e)) throw e
                val safeMessage = sanitizeErrorMessage(
                    error = e,
                    attemptedSecret = authSecretInput,
                    fallback = "Unable to save custom tool definition.",
                )
                localState.update {
                    it.copy(
                        isBusy = false,
                        isOnline = safeIsOnline(),
                        statusMessage = null,
                        errorMessage = safeMessage,
                    )
                }
            }
        }
    }

    fun clearCustomToolSecret(toolId: String) {
        try {
            toolSecretStore.clearSecret(ToolSecretIds.customTool(toolId))
            bumpSecretVersion()
            localState.update {
                it.copy(
                    statusMessage = "Cleared stored custom tool secret.",
                    errorMessage = null,
                )
            }
        } catch (e: Exception) {
            if (!isRecoverableMutationException(e)) throw e
            localState.update {
                it.copy(
                    statusMessage = null,
                    errorMessage = sanitizeErrorMessage(
                        error = e,
                        attemptedSecret = null,
                        fallback = "Unable to clear custom tool secret.",
                    ),
                )
            }
        }
    }

    fun deleteCustomTool(toolId: String) {
        viewModelScope.launch {
            try {
                val removed = customToolsRepository.remove(toolId)
                runCatching { toolSecretStore.clearSecret(ToolSecretIds.customTool(toolId)) }
                bumpSecretVersion()
                localState.update {
                    it.copy(
                        statusMessage = removed?.let { tool -> "Deleted custom tool '${tool.name}'." }
                            ?: "Custom tool removed.",
                        errorMessage = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isRecoverableMutationException(e)) throw e
                localState.update {
                    it.copy(
                        statusMessage = null,
                        errorMessage = sanitizeErrorMessage(
                            error = e,
                            attemptedSecret = null,
                            fallback = "Unable to delete custom tool.",
                        ),
                    )
                }
            }
        }
    }

    fun toggleCustomToolEnabled(toolId: String, enabled: Boolean) {
        viewModelScope.launch {
            try {
                customToolsRepository.setEnabled(toolId, enabled)
                localState.update { it.copy(errorMessage = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isRecoverableMutationException(e)) throw e
                localState.update {
                    it.copy(
                        statusMessage = null,
                        errorMessage = sanitizeErrorMessage(
                            error = e,
                            attemptedSecret = null,
                            fallback = "Unable to update custom tool state.",
                        ),
                    )
                }
            }
        }
    }

    fun setCustomToolTrustedReadOnly(toolId: String, trusted: Boolean) {
        viewModelScope.launch {
            try {
                customToolsRepository.setTrustedReadOnly(toolId, trusted)
                localState.update { it.copy(errorMessage = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isRecoverableMutationException(e)) throw e
                localState.update {
                    it.copy(
                        statusMessage = null,
                        errorMessage = sanitizeErrorMessage(
                            error = e,
                            attemptedSecret = null,
                            fallback = "Unable to update custom tool trust policy.",
                        ),
                    )
                }
            }
        }
    }

    fun testRunCustomTool(
        toolId: String,
        arguments: JsonObject = JsonObject(emptyMap()),
    ) {
        viewModelScope.launch {
            val definition = customToolsRepository.getById(toolId)
            if (definition == null) {
                localState.update {
                    it.copy(
                        statusMessage = null,
                        errorMessage = "Custom tool '$toolId' was not found.",
                    )
                }
                return@launch
            }

            localState.update {
                it.copy(
                    isOnline = safeIsOnline(),
                    testingCustomToolId = toolId,
                    statusMessage = null,
                    errorMessage = null,
                )
            }

            try {
                val qualifiedNames = CustomToolNaming.assignQualifiedNames(customToolsRepository.tools.value)
                val qualifiedName = qualifiedNames[definition.id]
                    ?: CustomToolNaming.qualifiedName(CustomToolNaming.sanitizeToolSlug(definition.name))
                val adapter = CustomToolAdapter(
                    definition = definition,
                    name = qualifiedName,
                    shellExecutor = customShellExecutor,
                    webhookExecutor = customWebhookExecutor,
                    connectivityProvider = connectivityProvider,
                )
                val execResult = adapter.execute(arguments)
                val safeOutput = safeRedact(execResult.output).ifBlank {
                    if (execResult.success) "(empty output)" else "Custom tool test failed."
                }
                localState.update {
                    it.copy(
                        testingCustomToolId = null,
                        statusMessage = if (execResult.success) {
                            "Custom tool '${definition.name}' test run succeeded."
                        } else {
                            null
                        },
                        errorMessage = if (execResult.success) null else safeOutput,
                        lastTestResult = ToolTestResultUi(
                            title = "Custom: ${definition.name}",
                            success = execResult.success,
                            output = safeOutput,
                            errorCode = execResult.errorCode,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                localState.update {
                    if (it.testingCustomToolId == toolId) it.copy(testingCustomToolId = null) else it
                }
                throw e
            } catch (e: Exception) {
                if (!isRecoverableMutationException(e)) {
                    localState.update {
                        if (it.testingCustomToolId == toolId) it.copy(testingCustomToolId = null) else it
                    }
                    throw e
                }
                val safeError = sanitizeErrorMessage(
                    error = e,
                    attemptedSecret = null,
                    fallback = "Custom tool '${definition.name}' test run failed.",
                )
                localState.update {
                    it.copy(
                        testingCustomToolId = null,
                        statusMessage = null,
                        errorMessage = safeError,
                        lastTestResult = ToolTestResultUi(
                            title = "Custom: ${definition.name}",
                            success = false,
                            output = safeError,
                        ),
                    )
                }
            }
        }
    }

    fun exportCustomToolsJson() {
        try {
            val tools = customToolsRepository.tools.value
            val json = CustomToolBundleCodec.exportJson(tools)
            localState.update {
                it.copy(
                    exportedBundleJson = json,
                    statusMessage = "Exported ${tools.size} custom tool(s) as JSON (secrets excluded).",
                    errorMessage = null,
                )
            }
        } catch (e: Exception) {
            if (!isRecoverableMutationException(e)) throw e
            localState.update {
                it.copy(
                    statusMessage = null,
                    errorMessage = sanitizeErrorMessage(
                        error = e,
                        attemptedSecret = null,
                        fallback = "Unable to export custom tools bundle.",
                    ),
                )
            }
        }
    }

    fun importCustomToolsJson(rawJson: String, onImported: () -> Unit = {}) {
        viewModelScope.launch {
            localState.update { it.copy(isBusy = true, statusMessage = null, errorMessage = null) }
            try {
                val imported = CustomToolBundleCodec.importJson(rawJson).getOrThrow()
                customToolsRepository.importTools(imported)
                localState.update {
                    it.copy(
                        isBusy = false,
                        statusMessage = "Imported ${imported.size} custom tool(s) (Trust as Read-Only reset to off).",
                        errorMessage = null,
                    )
                }
                onImported()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isRecoverableMutationException(e)) throw e
                localState.update {
                    it.copy(
                        isBusy = false,
                        statusMessage = null,
                        errorMessage = sanitizeErrorMessage(
                            error = e,
                            attemptedSecret = null,
                            fallback = "Unable to import custom tools JSON bundle.",
                        ),
                    )
                }
            }
        }
    }

    private fun validateAndNormalizeMcpServer(config: McpServerConfig): McpServerConfig {
        val trimmedName = config.name.trim()
        require(trimmedName.isNotEmpty()) { "MCP server name must not be blank." }
        require(config.timeoutSec in MIN_TIMEOUT_SEC..MAX_TIMEOUT_SEC) {
            "Timeout must be between $MIN_TIMEOUT_SEC and $MAX_TIMEOUT_SEC seconds."
        }

        val resolvedId = config.id.trim().ifEmpty {
            val baseSlug = McpToolNaming.sanitizeServerSlug(trimmedName)
            "mcp_${baseSlug}_${UUID.randomUUID().toString().take(8)}"
        }
        val resolvedSlug = McpToolNaming.sanitizeServerSlug(config.slug.ifBlank { trimmedName })

        return when (config.transportType) {
            McpTransportType.STREAMABLE_HTTP,
            McpTransportType.LEGACY_SSE -> {
                val validatedEndpoint = McpEndpointValidator
                    .validate(config.endpointUrl.orEmpty(), config.allowLocalhostHttp)
                    .getOrThrow()
                val cleanHeaderName = config.authHeaderName?.trim()?.takeIf { it.isNotEmpty() }
                if (cleanHeaderName != null) {
                    validateHttpHeaderName(cleanHeaderName)
                    validateHttpHeaderValue("authHeaderPrefix", config.authHeaderPrefix)
                }
                config.copy(
                    id = resolvedId,
                    name = trimmedName,
                    slug = resolvedSlug,
                    endpointUrl = validatedEndpoint.normalizedUrl,
                    authHeaderName = cleanHeaderName,
                    stdioCommand = null,
                    stdioArgs = emptyList(),
                )
            }

            McpTransportType.TERMUX_STDIO -> {
                val command = config.stdioCommand?.trim().orEmpty()
                validateStdioCommand(command)
                val normalizedDir = WorkspacePathConfiner
                    .normalizeRelativePath(config.stdioWorkingDir.ifBlank { "." }, allowRoot = true)
                    .getOrThrow()
                    .ifEmpty { "." }
                for ((idx, arg) in config.stdioArgs.withIndex()) {
                    require('\u0000' !in arg) {
                        "stdioArgs[$idx] must not contain NUL bytes."
                    }
                }
                config.copy(
                    id = resolvedId,
                    name = trimmedName,
                    slug = resolvedSlug,
                    endpointUrl = null,
                    allowLocalhostHttp = false,
                    authHeaderName = null,
                    stdioCommand = command,
                    stdioWorkingDir = normalizedDir,
                )
            }
        }
    }

    private fun validateAndNormalizeCustomTool(definition: CustomToolDefinition): CustomToolDefinition {
        val trimmedName = definition.name.trim()
        require(trimmedName.isNotEmpty()) { "Custom tool name must not be blank." }
        CustomToolParameterValidator.validateSchema(definition.parameters).getOrThrow()

        val normalizedBackend = when (val backend = definition.backend) {
            is CustomToolBackend.TermuxShell -> {
                val cleanBackend = backend.copy(
                    executable = backend.executable.trim(),
                    workingDir = backend.workingDir.trim().ifEmpty { "." },
                )
                TermuxShellCommandRenderer.validateBackend(definition.parameters, cleanBackend).getOrThrow()
                cleanBackend
            }

            is CustomToolBackend.HttpsWebhook -> {
                val cleanBackend = backend.copy(
                    urlTemplate = backend.urlTemplate.trim(),
                    authHeaderName = backend.authHeaderName?.trim()?.takeIf { it.isNotEmpty() },
                    bodyTemplateJson = backend.bodyTemplateJson?.takeIf { it.isNotBlank() },
                )
                HttpsWebhookRequestRenderer.validateBackend(definition.parameters, cleanBackend).getOrThrow()
                cleanBackend
            }
        }

        val resolvedId = definition.id.trim().ifEmpty {
            val slug = CustomToolNaming.sanitizeToolSlug(trimmedName)
            "custom_${slug}_${UUID.randomUUID().toString().take(8)}"
        }

        return definition.copy(
            id = resolvedId,
            name = trimmedName,
            description = definition.description.trim(),
            backend = normalizedBackend,
        )
    }

    private fun mcpServerRequiresNetwork(server: McpServerConfig): Boolean =
        when (server.transportType) {
            McpTransportType.TERMUX_STDIO -> false
            McpTransportType.STREAMABLE_HTTP,
            McpTransportType.LEGACY_SSE -> {
                val validated = McpEndpointValidator
                    .validate(server.endpointUrl.orEmpty(), server.allowLocalhostHttp)
                    .getOrNull()
                validated?.isLocalhost != true
            }
        }

    private fun validateStdioCommand(command: String) {
        require(command.isNotBlank()) { "stdioCommand must not be blank." }
        for (ch in command) {
            require(ch != '\u0000' && ch != '\r' && ch != '\n' && ch.code >= 0x20 && ch.code != 0x7F) {
                "stdioCommand must not contain NUL, newline, or control characters."
            }
            require(!ch.isWhitespace()) {
                "stdioCommand must not contain whitespace."
            }
            require(ch !in FORBIDDEN_STDIO_CHARS) {
                "stdioCommand contains disallowed shell metacharacter '$ch'."
            }
        }
    }

    private fun validateHttpHeaderName(name: String) {
        for (ch in name) {
            require(ch != '\u0000' && ch.code > 0x20 && ch.code != 0x7F && ch != ':') {
                "HTTP header name '$name' contains invalid characters."
            }
        }
    }

    private fun validateHttpHeaderValue(label: String, value: String) {
        for (ch in value) {
            require(ch != '\u0000' && ch != '\r' && ch != '\n' && (ch.code >= 0x20 || ch == '\t') && ch.code != 0x7F) {
                "HTTP header '$label' contains disallowed control or newline characters."
            }
        }
    }

    private fun sanitizeErrorMessage(
        error: Throwable,
        attemptedSecret: String?,
        fallback: String,
    ): String {
        val raw = error.message?.takeIf { it.isNotBlank() } ?: return fallback
        var sanitized = raw
        if (!attemptedSecret.isNullOrEmpty()) {
            val trimmedSecret = attemptedSecret.trim()
            if (attemptedSecret.length >= 4) {
                sanitized = sanitized.replace(attemptedSecret, REDACTED_MARKER)
            }
            if (trimmedSecret.length >= 4) {
                sanitized = sanitized.replace(trimmedSecret, REDACTED_MARKER)
            }
            for (segment in attemptedSecret.split(WHITESPACE_REGEX)) {
                if (shouldRedactSegment(segment)) {
                    sanitized = sanitized.replace(segment, REDACTED_MARKER)
                }
            }
        }
        return safeRedact(sanitized).ifBlank { fallback }
    }

    private fun safeRedact(text: String): String = try {
        toolSecretStore.redactSecrets(text)
    } catch (_: Exception) {
        text
    }

    private fun safeHasSecret(secretId: String): Boolean = try {
        toolSecretStore.hasSecret(secretId)
    } catch (_: Exception) {
        false
    }

    private fun safeMaskedSecret(secretId: String): String? = try {
        toolSecretStore.maskedSecret(secretId)
    } catch (_: Exception) {
        null
    }

    private fun safeIsOnline(): Boolean = try {
        connectivityProvider.isOnline()
    } catch (_: Exception) {
        true
    }

    private fun bumpSecretVersion() {
        secretVersion.update { it + 1 }
    }

    private fun isRecoverableMutationException(error: Throwable): Boolean =
        error is IllegalArgumentException ||
            error is GeneralSecurityException ||
            error is ProviderException ||
            error is IllegalStateException ||
            error is SecurityException ||
            error is IOException

    private companion object {
        const val MIN_TIMEOUT_SEC = 1
        const val MAX_TIMEOUT_SEC = 300
        const val REDACTED_MARKER = "[REDACTED]"
        const val INVALID_SECRET_MESSAGE =
            "Tool secret must contain only printable non-whitespace ASCII characters."
        val WHITESPACE_REGEX = Regex("\\s+")
        val FORBIDDEN_STDIO_CHARS = setOf(
            ';', '&', '|', '$', '`', '>', '<', '(', ')', '\'', '"', '\\',
            '*', '?', '{', '}', '[', ']', '~', '!', '#',
        )

        fun shouldRedactSegment(segment: String): Boolean =
            segment.length >= 8 || (segment.length >= 4 && segment.any { !it.isLetterOrDigit() })
    }
}
