package com.cinchrt.app.tools

import com.cinchrt.shared.agent.context.TraceToolNames

import com.cinchrt.shared.customtools.CustomShellExecutor
import com.cinchrt.shared.customtools.CustomToolAdapter
import com.cinchrt.shared.customtools.CustomToolDefinition
import com.cinchrt.shared.customtools.CustomToolNaming
import com.cinchrt.shared.customtools.CustomWebhookExecutor
import com.cinchrt.shared.mcp.McpClientTransport
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpToolAdapter
import com.cinchrt.shared.mcp.McpToolNaming
import com.cinchrt.shared.mcp.McpToolPolicy
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.ToolRegistry
import com.cinchrt.shared.web.NetworkConnectivityProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * Composes immutable [ToolRegistry] snapshots combining all [builtInTools] (always first and
 * never shadowed) with enabled MCP server tools (`mcp__<serverSlug>__<toolSlug>`) and enabled
 * Custom Tools (`custom__<toolSlug>`).
 */
class DynamicToolRegistryManager(
    private val builtInTools: List<AgentTool>,
    private val mcpServersFlow: StateFlow<List<McpServerConfig>>,
    private val customToolsFlow: StateFlow<List<CustomToolDefinition>>,
    private val mcpTransport: McpClientTransport,
    private val customShellExecutor: CustomShellExecutor,
    private val customWebhookExecutor: CustomWebhookExecutor,
    private val connectivityProvider: NetworkConnectivityProvider,
    scope: CoroutineScope,
) {
    private data class RegistrySnapshot(
        val registry: ToolRegistry,
        val externalToolCount: Int,
    )

    private val builtInNames: Set<String> = builtInTools.map { it.name }.toSet()
    private val syncLock = Any()
    private var lastMcpServers: List<McpServerConfig> = mcpServersFlow.value
    private var lastCustomTools: List<CustomToolDefinition> = customToolsFlow.value

    private val initialSnapshot = buildSnapshot(lastMcpServers, lastCustomTools)
    private val _registryFlow = MutableStateFlow(initialSnapshot.registry)
    val registryFlow: StateFlow<ToolRegistry> = _registryFlow.asStateFlow()

    private val _activeExternalToolCount = MutableStateFlow(initialSnapshot.externalToolCount)
    val activeExternalToolCount: StateFlow<Int> = _activeExternalToolCount.asStateFlow()

    init {
        combine(mcpServersFlow, customToolsFlow) { mcpServers, customTools ->
            mcpServers to customTools
        }.onEach { (mcpServers, customTools) ->
            syncSnapshot(mcpServers, customTools)
        }.launchIn(scope)
    }

    fun currentRegistry(): ToolRegistry =
        syncSnapshot(mcpServersFlow.value, customToolsFlow.value).registry

    private fun syncSnapshot(
        mcpServers: List<McpServerConfig>,
        customTools: List<CustomToolDefinition>,
    ): RegistrySnapshot = synchronized(syncLock) {
        if (mcpServers === lastMcpServers && customTools === lastCustomTools) {
            return RegistrySnapshot(_registryFlow.value, _activeExternalToolCount.value)
        }
        val snapshot = buildSnapshot(mcpServers, customTools)
        lastMcpServers = mcpServers
        lastCustomTools = customTools
        _registryFlow.value = snapshot.registry
        _activeExternalToolCount.value = snapshot.externalToolCount
        snapshot
    }

    private fun buildSnapshot(
        mcpServers: List<McpServerConfig>,
        customTools: List<CustomToolDefinition>,
    ): RegistrySnapshot {
        val usedNames = HashSet<String>(builtInNames)
        val composedTools = ArrayList<AgentTool>(builtInTools.size + 16)
        composedTools.addAll(builtInTools)
        var externalCount = 0

        for (server in mcpServers) {
            if (!server.enabled) continue
            val qualifiedNames = McpToolNaming.assignQualifiedNames(server.slug, server.cachedTools)
            for (discoveredTool in server.cachedTools) {
                val policy = server.toolPolicies[discoveredTool.remoteName] ?: McpToolPolicy()
                if (!policy.enabled) continue
                val qualifiedName = qualifiedNames[discoveredTool.remoteName] ?: continue
                if (!usedNames.add(qualifiedName)) continue

                composedTools.add(
                    McpToolAdapter(
                        name = qualifiedName,
                        server = server,
                        tool = discoveredTool,
                        policy = policy,
                        transport = mcpTransport,
                        connectivityProvider = connectivityProvider,
                    ),
                )
                externalCount++
            }
        }

        val enabledCustomTools = customTools.filter { it.enabled }
        val customQualifiedNames = CustomToolNaming.assignQualifiedNames(enabledCustomTools)
        for (definition in enabledCustomTools) {
            val qualifiedName = customQualifiedNames[definition.id] ?: continue
            if (!usedNames.add(qualifiedName)) continue

            composedTools.add(
                CustomToolAdapter(
                    definition = definition,
                    name = qualifiedName,
                    shellExecutor = customShellExecutor,
                    webhookExecutor = customWebhookExecutor,
                    connectivityProvider = connectivityProvider,
                ),
            )
            externalCount++
        }

        TraceToolNames.checkAvailable(composedTools.map { it.name })
        return RegistrySnapshot(
            registry = ToolRegistry(composedTools),
            externalToolCount = externalCount,
        )
    }
}
