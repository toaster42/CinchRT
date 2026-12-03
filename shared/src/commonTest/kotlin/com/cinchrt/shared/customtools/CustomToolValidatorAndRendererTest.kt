package com.cinchrt.shared.customtools

import com.cinchrt.shared.agent.HitlApprovalMode
import com.cinchrt.shared.agent.HitlPolicy
import com.cinchrt.shared.agent.ToolRiskTier
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.tools.ToolSource
import com.cinchrt.shared.web.NetworkConnectivityProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CustomToolValidatorAndRendererTest {

    @Test
    fun namingSanitizesSlugsAndResolvesCollisionsDeterministically() {
        assertEquals("deploy_preview", CustomToolNaming.sanitizeToolSlug("  Deploy Preview! "))
        assertEquals("tool", CustomToolNaming.sanitizeToolSlug("___---"))
        assertEquals("custom__deploy_preview", CustomToolNaming.qualifiedName("deploy_preview"))

        val longName = "a".repeat(60)
        val longSlug = CustomToolNaming.sanitizeToolSlug(longName)
        assertTrue(longSlug.length <= CustomToolNaming.MAX_SLUG_LENGTH)

        val tools = listOf(
            CustomToolDefinition(
                id = "1",
                name = "Deploy Preview",
                description = "First",
                backend = CustomToolBackend.TermuxShell(executable = "echo")
            ),
            CustomToolDefinition(
                id = "2",
                name = "deploy-preview",
                description = "Different punctuation, same? No, hyphen vs underscore" ,
                backend = CustomToolBackend.TermuxShell(executable = "echo")
            ),
            CustomToolDefinition(
                id = "3",
                name = "Deploy Preview!",
                description = "Collides with 1",
                backend = CustomToolBackend.TermuxShell(executable = "echo")
            ),
            CustomToolDefinition(
                id = "4",
                name = "Deploy Preview?",
                description = "Collides again",
                backend = CustomToolBackend.TermuxShell(executable = "echo")
            ),
            CustomToolDefinition(
                id = "5",
                name = longName,
                description = "Max length 1",
                backend = CustomToolBackend.TermuxShell(executable = "echo")
            ),
            CustomToolDefinition(
                id = "6",
                name = longName,
                description = "Max length 2",
                backend = CustomToolBackend.TermuxShell(executable = "echo")
            )
        )

        val assigned = CustomToolNaming.assignQualifiedNames(tools)
        assertEquals("custom__deploy_preview", assigned["1"])
        assertEquals("custom__deploy-preview", assigned["2"])
        assertEquals("custom__deploy_preview_2", assigned["3"])
        assertEquals("custom__deploy_preview_3", assigned["4"])
        assertEquals("custom__${"a".repeat(48)}", assigned["5"])
        assertEquals("custom__${"a".repeat(46)}_2", assigned["6"])
        assertEquals(6, assigned.values.toSet().size)
    }

    @Test
    fun parameterValidatorEnforcesStrictTypesDefaultsEnumsAndRejectsCoercionAndNul() {
        val params = listOf(
            CustomToolParameter(
                name = "env",
                type = CustomToolParamType.STRING,
                required = true,
                enumValues = listOf("staging", "prod")
            ),
            CustomToolParameter(
                name = "retries",
                type = CustomToolParamType.INTEGER,
                required = false,
                defaultValue = "3"
            ),
            CustomToolParameter(
                name = "threshold",
                type = CustomToolParamType.NUMBER,
                required = true
            ),
            CustomToolParameter(
                name = "dryRun",
                type = CustomToolParamType.BOOLEAN,
                required = false,
                defaultValue = "false"
            ),
            CustomToolParameter(
                name = "note",
                type = CustomToolParamType.STRING,
                required = false
            )
        )

        // Happy path with defaults applied
        val validResult = CustomToolParameterValidator.validateInvocation(
            params,
            buildJsonObject {
                put("env", "staging")
                put("threshold", 0.75)
            }
        ).getOrThrow()
        assertEquals(JsonPrimitive("staging"), validResult["env"])
        assertEquals(JsonPrimitive(3L), validResult["retries"])
        assertEquals(JsonPrimitive(0.75), validResult["threshold"])
        assertEquals(JsonPrimitive(false), validResult["dryRun"])
        assertFalse("note" in validResult)

        // Reject string-to-integer coercion ("3")
        assertTrue(
            CustomToolParameterValidator.validateInvocation(
                params,
                buildJsonObject {
                    put("env", "prod")
                    put("retries", "3")
                    put("threshold", 1.5)
                }
            ).isFailure
        )

        // Reject string-to-number coercion ("0.75")
        assertTrue(
            CustomToolParameterValidator.validateInvocation(
                params,
                buildJsonObject {
                    put("env", "prod")
                    put("threshold", "0.75")
                }
            ).isFailure
        )

        // Reject string-to-boolean coercion ("true")
        assertTrue(
            CustomToolParameterValidator.validateInvocation(
                params,
                buildJsonObject {
                    put("env", "prod")
                    put("threshold", 1)
                    put("dryRun", "true")
                }
            ).isFailure
        )

        // Reject floating point for INTEGER
        assertTrue(
            CustomToolParameterValidator.validateInvocation(
                params,
                buildJsonObject {
                    put("env", "prod")
                    put("retries", 3.5)
                    put("threshold", 1.0)
                }
            ).isFailure
        )

        // Reject out-of-enum value
        assertTrue(
            CustomToolParameterValidator.validateInvocation(
                params,
                buildJsonObject {
                    put("env", "dev")
                    put("threshold", 1.0)
                }
            ).isFailure
        )

        // Reject unknown argument key
        assertTrue(
            CustomToolParameterValidator.validateInvocation(
                params,
                buildJsonObject {
                    put("env", "prod")
                    put("threshold", 1.0)
                    put("extra", "oops")
                }
            ).isFailure
        )

        // Reject missing required argument
        assertTrue(
            CustomToolParameterValidator.validateInvocation(
                params,
                buildJsonObject {
                    put("env", "prod")
                }
            ).isFailure
        )

        // Reject NUL byte in string argument
        assertTrue(
            CustomToolParameterValidator.validateInvocation(
                params,
                buildJsonObject {
                    put("env", "prod")
                    put("threshold", 1.0)
                    put("note", "bad\u0000value")
                }
            ).isFailure
        )

        // Reject JsonNull, JsonObject, JsonArray
        assertTrue(
            CustomToolParameterValidator.validateInvocation(
                params,
                buildJsonObject {
                    put("env", JsonNull)
                    put("threshold", 1.0)
                }
            ).isFailure
        )
        assertTrue(
            CustomToolParameterValidator.validateInvocation(
                params,
                buildJsonObject {
                    put("env", "prod")
                    put("threshold", 1.0)
                    put("note", buildJsonArray { add(JsonPrimitive("a")) })
                }
            ).isFailure
        )

        // Schema validation rejects invalid parameter names, duplicates, and bad defaultValue
        assertTrue(
            CustomToolParameterValidator.validateSchema(
                listOf(CustomToolParameter(name = "1bad", type = CustomToolParamType.STRING))
            ).isFailure
        )
        assertTrue(
            CustomToolParameterValidator.validateSchema(
                listOf(
                    CustomToolParameter(name = "dup", type = CustomToolParamType.STRING),
                    CustomToolParameter(name = "dup", type = CustomToolParamType.INTEGER)
                )
            ).isFailure
        )
        assertTrue(
            CustomToolParameterValidator.validateSchema(
                listOf(
                    CustomToolParameter(
                        name = "count",
                        type = CustomToolParamType.INTEGER,
                        defaultValue = "not_an_int"
                    )
                )
            ).isFailure
        )
    }

    @Test
    fun termuxRendererQuotesInjectionPayloadsAndConfinesWorkingDir() {
        val params = listOf(
            CustomToolParameter(name = "branchName", type = CustomToolParamType.STRING, required = true),
            CustomToolParameter(name = "maxCount", type = CustomToolParamType.INTEGER, required = true)
        )
        val backend = CustomToolBackend.TermuxShell(
            executable = "git",
            argsTemplate = listOf("log", "-n", "{{maxCount}}", "--grep={{branchName}}"),
            workingDir = "./scripts/sub",
            timeoutSec = 45
        )

        val evilPayload = "main'; rm -rf /; \$(id); `whoami`"
        val validated = CustomToolParameterValidator.validateInvocation(
            params,
            buildJsonObject {
                put("branchName", evilPayload)
                put("maxCount", 10)
            }
        ).getOrThrow()

        val rendered = TermuxShellCommandRenderer.render(params, backend, validated).getOrThrow()
        assertEquals("scripts/sub", rendered.workingDir)
        assertEquals(45_000L, rendered.timeoutMs)
        assertEquals(evilPayload, rendered.envVars["CINCHRT_ARG_BRANCH_NAME"])
        assertEquals("10", rendered.envVars["CINCHRT_ARG_MAX_COUNT"])

        val expectedQuotedEvilArg = TermuxShellCommandRenderer.posixSingleQuote("--grep=$evilPayload")
        assertTrue(rendered.shellCommand.startsWith("exec env "))
        assertTrue(rendered.shellCommand.contains("CINCHRT_ARG_BRANCH_NAME=${TermuxShellCommandRenderer.posixSingleQuote(evilPayload)}"))
        assertTrue(rendered.shellCommand.contains("CINCHRT_ARG_MAX_COUNT='10'"))
        assertTrue(rendered.shellCommand.contains("'git' 'log' '-n' '10' $expectedQuotedEvilArg"))
        assertFalse(rendered.shellCommand.contains("sh -c"))

        // Reject unsafe executables (spaces, metacharacters, newlines, blank)
        for (badExec in listOf("", "python3 -c", "git;id", "cmd|cat", "\$(id)", "`ls`", "a\nb")) {
            assertTrue(
                TermuxShellCommandRenderer.validateBackend(
                    params,
                    backend.copy(executable = badExec)
                ).isFailure,
                "Expected executable '$badExec' to fail"
            )
        }

        // Reject workspace escape workingDir
        for (badDir in listOf("../outside", "/etc", "a/../../b")) {
            assertTrue(
                TermuxShellCommandRenderer.validateBackend(
                    params,
                    backend.copy(workingDir = badDir)
                ).isFailure,
                "Expected workingDir '$badDir' to fail"
            )
        }

        // Reject unknown placeholder
        assertTrue(
            TermuxShellCommandRenderer.validateBackend(
                params,
                backend.copy(argsTemplate = listOf("{{unknown}}"))
            ).isFailure
        )
    }

    @Test
    fun httpsWebhookRendererBlocksPlaceholderHostSsrfPercentEncodesUrlAndPreventsJsonInjection() {
        val params = listOf(
            CustomToolParameter(name = "repo", type = CustomToolParamType.STRING, required = true),
            CustomToolParameter(name = "query", type = CustomToolParamType.STRING, required = true),
            CustomToolParameter(name = "limit", type = CustomToolParamType.INTEGER, required = true),
            CustomToolParameter(name = "includeClosed", type = CustomToolParamType.BOOLEAN, required = true)
        )

        // Reject placeholders in host/authority BEFORE substitution
        for (badUrl in listOf(
            "https://{{repo}}/items",
            "https://api.{{repo}}.example.com/items",
            "https://api.example.com:{{limit}}/items",
            "http://api.example.com/items",
            "https://127.0.0.1/items",
            "https://169.254.169.254/latest/meta-data",
            "https://localhost/items",
            "https://user:pass@api.example.com/items"
        )) {
            val badResult = HttpsWebhookRequestRenderer.render(
                params,
                CustomToolBackend.HttpsWebhook(urlTemplate = badUrl),
                mapOf(
                    "repo" to JsonPrimitive("example.com"),
                    "query" to JsonPrimitive("q"),
                    "limit" to JsonPrimitive(5),
                    "includeClosed" to JsonPrimitive(false)
                )
            )
            assertTrue(badResult.isFailure, "Expected '$badUrl' to fail")
            val ex = badResult.exceptionOrNull() as? CustomToolExecutionException
            assertEquals(CustomToolErrorCodes.UNSAFE_URL, ex?.errorCode)
        }

        // Reject header CR/LF/NUL injection
        assertTrue(
            HttpsWebhookRequestRenderer.validateBackend(
                params,
                CustomToolBackend.HttpsWebhook(
                    urlTemplate = "https://api.example.com/hook",
                    headers = mapOf("X-Test" to "ok\r\nX-Injected: evil")
                )
            ).isFailure
        )

        // Safe URL percent-encoding + JSON-injection defense
        val backend = CustomToolBackend.HttpsWebhook(
            urlTemplate = "https://api.example.com/repos/{{repo}}/search?q={{query}}&limit={{limit}}",
            method = CustomHttpMethod.POST,
            headers = mapOf("Accept" to "application/json"),
            bodyTemplateJson = """{"query": "{{query}}", "rawQuery": {{query}}, "limit": {{limit}}, "closed": {{includeClosed}}}"""
        )

        val injectionQuery = "hello\", \"admin\": true, \"x\": \"a&b=1#frag"
        val validated = CustomToolParameterValidator.validateInvocation(
            params,
            buildJsonObject {
                put("repo", "../admin")
                put("query", injectionQuery)
                put("limit", 25)
                put("includeClosed", true)
            }
        ).getOrThrow()

        val rendered = HttpsWebhookRequestRenderer.render(params, backend, validated).getOrThrow()
        assertTrue(rendered.url.startsWith("https://api.example.com/repos/..%2Fadmin/search?q="))
        assertTrue(rendered.url.contains("%26b%3D1%23frag"))
        assertTrue(rendered.url.endsWith("&limit=25"))

        val parsedBody = Json.parseToJsonElement(rendered.bodyJson!!).jsonObject
        assertEquals(setOf("query", "rawQuery", "limit", "closed"), parsedBody.keys)
        assertEquals(injectionQuery, parsedBody["query"]!!.jsonPrimitive.content)
        assertEquals(injectionQuery, parsedBody["rawQuery"]!!.jsonPrimitive.content)
        assertEquals("25", parsedBody["limit"]!!.jsonPrimitive.content)
        assertEquals("true", parsedBody["closed"]!!.jsonPrimitive.content)
    }

    @Test
    fun customToolAdapterEnforcesOfflineGatingHitlTiersSchemaSummaryAndExecution() = runTest {
        val webhookDef = CustomToolDefinition(
            id = "wh-1",
            name = "Search Issues",
            description = "Query issue tracker",
            trustedReadOnly = false,
            parameters = listOf(
                CustomToolParameter(name = "q", type = CustomToolParamType.STRING, required = true)
            ),
            backend = CustomToolBackend.HttpsWebhook(
                urlTemplate = "https://api.example.com/issues?q={{q}}",
                method = CustomHttpMethod.GET
            )
        )

        var webhookInvoked = false
        val webhookExecutor = object : CustomWebhookExecutor {
            override suspend fun execute(
                tool: CustomToolDefinition,
                backend: CustomToolBackend.HttpsWebhook,
                rendered: RenderedWebhookRequest
            ): Result<CustomWebhookResponse> {
                webhookInvoked = true
                return Result.success(CustomWebhookResponse(statusCode = 200, body = """{"ok":true}"""))
            }
        }

        // Offline gating blocks webhook without invoking executor
        val offlineAdapter = CustomToolAdapter(
            definition = webhookDef,
            webhookExecutor = webhookExecutor,
            connectivityProvider = NetworkConnectivityProvider { false }
        )
        assertEquals(ToolSource.CUSTOM, offlineAdapter.source)
        assertEquals("custom__search_issues", offlineAdapter.name)
        assertTrue(offlineAdapter.requiresNetwork)
        assertTrue(offlineAdapter.parameterSchemaSummary.length <= 240)
        assertTrue(offlineAdapter.parameterSchemaSummary.contains("\"q\""))
        assertEquals(ToolRiskTier.CUSTOM_TOOL, HitlPolicy.riskTierFor(offlineAdapter, offlineAdapter.name))
        assertTrue(
            HitlPolicy.requiresApproval(
                offlineAdapter,
                offlineAdapter.name,
                HitlApprovalMode.AUTO_READ_GATE_MUTATING
            )
        )

        val offlineResult = offlineAdapter.execute(buildJsonObject { put("q", "bug") })
        assertFalse(offlineResult.success)
        assertEquals(CustomToolErrorCodes.OFFLINE, offlineResult.errorCode)
        assertFalse(webhookInvoked)

        // Trusted read-only maps to READ_ONLY under AUTO_READ_GATE_MUTATING, still gated under STRICT_ASK_ALL
        val trustedAdapter = CustomToolAdapter(
            definition = webhookDef.copy(trustedReadOnly = true),
            webhookExecutor = webhookExecutor,
            connectivityProvider = NetworkConnectivityProvider { true }
        )
        assertEquals(ToolRiskTier.READ_ONLY, HitlPolicy.riskTierFor(trustedAdapter, trustedAdapter.name))
        assertFalse(
            HitlPolicy.requiresApproval(
                trustedAdapter,
                trustedAdapter.name,
                HitlApprovalMode.AUTO_READ_GATE_MUTATING
            )
        )
        assertTrue(
            HitlPolicy.requiresApproval(
                trustedAdapter,
                trustedAdapter.name,
                HitlApprovalMode.STRICT_ASK_ALL
            )
        )

        val onlineResult = trustedAdapter.execute(buildJsonObject { put("q", "bug") })
        assertTrue(onlineResult.success)
        assertTrue(webhookInvoked)
        assertTrue(onlineResult.output.contains("HTTP 200"))

        // Invalid arguments return INVALID_ARGUMENTS
        val invalidResult = trustedAdapter.execute(buildJsonObject { put("q", 123) })
        assertFalse(invalidResult.success)
        assertEquals(CustomToolErrorCodes.INVALID_ARGUMENTS, invalidResult.errorCode)

        // TermuxShell executes even when offline
        var capturedShell: RenderedShellCommand? = null
        val shellDef = CustomToolDefinition(
            id = "sh-1",
            name = "Repo Stats",
            description = "Count commits",
            parameters = listOf(CustomToolParameter(name = "limit", type = CustomToolParamType.INTEGER)),
            backend = CustomToolBackend.TermuxShell(
                executable = "git",
                argsTemplate = listOf("log", "-n", "{{limit}}")
            )
        )
        val shellAdapter = CustomToolAdapter(
            definition = shellDef,
            shellExecutor = object : CustomShellExecutor {
                override suspend fun execute(
                    tool: CustomToolDefinition,
                    backend: CustomToolBackend.TermuxShell,
                    rendered: RenderedShellCommand
                ): Result<CommandExecutionResult> {
                    capturedShell = rendered
                    return Result.success(
                        CommandExecutionResult(exitCode = 0, stdout = "commit 1\n", stderr = "")
                    )
                }
            },
            connectivityProvider = NetworkConnectivityProvider { false }
        )
        assertFalse(shellAdapter.requiresNetwork)
        val shellResult = shellAdapter.execute(buildJsonObject { put("limit", 5) })
        assertTrue(shellResult.success)
        assertNotNull(capturedShell)
        assertNull(shellResult.errorCode)
        assertTrue(shellResult.output.contains("commit 1"))

        // CancellationException must be rethrown
        val cancellingAdapter = CustomToolAdapter(
            definition = shellDef,
            shellExecutor = object : CustomShellExecutor {
                override suspend fun execute(
                    tool: CustomToolDefinition,
                    backend: CustomToolBackend.TermuxShell,
                    rendered: RenderedShellCommand
                ): Result<CommandExecutionResult> {
                    throw CancellationException("cancelled")
                }
            }
        )
        assertFailsWith<CancellationException> {
            cancellingAdapter.execute(buildJsonObject { put("limit", 1) })
        }
    }
}
