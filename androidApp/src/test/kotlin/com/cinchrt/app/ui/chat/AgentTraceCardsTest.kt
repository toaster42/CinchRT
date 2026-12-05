package com.cinchrt.app.ui.chat

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.cinchrt.app.ui.theme.CinchRtTheme
import com.cinchrt.shared.agent.InlineDiffPreview
import com.cinchrt.shared.agent.ToolApprovalState
import com.cinchrt.shared.agent.ToolCallStatus
import com.cinchrt.shared.agent.ToolCallTrace
import com.cinchrt.shared.agent.ToolRiskTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentTraceCardsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun thinkingTraceCard_isHiddenWhenNotThinkingAndTextBlank() {
        composeRule.setContent {
            CinchRtTheme {
                ThinkingTraceCard(
                    turnId = "turn_empty",
                    thinkingText = "   ",
                    isThinking = false,
                    thinkingDurationMs = 0L,
                    hasAnswerStarted = false,
                )
            }
        }

        assertEquals(
            0,
            composeRule.onAllNodesWithTag("chat_thinking_accordion_turn_empty").fetchSemanticsNodes().size,
        )
    }

    @Test
    fun thinkingTraceCard_autoExpandsWhileThinkingAutoCollapsesOnAnswerAndTogglesOnClick() {
        composeRule.mainClock.autoAdvance = false

        var isThinking by mutableStateOf(true)
        var thinkingText by mutableStateOf("Inspecting workspace files...")
        var thinkingDurationMs by mutableLongStateOf(0L)
        var hasAnswerStarted by mutableStateOf(false)

        composeRule.setContent {
            CinchRtTheme {
                ThinkingTraceCard(
                    turnId = "turn_1",
                    thinkingText = thinkingText,
                    isThinking = isThinking,
                    thinkingDurationMs = thinkingDurationMs,
                    hasAnswerStarted = hasAnswerStarted,
                )
            }
        }

        composeRule.mainClock.advanceTimeBy(160L)
        shadowOf(Looper.getMainLooper()).idle()

        composeRule.onNodeWithTag("chat_thinking_accordion_turn_1").assertIsDisplayed()
        composeRule.onNodeWithText("Thinking…").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_thinking_content_turn_1").assertIsDisplayed()
        composeRule.onNodeWithText("Inspecting workspace files...").assertIsDisplayed()

        // Final answer begins and thinking completes: accordion should auto-collapse.
        isThinking = false
        thinkingDurationMs = 1_500L
        hasAnswerStarted = true
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.mainClock.advanceTimeBy(160L)
        shadowOf(Looper.getMainLooper()).idle()

        composeRule.onNodeWithText("Thought for 1.5 s").assertIsDisplayed()
        assertEquals(
            0,
            composeRule.onAllNodesWithTag("chat_thinking_content_turn_1").fetchSemanticsNodes().size,
        )

        // Manual click re-expands and second click collapses again.
        composeRule.onNodeWithTag("chat_thinking_accordion_turn_1").performClick()
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.mainClock.advanceTimeBy(160L)
        shadowOf(Looper.getMainLooper()).idle()

        composeRule.onNodeWithTag("chat_thinking_content_turn_1").assertIsDisplayed()
        composeRule.onNodeWithText("Inspecting workspace files...").assertIsDisplayed()

        composeRule.onNodeWithTag("chat_thinking_accordion_turn_1").performClick()
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.mainClock.advanceTimeBy(160L)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            0,
            composeRule.onAllNodesWithTag("chat_thinking_content_turn_1").fetchSemanticsNodes().size,
        )
    }

    @Test
    fun thinkingTraceCard_preservesUserToggleWhenAnswerStarts() {
        composeRule.mainClock.autoAdvance = false

        var isThinking by mutableStateOf(true)
        var hasAnswerStarted by mutableStateOf(false)
        var thinkingDurationMs by mutableLongStateOf(0L)

        composeRule.setContent {
            CinchRtTheme {
                ThinkingTraceCard(
                    turnId = "turn_user",
                    thinkingText = "Checking Patch hunk offsets",
                    isThinking = isThinking,
                    thinkingDurationMs = thinkingDurationMs,
                    hasAnswerStarted = hasAnswerStarted,
                )
            }
        }

        composeRule.mainClock.advanceTimeBy(160L)
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.onNodeWithTag("chat_thinking_content_turn_user").assertIsDisplayed()

        // User collapses then re-expands during active thinking, setting userToggled = true.
        composeRule.onNodeWithTag("chat_thinking_accordion_turn_user").performClick()
        composeRule.mainClock.advanceTimeBy(160L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            0,
            composeRule.onAllNodesWithTag("chat_thinking_content_turn_user").fetchSemanticsNodes().size,
        )

        composeRule.onNodeWithTag("chat_thinking_accordion_turn_user").performClick()
        composeRule.mainClock.advanceTimeBy(160L)
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.onNodeWithTag("chat_thinking_content_turn_user").assertIsDisplayed()

        // Answer starts; user-expanded trace remains open.
        isThinking = false
        thinkingDurationMs = 450L
        hasAnswerStarted = true
        composeRule.mainClock.advanceTimeBy(160L)
        shadowOf(Looper.getMainLooper()).idle()

        composeRule.onNodeWithText("Thought for 450 ms").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_thinking_content_turn_user").assertIsDisplayed()
    }

    @Test
    fun inlineDiffCard_displaysMetadataHorizontalScrollDryRunErrorAndApprovalCallbacks() {
        // Exceed 240.dp + scroll delta under Robolectric's 1px/char ShadowPaint metrics.
        val longAddedPayload = (1..25).joinToString(", ") { index -> "argument$index = ${index * 100}" }
        val longAddedLine = "+val updatedCall = executeLongPatchOperation($longAddedPayload)"
        val preview = InlineDiffPreview(
            path = "src/Hello.kt",
            linesAdded = 2,
            linesRemoved = 1,
            hunksCount = 1,
            unifiedDiffText = """
                --- a/src/Hello.kt
                +++ b/src/Hello.kt
                @@ -1,3 +1,4 @@
                 fun greet() {
                -    println("old")
                +    println("new")
                $longAddedLine
                 }
            """.trimIndent(),
            dryRunError = "Dry-run warning: context line offset shifted",
        )

        var showActions by mutableStateOf(true)
        var approvedCount = 0
        var rejectedCount = 0

        composeRule.setContent {
            CinchRtTheme {
                Box(modifier = Modifier.width(240.dp)) {
                    InlineDiffCard(
                        callId = "call_diff_1",
                        preview = preview,
                        showApprovalActions = showActions,
                        onApprove = { approvedCount += 1 },
                        onReject = { rejectedCount += 1 },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("chat_inline_diff_call_diff_1").assertIsDisplayed()
        composeRule.onNodeWithText("src/Hello.kt").assertIsDisplayed()
        composeRule.onNodeWithText("+2 / -1 (1 hunk)").assertIsDisplayed()
        composeRule.onNodeWithText("Dry-run warning: context line offset shifted").assertIsDisplayed()
        composeRule.onNodeWithText("-    println(\"old\")").assertIsDisplayed()
        composeRule.onNodeWithText("+    println(\"new\")").assertIsDisplayed()

        val scrollNode = composeRule.onNode(hasScrollAction())
        val initialAxis = scrollNode.fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.HorizontalScrollAxisRange)
        assertTrue(
            "Expected horizontal scroll range > 0 for long diff line",
            initialAxis != null && initialAxis.maxValue() > 0f,
        )

        scrollNode.performSemanticsAction(SemanticsActions.ScrollBy) { scrollBy ->
            scrollBy(120f, 0f)
        }
        composeRule.waitForIdle()
        val updatedAxis = scrollNode.fetchSemanticsNode()
            .config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue("Expected horizontal scroll offset to advance", updatedAxis.value() > 0f)

        composeRule.onNodeWithTag("chat_hitl_approve_call_diff_1").performClick()
        composeRule.onNodeWithTag("chat_hitl_reject_call_diff_1").performClick()
        assertEquals(1, approvedCount)
        assertEquals(1, rejectedCount)

        showActions = false
        composeRule.waitForIdle()
        assertEquals(
            0,
            composeRule.onAllNodesWithTag("chat_hitl_approve_call_diff_1").fetchSemanticsNodes().size,
        )
        assertEquals(
            0,
            composeRule.onAllNodesWithTag("chat_hitl_reject_call_diff_1").fetchSemanticsNodes().size,
        )
    }

    @Test
    fun toolCallTimelineCard_rendersBadgesAndExpandsArgumentsAndOutput() {
        val trace = ToolCallTrace(
            id = "call_read_1",
            stepIndex = 0,
            toolName = "read_file",
            argumentsJson = """{"path":"src/Main.kt"}""",
            riskTier = ToolRiskTier.READ_ONLY,
            approvalState = ToolApprovalState.AUTO_APPROVED,
            status = ToolCallStatus.SUCCEEDED,
            output = "fun main() = println(\"hello\")",
            durationMs = 14L,
        )

        composeRule.setContent {
            CinchRtTheme {
                ToolCallTimelineCard(
                    trace = trace,
                    onApprove = {},
                    onReject = {},
                )
            }
        }

        composeRule.onNodeWithTag("chat_tool_call_call_read_1").assertIsDisplayed()
        composeRule.onNodeWithText("#1").assertIsDisplayed()
        composeRule.onNodeWithText("read_file").assertIsDisplayed()
        composeRule.onNodeWithText("Read").assertIsDisplayed()
        composeRule.onNodeWithText("Auto").assertIsDisplayed()
        composeRule.onNodeWithText("Succeeded").assertIsDisplayed()
        composeRule.onNodeWithText("14 ms").assertIsDisplayed()
        assertEquals(
            0,
            composeRule.onAllNodesWithText("fun main() = println(\"hello\")").fetchSemanticsNodes().size,
        )

        composeRule.onNodeWithTag("chat_tool_call_toggle_call_read_1").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Arguments").assertIsDisplayed()
        composeRule.onNodeWithText("Output").assertIsDisplayed()
        composeRule.onNodeWithText("fun main() = println(\"hello\")").assertIsDisplayed()
    }

    @Test
    fun toolCallTimelineCard_rendersInlineDiffForPendingApplyPatchAndApproveRejectForShellAndFetch() {
        val patchTrace = ToolCallTrace(
            id = "call_patch_2",
            stepIndex = 1,
            toolName = "apply_patch",
            argumentsJson = """{"path":"src/App.kt","patch":"@@ -1 +1 @@"}""",
            riskTier = ToolRiskTier.MUTATING_FILE,
            approvalState = ToolApprovalState.PENDING,
            status = ToolCallStatus.PENDING_APPROVAL,
            diffPreview = InlineDiffPreview(
                path = "src/App.kt",
                linesAdded = 1,
                linesRemoved = 1,
                hunksCount = 1,
                unifiedDiffText = "@@ -1 +1 @@\n-oldLine()\n+newLine()",
            ),
        )
        val shellTrace = ToolCallTrace(
            id = "call_cmd_3",
            stepIndex = 2,
            toolName = "run_command",
            argumentsJson = """{"command":"./gradlew test"}""",
            riskTier = ToolRiskTier.SHELL_EXEC,
            approvalState = ToolApprovalState.PENDING,
            status = ToolCallStatus.PENDING_APPROVAL,
        )
        val fetchTrace = ToolCallTrace(
            id = "call_fetch_4",
            stepIndex = 3,
            toolName = "fetch_url",
            argumentsJson = """{"url":"https://developer.android.com"}""",
            riskTier = ToolRiskTier.NETWORK_FETCH,
            approvalState = ToolApprovalState.PENDING,
            status = ToolCallStatus.PENDING_APPROVAL,
        )

        val approvedIds = mutableListOf<String>()
        val rejectedIds = mutableListOf<String>()

        composeRule.setContent {
            CinchRtTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    ToolCallTimelineCard(
                        trace = patchTrace,
                        onApprove = { approvedIds.add(it) },
                        onReject = { rejectedIds.add(it) },
                    )
                    ToolCallTimelineCard(
                        trace = shellTrace,
                        onApprove = { approvedIds.add(it) },
                        onReject = { rejectedIds.add(it) },
                    )
                    ToolCallTimelineCard(
                        trace = fetchTrace,
                        onApprove = { approvedIds.add(it) },
                        onReject = { rejectedIds.add(it) },
                    )
                }
            }
        }

        // Apply patch card renders InlineDiffCard with approval actions.
        composeRule.onNodeWithTag("chat_tool_call_call_patch_2").assertIsDisplayed()
        composeRule.onNodeWithText("File Patch").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_inline_diff_call_patch_2").assertIsDisplayed()
        composeRule.onNodeWithText("+1 / -1 (1 hunk)").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_hitl_approve_call_patch_2").performClick()

        // Pending run_command renders Shell badge, arguments, and inline Approve/Reject.
        composeRule.onNodeWithTag("chat_tool_call_call_cmd_3").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Shell").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_hitl_reject_call_cmd_3").performScrollTo().performClick()

        // Pending fetch_url renders Web Fetch badge, arguments, and inline Approve/Reject.
        composeRule.onNodeWithTag("chat_tool_call_call_fetch_4").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Web Fetch").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_hitl_approve_call_fetch_4").performScrollTo().performClick()

        assertEquals(listOf("call_patch_2", "call_fetch_4"), approvedIds)
        assertEquals(listOf("call_cmd_3"), rejectedIds)
    }

    @Test
    fun toolCallTimelineCard_rendersFailedStateWithErrorCodeWhenExpanded() {
        val failedTrace = ToolCallTrace(
            id = "call_fail_5",
            stepIndex = 4,
            toolName = "web_search",
            argumentsJson = """{"query":"litertlm"}""",
            riskTier = ToolRiskTier.NETWORK_READ,
            approvalState = ToolApprovalState.APPROVED,
            status = ToolCallStatus.FAILED,
            output = "Network offline",
            errorCode = "OFFLINE",
            durationMs = 3L,
        )

        composeRule.setContent {
            CinchRtTheme {
                ToolCallTimelineCard(
                    trace = failedTrace,
                    onApprove = {},
                    onReject = {},
                )
            }
        }

        composeRule.onNodeWithText("Web Search").assertIsDisplayed()
        composeRule.onNodeWithText("Approved").assertIsDisplayed()
        composeRule.onNodeWithText("Failed").assertIsDisplayed()
        composeRule.onNodeWithText("3 ms").assertIsDisplayed()

        composeRule.onNodeWithTag("chat_tool_call_toggle_call_fail_5").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Error: OFFLINE").assertIsDisplayed()
        composeRule.onNodeWithText("Network offline").assertIsDisplayed()
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun toolCallTimelineCard_rendersPendingMcpExternalBadgesArgsAndCallbacksCompactAndNarrow() {
        val trace = ToolCallTrace(
            id = "call_mcp_1",
            stepIndex = 0,
            toolName = "mcp__github__get_issue",
            argumentsJson = """{"owner":"cinchrt","repo":"app","issue":42}""",
            riskTier = ToolRiskTier.MCP_EXTERNAL,
            approvalState = ToolApprovalState.PENDING,
            status = ToolCallStatus.PENDING_APPROVAL,
        )
        val expectedFormattedArgs = """
            {
                "owner": "cinchrt",
                "repo": "app",
                "issue": 42
            }
        """.trimIndent()

        var useNarrowContainer by mutableStateOf(false)
        val approvedIds = mutableListOf<String>()
        val rejectedIds = mutableListOf<String>()

        composeRule.setContent {
            CinchRtTheme {
                Box(
                    modifier = if (useNarrowContainer) {
                        Modifier.width(240.dp)
                    } else {
                        Modifier
                    },
                ) {
                    ToolCallTimelineCard(
                        trace = trace,
                        onApprove = { approvedIds.add(it) },
                        onReject = { rejectedIds.add(it) },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("chat_tool_call_call_mcp_1").assertIsDisplayed()
        composeRule.onNodeWithText("#1").assertIsDisplayed()
        composeRule.onNodeWithText("mcp__github__get_issue").assertIsDisplayed()
        composeRule.onNodeWithText("MCP").assertIsDisplayed()
        composeRule.onNodeWithText("Pending").assertIsDisplayed()
        composeRule.onNodeWithText("Approval required").assertIsDisplayed()
        composeRule.onNodeWithText("Arguments").assertIsDisplayed()
        composeRule.onNodeWithText(expectedFormattedArgs).assertIsDisplayed()
        composeRule.onNodeWithTag("chat_hitl_approve_call_mcp_1").assertIsDisplayed().performClick()
        assertEquals(listOf("call_mcp_1"), approvedIds)

        // Verify narrow container (240.dp) keeps approval prompt and action buttons usable.
        useNarrowContainer = true
        composeRule.waitForIdle()

        composeRule.onNodeWithText("MCP").assertIsDisplayed()
        composeRule.onNodeWithText("Pending").assertIsDisplayed()
        composeRule.onNodeWithText("Approval required").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_hitl_approve_call_mcp_1").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_hitl_reject_call_mcp_1").assertIsDisplayed().performClick()
        assertEquals(listOf("call_mcp_1"), rejectedIds)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w840dp-h900dp")
    fun toolCallTimelineCard_rendersPendingCustomToolBadgesArgsAndCallbacksExpanded() {
        val trace = ToolCallTrace(
            id = "call_custom_1",
            stepIndex = 1,
            toolName = "custom__deploy_check",
            argumentsJson = """{"environment":"staging","dryRun":true}""",
            riskTier = ToolRiskTier.CUSTOM_TOOL,
            approvalState = ToolApprovalState.PENDING,
            status = ToolCallStatus.PENDING_APPROVAL,
        )
        val expectedFormattedArgs = """
            {
                "environment": "staging",
                "dryRun": true
            }
        """.trimIndent()

        val approvedIds = mutableListOf<String>()
        val rejectedIds = mutableListOf<String>()

        composeRule.setContent {
            CinchRtTheme {
                ToolCallTimelineCard(
                    trace = trace,
                    onApprove = { approvedIds.add(it) },
                    onReject = { rejectedIds.add(it) },
                )
            }
        }

        composeRule.onNodeWithTag("chat_tool_call_call_custom_1").assertIsDisplayed()
        composeRule.onNodeWithText("#2").assertIsDisplayed()
        composeRule.onNodeWithText("custom__deploy_check").assertIsDisplayed()
        composeRule.onNodeWithText("Custom").assertIsDisplayed()
        composeRule.onNodeWithText("Pending").assertIsDisplayed()
        composeRule.onNodeWithText("Approval required").assertIsDisplayed()
        composeRule.onNodeWithText("Arguments").assertIsDisplayed()
        composeRule.onNodeWithText(expectedFormattedArgs).assertIsDisplayed()

        composeRule.onNodeWithTag("chat_hitl_approve_call_custom_1").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("chat_hitl_reject_call_custom_1").assertIsDisplayed().performClick()
        assertEquals(listOf("call_custom_1"), approvedIds)
        assertEquals(listOf("call_custom_1"), rejectedIds)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun toolCallTimelineCard_rendersCompletedMcpAndFailedCustomTracesAndExpandsDetails() {
        val mcpSucceededTrace = ToolCallTrace(
            id = "call_mcp_ok",
            stepIndex = 0,
            toolName = "mcp__github__get_issue",
            argumentsJson = """{"issue":42}""",
            riskTier = ToolRiskTier.MCP_EXTERNAL,
            approvalState = ToolApprovalState.APPROVED,
            status = ToolCallStatus.SUCCEEDED,
            output = "Issue #42 is open",
            durationMs = 84L,
        )
        val customFailedTrace = ToolCallTrace(
            id = "call_custom_err",
            stepIndex = 1,
            toolName = "custom__deploy_check",
            argumentsJson = """{"environment":"prod"}""",
            riskTier = ToolRiskTier.CUSTOM_TOOL,
            approvalState = ToolApprovalState.AUTO_APPROVED,
            status = ToolCallStatus.FAILED,
            output = "Webhook returned 503",
            errorCode = "HTTP_503",
            durationMs = 27L,
        )

        composeRule.setContent {
            CinchRtTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    ToolCallTimelineCard(
                        trace = mcpSucceededTrace,
                        onApprove = {},
                        onReject = {},
                    )
                    ToolCallTimelineCard(
                        trace = customFailedTrace,
                        onApprove = {},
                        onReject = {},
                    )
                }
            }
        }

        composeRule.onNodeWithTag("chat_tool_call_call_mcp_ok").assertIsDisplayed()
        composeRule.onNodeWithText("#1").assertIsDisplayed()
        composeRule.onNodeWithText("mcp__github__get_issue").assertIsDisplayed()
        composeRule.onNodeWithText("MCP").assertIsDisplayed()
        composeRule.onNodeWithText("Approved").assertIsDisplayed()
        composeRule.onNodeWithText("Succeeded").assertIsDisplayed()
        composeRule.onNodeWithText("84 ms").assertIsDisplayed()

        composeRule.onNodeWithTag("chat_tool_call_call_custom_err").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("#2").assertIsDisplayed()
        composeRule.onNodeWithText("custom__deploy_check").assertIsDisplayed()
        composeRule.onNodeWithText("Custom").assertIsDisplayed()
        composeRule.onNodeWithText("Auto").assertIsDisplayed()
        composeRule.onNodeWithText("Failed").assertIsDisplayed()
        composeRule.onNodeWithText("27 ms").assertIsDisplayed()

        assertEquals(0, composeRule.onAllNodesWithText("Issue #42 is open").fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("Error: HTTP_503").fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("Webhook returned 503").fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithTag("chat_hitl_approve_call_mcp_ok").fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithTag("chat_hitl_approve_call_custom_err").fetchSemanticsNodes().size)

        composeRule.onNodeWithTag("chat_tool_call_toggle_call_mcp_ok").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("{\n    \"issue\": 42\n}").assertIsDisplayed()
        composeRule.onNodeWithText("Issue #42 is open").assertIsDisplayed()

        composeRule.onNodeWithTag("chat_tool_call_toggle_call_custom_err").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_tool_call_call_custom_err").performScrollTo()
        composeRule.onNodeWithText("{\n    \"environment\": \"prod\"\n}").assertIsDisplayed()
        composeRule.onNodeWithText("Error: HTTP_503").assertIsDisplayed()
        composeRule.onNodeWithText("Webhook returned 503").assertIsDisplayed()

        assertEquals(2, composeRule.onAllNodesWithText("Arguments").fetchSemanticsNodes().size)
        assertEquals(2, composeRule.onAllNodesWithText("Output").fetchSemanticsNodes().size)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun inlineDiffCard_openInEditorExtractsPathAndHunkLineAndHidesForTraversalOrNullCallbackCompact() {
        val openedTargets = mutableListOf<Pair<String, Int?>>()
        val validPreview = InlineDiffPreview(
            path = "./src//Hello.kt",
            linesAdded = 1,
            linesRemoved = 1,
            hunksCount = 1,
            unifiedDiffText = """
                --- a/src/Hello.kt
                +++ b/src/Hello.kt
                @@ -10,3 +12,4 @@ fun greet()
                 fun greet() {
                -    println("old")
                +    println("new")
                 }
            """.trimIndent(),
        )
        val noHunkPreview = InlineDiffPreview(
            path = "README.md",
            linesAdded = 0,
            linesRemoved = 0,
            hunksCount = 0,
            unifiedDiffText = "",
        )
        val traversalPreview = InlineDiffPreview(
            path = "../secret.txt",
            linesAdded = 1,
            linesRemoved = 0,
            hunksCount = 1,
            unifiedDiffText = "@@ -1,0 +1,1 @@\n+leak",
        )

        composeRule.setContent {
            CinchRtTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    InlineDiffCard(
                        callId = "diff_open_1",
                        preview = validPreview,
                        showApprovalActions = true,
                        onApprove = {},
                        onReject = {},
                        onOpenInEditor = { path, line -> openedTargets.add(path to line) },
                    )
                    InlineDiffCard(
                        callId = "diff_no_hunk",
                        preview = noHunkPreview,
                        showApprovalActions = false,
                        onApprove = {},
                        onReject = {},
                        onOpenInEditor = { path, line -> openedTargets.add(path to line) },
                    )
                    InlineDiffCard(
                        callId = "diff_no_cb",
                        preview = validPreview,
                        showApprovalActions = false,
                        onApprove = {},
                        onReject = {},
                    )
                    InlineDiffCard(
                        callId = "diff_traversal",
                        preview = traversalPreview,
                        showApprovalActions = false,
                        onApprove = {},
                        onReject = {},
                        onOpenInEditor = { path, line -> openedTargets.add(path to line) },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("chat_open_in_editor_diff_open_1").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("chat_hitl_approve_diff_open_1").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_hitl_reject_diff_open_1").assertIsDisplayed()

        composeRule.onNodeWithTag("chat_open_in_editor_diff_no_hunk")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        assertEquals(0, composeRule.onAllNodesWithTag("chat_open_in_editor_diff_no_cb").fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithTag("chat_open_in_editor_diff_traversal").fetchSemanticsNodes().size)
        assertEquals(
            listOf(
                "src/Hello.kt" to 12,
                "README.md" to null,
            ),
            openedTargets,
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w840dp-h900dp")
    fun inlineDiffCard_openInEditorFitsHeaderAndPreservesApprovalActionsExpanded() {
        val openedTargets = mutableListOf<Pair<String, Int?>>()
        var approved = 0
        val preview = InlineDiffPreview(
            path = "app/Main.kt",
            linesAdded = 2,
            linesRemoved = 1,
            hunksCount = 1,
            unifiedDiffText = "@@ -3,2 +5,3 @@\n-old()\n+new()",
        )

        composeRule.setContent {
            CinchRtTheme {
                InlineDiffCard(
                    callId = "diff_expanded_1",
                    preview = preview,
                    showApprovalActions = true,
                    onApprove = { approved += 1 },
                    onReject = {},
                    onOpenInEditor = { path, line -> openedTargets.add(path to line) },
                )
            }
        }

        composeRule.onNodeWithTag("chat_open_in_editor_diff_expanded_1").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("chat_hitl_approve_diff_expanded_1").assertIsDisplayed().performClick()
        assertEquals(listOf("app/Main.kt" to 5), openedTargets)
        assertEquals(1, approved)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun toolCallTimelineCard_readFileAndApplyPatchOpenInEditorWithoutDuplicateTagCompact() {
        val openedTargets = mutableListOf<Pair<String, Int?>>()
        val readTrace = ToolCallTrace(
            id = "call_read_line",
            stepIndex = 0,
            toolName = "read_file",
            argumentsJson = """{"path":"src/Main.kt","startLine":18}""",
            riskTier = ToolRiskTier.READ_ONLY,
            approvalState = ToolApprovalState.AUTO_APPROVED,
            status = ToolCallStatus.SUCCEEDED,
            durationMs = 9L,
        )
        val readTraceNoLine = ToolCallTrace(
            id = "call_read_invalid_line",
            stepIndex = 1,
            toolName = "read_file",
            argumentsJson = """{"path":"src/Util.kt","startLine":0}""",
            riskTier = ToolRiskTier.READ_ONLY,
            approvalState = ToolApprovalState.AUTO_APPROVED,
            status = ToolCallStatus.SUCCEEDED,
            durationMs = 5L,
        )
        val patchWithPreview = ToolCallTrace(
            id = "call_patch_preview",
            stepIndex = 2,
            toolName = "apply_patch",
            argumentsJson = """{"path":"src/App.kt","patch":"@@ -1,2 +7,2 @@"}""",
            riskTier = ToolRiskTier.MUTATING_FILE,
            approvalState = ToolApprovalState.PENDING,
            status = ToolCallStatus.PENDING_APPROVAL,
            diffPreview = InlineDiffPreview(
                path = "src/App.kt",
                linesAdded = 1,
                linesRemoved = 1,
                hunksCount = 1,
                unifiedDiffText = "@@ -1,2 +7,2 @@\n-old()\n+new()",
            ),
        )
        val patchWithoutPreview = ToolCallTrace(
            id = "call_patch_no_preview",
            stepIndex = 3,
            toolName = "apply_patch",
            argumentsJson = """{"path":"src/Config.kt","startLine":7}""",
            riskTier = ToolRiskTier.MUTATING_FILE,
            approvalState = ToolApprovalState.APPROVED,
            status = ToolCallStatus.SUCCEEDED,
            durationMs = 11L,
        )

        composeRule.setContent {
            CinchRtTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    ToolCallTimelineCard(
                        trace = readTrace,
                        onApprove = {},
                        onReject = {},
                        onOpenInEditor = { path, line -> openedTargets.add(path to line) },
                    )
                    ToolCallTimelineCard(
                        trace = readTraceNoLine,
                        onApprove = {},
                        onReject = {},
                        onOpenInEditor = { path, line -> openedTargets.add(path to line) },
                    )
                    ToolCallTimelineCard(
                        trace = patchWithPreview,
                        onApprove = {},
                        onReject = {},
                        onOpenInEditor = { path, line -> openedTargets.add(path to line) },
                    )
                    ToolCallTimelineCard(
                        trace = patchWithoutPreview,
                        onApprove = {},
                        onReject = {},
                        onOpenInEditor = { path, line -> openedTargets.add(path to line) },
                    )
                }
            }
        }

        // read_file is accessible without expanding details.
        composeRule.onNodeWithTag("chat_open_in_editor_call_read_line").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("chat_open_in_editor_call_read_invalid_line")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        // apply_patch with diffPreview delegates to InlineDiffCard and renders exactly 1 node.
        assertEquals(
            1,
            composeRule.onAllNodesWithTag("chat_open_in_editor_call_patch_preview").fetchSemanticsNodes().size,
        )
        composeRule.onNodeWithTag("chat_open_in_editor_call_patch_preview")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithTag("chat_hitl_approve_call_patch_preview")
            .performScrollTo()
            .assertIsDisplayed()

        // apply_patch without diffPreview falls back to argumentsJson path/startLine.
        composeRule.onNodeWithTag("chat_open_in_editor_call_patch_no_preview")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        assertEquals(
            listOf(
                "src/Main.kt" to 18,
                "src/Util.kt" to null,
                "src/App.kt" to 7,
                "src/Config.kt" to 7,
            ),
            openedTargets,
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w840dp-h900dp")
    fun toolCallTimelineCard_hidesOpenInEditorForNonFileToolsAndTraversalPathsExpanded() {
        val openedTargets = mutableListOf<Pair<String, Int?>>()
        val nonFileAndUnsafeTraces = listOf(
            ToolCallTrace(
                id = "call_cmd_no_editor",
                stepIndex = 0,
                toolName = "run_command",
                argumentsJson = """{"command":"cat src/Main.kt","path":"src/Main.kt"}""",
                riskTier = ToolRiskTier.SHELL_EXEC,
                approvalState = ToolApprovalState.APPROVED,
                status = ToolCallStatus.SUCCEEDED,
            ),
            ToolCallTrace(
                id = "call_web_no_editor",
                stepIndex = 1,
                toolName = "web_search",
                argumentsJson = """{"query":"compose","path":"src/Main.kt"}""",
                riskTier = ToolRiskTier.NETWORK_READ,
                approvalState = ToolApprovalState.AUTO_APPROVED,
                status = ToolCallStatus.SUCCEEDED,
            ),
            ToolCallTrace(
                id = "call_fetch_no_editor",
                stepIndex = 2,
                toolName = "fetch_url",
                argumentsJson = """{"url":"https://example.com","path":"src/Main.kt"}""",
                riskTier = ToolRiskTier.NETWORK_FETCH,
                approvalState = ToolApprovalState.APPROVED,
                status = ToolCallStatus.SUCCEEDED,
            ),
            ToolCallTrace(
                id = "call_list_no_editor",
                stepIndex = 3,
                toolName = "list_files",
                argumentsJson = """{"path":"src"}""",
                riskTier = ToolRiskTier.READ_ONLY,
                approvalState = ToolApprovalState.AUTO_APPROVED,
                status = ToolCallStatus.SUCCEEDED,
            ),
            ToolCallTrace(
                id = "call_search_no_editor",
                stepIndex = 4,
                toolName = "search_files",
                argumentsJson = """{"path":"src","query":"main"}""",
                riskTier = ToolRiskTier.READ_ONLY,
                approvalState = ToolApprovalState.AUTO_APPROVED,
                status = ToolCallStatus.SUCCEEDED,
            ),
            ToolCallTrace(
                id = "call_mcp_no_editor",
                stepIndex = 5,
                toolName = "mcp__github__get_file",
                argumentsJson = """{"path":"src/Main.kt"}""",
                riskTier = ToolRiskTier.MCP_EXTERNAL,
                approvalState = ToolApprovalState.APPROVED,
                status = ToolCallStatus.SUCCEEDED,
            ),
            ToolCallTrace(
                id = "call_custom_no_editor",
                stepIndex = 6,
                toolName = "custom__lint_file",
                argumentsJson = """{"path":"src/Main.kt"}""",
                riskTier = ToolRiskTier.CUSTOM_TOOL,
                approvalState = ToolApprovalState.APPROVED,
                status = ToolCallStatus.SUCCEEDED,
            ),
            ToolCallTrace(
                id = "call_read_traversal",
                stepIndex = 7,
                toolName = "read_file",
                argumentsJson = """{"path":"../escape.kt","startLine":4}""",
                riskTier = ToolRiskTier.READ_ONLY,
                approvalState = ToolApprovalState.AUTO_APPROVED,
                status = ToolCallStatus.FAILED,
            ),
            ToolCallTrace(
                id = "call_patch_traversal",
                stepIndex = 8,
                toolName = "apply_patch",
                argumentsJson = """{"path":"/etc/passwd"}""",
                riskTier = ToolRiskTier.MUTATING_FILE,
                approvalState = ToolApprovalState.PENDING,
                status = ToolCallStatus.PENDING_APPROVAL,
                diffPreview = InlineDiffPreview(
                    path = "../escape.kt",
                    linesAdded = 1,
                    linesRemoved = 0,
                    hunksCount = 1,
                    unifiedDiffText = "@@ -1,0 +1,1 @@\n+x",
                ),
            ),
        )
        val validExpandedRead = ToolCallTrace(
            id = "call_read_expanded",
            stepIndex = 9,
            toolName = "read_file",
            argumentsJson = """{"path":"src/Expanded.kt","startLine":42}""",
            riskTier = ToolRiskTier.READ_ONLY,
            approvalState = ToolApprovalState.AUTO_APPROVED,
            status = ToolCallStatus.SUCCEEDED,
            durationMs = 4L,
        )

        composeRule.setContent {
            CinchRtTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    nonFileAndUnsafeTraces.forEach { trace ->
                        ToolCallTimelineCard(
                            trace = trace,
                            onApprove = {},
                            onReject = {},
                            onOpenInEditor = { path, line -> openedTargets.add(path to line) },
                        )
                    }
                    ToolCallTimelineCard(
                        trace = validExpandedRead,
                        onApprove = {},
                        onReject = {},
                        onOpenInEditor = { path, line -> openedTargets.add(path to line) },
                    )
                }
            }
        }

        nonFileAndUnsafeTraces.forEach { trace ->
            assertEquals(
                "Expected no Open in Editor action for ${trace.toolName} (${trace.id})",
                0,
                composeRule.onAllNodesWithTag("chat_open_in_editor_${trace.id}").fetchSemanticsNodes().size,
            )
        }

        composeRule.onNodeWithTag("chat_open_in_editor_call_read_expanded")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(listOf("src/Expanded.kt" to 42), openedTargets)
    }
}
