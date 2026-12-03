package com.cinchrt.app.mcp

import android.util.Base64
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.mcp.McpErrorCodes
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpTransportException
import com.cinchrt.shared.mcp.McpTransportType
import com.cinchrt.shared.tools.RunCommandTool
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TermuxStdioMcpTransportTest {

    @Test
    fun `listTools and callTool encode base64 stdin pipeline and support pagination while ignoring stdout noise`() =
        runTest {
            val capturedRequests = mutableListOf<CommandRequest>()
            val fakeExecutor = object : CommandExecutor {
                override suspend fun checkEnvironment(): TermuxEnvironmentStatus = readyStatus()

                override suspend fun execute(request: CommandRequest): CommandExecutionResult {
                    capturedRequests.add(request)
                    val shellCmd = request.arguments[1]
                    val b64 = extractBase64Payload(shellCmd)
                    val stdinLines = String(Base64.decode(b64, Base64.NO_WRAP), Charsets.UTF_8)
                        .trimEnd('\n')
                        .lines()
                    assertEquals(3, stdinLines.size)

                    val initJson = Json.parseToJsonElement(stdinLines[0]).jsonObject
                    val notifJson = Json.parseToJsonElement(stdinLines[1]).jsonObject
                    val reqJson = Json.parseToJsonElement(stdinLines[2]).jsonObject

                    assertEquals("initialize", initJson["method"]?.jsonPrimitive?.content)
                    assertEquals(
                        "notifications/initialized",
                        notifJson["method"]?.jsonPrimitive?.content,
                    )
                    val initId = initJson["id"]?.jsonPrimitive?.content
                    val reqId = reqJson["id"]?.jsonPrimitive?.content
                    val method = reqJson["method"]?.jsonPrimitive?.content

                    val stdoutPayload = when (method) {
                        "tools/list" -> {
                            val cursor = reqJson["params"]?.jsonObject?.get("cursor")?.jsonPrimitive?.content
                            if (cursor == null) {
                                """
                                [INFO] starting stdio server...
                                {"jsonrpc":"2.0","id":$initId,"result":{"protocolVersion":"2025-03-26"}}
                                {"jsonrpc":"2.0","method":"notifications/log","params":{"msg":"noise"}}
                                {"jsonrpc":"2.0","id":$reqId,"result":{"tools":[{"name":"tool_a","description":"First tool"}],"nextCursor":"c2"}}
                                """.trimIndent()
                            } else {
                                """
                                {"jsonrpc":"2.0","id":$initId,"result":{"protocolVersion":"2025-03-26"}}
                                {"jsonrpc":"2.0","id":$reqId,"result":{"tools":[{"name":"tool_b","description":"Second tool"}]}}
                                """.trimIndent()
                            }
                        }

                        "tools/call" -> """
                            debug: warming up
                            {"jsonrpc":"2.0","id":$initId,"result":{"protocolVersion":"2025-03-26"}}
                            {"jsonrpc":"2.0","id":$reqId,"result":{"content":[{"type":"text","text":"ran successfully"}],"isError":false}}
                        """.trimIndent()

                        else -> ""
                    }
                    return CommandExecutionResult(exitCode = 0, stdout = stdoutPayload, stderr = "")
                }
            }

            val transport = TermuxStdioMcpTransport(
                executor = fakeExecutor,
                termuxDirProvider = { "/data/data/com.termux/files/home/project/" },
            )
            val server = McpServerConfig(
                id = "stdio-1",
                name = "Local Stdio",
                slug = "local_stdio",
                transportType = McpTransportType.TERMUX_STDIO,
                stdioCommand = "npx",
                stdioArgs = listOf("-y", "@modelcontextprotocol/server-filesystem"),
                stdioWorkingDir = "sub/dir",
                timeoutSec = 45,
            )

            val tools = transport.listTools(server).getOrThrow()
            assertEquals(listOf("tool_a", "tool_b"), tools.map { it.remoteName })
            assertEquals(2, capturedRequests.size)
            assertEquals(RunCommandTool.DEFAULT_SHELL_EXECUTABLE, capturedRequests[0].executablePath)
            assertEquals("-c", capturedRequests[0].arguments[0])
            assertEquals(
                "/data/data/com.termux/files/home/project/sub/dir",
                capturedRequests[0].workingDir,
            )
            assertTrue(capturedRequests[0].background)
            assertEquals(45_000L, capturedRequests[0].timeoutMs)

            val callOutput = transport.callTool(
                server = server,
                remoteToolName = "tool_a",
                arguments = buildJsonObject { put("path", JsonPrimitive("README.md")) },
            ).getOrThrow()
            assertEquals("ran successfully", callOutput.text)
            assertFalse(callOutput.isError)
        }

    @Test
    fun `single quotes injection payloads in stdioArgs and blocks unsafe stdioCommand and path traversal`() =
        runTest {
            val capturedRequests = mutableListOf<CommandRequest>()
            val fakeExecutor = object : CommandExecutor {
                override suspend fun checkEnvironment(): TermuxEnvironmentStatus = readyStatus()

                override suspend fun execute(request: CommandRequest): CommandExecutionResult {
                    capturedRequests.add(request)
                    return CommandExecutionResult(
                        exitCode = 0,
                        stdout = """{"jsonrpc":"2.0","id":2,"result":{"tools":[]}}""",
                        stderr = "",
                    )
                }
            }

            val transport = TermuxStdioMcpTransport(
                executor = fakeExecutor,
                termuxDirProvider = { "/data/data/com.termux/files/home/ws" },
            )

            // Malicious args must be individually POSIX single-quoted, never raw shell interpolated.
            val injectedArgsServer = McpServerConfig(
                id = "stdio-args",
                name = "Injected Args",
                slug = "inj",
                transportType = McpTransportType.TERMUX_STDIO,
                stdioCommand = "node",
                stdioArgs = listOf("; rm -rf /", "$(id)", "`whoami`", "it's"),
                stdioWorkingDir = ".",
            )
            assertTrue(transport.listTools(injectedArgsServer).isSuccess)
            val shellCmd = capturedRequests.single().arguments[1]
            val invocation = shellCmd.substringAfter(" | base64 -d | ")
            assertEquals(
                "'node' '; rm -rf /' '\$(id)' '`whoami`' 'it'\"'\"'s'",
                invocation,
            )

            // Unsafe commands must be rejected before calling executor.
            val unsafeCommands = listOf(
                "",
                "   ",
                "node; rm -rf /",
                "node $(id)",
                "node\nid",
                "node --flag",
            )
            for (badCmd in unsafeCommands) {
                val res = transport.listTools(
                    injectedArgsServer.copy(stdioCommand = badCmd),
                )
                assertTrue("Expected failure for command '$badCmd'", res.isFailure)
                assertEquals(1, capturedRequests.size)
            }

            // Path traversal in stdioWorkingDir must be rejected.
            val traversalRes = transport.listTools(
                injectedArgsServer.copy(stdioWorkingDir = "../../etc"),
            )
            assertTrue(traversalRes.isFailure)
            assertEquals(
                McpErrorCodes.UNSAFE_ENDPOINT,
                (traversalRes.exceptionOrNull() as McpTransportException).errorCode,
            )
            assertEquals(1, capturedRequests.size)
        }

    @Test
    fun `handles timeout non-zero exit missing termux workspace and secret redaction`() = runTest {
        val missingDirTransport = TermuxStdioMcpTransport(
            executor = object : CommandExecutor {
                override suspend fun checkEnvironment(): TermuxEnvironmentStatus = readyStatus()
                override suspend fun execute(request: CommandRequest): CommandExecutionResult =
                    error("Should not execute")
            },
            termuxDirProvider = { "   " },
        )
        val server = McpServerConfig(
            id = "stdio-err",
            name = "Err Stdio",
            slug = "err",
            transportType = McpTransportType.TERMUX_STDIO,
            stdioCommand = "mcp-server",
        )
        val missingDirRes = missingDirTransport.listTools(server)
        assertTrue(missingDirRes.isFailure)
        assertEquals(
            McpErrorCodes.MCP_EXECUTION_FAILED,
            (missingDirRes.exceptionOrNull() as McpTransportException).errorCode,
        )

        var nextResult = CommandExecutionResult(
            exitCode = -1,
            stdout = "",
            stderr = "",
            timedOut = true,
        )
        val secret = "tok_stdio_secret_12345"
        val transport = TermuxStdioMcpTransport(
            executor = object : CommandExecutor {
                override suspend fun checkEnvironment(): TermuxEnvironmentStatus = readyStatus()
                override suspend fun execute(request: CommandRequest): CommandExecutionResult =
                    nextResult
            },
            termuxDirProvider = { "/data/data/com.termux/files/home/ws" },
            secretRedactor = { it.replace(secret, "[REDACTED]") },
        )

        val timeoutRes = transport.listTools(server)
        assertTrue(timeoutRes.isFailure)
        assertEquals(
            McpErrorCodes.MCP_EXECUTION_FAILED,
            (timeoutRes.exceptionOrNull() as McpTransportException).errorCode,
        )

        nextResult = CommandExecutionResult(
            exitCode = 127,
            stdout = "",
            stderr = "failed with token $secret",
        )
        val exitRes = transport.callTool(server, "ping", buildJsonObject { })
        assertTrue(exitRes.isFailure)
        val errMsg = exitRes.exceptionOrNull()?.message.orEmpty()
        assertFalse(errMsg.contains(secret))
        assertTrue(errMsg.contains("[REDACTED]"))

        // Missing matching response id in stdout -> MCP_PROTOCOL_ERROR.
        nextResult = CommandExecutionResult(
            exitCode = 0,
            stdout = "only log noise\n{\"jsonrpc\":\"2.0\",\"id\":999,\"result\":{}}\n",
            stderr = "",
        )
        val missingIdRes = transport.listTools(server)
        assertTrue(missingIdRes.isFailure)
        assertEquals(
            McpErrorCodes.MCP_PROTOCOL_ERROR,
            (missingIdRes.exceptionOrNull() as McpTransportException).errorCode,
        )
    }

    private fun extractBase64Payload(shellCommand: String): String {
        val prefix = "printf '%s' '"
        assertTrue(shellCommand.startsWith(prefix))
        val endIdx = shellCommand.indexOf("' | base64 -d | ", startIndex = prefix.length)
        assertTrue(endIdx > prefix.length)
        return shellCommand.substring(prefix.length, endIdx)
    }

    private fun readyStatus(): TermuxEnvironmentStatus = TermuxEnvironmentStatus(
        status = TermuxReadinessStatus.READY,
        termuxInstalled = true,
        runCommandPermissionGranted = true,
        externalAppsConfirmed = true,
        diagnosticMessage = "ready",
    )
}
