package com.cinchrt.shared.execution

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExecutionContractsTest {
    @Test
    fun succeededReflectsExitCodeTimeoutAndInternalErrorCode() {
        assertTrue(CommandExecutionResult(exitCode = 0, stdout = "ok", stderr = "").succeeded)
        assertFalse(CommandExecutionResult(exitCode = 1, stdout = "", stderr = "err").succeeded)
        assertFalse(CommandExecutionResult(exitCode = 0, stdout = "", stderr = "", timedOut = true).succeeded)
        assertFalse(CommandExecutionResult(exitCode = 0, stdout = "", stderr = "", internalErrorCode = 2).succeeded)
    }

    @Test
    fun defaultsAndJsonRoundTripPreserveFields() {
        val original = CommandExecutionResult(
            exitCode = 0,
            stdout = "hello",
            stderr = "warn",
            stdoutTruncated = true,
            stderrTruncated = false,
            stdoutOriginalLength = 1024,
            stderrOriginalLength = 4,
            durationMs = 42L,
            timedOut = false,
            internalErrorCode = -1,
            internalErrorMessage = null
        )

        assertEquals(5, CommandExecutionResult(exitCode = 0, stdout = "hello", stderr = "").stdoutOriginalLength)
        assertEquals(4, CommandExecutionResult(exitCode = 0, stdout = "", stderr = "warn").stderrOriginalLength)

        val json = Json.encodeToString(original)
        val decoded = Json.decodeFromString<CommandExecutionResult>(json)
        assertEquals(original, decoded)

        val statusJson = Json.encodeToString(TermuxReadinessStatus.EXTERNAL_APPS_DISABLED)
        assertEquals(
            TermuxReadinessStatus.EXTERNAL_APPS_DISABLED,
            Json.decodeFromString<TermuxReadinessStatus>(statusJson)
        )
    }
}
