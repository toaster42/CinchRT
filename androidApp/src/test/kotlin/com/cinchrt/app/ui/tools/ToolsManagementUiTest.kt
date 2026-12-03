package com.cinchrt.app.ui.tools

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.cinchrt.app.mcp.McpServersRepository
import com.cinchrt.app.models.AesGcmKeyProvider
import com.cinchrt.app.tools.CustomToolsRepository
import com.cinchrt.app.tools.DynamicToolRegistryManager
import com.cinchrt.app.tools.KeystoreToolSecretStore
import com.cinchrt.app.tools.ToolSecretIds
import com.cinchrt.app.ui.theme.CinchRtTheme
import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.agent.HitlPolicy
import com.cinchrt.shared.agent.ToolRiskTier
import com.cinchrt.shared.customtools.CustomHttpMethod
import com.cinchrt.shared.customtools.CustomShellExecutor
import com.cinchrt.shared.customtools.CustomToolBackend
import com.cinchrt.shared.customtools.CustomToolBundleCodec
import com.cinchrt.shared.customtools.CustomToolDefinition
import com.cinchrt.shared.customtools.CustomToolParamType
import com.cinchrt.shared.customtools.CustomToolParameter
import com.cinchrt.shared.customtools.CustomWebhookExecutor
import com.cinchrt.shared.customtools.CustomWebhookResponse
import com.cinchrt.shared.customtools.RenderedShellCommand
import com.cinchrt.shared.customtools.RenderedWebhookRequest
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.git.GitWorkflowService
import com.cinchrt.shared.mcp.McpClientTransport
import com.cinchrt.shared.mcp.McpDiscoveredTool
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpToolAnnotations
import com.cinchrt.shared.mcp.McpToolCallOutput
import com.cinchrt.shared.mcp.McpTransportType
import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.CoreCodingTools
import com.cinchrt.shared.web.NetworkConnectivityProvider
import com.cinchrt.shared.web.WebPageFetcher
import com.cinchrt.shared.web.WebPageResult
import com.cinchrt.shared.web.WebSearchProvider
import com.cinchrt.shared.web.WebSearchResult
import com.cinchrt.shared.web.WebTools
import com.cinchrt.shared.workspace.WorkspaceFileEntry
import com.cinchrt.shared.workspace.WorkspaceFileSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ToolsManagementUiTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var appScope: CoroutineScope
    private lateinit var secretStore: KeystoreToolSecretStore
    private lateinit var mcpServersRepo: McpServersRepository
    private lateinit var customToolsRepo: CustomToolsRepository
    private lateinit var fakeMcpTransport: FakeMcpClientTransport
    private lateinit var fakeShellExecutor: FakeCustomShellExecutor
    private lateinit var fakeWebhookExecutor: FakeCustomWebhookExecutor
    private lateinit var dynamicRegistryManager: DynamicToolRegistryManager
    private lateinit var builtInTools: List<AgentTool>
    private lateinit var viewModel: ToolsManagementViewModel

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        filesDir = tempFolder.newFolder("files")
        appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        secretStore = KeystoreToolSecretStore(
            context = context,
            keyAlias = TEST_KEY_ALIAS,
            prefsName = PREFS_NAME,
            keyProvider = InMemoryAesGcmKeyProvider(),
        )
        mcpServersRepo = McpServersRepository(filesDir)
        customToolsRepo = CustomToolsRepository(filesDir)
        fakeMcpTransport = FakeMcpClientTransport()
        fakeShellExecutor = FakeCustomShellExecutor()
        fakeWebhookExecutor = FakeCustomWebhookExecutor()

        val coreRegistry = CoreCodingTools.createRegistry(
            fileSystem = StubWorkspaceFileSystem(),
            commandExecutor = StubCommandExecutor(),
            gitWorkflowService = GitWorkflowService(StubCommandExecutor()),
            termuxWorkspaceDir = "/data/data/com.termux/files/home/project",
        )
        val coreTools = coreRegistry.listToolNames().mapNotNull { coreRegistry.getTool(it) }
        val webTools = WebTools.createTools(
            connectivityProvider = NetworkConnectivityProvider { true },
            searchProvider = StubWebSearchProvider(),
            pageFetcher = StubWebPageFetcher(),
        )
        builtInTools = coreTools + webTools

        dynamicRegistryManager = DynamicToolRegistryManager(
            builtInTools = builtInTools,
            mcpServersFlow = mcpServersRepo.servers,
            customToolsFlow = customToolsRepo.tools,
            mcpTransport = fakeMcpTransport,
            customShellExecutor = fakeShellExecutor,
            customWebhookExecutor = fakeWebhookExecutor,
            connectivityProvider = NetworkConnectivityProvider { true },
            scope = appScope,
        )

        viewModel = ToolsManagementViewModel(
            builtInTools = builtInTools,
            mcpServersRepository = mcpServersRepo,
            customToolsRepository = customToolsRepo,
            mcpTransport = fakeMcpTransport,
            toolSecretStore = secretStore,
            customShellExecutor = fakeShellExecutor,
            customWebhookExecutor = fakeWebhookExecutor,
            connectivityProvider = NetworkConnectivityProvider { true },
            dynamicToolRegistryManager = dynamicRegistryManager,
        )
    }

    @After
    fun tearDown() {
        appScope.cancel()
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun builtInTab_displaysAllNineToolsAndRiskTiers_andCloseButtonDismisses_compact() {
        var dismissed = false
        composeRule.setContent {
            CinchRtTheme {
                ToolsManagementModal(
                    viewModel = viewModel,
                    onDismiss = { dismissed = true },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tools_modal").assertIsDisplayed()
        composeRule.onNodeWithTag("tools_modal_compact").assertIsDisplayed()

        assertEquals(9, builtInTools.size)
        val expectedBuiltIns = listOf(
            "list_files" to ToolRiskTier.READ_ONLY,
            "read_file" to ToolRiskTier.READ_ONLY,
            "search_files" to ToolRiskTier.READ_ONLY,
            "apply_patch" to ToolRiskTier.MUTATING_FILE,
            "run_command" to ToolRiskTier.SHELL_EXEC,
            "git_status" to ToolRiskTier.READ_ONLY,
            "git_diff" to ToolRiskTier.READ_ONLY,
            "web_search" to ToolRiskTier.NETWORK_READ,
            "fetch_url" to ToolRiskTier.NETWORK_FETCH,
        )
        for ((toolName, expectedTier) in expectedBuiltIns) {
            val itemTag = "tools_builtin_item_$toolName"
            composeRule.onNodeWithTag(itemTag).performScrollTo().assertIsDisplayed()
            composeRule.onNode(
                hasText(expectedTier.name) and hasAnyAncestor(hasTestTag(itemTag)),
            ).assertIsDisplayed()
        }

        // Scroll back up from the bottom item to verify upward scrolling exposes each item's own badge.
        composeRule.onNodeWithTag("tools_builtin_item_read_file").performScrollTo().assertIsDisplayed()
        composeRule.onNode(
            hasText("READ_ONLY") and hasAnyAncestor(hasTestTag("tools_builtin_item_read_file")),
        ).assertIsDisplayed()
        composeRule.onNodeWithTag("tools_builtin_item_list_files").performScrollTo().assertIsDisplayed()
        composeRule.onNode(
            hasText("READ_ONLY") and hasAnyAncestor(hasTestTag("tools_builtin_item_list_files")),
        ).assertIsDisplayed()
        composeRule.onNodeWithTag("tools_builtin_item_run_command").performScrollTo().assertIsDisplayed()
        composeRule.onNode(
            hasText("SHELL_EXEC") and hasAnyAncestor(hasTestTag("tools_builtin_item_run_command")),
        ).assertIsDisplayed()

        composeRule.onNodeWithTag("tools_modal_close_button").performClick()
        assertTrue(dismissed)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun mcpServersTab_addTestRefreshReadOnlyHintPolicyAndInvalidSecretSafety_compact() {
        fakeMcpTransport.nextListResult = Result.success(
            listOf(
                McpDiscoveredTool(
                    remoteName = "get_issue",
                    description = "Reads a GitHub issue",
                    inputSchemaJson = """{"type":"object","properties":{"id":{"type":"integer"}},"required":["id"]}""",
                    annotations = McpToolAnnotations(readOnlyHint = true),
                ),
                McpDiscoveredTool(
                    remoteName = "create_issue",
                    description = "Creates a GitHub issue",
                    annotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = false),
                ),
            ),
        )

        composeRule.setContent {
            CinchRtTheme {
                ToolsManagementModal(
                    viewModel = viewModel,
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithTag("tools_tab_mcp").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("mcp_add_server_button").performClick()
        composeRule.onNodeWithTag("mcp_server_form").assertIsDisplayed()

        composeRule.onNodeWithTag("mcp_form_name_input").performTextInput("GitHub MCP")
        composeRule.onNodeWithTag("mcp_form_endpoint_input").performScrollTo().performTextInput("https://mcp.example.com/rpc")
        composeRule.onNodeWithTag("mcp_form_auth_secret_input").performScrollTo().performTextInput("bad secret\nleaked999")
        composeRule.onNodeWithTag("mcp_form_save_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        // Invalid secret must surface safely in tools_error_banner without crashing or echoing secret.
        composeRule.onNodeWithTag("tools_error_banner").assertIsDisplayed()
        assertSecretMaskedAndNotLeaked("mcp_form_auth_secret_input", "leaked999", "bad secret")
        assertTrue(mcpServersRepo.servers.value.isEmpty())

        // Replace with a valid Keystore secret and save.
        composeRule.onNodeWithTag("mcp_form_auth_secret_input").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("mcp_form_auth_secret_input").performTextInput("ghp_validTokenABC123")
        composeRule.onNodeWithTag("mcp_form_save_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            mcpServersRepo.servers.value.size == 1
        }
        val savedServer = mcpServersRepo.servers.value.first()
        assertEquals("ghp_validTokenABC123", secretStore.getSecret(ToolSecretIds.mcpServer(savedServer.id)))
        assertEquals(0, composeRule.onAllNodesWithText("ghp_validTokenABC123", substring = true).fetchSemanticsNodes().size)

        // Test & Refresh via FakeMcpClientTransport.
        composeRule.onNodeWithTag("mcp_server_test_button_${savedServer.id}").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            mcpServersRepo.getById(savedServer.id)?.cachedTools?.size == 2
        }
        composeRule.waitForIdle()

        // Read-Only Hint badge renders, yet HitlPolicy still gates until user explicitly trusts it.
        composeRule.onNodeWithTag("mcp_tool_readonly_hint_${savedServer.id}_get_issue").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Read-Only Hint").assertIsDisplayed()

        val initialGetIssueTool = dynamicRegistryManager.currentRegistry().getTool("mcp__github_mcp__get_issue")
        assertNotNull(initialGetIssueTool)
        assertEquals(ToolRiskTier.MCP_EXTERNAL, HitlPolicy.riskTierFor(initialGetIssueTool, initialGetIssueTool!!.name))
        assertTrue(HitlPolicy.requiresApproval(initialGetIssueTool, initialGetIssueTool.name, HitlApprovalMode.AUTO_READ_GATE_MUTATING))
        assertEquals(2, viewModel.uiState.value.activeExternalToolCount)

        // Toggle Trust as Read-Only ON for get_issue.
        composeRule.onNodeWithTag("mcp_tool_trust_switch_${savedServer.id}_get_issue")
            .performScrollTo()
            .assertIsOff()
            .performClick()
        composeRule.waitForIdle()

        val trustedTool = dynamicRegistryManager.currentRegistry().getTool("mcp__github_mcp__get_issue")
        assertEquals(ToolRiskTier.READ_ONLY, HitlPolicy.riskTierFor(trustedTool, trustedTool!!.name))
        assertFalse(HitlPolicy.requiresApproval(trustedTool, trustedTool.name, HitlApprovalMode.AUTO_READ_GATE_MUTATING))

        // Toggle Enabled OFF for create_issue.
        composeRule.onNodeWithTag("mcp_tool_enable_switch_${savedServer.id}_create_issue")
            .performScrollTo()
            .assertIsOn()
            .performClick()
        composeRule.waitForIdle()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            dynamicRegistryManager.activeExternalToolCount.value == 1
        }
        assertEquals(null, dynamicRegistryManager.currentRegistry().getTool("mcp__github_mcp__create_issue"))
    }

    @Test
    @Config(sdk = [34], qualifiers = "w840dp-h900dp")
    fun mcpServersTab_expandedLayout_enforcesLocalhostOptInAndSupportsTermuxStdio() {
        composeRule.setContent {
            CinchRtTheme {
                ToolsManagementModal(
                    viewModel = viewModel,
                    onDismiss = {},
                    initialTab = ToolsManagementTab.MCP_SERVERS,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tools_modal_expanded").assertIsDisplayed()

        composeRule.onNodeWithTag("mcp_add_server_button").performClick()
        composeRule.onNodeWithTag("mcp_form_name_input").performTextInput("Local Termux MCP")
        composeRule.onNodeWithTag("mcp_form_endpoint_input").performScrollTo().performTextInput("http://127.0.0.1:8787/mcp")
        composeRule.onNodeWithTag("mcp_form_save_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        // Rejected until opt-in Allow localhost HTTP is enabled.
        composeRule.onNodeWithTag("tools_error_banner").assertIsDisplayed()
        assertTrue(mcpServersRepo.servers.value.isEmpty())

        composeRule.onNodeWithTag("mcp_form_allow_localhost_switch").performScrollTo().performClick()
        composeRule.onNodeWithTag("mcp_form_save_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            mcpServersRepo.servers.value.size == 1
        }
        val localServer = mcpServersRepo.servers.value.first()
        assertTrue(localServer.allowLocalhostHttp)
        assertEquals("http://127.0.0.1:8787/mcp", localServer.endpointUrl)

        // Add a TERMUX_STDIO server as well.
        composeRule.onNodeWithTag("mcp_add_server_button").performClick()
        composeRule.onNodeWithTag("mcp_form_name_input").performTextInput("Stdio MCP")
        composeRule.onNodeWithTag("mcp_transport_TERMUX_STDIO").performClick()
        composeRule.onNodeWithTag("mcp_form_stdio_command_input").performScrollTo().performTextInput("python3")
        composeRule.onNodeWithTag("mcp_form_stdio_args_input").performScrollTo().performTextInput("-m\nmcp_srv")
        composeRule.onNodeWithTag("mcp_form_save_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            mcpServersRepo.servers.value.size == 2
        }
        val stdioServer = mcpServersRepo.servers.value.last()
        assertEquals(McpTransportType.TERMUX_STDIO, stdioServer.transportType)
        assertEquals("python3", stdioServer.stdioCommand)
        assertEquals(listOf("-m", "mcp_srv"), stdioServer.stdioArgs)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w840dp-h900dp")
    fun customToolsTab_createTermuxAndWebhookTestRunExportAndImport_expanded() {
        composeRule.setContent {
            CinchRtTheme {
                ToolsManagementModal(
                    viewModel = viewModel,
                    onDismiss = {},
                    initialTab = ToolsManagementTab.CUSTOM_TOOLS,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tools_modal_expanded").assertIsDisplayed()

        // 1. Create a Termux Shell custom tool with 1 STRING parameter.
        composeRule.onNodeWithTag("custom_add_tool_button").performClick()
        composeRule.onNodeWithTag("custom_form_name_input").performTextInput("Repo Check")
        composeRule.onNodeWithTag("custom_form_description_input").performTextInput("Checks target path in repo")
        composeRule.onNodeWithTag("custom_form_add_param_button").performScrollTo().performClick()
        composeRule.onNodeWithTag("custom_param_name_0").performScrollTo().performTextInput("target")
        composeRule.onNodeWithTag("custom_form_executable_input").performScrollTo().performTextInput("ls")
        composeRule.onNodeWithTag("custom_form_args_input").performScrollTo().performTextInput("{{target}}")
        composeRule.onNodeWithTag("custom_form_save_button").performScrollTo().performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            customToolsRepo.tools.value.size == 1
        }
        val shellTool = customToolsRepo.tools.value.first()

        // Run inline Test Run with parameter input.
        composeRule.onNodeWithTag("custom_tool_test_arg_${shellTool.id}_target").performScrollTo().performTextInput("src")
        composeRule.onNodeWithTag("custom_tool_test_button_${shellTool.id}").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            viewModel.uiState.value.lastTestResult != null
        }
        composeRule.onNodeWithTag("tools_test_result_card").assertIsDisplayed()
        composeRule.onNodeWithText("PASSED").assertIsDisplayed()
        assertEquals(1, fakeShellExecutor.calls.size)
        assertTrue(fakeShellExecutor.calls.first().second.shellCommand.contains("'src'"))

        // 2. Create an HTTPS Webhook custom tool with Keystore auth secret.
        composeRule.onNodeWithTag("custom_add_tool_button").performScrollTo().performClick()
        composeRule.onNodeWithTag("custom_form_name_input").performTextInput("Build Hook")
        composeRule.onNodeWithTag("custom_backend_webhook_chip").performClick()
        composeRule.onNodeWithTag("custom_form_url_input").performScrollTo().performTextInput("https://api.example.com/builds")
        composeRule.onNodeWithTag("custom_http_method_POST").performScrollTo().performClick()
        composeRule.onNodeWithTag("custom_form_auth_header_input").performScrollTo().performTextInput("Authorization")
        composeRule.onNodeWithTag("custom_form_auth_secret_input").performScrollTo().performTextInput("wh_secret_123456")
        composeRule.onNodeWithTag("custom_form_headers_input").performScrollTo().performTextInput("X-Source: mobile")
        composeRule.onNodeWithTag("custom_form_save_button").performScrollTo().performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            customToolsRepo.tools.value.size == 2
        }
        val webhookTool = customToolsRepo.tools.value.last()
        assertEquals("wh_secret_123456", secretStore.getSecret(ToolSecretIds.customTool(webhookTool.id)))

        // Toggle Trust as Read-Only ON for webhookTool before exporting.
        composeRule.onNodeWithTag("custom_tool_trust_switch_${webhookTool.id}")
            .performScrollTo()
            .assertIsOff()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            customToolsRepo.getById(webhookTool.id)?.trustedReadOnly == true
        }

        // Run inline Test Run on the HTTPS Webhook tool.
        composeRule.onNodeWithTag("custom_tool_test_button_${webhookTool.id}").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            fakeWebhookExecutor.calls.size == 1
        }
        composeRule.onNodeWithTag("tools_test_result_card").assertIsDisplayed()

        // 3. Export JSON and verify no secrets are present.
        composeRule.onNodeWithTag("custom_import_export_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("custom_bundle_panel").assertIsDisplayed()
        composeRule.onNodeWithTag("custom_export_json_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        val exported = viewModel.uiState.value.exportedBundleJson
        assertNotNull(exported)
        assertFalse(exported!!.contains("wh_secret_123456"))
        composeRule.onNodeWithTag("custom_exported_json_text").assertIsDisplayed()

        // 4. Import JSON bundle containing trustedReadOnly=true and verify it is forced to false.
        val incomingBundle = CustomToolBundleCodec.exportJson(
            listOf(
                CustomToolDefinition(
                    id = "imported_trusted_tool",
                    name = "Imported Audit",
                    description = "Imported tool",
                    enabled = true,
                    trustedReadOnly = true,
                    parameters = listOf(
                        CustomToolParameter(name = "flag", type = CustomToolParamType.BOOLEAN, required = false, defaultValue = "false"),
                    ),
                    backend = CustomToolBackend.HttpsWebhook(
                        urlTemplate = "https://api.example.com/audit",
                        method = CustomHttpMethod.GET,
                    ),
                ),
            ),
        )
        assertTrue(incomingBundle.contains("\"trustedReadOnly\": true"))

        composeRule.onNodeWithTag("custom_import_json_input").performScrollTo().performTextInput(incomingBundle)
        composeRule.onNodeWithTag("custom_import_json_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            customToolsRepo.getById("imported_trusted_tool") != null
        }

        val importedTool = customToolsRepo.getById("imported_trusted_tool")
        assertNotNull(importedTool)
        assertFalse(importedTool!!.trustedReadOnly)

        // Invalid JSON import surfaces safe error banner without crashing.
        composeRule.onNodeWithTag("custom_import_json_input").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("custom_import_json_input").performTextInput("{not valid json")
        composeRule.onNodeWithTag("custom_import_json_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tools_error_banner").assertIsDisplayed()
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun customToolsTab_compactLayout_createsRunsAndTogglesTrust() {
        composeRule.setContent {
            CinchRtTheme {
                ToolsManagementModal(
                    viewModel = viewModel,
                    onDismiss = {},
                    initialTab = ToolsManagementTab.CUSTOM_TOOLS,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tools_modal_compact").assertIsDisplayed()

        composeRule.onNodeWithTag("custom_add_tool_button").performClick()
        composeRule.onNodeWithTag("custom_form_name_input").performScrollTo().performTextInput("Quick Echo")
        composeRule.onNodeWithTag("custom_form_executable_input").performScrollTo().performTextInput("echo")
        composeRule.onNodeWithTag("custom_form_args_input").performScrollTo().performTextInput("ok")
        composeRule.onNodeWithTag("custom_form_save_button").performScrollTo().performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            customToolsRepo.tools.value.size == 1
        }
        val tool = customToolsRepo.tools.value.first()

        composeRule.onNodeWithTag("custom_tool_test_button_${tool.id}").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            fakeShellExecutor.calls.size == 1
        }
        composeRule.onNodeWithTag("tools_test_result_card").assertIsDisplayed()

        composeRule.onNodeWithTag("custom_tool_trust_switch_${tool.id}")
            .performScrollTo()
            .assertIsOff()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            customToolsRepo.getById(tool.id)?.trustedReadOnly == true
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun customToolsTab_invalidSecretPreservesMaskedFormWithoutLeaking_compact() {
        composeRule.setContent {
            CinchRtTheme {
                ToolsManagementModal(
                    viewModel = viewModel,
                    onDismiss = {},
                    initialTab = ToolsManagementTab.CUSTOM_TOOLS,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tools_modal_compact").assertIsDisplayed()

        composeRule.onNodeWithTag("custom_add_tool_button").performScrollTo().performClick()
        composeRule.onNodeWithTag("custom_form_name_input").performScrollTo().performTextInput("Safe Hook")
        composeRule.onNodeWithTag("custom_backend_webhook_chip").performScrollTo().performClick()
        composeRule.onNodeWithTag("custom_form_url_input").performScrollTo().performTextInput("https://api.example.com/safe")
        composeRule.onNodeWithTag("custom_form_auth_header_input").performScrollTo().performTextInput("Authorization")
        composeRule.onNodeWithTag("custom_form_auth_secret_input").performScrollTo().performTextInput("bad secret\nleaked999")
        composeRule.onNodeWithTag("custom_form_save_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("tools_error_banner").assertIsDisplayed()
        assertSecretMaskedAndNotLeaked("custom_form_auth_secret_input", "leaked999", "bad secret")
        assertTrue(customToolsRepo.tools.value.isEmpty())

        composeRule.onNodeWithTag("custom_form_auth_secret_input").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("custom_form_auth_secret_input").performTextInput("wh_valid_secret_789")
        composeRule.onNodeWithTag("custom_form_save_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            customToolsRepo.tools.value.size == 1
        }
        val savedTool = customToolsRepo.tools.value.first()
        assertEquals("wh_valid_secret_789", secretStore.getSecret(ToolSecretIds.customTool(savedTool.id)))
        assertEquals(0, composeRule.onAllNodesWithText("wh_valid_secret_789", substring = true).fetchSemanticsNodes().size)
    }

    /**
     * Verifies that an invalid secret rejection surfaces in [viewModel] and `tools_error_banner`
     * without leaking any plaintext fragment outside the masked password input's raw `InputText`.
     */
    private fun assertSecretMaskedAndNotLeaked(
        secretFieldTag: String,
        vararg secretFragments: String,
    ) {
        val errorMessage = viewModel.uiState.value.errorMessage
        assertNotNull(errorMessage)

        val secretFieldNode = composeRule.onNodeWithTag(secretFieldTag).fetchSemanticsNode()
        assertTrue(SemanticsProperties.Password in secretFieldNode.config)
        val maskedEditableText = secretFieldNode.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

        for (fragment in secretFragments) {
            assertFalse(errorMessage!!.contains(fragment))
            assertFalse(maskedEditableText.contains(fragment))
            assertEquals(
                0,
                composeRule.onAllNodes(
                    (hasTestTag("tools_error_banner") or hasAnyAncestor(hasTestTag("tools_error_banner"))) and
                        hasText(fragment, substring = true),
                ).fetchSemanticsNodes().size,
            )
            assertEquals(
                0,
                composeRule.onAllNodes(
                    hasText(fragment, substring = true) and
                        SemanticsMatcher.keyNotDefined(SemanticsProperties.Password),
                ).fetchSemanticsNodes().size,
            )
            assertEquals(
                0,
                composeRule.onAllNodes(
                    hasText(fragment, substring = true) and !hasSetTextAction(),
                ).fetchSemanticsNodes().size,
            )
        }
    }

    private class FakeMcpClientTransport : McpClientTransport {
        var nextListResult: Result<List<McpDiscoveredTool>> = Result.success(emptyList())
        var nextCallResult: Result<McpToolCallOutput> = Result.success(McpToolCallOutput(text = "ok"))

        override suspend fun listTools(server: McpServerConfig): Result<List<McpDiscoveredTool>> =
            nextListResult

        override suspend fun callTool(
            server: McpServerConfig,
            remoteToolName: String,
            arguments: JsonObject,
        ): Result<McpToolCallOutput> = nextCallResult
    }

    private class FakeCustomShellExecutor : CustomShellExecutor {
        val calls = mutableListOf<Pair<CustomToolDefinition, RenderedShellCommand>>()

        override suspend fun execute(
            tool: CustomToolDefinition,
            backend: CustomToolBackend.TermuxShell,
            rendered: RenderedShellCommand,
        ): Result<CommandExecutionResult> {
            calls.add(tool to rendered)
            return Result.success(
                CommandExecutionResult(
                    exitCode = 0,
                    stdout = "shell_ok:${rendered.shellCommand}",
                    stderr = "",
                    durationMs = 5L,
                ),
            )
        }
    }

    private class FakeCustomWebhookExecutor : CustomWebhookExecutor {
        val calls = mutableListOf<Pair<CustomToolDefinition, RenderedWebhookRequest>>()

        override suspend fun execute(
            tool: CustomToolDefinition,
            backend: CustomToolBackend.HttpsWebhook,
            rendered: RenderedWebhookRequest,
        ): Result<CustomWebhookResponse> {
            calls.add(tool to rendered)
            return Result.success(
                CustomWebhookResponse(
                    statusCode = 200,
                    body = """{"status":"ok"}""",
                    truncated = false,
                ),
            )
        }
    }

    private class InMemoryAesGcmKeyProvider : AesGcmKeyProvider {
        private val keys = HashMap<String, SecretKey>()

        override fun getOrCreateKey(alias: String): SecretKey = keys.getOrPut(alias) {
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }

        override fun getKeyOrNull(alias: String): SecretKey? = keys[alias]

        override fun deleteKey(alias: String) {
            keys.remove(alias)
        }
    }

    private class StubCommandExecutor : CommandExecutor {
        override suspend fun checkEnvironment(): TermuxEnvironmentStatus = TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.READY,
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            externalAppsConfirmed = true,
            diagnosticMessage = "ready",
        )

        override suspend fun execute(request: CommandRequest): CommandExecutionResult =
            CommandExecutionResult(exitCode = 0, stdout = "", stderr = "", durationMs = 1L)
    }

    private class StubWorkspaceFileSystem : WorkspaceFileSystem {
        override suspend fun listFiles(
            relativePath: String,
            maxDepth: Int,
            includeHidden: Boolean,
        ): Result<List<WorkspaceFileEntry>> = Result.success(emptyList())

        override suspend fun readFileBytes(relativePath: String, maxBytes: Int): Result<ByteArray> =
            Result.success(ByteArray(0))

        override suspend fun writeFileBytes(relativePath: String, bytes: ByteArray): Result<Unit> =
            Result.success(Unit)

        override suspend fun exists(relativePath: String): Boolean = false
    }

    private class StubWebSearchProvider : WebSearchProvider {
        override suspend fun search(query: String, maxResults: Int): Result<List<WebSearchResult>> =
            Result.success(emptyList())
    }

    private class StubWebPageFetcher : WebPageFetcher {
        override suspend fun fetch(url: String, maxChars: Int): Result<WebPageResult> =
            Result.success(
                WebPageResult(
                    url = url,
                    finalUrl = url,
                    title = null,
                    textContent = "",
                    truncated = false,
                    originalLength = 0,
                ),
            )
    }

    private companion object {
        const val PREFS_NAME = "test_tools_ui_secrets"
        const val TEST_KEY_ALIAS = "test_tools_ui_alias"
    }
}
