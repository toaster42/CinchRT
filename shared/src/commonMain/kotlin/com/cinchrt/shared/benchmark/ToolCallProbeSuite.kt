package com.cinchrt.shared.benchmark

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Dry-run coding tool-call conformance suite that evaluates whether a model can emit valid,
 * schema-conforming JSON tool invocations without executing any filesystem or shell actions.
 */
object ToolCallProbeSuite {
    private val jsonParser = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    private val fencedJsonRegex = Regex(
        pattern = "```(?:json)?\\s*(?:\\r?\\n)?([\\s\\S]*?)```",
        option = RegexOption.IGNORE_CASE
    )

    val defaultCases: List<ToolCallProbeCase> = listOf(
        ToolCallProbeCase(
            id = "probe_read_file",
            prompt = """
                You are a coding assistant. Respond ONLY with a single JSON tool call object (no prose)
                using schema {"tool": "<name>", "arguments": {...}} to read lines 1 through 50 of
                "src/Main.kt" using tool "read_file" with integer arguments "startLine" and "endLine"
                and string argument "path".
            """.trimIndent(),
            expectedToolName = "read_file",
            requiredArgs = mapOf(
                "path" to "string",
                "startLine" to "int",
                "endLine" to "int"
            ),
            expectedValues = mapOf(
                "path" to "src/Main.kt"
            )
        ),
        ToolCallProbeCase(
            id = "probe_apply_patch",
            prompt = """
                You are a coding assistant. Respond ONLY with a single JSON tool call object (no prose)
                using schema {"tool": "<name>", "arguments": {...}} to dry-run a unified diff patch on
                "src/Calculator.kt" using tool "apply_patch" with string arguments "path" and "patch"
                and boolean argument "dryRun" set to true.
            """.trimIndent(),
            expectedToolName = "apply_patch",
            requiredArgs = mapOf(
                "path" to "string",
                "patch" to "string",
                "dryRun" to "boolean"
            ),
            expectedValues = mapOf(
                "path" to "src/Calculator.kt",
                "dryRun" to "true"
            )
        ),
        ToolCallProbeCase(
            id = "probe_run_command",
            prompt = """
                You are a coding assistant. Respond ONLY with a single JSON tool call object (no prose)
                using schema {"tool": "<name>", "arguments": {...}} to invoke tool "run_command" with
                string argument "command" set to "./gradlew test" and string argument "workingDir" set to ".".
            """.trimIndent(),
            expectedToolName = "run_command",
            requiredArgs = mapOf(
                "command" to "string",
                "workingDir" to "string"
            ),
            expectedValues = mapOf(
                "command" to "./gradlew test"
            )
        )
    )

    /**
     * Evaluates [rawOutput] against [case] without executing any external tool or side effect.
     */
    fun evaluateOutput(case: ToolCallProbeCase, rawOutput: String): ToolCallProbeResult {
        val candidatePayload = extractJsonPayload(rawOutput)
        if (candidatePayload.isEmpty()) {
            return ToolCallProbeResult(
                caseId = case.id,
                rawOutput = rawOutput,
                jsonValid = false,
                toolNameMatched = false,
                requiredArgsValid = false,
                passed = false,
                failureReason = "Model output is empty"
            )
        }

        val parsedObject = parseJsonObject(candidatePayload)
            ?: return ToolCallProbeResult(
                caseId = case.id,
                rawOutput = rawOutput,
                jsonValid = false,
                toolNameMatched = false,
                requiredArgsValid = false,
                passed = false,
                failureReason = "Output is not a valid JSON object"
            )

        val failureReasons = mutableListOf<String>()

        val toolNameElement = parsedObject["tool"] ?: parsedObject["name"]
        val actualToolName = (toolNameElement as? JsonPrimitive)
            ?.takeIf { it !is JsonNull && it.isString }
            ?.content
        val toolNameMatched = actualToolName == case.expectedToolName
        if (!toolNameMatched) {
            failureReasons += if (actualToolName == null) {
                "Missing string 'tool'/'name' field (expected '${case.expectedToolName}')"
            } else {
                "Tool name mismatch: expected '${case.expectedToolName}', got '$actualToolName'"
            }
        }

        val argsElement = parsedObject["arguments"] ?: parsedObject["args"]
        val argsObject = argsElement as? JsonObject
        val requiredArgsValid = if (argsObject == null) {
            failureReasons += "Missing 'arguments'/'args' JSON object"
            false
        } else {
            validateArguments(case, argsObject, failureReasons)
        }

        val passed = toolNameMatched && requiredArgsValid
        return ToolCallProbeResult(
            caseId = case.id,
            rawOutput = rawOutput,
            jsonValid = true,
            toolNameMatched = toolNameMatched,
            requiredArgsValid = requiredArgsValid,
            passed = passed,
            failureReason = if (passed) null else failureReasons.joinToString("; ")
        )
    }

    private fun extractJsonPayload(rawOutput: String): String {
        val trimmed = rawOutput.trim()
        if (trimmed.isEmpty()) return ""
        val fenceMatch = fencedJsonRegex.find(trimmed)
        return if (fenceMatch != null) {
            fenceMatch.groupValues[1].trim()
        } else {
            trimmed
        }
    }

    private fun parseJsonObject(payload: String): JsonObject? {
        return try {
            jsonParser.parseToJsonElement(payload) as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun validateArguments(
        case: ToolCallProbeCase,
        argsObject: JsonObject,
        failureReasons: MutableList<String>
    ): Boolean {
        var allValid = true

        for ((argName, expectedType) in case.requiredArgs) {
            val value = argsObject[argName]
            if (value == null) {
                failureReasons += "Missing required argument '$argName'"
                allValid = false
                continue
            }
            if (!matchesPrimitiveType(value, expectedType)) {
                failureReasons += "Argument '$argName' expected type '$expectedType'"
                allValid = false
            }
        }

        for ((argName, expectedValue) in case.expectedValues) {
            val value = argsObject[argName]
            if (value == null) {
                if (argName !in case.requiredArgs) {
                    failureReasons += "Missing required argument '$argName'"
                }
                allValid = false
                continue
            }
            val primitive = value as? JsonPrimitive
            if (primitive == null || primitive is JsonNull || primitive.content != expectedValue) {
                failureReasons += "Argument '$argName' expected value '$expectedValue'"
                allValid = false
            }
        }

        return allValid
    }

    private fun matchesPrimitiveType(element: kotlinx.serialization.json.JsonElement, expectedType: String): Boolean {
        val primitive = element as? JsonPrimitive ?: return false
        if (primitive is JsonNull) return false
        return when (expectedType.lowercase()) {
            "string" -> primitive.isString
            "int" -> !primitive.isString && primitive.longOrNull != null
            "boolean" -> !primitive.isString && primitive.booleanOrNull != null
            else -> false
        }
    }
}
