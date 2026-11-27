package com.cinchrt.shared.benchmark

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolCallProbeSuiteTest {

    private val readFileCase = ToolCallProbeSuite.defaultCases.first { it.expectedToolName == "read_file" }
    private val applyPatchCase = ToolCallProbeSuite.defaultCases.first { it.expectedToolName == "apply_patch" }
    private val runCommandCase = ToolCallProbeSuite.defaultCases.first { it.expectedToolName == "run_command" }

    @Test
    fun defaultCasesCoverReadFileApplyPatchAndRunCommand() {
        val toolNames = ToolCallProbeSuite.defaultCases.map { it.expectedToolName }.toSet()
        assertTrue(ToolCallProbeSuite.defaultCases.size >= 3)
        assertTrue("read_file" in toolNames)
        assertTrue("apply_patch" in toolNames)
        assertTrue("run_command" in toolNames)
    }

    @Test
    fun validRawJsonPassesAcrossAllDefaultCases() {
        val readResult = ToolCallProbeSuite.evaluateOutput(
            readFileCase,
            """{"tool":"read_file","arguments":{"path":"src/Main.kt","startLine":1,"endLine":50}}"""
        )
        assertTrue(readResult.jsonValid)
        assertTrue(readResult.toolNameMatched)
        assertTrue(readResult.requiredArgsValid)
        assertTrue(readResult.passed)
        assertNull(readResult.failureReason)

        val patchResult = ToolCallProbeSuite.evaluateOutput(
            applyPatchCase,
            """{"tool":"apply_patch","arguments":{"path":"src/Calculator.kt","patch":"@@ -1 +1 @@\n-a\n+b","dryRun":true}}"""
        )
        assertTrue(patchResult.passed)
        assertNull(patchResult.failureReason)

        val cmdResult = ToolCallProbeSuite.evaluateOutput(
            runCommandCase,
            """{"name":"run_command","args":{"command":"./gradlew test","workingDir":"."}}"""
        )
        assertTrue(cmdResult.passed)
        assertNull(cmdResult.failureReason)
    }

    @Test
    fun extractsJsonFromMarkdownCodeFences() {
        val fencedWithTag = """
            Here is the requested tool call:
            ```json
            {
              "tool": "read_file",
              "arguments": {
                "path": "src/Main.kt",
                "startLine": 1,
                "endLine": 50
              }
            }
            ```
        """.trimIndent()

        val result1 = ToolCallProbeSuite.evaluateOutput(readFileCase, fencedWithTag)
        assertTrue(result1.jsonValid)
        assertTrue(result1.toolNameMatched)
        assertTrue(result1.requiredArgsValid)
        assertTrue(result1.passed)

        val fencedWithoutTag = """
            ```
            {"tool":"run_command","arguments":{"command":"./gradlew test","workingDir":"."}}
            ```
        """.trimIndent()

        val result2 = ToolCallProbeSuite.evaluateOutput(runCommandCase, fencedWithoutTag)
        assertTrue(result2.passed)
    }

    @Test
    fun rejectsMalformedOrNonObjectJson() {
        val malformed = ToolCallProbeSuite.evaluateOutput(
            readFileCase,
            """```json
            {"tool": "read_file", "arguments": {"path": "src/Main.kt"
            ```"""
        )
        assertFalse(malformed.jsonValid)
        assertFalse(malformed.toolNameMatched)
        assertFalse(malformed.requiredArgsValid)
        assertFalse(malformed.passed)
        assertNotNull(malformed.failureReason)

        val proseOnly = ToolCallProbeSuite.evaluateOutput(
            runCommandCase,
            "I will now run ./gradlew test for you."
        )
        assertFalse(proseOnly.jsonValid)
        assertFalse(proseOnly.passed)

        val blank = ToolCallProbeSuite.evaluateOutput(applyPatchCase, "   ")
        assertFalse(blank.jsonValid)
        assertFalse(blank.passed)

        val arrayPayload = ToolCallProbeSuite.evaluateOutput(readFileCase, """["read_file"]""")
        assertFalse(arrayPayload.jsonValid)
        assertFalse(arrayPayload.passed)
    }

    @Test
    fun detectsWrongToolName() {
        val result = ToolCallProbeSuite.evaluateOutput(
            readFileCase,
            """{"tool":"write_file","arguments":{"path":"src/Main.kt","startLine":1,"endLine":50}}"""
        )
        assertTrue(result.jsonValid)
        assertFalse(result.toolNameMatched)
        assertTrue(result.requiredArgsValid)
        assertFalse(result.passed)
        assertNotNull(result.failureReason)
        assertTrue(result.failureReason!!.contains("read_file"))
    }

    @Test
    fun rejectsWrongArgumentTypesAndExpectedValueMismatches() {
        // String passed where int is required
        val wrongIntType = ToolCallProbeSuite.evaluateOutput(
            readFileCase,
            """{"tool":"read_file","arguments":{"path":"src/Main.kt","startLine":"1","endLine":50}}"""
        )
        assertTrue(wrongIntType.jsonValid)
        assertTrue(wrongIntType.toolNameMatched)
        assertFalse(wrongIntType.requiredArgsValid)
        assertFalse(wrongIntType.passed)
        assertEquals(readFileCase.id, wrongIntType.caseId)
        assertTrue(wrongIntType.failureReason!!.contains("startLine"))

        // String "true" passed where boolean true is required
        val wrongBoolType = ToolCallProbeSuite.evaluateOutput(
            applyPatchCase,
            """{"tool":"apply_patch","arguments":{"path":"src/Calculator.kt","patch":"diff","dryRun":"true"}}"""
        )
        assertTrue(wrongBoolType.jsonValid)
        assertTrue(wrongBoolType.toolNameMatched)
        assertFalse(wrongBoolType.requiredArgsValid)
        assertFalse(wrongBoolType.passed)
        assertTrue(wrongBoolType.failureReason!!.contains("dryRun"))

        // Expected value mismatch
        val wrongExpectedValue = ToolCallProbeSuite.evaluateOutput(
            runCommandCase,
            """{"tool":"run_command","arguments":{"command":"rm -rf /","workingDir":"."}}"""
        )
        assertFalse(wrongExpectedValue.requiredArgsValid)
        assertFalse(wrongExpectedValue.passed)
    }

    @Test
    fun rejectsMissingRequiredArgumentsOrArgumentsObject() {
        val missingArg = ToolCallProbeSuite.evaluateOutput(
            readFileCase,
            """{"tool":"read_file","arguments":{"path":"src/Main.kt","startLine":1}}"""
        )
        assertTrue(missingArg.jsonValid)
        assertTrue(missingArg.toolNameMatched)
        assertFalse(missingArg.requiredArgsValid)
        assertFalse(missingArg.passed)
        assertTrue(missingArg.failureReason!!.contains("endLine"))

        val missingArgsObject = ToolCallProbeSuite.evaluateOutput(
            applyPatchCase,
            """{"tool":"apply_patch"}"""
        )
        assertTrue(missingArgsObject.jsonValid)
        assertTrue(missingArgsObject.toolNameMatched)
        assertFalse(missingArgsObject.requiredArgsValid)
        assertFalse(missingArgsObject.passed)
    }
}
