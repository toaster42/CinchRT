package com.cinchrt.app.ui.chat

import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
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
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.web.WebSearchTokenStore
import com.cinchrt.app.workspace.SafTreeNode
import com.cinchrt.app.workspace.SafTreeRootProvider
import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.engine.FakeStreamChunk
import com.cinchrt.shared.model.InstalledModelRecord
import com.cinchrt.shared.model.ModelSource
import com.cinchrt.shared.web.NetworkConnectivityProvider
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w840dp-h900dp")
class AgenticChatFlowUiTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var fakeEngine: FakeInferenceEngine
    private lateinit var safRootProvider: InMemorySafTreeRootProvider
    private lateinit var webSearchTokenStore: InMemoryWebSearchTokenStore
    private lateinit var connectivityProvider: MutableConnectivityProvider
    private lateinit var container: AppContainer
    private lateinit var helloNode: InMemorySafNode

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")

        fakeEngine = FakeInferenceEngine(
            FakeInferenceConfig(
                defaultTokens = listOf("Ready."),
                ttftMs = 15L,
                perTokenDelayMs = 8L,
                peakMemoryMb = 1500L,
            ),
        )
        safRootProvider = InMemorySafTreeRootProvider()
        webSearchTokenStore = InMemoryWebSearchTokenStore()
        connectivityProvider = MutableConnectivityProvider(online = false)

        container = AppContainer.createForTesting(
            context = context,
            filesDir = filesDir,
            cacheDir = cacheDir,
            inferenceEngine = fakeEngine,
            memoryMonitor = FixedMemoryMonitor(totalRamMb = 12_288L, availableRamMb = 6_400L),
            hfTokenStore = InMemoryHfTokenStore(),
            mainDispatcher = Dispatchers.Main.immediate,
            safTreeRootProvider = safRootProvider,
            connectivityProvider = connectivityProvider,
            webSearchTokenStore = webSearchTokenStore,
        )
        AppContainerHolder.setForTesting(container)

        seedInstalledModel()
        helloNode = seedSafWorkspace()
    }

    @After
    fun tearDown() {
        AppContainerHolder.reset()
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun compactLayoutExposesAgentControlsBoundedScrollWebSearchKeyAndRedaction() {
        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("chat_compact_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_slim_toolbar").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_messages_list").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_composer_input")
                .assertIsDisplayed()
                .assertHeightIsAtLeast(36.dp)
            composeRule.onNodeWithTag("chat_send_button")
                .assertIsDisplayed()
                .assertHeightIsAtLeast(36.dp)
                .assertWidthIsAtLeast(36.dp)

            // Compact composer dock shows model+backend pill, Agent, HITL, and Think chips (AC-5).
            composeRule.onNodeWithTag("chat_model_pill").assertIsDisplayed()
            composeRule.onNodeWithText("Auto", substring = true).assertIsDisplayed()
            composeRule.onNodeWithTag("chat_agent_chip").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("chat_hitl_chip").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("chat_think_chip").performScrollTo().assertIsDisplayed()

            // Workspace and connectivity badges live in the slim toolbar, always visible.
            composeRule.onNodeWithTag("chat_workspace_badge").assertIsDisplayed()
            composeRule.onNodeWithText("CinchRepo").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_connectivity_badge")
                .assertIsDisplayed()
                .assertContentDescriptionContains("offline", substring = true, ignoreCase = true)

            // Flip connectivity online and refresh via toolbar badge tap.
            connectivityProvider.online = true
            composeRule.onNodeWithTag("chat_connectivity_badge").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_connectivity_badge")
                .assertContentDescriptionContains("online", substring = true, ignoreCase = true)

            // Open Runtime Config ModalBottomSheet.
            composeRule.onNodeWithTag("chat_toggle_config_button").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_runtime_sheet").assertIsDisplayed()

            composeRule.onNodeWithTag("chat_agent_mode_switch")
                .performScrollTo()
                .assertIsDisplayed()
                .assertIsOff()
                .performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_agent_mode_switch").assertIsOn()

            // Verify HITL policy chips and Thinking controls inside the sheet.
            composeRule.onNodeWithTag("chat_hitl_mode_STRICT_ASK_ALL")
                .performScrollTo()
                .assertIsDisplayed()
            composeRule.onNodeWithTag("chat_hitl_mode_AUTO_READ_GATE_MUTATING")
                .performScrollTo()
                .assertIsSelected()
            composeRule.onNodeWithTag("chat_hitl_mode_SESSION_TRUST")
                .performScrollTo()
                .assertIsDisplayed()

            composeRule.onNodeWithTag("chat_thinking_toggle")
                .performScrollTo()
                .assertIsDisplayed()
                .assertIsOn()
            composeRule.onNodeWithTag("chat_thinking_budget_slider")
                .performScrollTo()
                .assertIsDisplayed()
            composeRule.onNodeWithTag("chat_thinking_budget_preset_1024")
                .performScrollTo()
                .performClick()
            composeRule.waitForIdle()
            assertEquals(1024, container.chatSessionController.uiState.value.generationConfig.thinkingTokenBudget)

            composeRule.onNodeWithTag("chat_web_search_key_button")
                .performScrollTo()
                .assertIsDisplayed()

            // Dismiss sheet and verify composer remains intact and unclipped.
            composeRule.onNodeWithText("Done").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_composer_input")
                .assertIsDisplayed()
                .assertHeightIsAtLeast(36.dp)
            composeRule.onNodeWithTag("chat_send_button")
                .assertIsDisplayed()
                .assertHeightIsAtLeast(36.dp)
                .assertWidthIsAtLeast(36.dp)
        }
    }

    @Test
    fun webSearchApiKeyDialogValidatesRedactsSavesAndClearsKey() {
        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_chat").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_toggle_config_button").performClick()
            composeRule.waitForIdle()

            // Test Web Search API key dialog: invalid whitespace input redacts secret.
            composeRule.onNodeWithTag("chat_web_search_key_button")
                .performScrollTo()
                .performClick()
            composeRule.waitForIdle()

            val invalidSecret = "bsa_secretKey WithSpace"
            composeRule.onNodeWithTag("chat_web_search_key_input").performTextInput(invalidSecret)
            composeRule.onNodeWithTag("chat_web_search_key_save").performClick()
            composeRule.waitForIdle()

            assertFalse(webSearchTokenStore.hasToken())
            composeRule.onNodeWithText("[REDACTED]", substring = true).assertIsDisplayed()
            assertEquals(
                0,
                composeRule.onAllNodesWithText("bsa_secretKey", substring = true).fetchSemanticsNodes().size,
            )

            // Save valid API key, verify masked preview, then clear.
            composeRule.onNodeWithTag("chat_web_search_key_button")
                .performScrollTo()
                .performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_web_search_key_input").performTextInput("bsa_validApiKey1234")
            composeRule.onNodeWithTag("chat_web_search_key_save").performClick()
            composeRule.waitForIdle()

            assertEquals("bsa_validApiKey1234", webSearchTokenStore.getToken())
            composeRule.onNodeWithText("Brave Key (Saved)").assertIsDisplayed()

            composeRule.onNodeWithTag("chat_web_search_key_button")
                .performScrollTo()
                .performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Current key: bsa••••••1234").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_web_search_key_clear").performClick()
            composeRule.waitForIdle()
            assertFalse(webSearchTokenStore.hasToken())
        }
    }

    @Test
    fun expandedLayoutAgentLoopReadsFileShowsInlineDiffApprovesPatchAndCopiesAnswerOnly() {
        assertEquals(
            setOf(
                "list_files",
                "read_file",
                "search_files",
                "apply_patch",
                "run_command",
                "git_status",
                "git_diff",
                "web_search",
                "fetch_url",
            ),
            container.toolRegistry.listToolNames().toSet(),
        )

        val expectedPatch = """
            --- a/Hello.kt
            +++ b/Hello.kt
            @@ -1,3 +1,3 @@
             fun greet() {
            -    println("old")
            +    println("new")
             }
        """.trimIndent()

        fakeEngine.config = fakeEngine.config.copy(
            chunkMatcher = { prompt ->
                when {
                    prompt.contains("[Step 2]") -> listOf(
                        FakeStreamChunk.Thinking("Patch succeeded cleanly."),
                        FakeStreamChunk.Answer("Updated `Hello.kt` to print `new`."),
                    )
                    prompt.contains("[Step 1]") -> listOf(
                        FakeStreamChunk.Thinking("Preparing unified diff for Hello.kt."),
                        FakeStreamChunk.ToolCall(
                            toolName = "apply_patch",
                            arguments = buildJsonObject {
                                put("path", "Hello.kt")
                                put("patch", expectedPatch)
                            },
                        ),
                    )
                    else -> listOf(
                        FakeStreamChunk.Thinking("Inspecting Hello.kt before patching."),
                        FakeStreamChunk.ToolCall(
                            toolName = "read_file",
                            arguments = buildJsonObject {
                                put("path", "Hello.kt")
                            },
                        ),
                    )
                }
            },
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.mainClock.autoAdvance = false
            advanceComposeFramesOnly(totalMs = 64L)
            composeRule.onNodeWithTag("nav_chat").performClick()
            advanceComposeFramesOnly(totalMs = 64L)
            composeRule.onNodeWithTag("chat_expanded_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_toggle_config_button").performClick()
            advanceComposeFramesOnly(totalMs = 64L)
            composeRule.onNodeWithTag("chat_runtime_inspector").assertIsDisplayed()

            composeRule.onNodeWithTag("chat_load_model_button").performClick()
            waitUntilWithClock {
                fakeEngine.activeBackend != null
            }

            // Enable Agent Mode & verify offline badge in slim toolbar.
            composeRule.onNodeWithTag("chat_agent_mode_switch").performClick()
            advanceComposeFramesOnly(totalMs = 64L)
            composeRule.onNodeWithTag("chat_connectivity_badge")
                .assertIsDisplayed()
                .assertContentDescriptionContains("offline", substring = true, ignoreCase = true)

            // Verify Session Trust banner remains visible even when the inspector is closed!
            composeRule.onNodeWithTag("chat_hitl_mode_SESSION_TRUST").performClick()
            advanceComposeFramesOnly(totalMs = 64L)
            composeRule.onNodeWithTag("chat_toggle_config_button").performClick()
            advanceComposeFramesOnly(totalMs = 64L)
            composeRule.onNodeWithTag("chat_session_trust_banner").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_session_trust_revoke_button").performClick()
            advanceComposeFramesOnly(totalMs = 64L)
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("chat_session_trust_banner").fetchSemanticsNodes().size,
            )
            assertEquals(
                HitlApprovalMode.AUTO_READ_GATE_MUTATING,
                container.chatSessionController.uiState.value.hitlApprovalMode,
            )

            // Send agentic prompt: read_file auto-runs, then apply_patch pauses for HITL approval.
            composeRule.onNodeWithTag("chat_composer_input").performTextInput("Update Hello.kt greeting")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            waitUntilWithClock(timeoutMs = 10_000L) {
                container.chatSessionController.uiState.value.pendingApprovalCallId != null
            }
            val pendingCallId = container.chatSessionController.uiState.value.pendingApprovalCallId!!
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onNodeWithText("read_file").assertIsDisplayed()
            composeRule.onNodeWithText("apply_patch").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_inline_diff_$pendingCallId").assertIsDisplayed()
            composeRule.onNodeWithText("+1 / -1 (1 hunk)").assertIsDisplayed()

            // Scroll the message list so the inline diff Approve button is unobstructed in viewport.
            composeRule.onNodeWithTag("chat_messages_list").performTouchInput { swipeUp() }
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onNodeWithTag("chat_hitl_approve_$pendingCallId")
                .assertIsDisplayed()
                .performClick()
            waitUntilWithClock(
                timeoutMs = 10_000L,
                failureInfo = {
                    val s = container.chatSessionController.uiState.value
                    "isGenerating=${s.isGenerating}, pending=${s.pendingApprovalCallId}, err=${s.errorMessage}, lastText=${s.messages.lastOrNull()?.text}, calls=${s.messages.lastOrNull()?.toolCalls}"
                },
            ) {
                !container.chatSessionController.uiState.value.isGenerating &&
                    composeRule.onAllNodesWithText("Updated Hello.kt to print new.")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }
            advanceComposeFramesOnly(totalMs = 64L)

            assertTrue(helloNode.readText().contains("println(\"new\")"))
            assertFalse(helloNode.readText().contains("println(\"old\")"))

            // Copy button copies ONLY turn.text (excluding thinking text and tool call output).
            val assistantTurn = container.chatSessionController.uiState.value.messages.last()
            composeRule.onNodeWithTag("chat_copy_message_${assistantTurn.id}")
                .assertIsDisplayed()
                .performClick()
            advanceComposeFramesOnly(totalMs = 64L)

            val clipboard = context.getSystemService(ClipboardManager::class.java)
            assertNotNull(clipboard)
            val copied = clipboard?.primaryClip?.getItemAt(0)?.text?.toString()
            assertEquals("Updated `Hello.kt` to print `new`.", copied)
            assertFalse(copied.orEmpty().contains("Inspecting Hello.kt"))
            assertFalse(copied.orEmpty().contains("apply_patch"))
        }
    }

    @Test
    fun hitlRejectLeavesDiskUntouchedAndShowsRejectedBadge() {
        val expectedPatch = """
            --- a/Hello.kt
            +++ b/Hello.kt
            @@ -1,3 +1,3 @@
             fun greet() {
            -    println("old")
            +    println("new")
             }
        """.trimIndent()

        fakeEngine.config = fakeEngine.config.copy(
            chunkMatcher = { prompt ->
                if (prompt.contains("[Step 1]")) {
                    listOf(
                        FakeStreamChunk.Answer("Patch was rejected by user; file unchanged."),
                    )
                } else {
                    listOf(
                        FakeStreamChunk.ToolCall(
                            toolName = "apply_patch",
                            arguments = buildJsonObject {
                                put("path", "Hello.kt")
                                put("patch", expectedPatch)
                            },
                        ),
                    )
                }
            },
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.mainClock.autoAdvance = false
            advanceComposeFramesOnly(totalMs = 64L)
            composeRule.onNodeWithTag("nav_chat").performClick()
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onNodeWithTag("chat_empty_load_model_button").performClick()
            waitUntilWithClock {
                fakeEngine.activeBackend != null
            }

            composeRule.onNodeWithTag("chat_agent_chip").performClick()
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onNodeWithTag("chat_composer_input").performTextInput("Patch Hello.kt")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            waitUntilWithClock(timeoutMs = 10_000L) {
                container.chatSessionController.uiState.value.pendingApprovalCallId != null
            }
            val pendingCallId = container.chatSessionController.uiState.value.pendingApprovalCallId!!
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onNodeWithTag("chat_hitl_reject_$pendingCallId").performClick()
            waitUntilWithClock(timeoutMs = 10_000L) {
                !container.chatSessionController.uiState.value.isGenerating &&
                    composeRule.onAllNodesWithText("Rejected").fetchSemanticsNodes().isNotEmpty()
            }
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onAllNodesWithText("Rejected").onFirst().assertIsDisplayed()
            assertTrue(helloNode.readText().contains("println(\"old\")"))
            assertFalse(helloNode.readText().contains("println(\"new\")"))
        }
    }

    @Test
    fun thinkingAccordionUpdatesLiveAutoCollapsesOnAnswerStartAndExpandsOnClick() {
        fakeEngine.config = fakeEngine.config.copy(
            ttftMs = 20L,
            perTokenDelayMs = 150L,
            chunkMatcher = {
                listOf(
                    FakeStreamChunk.Thinking("Step 1: checking AST."),
                    FakeStreamChunk.Thinking(" Step 2: verifying types."),
                    FakeStreamChunk.Answer("Final verified answer."),
                )
            },
        )

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.mainClock.autoAdvance = false
            advanceComposeFramesOnly(totalMs = 64L)
            composeRule.onNodeWithTag("nav_chat").performClick()
            advanceComposeFramesOnly(totalMs = 64L)

            composeRule.onNodeWithTag("chat_empty_load_model_button").performClick()
            waitUntilWithClock {
                fakeEngine.activeBackend != null
            }

            composeRule.onNodeWithTag("chat_composer_input").performTextInput("Analyze AST")
            composeRule.onNodeWithTag("chat_send_button").performClick()

            // Live thinking state: accordion visible and expanded while thinking before answer starts.
            waitUntilWithClock {
                composeRule.onAllNodesWithText("Thinking…").fetchSemanticsNodes().isNotEmpty()
            }
            val turnId = container.chatSessionController.uiState.value.messages.last().id
            composeRule.onNodeWithTag("chat_thinking_accordion_$turnId").assertIsDisplayed()
            composeRule.onNodeWithTag("chat_thinking_content_$turnId").assertIsDisplayed()
            composeRule.onNodeWithText("Step 1: checking AST.", substring = true).assertIsDisplayed()

            // Once answer arrives and thinking finishes, accordion auto-collapses.
            waitUntilWithClock {
                !container.chatSessionController.uiState.value.isGenerating &&
                    composeRule.onAllNodesWithText("Final verified answer.").fetchSemanticsNodes().isNotEmpty()
            }
            advanceComposeFramesOnly(totalMs = 64L)
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("chat_thinking_content_$turnId").fetchSemanticsNodes().size,
            )

            // Clicking accordion re-expands full thinking trace.
            composeRule.onNodeWithTag("chat_thinking_accordion_$turnId").performClick()
            advanceComposeFramesOnly(totalMs = 64L)
            composeRule.onNodeWithTag("chat_thinking_content_$turnId").assertIsDisplayed()
            composeRule.onNodeWithText("Step 1: checking AST. Step 2: verifying types.").assertIsDisplayed()
        }
    }

    private fun waitUntilWithClock(
        timeoutMs: Long = 5_000L,
        stepMs: Long = 20L,
        failureInfo: () -> String = { "" },
        condition: () -> Boolean,
    ) {
        var elapsed = 0L
        while (!condition()) {
            if (elapsed >= timeoutMs) {
                val extra = failureInfo()
                throw AssertionError("Condition was not satisfied within ${timeoutMs}ms" + if (extra.isNotEmpty()) ": $extra" else "")
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
            composeRule.mainClock.advanceTimeBy(stepMs)
            elapsed += stepMs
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

    private fun seedSafWorkspace(): InMemorySafNode {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ACinchRepo"
        val root = InMemorySafNode(name = "CinchRepo", isDir = true)
        val fileNode = root.addChildFile(
            name = "Hello.kt",
            text = "fun greet() {\n    println(\"old\")\n}\n",
        )
        safRootProvider.roots[treeUri] = root
        runBlocking {
            container.workspacesRepository.upsert(
                WorkspaceRecord(
                    id = "ws_test_1",
                    displayName = "CinchRepo",
                    backing = WorkspaceBacking.SAF_TREE,
                    safTreeUri = treeUri,
                    createdAtUtc = "2026-11-27T00:00:00Z",
                    lastOpenedAtUtc = "2026-11-27T00:00:00Z",
                ),
                setActive = true,
            )
        }
        return fileNode
    }

    private class MutableConnectivityProvider(
        @Volatile var online: Boolean = false,
    ) : NetworkConnectivityProvider {
        override fun isOnline(): Boolean = online
    }

    private class InMemoryWebSearchTokenStore : WebSearchTokenStore {
        private var token: String? = null

        override fun saveToken(token: String) {
            val normalized = token.trim()
            if (normalized.isEmpty()) {
                this.token = null
                return
            }
            require(normalized.all { it in '\u0021'..'\u007e' }) {
                "Invalid Brave Search API key '$normalized': must not contain whitespace."
            }
            this.token = normalized
        }

        override fun getToken(): String? = token
        override fun clearToken() {
            token = null
        }
        override fun hasToken(): Boolean = token != null
        override fun redactSecrets(text: String): String =
            token?.let { text.replace(it, "[REDACTED]") } ?: text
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

    private class InMemorySafTreeRootProvider : SafTreeRootProvider {
        val roots = linkedMapOf<String, InMemorySafNode>()
        override fun openRoot(treeUri: String): SafTreeNode? = roots[treeUri]
    }

    private class InMemorySafNode(
        override val name: String,
        private val isDir: Boolean,
        private var contentBytes: ByteArray = ByteArray(0),
    ) : SafTreeNode {
        private val children = linkedMapOf<String, InMemorySafNode>()

        override val isDirectory: Boolean get() = isDir
        override val isFile: Boolean get() = !isDir
        override val sizeBytes: Long get() = if (isDir) 0L else contentBytes.size.toLong()

        fun addChildFile(name: String, text: String): InMemorySafNode {
            val child = InMemorySafNode(
                name = name,
                isDir = false,
                contentBytes = text.toByteArray(Charsets.UTF_8),
            )
            children[name] = child
            return child
        }

        fun readText(): String = contentBytes.toString(Charsets.UTF_8)

        override fun listChildren(): List<SafTreeNode> = children.values.toList()

        override fun findChild(name: String): SafTreeNode? = children[name]

        override fun createDirectory(name: String): SafTreeNode? {
            if (!isDir) return null
            return children[name] ?: InMemorySafNode(name = name, isDir = true).also {
                children[name] = it
            }
        }

        override fun createFile(mimeType: String, name: String): SafTreeNode? {
            if (!isDir) return null
            return children[name] ?: addChildFile(name, "")
        }

        override fun openInputStream(): InputStream? =
            if (isDir) null else ByteArrayInputStream(contentBytes)

        override fun openOutputStreamForOverwrite(): OutputStream? {
            if (isDir) return null
            return object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    contentBytes = toByteArray()
                }
            }
        }
    }
}
