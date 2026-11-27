package com.cinchrt.shared.agent

import com.cinchrt.shared.tools.AgentTool
import com.cinchrt.shared.tools.ToolExecutionResult
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentPromptBuilderTest {

    private class FakeTool(
        override val name: String,
        override val description: String = "Description for $name"
    ) : AgentTool {
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult =
            ToolExecutionResult(toolName = name, success = true, output = "")
    }

    private val allTools = listOf(
        FakeTool("list_files"),
        FakeTool("read_file"),
        FakeTool("search_files"),
        FakeTool("apply_patch"),
        FakeTool("run_command"),
        FakeTool("git_status"),
        FakeTool("git_diff"),
        FakeTool("web_search"),
        FakeTool("fetch_url")
    )

    @Test
    fun omitsWebToolsWhenOfflineAndIncludesWhenOnline() {
        val offlinePrompt = AgentPromptBuilder.buildPrompt(
            userPrompt = "Find docs",
            conversationHistory = emptyList(),
            stepObservations = emptyList(),
            availableTools = allTools,
            isOnline = false,
            workspaceContext = "Workspace: /demo"
        )
        assertFalse(offlinePrompt.contains("web_search"))
        assertFalse(offlinePrompt.contains("fetch_url"))
        assertTrue(offlinePrompt.contains("read_file"))
        assertTrue(offlinePrompt.contains("Workspace: /demo"))

        val onlinePrompt = AgentPromptBuilder.buildPrompt(
            userPrompt = "Find docs",
            conversationHistory = emptyList(),
            stepObservations = emptyList(),
            availableTools = allTools,
            isOnline = true,
            workspaceContext = null
        )
        assertTrue(onlinePrompt.contains("web_search"))
        assertTrue(onlinePrompt.contains("fetch_url"))
    }

    @Test
    fun truncateToolOutputCapsLengthAndIncludesMarkerWithOmittedCount() {
        val shortText = "short output"
        assertEquals(shortText, AgentPromptBuilder.truncateToolOutput(shortText, maxChars = 100))

        val longText = "x".repeat(500)
        val truncated = AgentPromptBuilder.truncateToolOutput(longText, maxChars = 120)
        assertTrue(truncated.length <= 120, "Expected length <= 120, got ${truncated.length}")
        assertTrue(truncated.contains("\n[truncated]"))
        assertTrue(truncated.contains("chars omitted"))
    }

    @Test
    fun trimsOldestConversationHistoryFirstWhilePreservingObservationsAndUserPrompt() {
        val history = listOf(
            "OLD_USER_1" to "OLD_ASSISTANT_1_${"a".repeat(250)}",
            "OLD_USER_2" to "OLD_ASSISTANT_2_${"b".repeat(250)}",
            "RECENT_USER_3" to "RECENT_ASSISTANT_3"
        )
        val observations = listOf("ACTIVE_OBSERVATION_FROM_TOOL")

        // First measure prompt with only RECENT_USER_3 to choose a tight budget that retains it
        val recentOnly = AgentPromptBuilder.buildPrompt(
            userPrompt = "CURRENT_USER_PROMPT",
            conversationHistory = listOf(history.last()),
            stepObservations = observations,
            availableTools = allTools.take(2),
            isOnline = false,
            workspaceContext = null,
            maxContextChars = 10_000
        )
        val budget = recentOnly.length + 20

        val trimmed = AgentPromptBuilder.buildPrompt(
            userPrompt = "CURRENT_USER_PROMPT",
            conversationHistory = history,
            stepObservations = observations,
            availableTools = allTools.take(2),
            isOnline = false,
            workspaceContext = null,
            maxContextChars = budget
        )

        assertTrue(trimmed.length <= budget, "Expected <= $budget chars, got ${trimmed.length}")
        assertFalse(trimmed.contains("OLD_USER_1"))
        assertFalse(trimmed.contains("OLD_USER_2"))
        assertTrue(trimmed.contains("RECENT_USER_3"))
        assertTrue(trimmed.contains("RECENT_ASSISTANT_3"))
        assertTrue(trimmed.contains("ACTIVE_OBSERVATION_FROM_TOOL"))
        assertTrue(trimmed.contains("CURRENT_USER_PROMPT"))
    }
}
