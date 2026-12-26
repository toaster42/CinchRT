package com.cinchrt.shared.agent

import com.cinchrt.shared.tools.AgentTool

/**
 * Builds bounded prompts for [AgentLoopController], advertising connectivity-gated tools,
 * workspace context, truncated tool observations, and sliding conversation history.
 */
object AgentPromptBuilder {

    const val DEFAULT_MAX_TOOL_OUTPUT_CHARS: Int = 4_000
    const val DEFAULT_MAX_CONTEXT_CHARS: Int = 12_000

    private val WEB_TOOL_NAMES = setOf("web_search", "fetch_url")

    private val TOOL_SCHEMAS: Map<String, String> = mapOf(
        "list_files" to """{"path": string (optional, relative dir, default ""), "maxDepth": int (optional), "includeHidden": boolean (optional)}""",
        "read_file" to """{"path": string (required), "startLine": int (optional, 1-based), "endLine": int (optional)}""",
        "search_files" to """{"query": string (required), "path": string (optional), "isRegex": boolean (optional), "maxResults": int (optional)}""",
        "apply_patch" to """{"path": string (required), "patch": string (required unified diff with @@ hunks)}""",
        "run_command" to """{"command": string (required), "workingDir": string (optional), "timeoutSec": int (optional)}""",
        "git_status" to """{}""",
        "git_diff" to """{"path": string (optional), "staged": boolean (optional)}""",
        "web_search" to """{"query": string (required), "maxResults": int (optional, 1..10)}""",
        "fetch_url" to """{"url": string (required, https:// only), "maxChars": int (optional, 200..12000)}"""
    )

    fun truncateToolOutput(
        output: String,
        maxChars: Int = DEFAULT_MAX_TOOL_OUTPUT_CHARS
    ): String {
        if (maxChars <= 0) return ""
        if (output.length <= maxChars) return output

        val maxMarker = "\n[truncated] (${output.length} chars omitted)"
        val baseMarker = "\n[truncated]"
        if (maxChars > maxMarker.length) {
            val keep = maxChars - maxMarker.length
            val omitted = output.length - keep
            return output.take(keep) + "\n[truncated] ($omitted chars omitted)"
        }
        if (maxChars > baseMarker.length) {
            val keep = maxChars - baseMarker.length
            return output.take(keep) + baseMarker
        }
        return baseMarker.trimStart('\n').take(maxChars)
    }

    fun buildPrompt(
        userPrompt: String,
        conversationHistory: List<Pair<String, String>>,
        stepObservations: List<String>,
        availableTools: List<AgentTool>,
        isOnline: Boolean,
        workspaceContext: String?,
        maxContextChars: Int = DEFAULT_MAX_CONTEXT_CHARS,
        wholeSchemas: Boolean = false
    ): String {
        val advertisedTools = if (isOnline) {
            availableTools
        } else {
            availableTools.filterNot { it.name in WEB_TOOL_NAMES || it.requiresNetwork }
        }

        val systemSection = buildSystemSection(advertisedTools, workspaceContext, wholeSchemas)
        val observationsSection = buildObservationsSection(stepObservations)
        val userSection = "User Request:\n$userPrompt"

        var startIndex = 0
        while (true) {
            val historySlice = if (startIndex < conversationHistory.size) {
                conversationHistory.subList(startIndex, conversationHistory.size)
            } else {
                emptyList()
            }
            val rendered = renderPrompt(
                systemSection = systemSection,
                history = historySlice,
                observationsSection = observationsSection,
                userSection = userSection
            )
            if (rendered.length <= maxContextChars || startIndex >= conversationHistory.size) {
                return rendered
            }
            startIndex += 1
        }
    }

    private fun buildSystemSection(
        tools: List<AgentTool>,
        workspaceContext: String?,
        wholeSchemas: Boolean
    ): String = buildString {
        appendLine("You are CinchRT, a local on-device coding assistant.")
        appendLine("When you need to invoke a tool, respond ONLY with a JSON object matching:")
        appendLine("""{"tool": "<tool_name>", "arguments": {<args>}}""")
        appendLine("When you have enough information to answer, respond directly to the user without a tool JSON block.")
        if (!workspaceContext.isNullOrBlank()) {
            appendLine()
            appendLine("Workspace Context:")
            appendLine(workspaceContext.trim())
        }
        appendLine()
        appendLine("Available Tools:")
        if (tools.isEmpty()) {
            appendLine("(none)")
        } else {
            for (tool in tools) {
                val schema = tool.parameterSchemaSummary
                    ?.takeIf { it.isNotBlank() }
                    ?.let {
                        JsonSchemaPromptFormatter.clampSingleLine(
                            it,
                            if (wholeSchemas) Int.MAX_VALUE else JsonSchemaPromptFormatter.DEFAULT_MAX_SCHEMA_CHARS
                        )
                    }
                    ?: TOOL_SCHEMAS[tool.name]
                    ?: "{}"
                append("- ").append(tool.name).append(": ").append(tool.description)
                append(" | args: ").appendLine(schema)
            }
        }
    }.trimEnd()

    private fun buildObservationsSection(stepObservations: List<String>): String {
        if (stepObservations.isEmpty()) return ""
        return buildString {
            appendLine("Tool Observations:")
            stepObservations.forEachIndexed { index, obs ->
                append("[Step ").append(index + 1).appendLine("]")
                appendLine(obs)
            }
        }.trimEnd()
    }

    private fun renderPrompt(
        systemSection: String,
        history: List<Pair<String, String>>,
        observationsSection: String,
        userSection: String
    ): String = buildString {
        append(systemSection)
        if (history.isNotEmpty()) {
            append("\n\nConversation History:\n")
            history.forEachIndexed { index, (userMsg, assistantMsg) ->
                if (index > 0) append('\n')
                append("User: ").append(userMsg)
                if (assistantMsg.isNotEmpty()) {
                    append("\nAssistant: ").append(assistantMsg)
                }
            }
        }
        append("\n\n").append(userSection)
        if (observationsSection.isNotEmpty()) {
            append("\n\n").append(observationsSection)
        }
    }
}
