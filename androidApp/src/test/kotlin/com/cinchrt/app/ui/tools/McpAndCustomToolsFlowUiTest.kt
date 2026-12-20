package com.cinchrt.app.ui.tools

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.AppContainer
import com.cinchrt.app.AppContainerHolder
import com.cinchrt.app.MainActivity
import com.cinchrt.app.models.AesGcmKeyProvider
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.tools.KeystoreToolSecretStore
import com.cinchrt.app.tools.ToolSecretIds
import com.cinchrt.app.ui.navigation.CinchRtDestination
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.FakeStreamChunk
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.web.NetworkConnectivityProvider
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class McpAndCustomToolsFlowUiTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var mockMcpServer: MockWebServer
    private lateinit var fakeEngine: FakeInferenceEngine
    private lateinit var fakeCommandExecutor: RecordingCommandExecutor
    private lateinit var toolSecretStore: KeystoreToolSecretStore
    private lateinit var container: AppContainer

    private val mcpToolCalls = CopyOnWriteArrayList<String>()
    private val capturedAuthHeaders = CopyOnWriteArrayList<String?>()
    private val failMcpRequests = AtomicBoolean(false)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences(SECRET_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")

        mcpToolCalls.clear()
        capturedAuthHeaders.clear()
        failMcpRequests.set(false)

        mockMcpServer = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    capturedAuthHeaders.add(request.getHeader("Authorization"))
                    if (failMcpRequests.get()) {
                        return MockResponse()
                            .setResponseCode(500)
                            .setBody("""{"error":"upstream unavailable"}""")
                    }
                    val bodyText = request.body.readUtf8()
                    val json = Json.parseToJsonElement(bodyText).jsonObject
                    val method = json["method"]?.jsonPrimitive?.content
                    val id = json["id"]?.jsonPrimitive?.content

                    return when (method) {
                        "initialize" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .addHeader("Mcp-Session-Id", "mcp-sess-1")
                            .setBody(
                                """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-03-26","serverInfo":{"name":"LocalDevMcp","version":"1.0"}}}""",
                            )

                        "notifications/initialized" -> MockResponse().setResponseCode(202)

                        "tools/list" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .setBody(
                                """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"get_status","description":"Read CI status","inputSchema":{"type":"object","properties":{"scope":{"type":"string"}},"required":["scope"]},"annotations":{"readOnlyHint":true}}]}}""",
                            )

                        "tools/call" -> {
                            val toolName = json["params"]?.jsonObject?.get("name")?.jsonPrimitive?.content.orEmpty()
                            mcpToolCalls.add(toolName)
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody(
                                    """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"CI green for scope=ci (echoed secret: $TEST_MCP_SECRET)"}],"isError":false}}""",
                                )
                        }

                        else -> MockResponse().setResponseCode(400)
                    }
                }
            }
            start()
        }

        fakeEngine = FakeInferenceEngine(
            FakeInferenceConfig(
                defaultTokens = listOf("Ready."),
                ttftMs = 15L,
                perTokenDelayMs = 8L,
                peakMemoryMb = 1500L,
            ),
        )
        fakeCommandExecutor = RecordingCommandExecutor()
        toolSecretStore = KeystoreToolSecretStore(
            context = context,
            keyAlias = TEST_KEY_ALIAS,
            prefsName = SECRET_PREFS_NAME,
            keyProvider = InMemoryAesGcmKeyProvider(),
        )

        container = AppContainer.createForTesting(
            context = context,
            filesDir = filesDir,
            cacheDir = cacheDir,
            inferenceEngine = fakeEngine,
            memoryMonitor = FixedMemoryMonitor(totalRamMb = 12_288L, availableRamMb = 6_400L),
            hfTokenStore = InMemoryHfTokenStore(),
            mainDispatcher = Dispatchers.Main.immediate,
            commandExecutor = fakeCommandExecutor,
            connectivityProvider = NetworkConnectivityProvider { true },
            toolSecretStore = toolSecretStore,
        )
        AppContainerHolder.setForTesting(container)

        seedInstalledModel()
        seedTermuxWorkspace()
    }

    @After
    fun tearDown() {
        AppContainerHolder.reset()
        mockMcpServer.shutdown()
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun compactLayout_preservesFourTabs_configuresMcpAndCustomTools_gatesAndRedactsSecretsEndToEnd() {
        val capturedPrompts = mutableListOf<String>()
        fakeEngine.config = fakeEngine.config.copy(
            chunkMatcher = { prompt ->
                capturedPrompts.add(prompt)
                when {
                    prompt.contains("[Step 2]") -> listOf(
                        FakeStreamChunk.Answer("MCP status and custom repo check succeeded."),
                    )
                    prompt.contains("[Step 1]") -> listOf(
                        FakeStreamChunk.ToolCall(
                            toolName = "custom__repo_check",
                            arguments = buildJsonObject {
                                put("target", "src")
                            },
                        ),
                    )
                    else -> listOf(
                        FakeStreamChunk.ToolCall(
                            toolName = "mcp__local_dev_mcp__get_status",
                            arguments = buildJsonObject {
                                put("scope", "ci")
                            },
                        ),
                    )
                }
            },
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("shell_compact").assertIsDisplayed()

            // Verify top-level navigation strictly remains 4 tabs.
            assertEquals(4, CinchRtDestination.entries.size)
            composeRule.onNodeWithTag("nav_models").assertIsDisplayed()
            composeRule.onNodeWithTag("nav_chat").assertIsDisplayed()
            composeRule.onNodeWithTag("nav_benchmark").assertIsDisplayed()
            composeRule.onNodeWithTag("nav_workspace").assertIsDisplayed()

            // Open ToolsManagementModal from WorkspaceScreen and dismiss.
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_open_tools_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("tools_modal").assertIsDisplayed()
            composeRule.onNodeWithTag("tools_modal_compact").assertIsDisplayed()
            composeRule.onNodeWithTag("tools_modal_close_button").performClick()
            composeRule.waitForIdle()
            assertEquals(0, composeRule.onAllNodesWithTag("tools_modal").fetchSemanticsNodes().size)

            // Navigate to ChatScreen, load model, open config, and launch ToolsManagementModal.
            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_compact_layout").assertIsDisplayed()

            composeRule.onNodeWithTag("chat_empty_load_model_button").performClick()
            waitUntilWithMainLooper {
                fakeEngine.activeBackend != null
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("chat_toggle_config_button").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_runtime_sheet").assertIsDisplayed()

            composeRule.onNodeWithTag("chat_open_tools_button").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("tools_modal").assertIsDisplayed()

            // 1. Add localhost HTTP MCP server with Keystore secret and discover tools via MockWebServer.
            composeRule.onNodeWithTag("tools_tab_mcp").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("mcp_add_server_button").performClick()
            composeRule.onNodeWithTag("mcp_form_name_input").performTextInput("Local Dev MCP")
            composeRule.onNodeWithTag("mcp_form_endpoint_input")
                .performScrollTo()
                .performTextInput("http://127.0.0.1:${mockMcpServer.port}/mcp")
            composeRule.onNodeWithTag("mcp_form_allow_localhost_switch").performScrollTo().performClick()
            composeRule.onNodeWithTag("mcp_form_auth_secret_input")
                .performScrollTo()
                .performTextInput(TEST_MCP_SECRET)
            composeRule.onNodeWithTag("mcp_form_save_button").performScrollTo().performClick()

            waitUntilWithMainLooper(
                failureInfo = { "servers=${container.mcpServersRepository.servers.value.size}" },
            ) {
                container.mcpServersRepository.servers.value.size == 1
            }
            val savedServer = container.mcpServersRepository.servers.value.first()
            assertEquals(TEST_MCP_SECRET, toolSecretStore.getSecret(ToolSecretIds.mcpServer(savedServer.id)))

            composeRule.onNodeWithTag("mcp_server_test_button_${savedServer.id}")
                .performScrollTo()
                .performClick()
            waitForMcpServerSync(serverId = savedServer.id, expectedToolCount = 1)
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("mcp_tool_readonly_hint_${savedServer.id}_get_status")
                .performScrollTo()
                .assertIsDisplayed()

            // 2. Add a Termux Shell Custom Tool.
            composeRule.onNodeWithTag("tools_tab_custom").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("custom_add_tool_button").performClick()
            composeRule.onNodeWithTag("custom_form_name_input").performScrollTo().performTextInput("Repo Check")
            composeRule.onNodeWithTag("custom_form_description_input")
                .performScrollTo()
                .performTextInput("Checks workspace target")
            composeRule.onNodeWithTag("custom_form_add_param_button").performScrollTo().performClick()
            composeRule.onNodeWithTag("custom_param_name_0").performScrollTo().performTextInput("target")
            composeRule.onNodeWithTag("custom_form_executable_input").performScrollTo().performTextInput("echo")
            composeRule.onNodeWithTag("custom_form_args_input").performScrollTo().performTextInput("{{target}}")
            composeRule.onNodeWithTag("custom_form_save_button").performScrollTo().performClick()

            waitUntilWithMainLooper(
                failureInfo = { "customTools=${container.customToolsRepository.tools.value.size}" },
            ) {
                container.customToolsRepository.tools.value.size == 1
            }

            // Close modal and verify Chat controls show active external tool count (2).
            composeRule.onNodeWithTag("tools_modal_close_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_open_tools_button").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText("Tools & MCP (2)").assertIsDisplayed()

            // Enable Agent Mode and collapse config card so conversation timeline has full space.
            composeRule.onNodeWithTag("chat_agent_mode_switch")
                .performScrollTo()
                .assertIsOff()
                .performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_agent_mode_switch").assertIsOn()
            composeRule.onNodeWithText("Done").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()

            // Switch to manual clock before starting generation (TypingIndicator uses infinite animation).
            composeRule.mainClock.autoAdvance = false
            composeRule.onNodeWithTag("chat_composer_input").performTextInput("Run MCP and custom tools")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            // Step 0: MCP tool pauses for HITL approval even though readOnlyHint=true.
            waitUntilWithClock(timeoutMs = 10_000L) {
                container.chatSessionController.uiState.value.pendingApprovalCallId != null
            }
            val mcpCallId = container.chatSessionController.uiState.value.pendingApprovalCallId!!
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onNodeWithText("mcp__local_dev_mcp__get_status").assertIsDisplayed()
            composeRule.onNodeWithText("MCP").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_hitl_approve_$mcpCallId").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_hitl_reject_$mcpCallId").assertIsDisplayed()

            composeRule.onNodeWithTag("chat_hitl_approve_$mcpCallId").performClick()

            // Step 1: Custom tool pauses for HITL approval with "Custom" badge.
            waitUntilWithClock(timeoutMs = 10_000L) {
                val pending = container.chatSessionController.uiState.value.pendingApprovalCallId
                pending != null && pending != mcpCallId
            }
            val customCallId = container.chatSessionController.uiState.value.pendingApprovalCallId!!
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onNodeWithTag("chat_messages_list").performTouchInput { swipeUp() }
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onNodeWithText("custom__repo_check").assertIsDisplayed()
            composeRule.onNodeWithText("Custom").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_hitl_approve_$customCallId")
                .assertIsDisplayed()
                .performClick()

            // Step 2: Final response completes using outputs from both tools.
            waitUntilWithClock(timeoutMs = 10_000L) {
                !container.chatSessionController.uiState.value.isGenerating &&
                    composeRule.onAllNodesWithText("MCP status and custom repo check succeeded.")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }
            advanceComposeFramesOnly(totalMs = 64L)

            assertEquals(listOf("get_status"), mcpToolCalls)
            assertTrue(capturedAuthHeaders.any { it == "Bearer $TEST_MCP_SECRET" })
            assertTrue(fakeCommandExecutor.executedCommands.any { it.contains("'src'") })
            assertTrue(capturedPrompts.any { it.contains("CI green for scope=ci") && it.contains("[REDACTED]") })
            assertTrue(capturedPrompts.any { it.contains("custom-shell-ok:src") })

            // Verify Keystore secret never leaks into UI, timeline, or persisted JSON files.
            assertEquals(
                0,
                composeRule.onAllNodesWithText(TEST_MCP_SECRET, substring = true).fetchSemanticsNodes().size,
            )
            val serializedMessages = container.chatSessionController.uiState.value.messages
                .joinToString("\n") { turn ->
                    turn.text + "\n" + turn.toolCalls.joinToString("\n") { it.output.orEmpty() + it.argumentsJson }
                }
            assertFalse(serializedMessages.contains(TEST_MCP_SECRET))
            assertTrue(serializedMessages.contains("[REDACTED]"))
            assertFalse(File(filesDir, "mcp_servers.json").readText().contains(TEST_MCP_SECRET))
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w840dp-h900dp")
    fun expandedLayout_opensModalFromWorkspaceAndChat_andGatesMcpCallWithHitlRejection() {
        val capturedPrompts = mutableListOf<String>()
        fakeEngine.config = fakeEngine.config.copy(
            chunkMatcher = { prompt ->
                capturedPrompts.add(prompt)
                if (prompt.contains("[Step 1]")) {
                    listOf(
                        FakeStreamChunk.Answer("MCP tool execution was rejected by user."),
                    )
                } else {
                    listOf(
                        FakeStreamChunk.ToolCall(
                            toolName = "mcp__local_dev_mcp__get_status",
                            arguments = buildJsonObject { put("scope", "ci") },
                        ),
                    )
                }
            },
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("shell_expanded").assertIsDisplayed()
            assertEquals(4, CinchRtDestination.entries.size)

            // Open modal from WorkspaceScreen in expanded layout.
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_expanded_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_open_tools_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("tools_modal_expanded").assertIsDisplayed()
            composeRule.onNodeWithTag("tools_modal_close_button").performClick()
            composeRule.waitForIdle()

            // Navigate to ChatScreen in expanded layout and configure MCP server via modal.
            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_expanded_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_toggle_config_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_runtime_inspector").assertIsDisplayed()

            composeRule.onNodeWithTag("chat_open_tools_button").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("tools_modal_expanded").assertIsDisplayed()

            composeRule.onNodeWithTag("tools_tab_mcp").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("mcp_add_server_button").performClick()
            composeRule.onNodeWithTag("mcp_form_name_input").performTextInput("Local Dev MCP")
            composeRule.onNodeWithTag("mcp_form_endpoint_input")
                .performScrollTo()
                .performTextInput("http://127.0.0.1:${mockMcpServer.port}/mcp")
            composeRule.onNodeWithTag("mcp_form_allow_localhost_switch").performScrollTo().performClick()
            composeRule.onNodeWithTag("mcp_form_save_button").performScrollTo().performClick()

            waitUntilWithMainLooper(
                failureInfo = { "servers=${container.mcpServersRepository.servers.value.size}" },
            ) {
                container.mcpServersRepository.servers.value.size == 1
            }
            val savedServer = container.mcpServersRepository.servers.value.first()
            composeRule.onNodeWithTag("mcp_server_test_button_${savedServer.id}")
                .performScrollTo()
                .performClick()
            waitForMcpServerSync(serverId = savedServer.id, expectedToolCount = 1)
            composeRule.onNodeWithTag("tools_modal_close_button").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithText("Tools & MCP (1)").assertIsDisplayed()

            // Switch to manual clock for model load + agent loop.
            composeRule.mainClock.autoAdvance = false
            composeRule.onNodeWithTag("chat_load_model_button").performClick()
            waitUntilWithClock {
                fakeEngine.activeBackend != null
            }

            composeRule.onNodeWithTag("chat_agent_mode_switch").performClick()
            advanceComposeFramesOnly(totalMs = 64L)
            composeRule.onNodeWithTag("chat_toggle_config_button").performClick()
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onNodeWithTag("chat_composer_input").performTextInput("Check CI status")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            waitUntilWithClock(timeoutMs = 10_000L) {
                container.chatSessionController.uiState.value.pendingApprovalCallId != null
            }
            val pendingCallId = container.chatSessionController.uiState.value.pendingApprovalCallId!!
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onNodeWithText("mcp__local_dev_mcp__get_status").assertIsDisplayed()
            composeRule.onNodeWithText("MCP").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_hitl_reject_$pendingCallId")
                .assertIsDisplayed()
                .performClick()

            waitUntilWithClock(timeoutMs = 10_000L) {
                !container.chatSessionController.uiState.value.isGenerating &&
                    composeRule.onAllNodesWithText("MCP tool execution was rejected by user.")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }
            advanceComposeFramesOnly(totalMs = 64L)

            assertTrue(mcpToolCalls.isEmpty())
            assertTrue(capturedPrompts.any { it.contains("mcp__local_dev_mcp__get_status") })
            composeRule.onNodeWithText("Rejected").assertIsDisplayed()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun mcpServerTestRefresh_httpError_drainsIoResumptionAndSurfacesLastError_thenRecovers() {
        failMcpRequests.set(true)

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_open_tools_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("tools_modal").assertIsDisplayed()

            composeRule.onNodeWithTag("tools_tab_mcp").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("mcp_add_server_button").performClick()
            composeRule.onNodeWithTag("mcp_form_name_input").performTextInput("Flaky Dev MCP")
            composeRule.onNodeWithTag("mcp_form_endpoint_input")
                .performScrollTo()
                .performTextInput("http://127.0.0.1:${mockMcpServer.port}/mcp")
            composeRule.onNodeWithTag("mcp_form_allow_localhost_switch").performScrollTo().performClick()
            composeRule.onNodeWithTag("mcp_form_auth_secret_input")
                .performScrollTo()
                .performTextInput(TEST_MCP_SECRET)
            composeRule.onNodeWithTag("mcp_form_save_button").performScrollTo().performClick()

            waitUntilWithMainLooper(
                failureInfo = { "servers=${container.mcpServersRepository.servers.value.size}" },
            ) {
                container.mcpServersRepository.servers.value.size == 1
            }
            val savedServer = container.mcpServersRepository.servers.value.first()

            composeRule.onNodeWithTag("mcp_server_test_button_${savedServer.id}")
                .performScrollTo()
                .performClick()

            waitUntilWithMainLooper(
                timeoutMs = 5_000L,
                failureInfo = {
                    val server = container.mcpServersRepository.getById(savedServer.id)
                    "serverId=${savedServer.id}, lastError=${server?.lastError}, " +
                        "cachedTools=${server?.cachedTools?.size}, mockRequests=${mockMcpServer.requestCount}"
                },
            ) {
                val server = container.mcpServersRepository.getById(savedServer.id)
                !server?.lastError.isNullOrBlank() &&
                    composeRule.onAllNodesWithText("Last sync error:", substring = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }

            val failedServer = container.mcpServersRepository.getById(savedServer.id)
            assertNotNull(failedServer)
            assertTrue(failedServer!!.lastError.orEmpty().contains("500"))
            assertFalse(failedServer.lastError.orEmpty().contains(TEST_MCP_SECRET))
            assertTrue(failedServer.cachedTools.isEmpty())
            composeRule.onNodeWithTag("tools_error_banner").assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText(TEST_MCP_SECRET, substring = true).fetchSemanticsNodes().size,
            )

            val syncFailure = try {
                waitForMcpServerSync(serverId = savedServer.id, expectedToolCount = 1)
                null
            } catch (e: SyncFailureAssertion) {
                e
            }
            assertNotNull(syncFailure)
            assertTrue(syncFailure!!.message.orEmpty().contains("500"))

            // Restore healthy MCP responses and retry Test & Refresh; lastError clears and tool is discovered.
            failMcpRequests.set(false)
            composeRule.onNodeWithTag("mcp_server_test_button_${savedServer.id}")
                .performScrollTo()
                .performClick()

            waitUntilWithMainLooper(
                timeoutMs = 5_000L,
                failureInfo = {
                    val server = container.mcpServersRepository.getById(savedServer.id)
                    "serverId=${savedServer.id}, cachedTools=${server?.cachedTools?.size}, " +
                        "lastSyncEpochMs=${server?.lastSyncEpochMs}, lastError=${server?.lastError}, " +
                        "mockRequests=${mockMcpServer.requestCount}, authHeadersSeen=${capturedAuthHeaders.size}"
                },
            ) {
                val server = container.mcpServersRepository.getById(savedServer.id)
                server != null &&
                    server.lastError == null &&
                    server.cachedTools.size == 1 &&
                    server.lastSyncEpochMs != null &&
                    composeRule.onAllNodesWithText("Discovered Tools (1)")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }
            val recoveredServer = container.mcpServersRepository.getById(savedServer.id)
            assertNotNull(recoveredServer)
            assertNull(recoveredServer!!.lastError)
            assertNotNull(recoveredServer.lastSyncEpochMs)
            assertEquals(1, recoveredServer.cachedTools.size)
            assertEquals(
                0,
                composeRule.onAllNodesWithText("Last sync error:", substring = true).fetchSemanticsNodes().size,
            )
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("tools_error_banner").fetchSemanticsNodes().size,
            )
            composeRule.onNodeWithTag("mcp_tool_readonly_hint_${savedServer.id}_get_status")
                .performScrollTo()
                .assertIsDisplayed()
        }
    }

    private class SyncFailureAssertion(message: String) : AssertionError(message)

    /**
     * Drains Robolectric's paused main [Looper] on every `composeRule.waitUntil` poll so
     * `Dispatchers.IO` -> `Dispatchers.Main.immediate` coroutine resumptions execute promptly.
     */
    private fun waitUntilWithMainLooper(
        timeoutMs: Long = 5_000L,
        failureInfo: () -> String = { "" },
        condition: () -> Boolean,
    ) {
        try {
            composeRule.waitUntil(timeoutMillis = timeoutMs) {
                shadowOf(Looper.getMainLooper()).idle()
                condition()
            }
        } catch (e: SyncFailureAssertion) {
            throw e
        } catch (e: Throwable) {
            val extra = failureInfo()
            throw AssertionError(
                "Condition was not satisfied within ${timeoutMs}ms" +
                    if (extra.isNotEmpty()) ": $extra" else "",
                e,
            )
        }
    }

    private fun waitForMcpServerSync(
        serverId: String,
        expectedToolCount: Int = 1,
        timeoutMs: Long = 5_000L,
    ) {
        waitUntilWithMainLooper(
            timeoutMs = timeoutMs,
            failureInfo = {
                val server = container.mcpServersRepository.getById(serverId)
                "serverId=$serverId, cachedTools=${server?.cachedTools?.size}, " +
                    "lastSyncEpochMs=${server?.lastSyncEpochMs}, lastError=${server?.lastError}, " +
                    "mockRequests=${mockMcpServer.requestCount}, authHeadersSeen=${capturedAuthHeaders.size}"
            },
        ) {
            // Drain Compose/Robolectric main looper via fetchSemanticsNodes() before reading
            // repository state so an in-flight sync finishing during waitForIdle() cannot be
            // misreported against a stale pre-idle lastError snapshot.
            val isStillTesting = composeRule.onAllNodesWithText(" Testing...", substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
            val latestServer = container.mcpServersRepository.getById(serverId)
            val lastError = latestServer?.lastError
            if (!isStillTesting &&
                latestServer != null &&
                !lastError.isNullOrBlank() &&
                (latestServer.cachedTools.size != expectedToolCount || latestServer.lastSyncEpochMs == null)
            ) {
                throw SyncFailureAssertion(
                    "MCP server sync failed for '$serverId': lastError=$lastError, " +
                        "mockRequests=${mockMcpServer.requestCount}",
                )
            }
            if (latestServer == null ||
                !lastError.isNullOrBlank() ||
                latestServer.cachedTools.size != expectedToolCount ||
                latestServer.lastSyncEpochMs == null
            ) {
                return@waitUntilWithMainLooper false
            }
            if (expectedToolCount > 0) {
                composeRule.onAllNodesWithText("Discovered Tools ($expectedToolCount)")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            } else {
                composeRule.onAllNodesWithText("Synced 0 tool(s)", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
        }
    }

    private fun waitUntilWithClock(
        timeoutMs: Long = 5_000L,
        stepMs: Long = 20L,
        condition: () -> Boolean,
    ) {
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        var elapsed = 0L
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) {
                break
            }
            if (elapsed >= timeoutMs && System.nanoTime() >= deadlineNanos) {
                val s = container.chatSessionController.uiState.value
                throw AssertionError(
                    "Condition was not satisfied within ${timeoutMs}ms: " +
                        "isGenerating=${s.isGenerating}, pending=${s.pendingApprovalCallId}, " +
                        "err=${s.errorMessage}, lastText=${s.messages.lastOrNull()?.text}",
                )
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
            composeRule.mainClock.advanceTimeBy(stepMs)
            elapsed += stepMs
            if (System.nanoTime() < deadlineNanos) {
                Thread.sleep(5L)
            }
        }
        assertTrue(condition())
    }

    private fun advanceComposeFramesOnly(totalMs: Long, stepMs: Long = 16L) {
        var remaining = totalMs
        while (remaining > 0L) {
            val step = minOf(stepMs, remaining)
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeBy(step)
            remaining -= step
        }
    }

    private fun seedInstalledModel() {
        val modelFile = File(container.modelsDir, "qwen-2.5-coder-3b-int4.litertlm").apply {
            parentFile?.mkdirs()
            writeText("fake-litertlm-model-data")
        }
        runBlocking {
            container.installedModelsRepository.upsert(
                InstalledModelRecord(
                    id = "qwen-2.5-coder-3b-int4",
                    displayName = "Qwen 2.5 Coder 3B (INT4)",
                    filePath = modelFile.absolutePath,
                    fileSizeBytes = modelFile.length(),
                    sha256 = "0".repeat(64),
                    source = ModelSource.CATALOG_DOWNLOAD,
                    installedAtEpochMs = 1_700_000_000_000L,
                    estimatedRamMb = 3200,
                ),
            )
        }
    }

    private fun seedTermuxWorkspace() {
        runBlocking {
            container.workspacesRepository.upsert(
                WorkspaceRecord(
                    id = "ws_termux_test",
                    displayName = "TermuxProject",
                    backing = WorkspaceBacking.TERMUX_POSIX,
                    termuxPath = "/data/data/com.termux/files/home/project",
                    createdAtUtc = "2026-12-02T00:00:00Z",
                    lastOpenedAtUtc = "2026-12-02T00:00:00Z",
                ),
                setActive = true,
            )
        }
    }

    private class RecordingCommandExecutor : CommandExecutor {
        val executedCommands = mutableListOf<String>()

        override suspend fun checkEnvironment(): TermuxEnvironmentStatus = TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.READY,
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            externalAppsConfirmed = true,
            diagnosticMessage = "Ready",
        )

        override suspend fun execute(request: CommandRequest): CommandExecutionResult {
            val shellCmd = request.arguments.lastOrNull().orEmpty()
            executedCommands.add(shellCmd)
            return CommandExecutionResult(
                exitCode = 0,
                stdout = "custom-shell-ok:src",
                stderr = "",
                durationMs = 10L,
            )
        }
    }

    private class InMemoryAesGcmKeyProvider : AesGcmKeyProvider {
        private val keys = mutableMapOf<String, SecretKey>()

        override fun getOrCreateKey(alias: String): SecretKey =
            keys.getOrPut(alias) {
                val generator = KeyGenerator.getInstance("AES")
                generator.init(256)
                generator.generateKey()
            }

        override fun getKeyOrNull(alias: String): SecretKey? = keys[alias]

        override fun deleteKey(alias: String) {
            keys.remove(alias)
        }
    }

    private class FixedMemoryMonitor(
        private val totalRamMb: Long,
        private val availableRamMb: Long,
    ) : DeviceMemoryMonitor {
        override fun deviceTotalRamMb(): Long = totalRamMb
        override fun deviceAvailableRamMb(): Long = availableRamMb
        override fun currentProcessMemoryMb(): Long = 512L
    }

    private class InMemoryHfTokenStore : HfTokenStore {
        private var token: String? = null
        override fun saveToken(token: String) {
            this.token = token.trim().ifEmpty { null }
        }
        override fun getToken(): String? = token
        override fun clearToken() {
            token = null
        }
        override fun hasToken(): Boolean = token != null
        override fun redactSecrets(text: String): String =
            token?.let { text.replace(it, "[REDACTED]") } ?: text
    }

    private companion object {
        const val SECRET_PREFS_NAME = "cinchrt_flow_test_tool_secrets"
        const val TEST_KEY_ALIAS = "cinchrt_flow_test_tool_key"
        const val TEST_MCP_SECRET = "mcp_secret_token_xyz_999"
    }
}
