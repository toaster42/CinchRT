package com.cinchrt.shared.agent

import com.cinchrt.shared.engine.TokenStreamEvent
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ToolCallExtractorTest {

    private val knownTools = setOf(
        "list_files",
        "read_file",
        "search_files",
        "apply_patch",
        "run_command",
        "git_status",
        "git_diff",
        "web_search",
        "fetch_url"
    )

    @Test
    fun prefersNativeToolCallEventsOverFallbackText() {
        val nativeArgs = buildJsonObject { put("path", "src/Main.kt") }
        val nativeEvents = listOf(
            TokenStreamEvent.ToolCallEvent(toolName = "read_file", arguments = nativeArgs),
            TokenStreamEvent.ToolCallEvent(toolName = "git_status", arguments = buildJsonObject {})
        )
        val fallbackText = """{"tool": "run_command", "arguments": {"command": "rm -rf /"}}"""

        val extracted = ToolCallExtractor.extract(nativeEvents, fallbackText, knownTools)

        assertEquals(2, extracted.size)
        assertEquals("read_file", extracted[0].toolName)
        assertEquals("src/Main.kt", extracted[0].arguments["path"]?.jsonPrimitive?.content)
        assertEquals("git_status", extracted[1].toolName)
    }

    @Test
    fun extractsRawJsonObjectAndJsonArray() {
        val rawSingle = """
            {"tool": "read_file", "arguments": {"path": "README.md", "startLine": 1}}
        """.trimIndent()
        val single = ToolCallExtractor.extract(emptyList(), rawSingle, knownTools)
        assertEquals(1, single.size)
        assertEquals("read_file", single.single().toolName)
        assertEquals("README.md", single.single().arguments["path"]?.jsonPrimitive?.content)

        val rawArray = """
            [
              {"name": "list_files", "args": {"path": "src"}},
              {"tool": "git_status"}
            ]
        """.trimIndent()
        val array = ToolCallExtractor.extract(emptyList(), rawArray, knownTools)
        assertEquals(2, array.size)
        assertEquals("list_files", array[0].toolName)
        assertEquals("src", array[0].arguments["path"]?.jsonPrimitive?.content)
        assertEquals("git_status", array[1].toolName)
        assertTrue(array[1].arguments.isEmpty())
    }

    @Test
    fun extractsFromFencedJsonBlockAndIgnoresKotlinMarkdownSnippets() {
        val textWithKotlinAndJson = """
            Here is an example Kotlin snippet:
            ```kotlin
            val user = mapOf("name" to "Alice", "role" to "dev")
            ```
            Now I will inspect the file:
            ```json
            {"tool": "search_files", "arguments": {"query": "AgentLoop"}}
            ```
        """.trimIndent()

        val extracted = ToolCallExtractor.extract(emptyList(), textWithKotlinAndJson, knownTools)
        assertEquals(1, extracted.size)
        assertEquals("search_files", extracted.single().toolName)
        assertEquals("AgentLoop", extracted.single().arguments["query"]?.jsonPrimitive?.content)
    }

    @Test
    fun extractsBalancedJsonInsideProseIgnoringBracesInStrings() {
        val proseWrapped = """
            Let me patch the file with a brace in the string literal:
            {"tool": "apply_patch", "arguments": {"path": "Main.kt", "patch": "@@ -1 +1 @@\n-fun a() {}\n+fun a() { println(\"}\") }"}}
            Waiting for confirmation.
        """.trimIndent()

        val extracted = ToolCallExtractor.extract(emptyList(), proseWrapped, knownTools)
        assertEquals(1, extracted.size)
        assertEquals("apply_patch", extracted.single().toolName)
        assertEquals("Main.kt", extracted.single().arguments["path"]?.jsonPrimitive?.content)
    }

    @Test
    fun rejectsNormalCodeSnippetsAndMalformedOrNonToolJson() {
        val kotlinBlock = """
            ```kotlin
            fun greet() {
                println("hello")
            }
            ```
        """.trimIndent()
        assertTrue(ToolCallExtractor.extract(emptyList(), kotlinBlock, knownTools).isEmpty())

        // Object with "name" but no "arguments"/"args" and not in knownTools
        val nonToolJson = """{"name": "Alice", "email": "alice@example.com"}"""
        assertTrue(ToolCallExtractor.extract(emptyList(), nonToolJson, knownTools).isEmpty())

        // Known tool with non-object "arguments"
        val invalidArgsType = """{"tool": "read_file", "arguments": "Main.kt"}"""
        assertTrue(ToolCallExtractor.extract(emptyList(), invalidArgsType, knownTools).isEmpty())

        // Blank tool name
        val blankToolName = """{"tool": "   ", "arguments": {}}"""
        assertTrue(ToolCallExtractor.extract(emptyList(), blankToolName, knownTools).isEmpty())
    }
}
