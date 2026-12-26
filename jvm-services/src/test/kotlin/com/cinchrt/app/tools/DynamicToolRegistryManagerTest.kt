package com.cinchrt.app.tools

import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.agent.HitlPolicy
import com.cinchrt.shared.agent.ToolRiskTier
import com.cinchrt.shared.customtools.CustomHttpMethod
import com.cinchrt.shared.customtools.CustomShellExecutor
import com.cinchrt.shared.customtools.CustomToolBackend
import com.cinchrt.shared.customtools.CustomToolDefinition
import com.cinchrt.shared.customtools.CustomToolErrorCodes
import com.cinchrt.shared.customtools.CustomWebhookExecutor
import com.cinchrt.shared.customtools.CustomWebhookResponse
import com.cinchrt.shared.customtools.RenderedShellCommand
import com.cinchrt.shared.customtools.RenderedWebhookRequest
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.mcp.McpClientTransport
import com.cinchrt.shared.mcp.McpDiscoveredTool
import com.cinchrt.shared.mcp.McpErrorCodes
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpToolAnnotations
import com.cinchrt.shared.mcp.McpToolCallOutput
import com.cinchrt.shared.mcp.McpToolPolicy
import com.cinchrt.shared.mcp.McpTransportType
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.tools.ToolSource
import com.cinchrt.shared.web.NetworkConnectivityProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DynamicToolRegistryManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun reservedTraceNamesCannotBeShadowed() = runTest {
        for (name in listOf("read_trace", "search_trace")) {
            val error = runCatching {
                DynamicToolRegistryManager(
                    builtInTools = listOf(FakeBuiltInTool(name)),
                    mcpServersFlow = MutableStateFlow(emptyList()),
                    customToolsFlow = MutableStateFlow(emptyList()),
                    mcpTransport = FakeMcpTransport(),
                    customShellExecutor = FakeShellExecutor(),
                    customWebhookExecutor = FakeWebhookExecutor(),
                    connectivityProvider = NetworkConnectivityProvider { true },
                    scope = backgroundScope,
                )
            }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException && error.message.orEmpty().contains("Reserved"))
        }
    }

    @Test
    fun `preserves built-in tools unshadowed and omits disabled servers and disabled tools`() = runTest(UnconfinedTestDispatcher()) {
        val builtInRead = FakeBuiltInTool("read_file")
        val builtInRun = FakeBuiltInTool("run_command")
        val builtInCollision = FakeBuiltInTool("mcp__github__list_issues")

        val mcpServers = MutableStateFlow(
            listOf(
                McpServerConfig(
                    id = "srv-gh",
                    name = "GitHub",
                    slug = "github",
                    transportType = McpTransportType.STREAMABLE_HTTP,
                    enabled = true,
                    endpointUrl = "https://mcp.example.com/gh",
                    toolPolicies = mapOf(
                        "list_issues" to McpToolPolicy(enabled = true, trustedReadOnly = false),
                        "create_issue" to McpToolPolicy(enabled = true, trustedReadOnly = false),
                        "delete_repo" to McpToolPolicy(enabled = false, trustedReadOnly = false),
                    ),
                    cachedTools = listOf(
                        McpDiscoveredTool(remoteName = "list_issues", description = "Collides with built-in"),
                        McpDiscoveredTool(remoteName = "create_issue", description = "Create issue"),
                        McpDiscoveredTool(remoteName = "delete_repo", description = "Disabled tool"),
                    ),
                ),
                McpServerConfig(
                    id = "srv-disabled",
                    name = "Disabled Server",
                    slug = "disabled_srv",
                    transportType = McpTransportType.TERMUX_STDIO,
                    enabled = false,
                    stdioCommand = "mcp-off",
                    cachedTools = listOf(
                        McpDiscoveredTool(remoteName = "ping"),
                    ),
                ),
            ),
        )

        val customToolsRepo = CustomToolsRepository(tempFolder.newFolder("custom-tools-1"))
        customToolsRepo.upsert(
            CustomToolDefinition(
                id = "c-enabled",
                name = "Deploy Preview",
                enabled = true,
                backend = CustomToolBackend.TermuxShell(executable = "echo"),
            ),
        )
        customToolsRepo.upsert(
            CustomToolDefinition(
                id = "c-disabled",
                name = "Disabled Script",
                enabled = false,
                backend = CustomToolBackend.TermuxShell(executable = "ls"),
            ),
        )

        val manager = DynamicToolRegistryManager(
            builtInTools = listOf(builtInRead, builtInRun, builtInCollision),
            mcpServersFlow = mcpServers,
            customToolsFlow = customToolsRepo.tools,
            mcpTransport = FakeMcpTransport(),
            customShellExecutor = FakeShellExecutor(),
            customWebhookExecutor = FakeWebhookExecutor(),
            connectivityProvider = NetworkConnectivityProvider { true },
            scope = backgroundScope,
        )

        val registry = manager.currentRegistry()
        assertSame(builtInCollision, registry.getTool("mcp__github__list_issues"))
        assertEquals(ToolSource.BUILT_IN, registry.getTool("read_file")?.source)
        assertEquals(ToolSource.BUILT_IN, registry.getTool("run_command")?.source)

        assertNotNull(registry.getTool("mcp__github__create_issue"))
        assertNull(registry.getTool("mcp__github__delete_repo"))
        assertNull(registry.getTool("mcp__disabled_srv__ping"))
        assertNotNull(registry.getTool("custom__deploy_preview"))
        assertNull(registry.getTool("custom__disabled_script"))

        assertEquals(2, manager.activeExternalToolCount.value)
        assertEquals(
            listOf(
                "read_file",
                "run_command",
                "mcp__github__list_issues",
                "mcp__github__create_issue",
                "custom__deploy_preview",
            ),
            registry.listToolNames(),
        )
    }

    @Test
    fun `updates registryFlow and activeExternalToolCount live when MCP or CustomTools mutate`() = runTest(UnconfinedTestDispatcher()) {
        val builtIn = listOf(FakeBuiltInTool("read_file"), FakeBuiltInTool("web_search"))
        val mcpServers = MutableStateFlow<List<McpServerConfig>>(emptyList())
        val customToolsRepo = CustomToolsRepository(tempFolder.newFolder("custom-tools-2"))

        val manager = DynamicToolRegistryManager(
            builtInTools = builtIn,
            mcpServersFlow = mcpServers,
            customToolsFlow = customToolsRepo.tools,
            mcpTransport = FakeMcpTransport(),
            customShellExecutor = FakeShellExecutor(),
            customWebhookExecutor = FakeWebhookExecutor(),
            connectivityProvider = NetworkConnectivityProvider { true },
            scope = backgroundScope,
        )

        assertEquals(0, manager.activeExternalToolCount.value)
        assertEquals(listOf("read_file", "web_search"), manager.registryFlow.value.listToolNames())

        mcpServers.value = listOf(
            McpServerConfig(
                id = "srv-1",
                name = "Docs",
                slug = "docs",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = "https://docs.example.com/mcp",
                cachedTools = listOf(
                    McpDiscoveredTool(remoteName = "search"),
                    McpDiscoveredTool(remoteName = "get_page"),
                ),
            ),
        )
        assertEquals(2, manager.activeExternalToolCount.value)
        assertNotNull(manager.registryFlow.value.getTool("mcp__docs__search"))
        assertNotNull(manager.registryFlow.value.getTool("mcp__docs__get_page"))

        customToolsRepo.upsert(
            CustomToolDefinition(
                id = "cust-1",
                name = "Run Lint",
                backend = CustomToolBackend.TermuxShell(executable = "gradle"),
            ),
        )
        assertEquals(3, manager.activeExternalToolCount.value)
        assertNotNull(manager.currentRegistry().getTool("custom__run_lint"))

        mcpServers.value = listOf(
            mcpServers.value.single().copy(
                toolPolicies = mapOf("get_page" to McpToolPolicy(enabled = false)),
            ),
        )
        customToolsRepo.remove("cust-1")
        assertEquals(1, manager.activeExternalToolCount.value)
        assertNotNull(manager.registryFlow.value.getTool("mcp__docs__search"))
        assertNull(manager.registryFlow.value.getTool("mcp__docs__get_page"))
        assertNull(manager.registryFlow.value.getTool("custom__run_lint"))
    }

    @Test
    fun `respects trustedReadOnly per tool and never auto-trusts MCP readOnlyHint`() = runTest(UnconfinedTestDispatcher()) {
        val mcpServers = MutableStateFlow(
            listOf(
                McpServerConfig(
                    id = "srv-ro",
                    name = "Reader",
                    slug = "reader",
                    transportType = McpTransportType.STREAMABLE_HTTP,
                    endpointUrl = "https://reader.example.com/mcp",
                    toolPolicies = mapOf(
                        "hinted_only" to McpToolPolicy(enabled = true, trustedReadOnly = false),
                        "explicitly_trusted" to McpToolPolicy(enabled = true, trustedReadOnly = true),
                    ),
                    cachedTools = listOf(
                        McpDiscoveredTool(
                            remoteName = "hinted_only",
                            annotations = McpToolAnnotations(readOnlyHint = true),
                        ),
                        McpDiscoveredTool(
                            remoteName = "explicitly_trusted",
                            annotations = McpToolAnnotations(readOnlyHint = true),
                        ),
                    ),
                ),
            ),
        )
        val customToolsRepo = CustomToolsRepository(tempFolder.newFolder("custom-tools-3"))
        customToolsRepo.upsert(
            CustomToolDefinition(
                id = "c-untrusted",
                name = "Untrusted Tool",
                trustedReadOnly = false,
                backend = CustomToolBackend.TermuxShell(executable = "echo"),
            ),
        )
        customToolsRepo.upsert(
            CustomToolDefinition(
                id = "c-trusted",
                name = "Trusted Tool",
                trustedReadOnly = true,
                backend = CustomToolBackend.TermuxShell(executable = "pwd"),
            ),
        )

        val manager = DynamicToolRegistryManager(
            builtInTools = emptyList(),
            mcpServersFlow = mcpServers,
            customToolsFlow = customToolsRepo.tools,
            mcpTransport = FakeMcpTransport(),
            customShellExecutor = FakeShellExecutor(),
            customWebhookExecutor = FakeWebhookExecutor(),
            connectivityProvider = NetworkConnectivityProvider { true },
            scope = backgroundScope,
        )

        val reg = manager.currentRegistry()
        val hintedMcp = reg.getTool("mcp__reader__hinted_only")!!
        val trustedMcp = reg.getTool("mcp__reader__explicitly_trusted")!!
        val untrustedCustom = reg.getTool("custom__untrusted_tool")!!
        val trustedCustom = reg.getTool("custom__trusted_tool")!!

        assertEquals(ToolRiskTier.MCP_EXTERNAL, HitlPolicy.riskTierFor(hintedMcp, hintedMcp.name))
        assertTrue(HitlPolicy.requiresApproval(hintedMcp, hintedMcp.name, HitlApprovalMode.AUTO_READ_GATE_MUTATING))
        assertTrue(hintedMcp.mcpMetadata?.readOnlyHint == true)

        assertEquals(ToolRiskTier.READ_ONLY, HitlPolicy.riskTierFor(trustedMcp, trustedMcp.name))
        assertFalse(HitlPolicy.requiresApproval(trustedMcp, trustedMcp.name, HitlApprovalMode.AUTO_READ_GATE_MUTATING))

        assertEquals(ToolRiskTier.CUSTOM_TOOL, HitlPolicy.riskTierFor(untrustedCustom, untrustedCustom.name))
        assertTrue(HitlPolicy.requiresApproval(untrustedCustom, untrustedCustom.name, HitlApprovalMode.AUTO_READ_GATE_MUTATING))

        assertEquals(ToolRiskTier.READ_ONLY, HitlPolicy.riskTierFor(trustedCustom, trustedCustom.name))
        assertFalse(HitlPolicy.requiresApproval(trustedCustom, trustedCustom.name, HitlApprovalMode.AUTO_READ_GATE_MUTATING))
    }

    @Test
    fun `skips duplicate server slug collisions and enforces offline gating by tool requiresNetwork`() = runTest(UnconfinedTestDispatcher()) {
        val onlineState = MutableStateFlow(false)
        val mcpServers = MutableStateFlow(
            listOf(
                McpServerConfig(
                    id = "srv-a",
                    name = "Shared A",
                    slug = "shared",
                    transportType = McpTransportType.STREAMABLE_HTTP,
                    endpointUrl = "https://remote.example.com/mcp",
                    cachedTools = listOf(McpDiscoveredTool(remoteName = "ping", description = "first")),
                ),
                McpServerConfig(
                    id = "srv-b",
                    name = "Shared B",
                    slug = "shared",
                    transportType = McpTransportType.TERMUX_STDIO,
                    stdioCommand = "mcp-local",
                    cachedTools = listOf(
                        McpDiscoveredTool(remoteName = "ping", description = "duplicate"),
                        McpDiscoveredTool(remoteName = "local_check", description = "local"),
                    ),
                ),
            ),
        )
        val customToolsRepo = CustomToolsRepository(tempFolder.newFolder("custom-tools-4"))
        customToolsRepo.upsert(
            CustomToolDefinition(
                id = "c-web",
                name = "Remote Hook",
                backend = CustomToolBackend.HttpsWebhook(
                    urlTemplate = "https://api.example.com/status",
                    method = CustomHttpMethod.GET,
                ),
            ),
        )
        customToolsRepo.upsert(
            CustomToolDefinition(
                id = "c-local",
                name = "Local Shell",
                backend = CustomToolBackend.TermuxShell(executable = "echo"),
            ),
        )

        val manager = DynamicToolRegistryManager(
            builtInTools = emptyList(),
            mcpServersFlow = mcpServers,
            customToolsFlow = customToolsRepo.tools,
            mcpTransport = FakeMcpTransport(),
            customShellExecutor = FakeShellExecutor(),
            customWebhookExecutor = FakeWebhookExecutor(),
            connectivityProvider = NetworkConnectivityProvider { onlineState.value },
            scope = backgroundScope,
        )

        val reg = manager.currentRegistry()
        assertEquals(4, manager.activeExternalToolCount.value)
        assertEquals("first", reg.getTool("mcp__shared__ping")?.description)

        val remoteMcp = reg.getTool("mcp__shared__ping")!!
        val localMcp = reg.getTool("mcp__shared__local_check")!!
        val remoteWebhook = reg.getTool("custom__remote_hook")!!
        val localShell = reg.getTool("custom__local_shell")!!

        assertTrue(remoteMcp.requiresNetwork)
        assertFalse(localMcp.requiresNetwork)
        assertTrue(remoteWebhook.requiresNetwork)
        assertFalse(localShell.requiresNetwork)

        assertEquals(McpErrorCodes.OFFLINE, remoteMcp.execute(buildJsonObject { }).errorCode)
        assertEquals(CustomToolErrorCodes.OFFLINE, remoteWebhook.execute(buildJsonObject { }).errorCode)
        assertTrue(localMcp.execute(buildJsonObject { }).success)
        assertTrue(localShell.execute(buildJsonObject { }).success)

        onlineState.value = true
        assertTrue(remoteMcp.execute(buildJsonObject { }).success)
        assertTrue(remoteWebhook.execute(buildJsonObject { }).success)
    }

    private class FakeBuiltInTool(override val name: String) : AgentTool {
        override val description: String = "Built-in $name"
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult =
            ToolExecutionResult(toolName = name, success = true, output = "built-in")
    }

    private class FakeMcpTransport : McpClientTransport {
        override suspend fun listTools(server: McpServerConfig): Result<List<McpDiscoveredTool>> =
            Result.success(server.cachedTools)

        override suspend fun callTool(
            server: McpServerConfig,
            remoteToolName: String,
            arguments: JsonObject,
        ): Result<McpToolCallOutput> = Result.success(McpToolCallOutput(text = "mcp:$remoteToolName"))
    }

    private class FakeShellExecutor : CustomShellExecutor {
        override suspend fun execute(
            tool: CustomToolDefinition,
            backend: CustomToolBackend.TermuxShell,
            rendered: RenderedShellCommand,
        ): Result<CommandExecutionResult> = Result.success(
            CommandExecutionResult(exitCode = 0, stdout = "shell:${tool.name}", stderr = ""),
        )
    }

    private class FakeWebhookExecutor : CustomWebhookExecutor {
        override suspend fun execute(
            tool: CustomToolDefinition,
            backend: CustomToolBackend.HttpsWebhook,
            rendered: RenderedWebhookRequest,
        ): Result<CustomWebhookResponse> = Result.success(
            CustomWebhookResponse(statusCode = 200, body = "webhook:${tool.name}"),
        )
    }
}
