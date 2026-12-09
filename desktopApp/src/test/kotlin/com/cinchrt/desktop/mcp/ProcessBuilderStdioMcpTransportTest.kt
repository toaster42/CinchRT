package com.cinchrt.desktop.mcp

import com.cinchrt.desktop.execution.ChildProcessHarness
import com.cinchrt.desktop.execution.DesktopExecutionDefaults
import com.cinchrt.shared.mcp.McpErrorCodes
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpTransportException
import com.cinchrt.shared.mcp.McpTransportType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

object ChildStdioMcpServer {
    private val json = Json { ignoreUnknownKeys = true }

    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args.getOrNull(0) ?: "normal"
        val pidFilePath = args.getOrNull(1)
        if (!pidFilePath.isNullOrBlank()) {
            File(pidFilePath).writeText("${ProcessHandle.current().pid()}\n")
        }

        if (mode == "hang") {
            Thread.sleep(60_000L)
            return
        }

        val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) continue
            val req = json.parseToJsonElement(line) as? JsonObject ?: continue
            val method = (req["method"] as? JsonPrimitive)?.content ?: continue
            val idEl = req["id"] as? JsonPrimitive ?: continue
            val id = idEl.long

            when (method) {
                "initialize" -> {
                    if (mode == "init-error") {
                        println("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"Init rejected"}}""")
                    } else {
                        println("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-03-26","serverInfo":{"name":"test-mcp","version":"1.0"}}}""")
                    }
                }
                "tools/list" -> {
                    val params = req["params"] as? JsonObject
                    val cursor = (params?.get("cursor") as? JsonPrimitive)?.content
                    if (cursor == null) {
                        println("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"alpha","description":"First tool","inputSchema":{"type":"object"},"annotations":{"readOnlyHint":true}}],"nextCursor":"page2"}}""")
                    } else {
                        println("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"beta","description":"Second tool","inputSchema":{"type":"object"}}]}}""")
                    }
                }
                "tools/call" -> {
                    val params = req["params"] as? JsonObject
                    val name = (params?.get("name") as? JsonPrimitive)?.content ?: ""
                    val callArgs = params?.get("arguments") as? JsonObject
                    val secretEcho = (callArgs?.get("text") as? JsonPrimitive)?.content ?: ""
                    val cwd = File(".").canonicalFile.name
                    println("""{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"called $name in $cwd: $secretEcho"}],"isError":false}}""")
                }
            }
            System.out.flush()
        }
    }
}

class ProcessBuilderStdioMcpTransportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val cpArgFile: File by lazy {
        File(tempFolder.root, "mcp-cp.arg").apply {
            val cp = System.getProperty("java.class.path").replace("\\", "\\\\")
            writeText("-cp\n\"$cp\"\n")
        }
    }

    private fun baseServer(
        mode: String = "normal",
        pidFile: File? = null,
        workingDir: String = ".",
        timeoutSec: Int = 15,
    ): McpServerConfig {
        val javaExe = ChildProcessHarness.javaExecutablePath()
        val (command, args) = if (DesktopExecutionDefaults.isWindows()) {
            val pidArg = if (pidFile != null) " \"${pidFile.absolutePath}\"" else ""
            "cmd.exe" to listOf(
                "/c",
                "\"\"$javaExe\" \"@${cpArgFile.absolutePath}\" ${ChildStdioMcpServer::class.java.name} $mode$pidArg\"",
            )
        } else {
            val argsList = buildList {
                add("@${cpArgFile.absolutePath}")
                add(ChildStdioMcpServer::class.java.name)
                add(mode)
                if (pidFile != null) add(pidFile.absolutePath)
            }
            javaExe to argsList
        }

        return McpServerConfig(
            id = "srv-1",
            name = "Test MCP",
            slug = "test_mcp",
            transportType = McpTransportType.TERMUX_STDIO,
            stdioCommand = command,
            stdioArgs = args,
            stdioWorkingDir = workingDir,
            timeoutSec = timeoutSec,
        )
    }

    @Test
    fun `lists paginated tools and calls tool with secret redaction`() = runBlocking {
        val workspaceDir = tempFolder.newFolder("ws")
        File(workspaceDir, "sub").mkdirs()
        val secret = "mcp_secret_value_777"

        val transport = ProcessBuilderStdioMcpTransport(
            workspaceDirProvider = { workspaceDir.absolutePath },
            secretRedactor = { it.replace(secret, "[REDACTED]") },
        )

        val tools = transport.listTools(baseServer(workingDir = "sub")).getOrThrow()
        assertEquals(listOf("alpha", "beta"), tools.map { it.remoteName })
        assertTrue(tools.first().annotations.readOnlyHint)

        val callOutput = transport.callTool(
            server = baseServer(workingDir = "sub"),
            remoteToolName = "alpha",
            arguments = buildJsonObject { put("text", JsonPrimitive("token=$secret")) },
        ).getOrThrow()

        assertFalse(callOutput.isError)
        assertFalse(callOutput.text.contains(secret))
        assertTrue(callOutput.text.contains("called alpha in sub: token=[REDACTED]"))
    }

    @Test
    fun `propagates initialize JSON-RPC error`() = runBlocking {
        val workspaceDir = tempFolder.newFolder("ws")
        val transport = ProcessBuilderStdioMcpTransport(workspaceDirProvider = { workspaceDir.absolutePath })

        val result = transport.listTools(baseServer(mode = "init-error"))
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull() as McpTransportException
        assertEquals(McpErrorCodes.MCP_PROTOCOL_ERROR, err.errorCode)
        assertTrue(err.message.contains("Init rejected"))
    }

    @Test
    fun `enforces timeout and coroutine cancellation destroying spawned MCP process`() = runBlocking {
        val workspaceDir = tempFolder.newFolder("ws")
        val timeoutPidFile = File(workspaceDir, "timeout-mcp.pid")
        val transport = ProcessBuilderStdioMcpTransport(workspaceDirProvider = { workspaceDir.absolutePath })

        val timeoutResult = transport.listTools(
            baseServer(mode = "hang", pidFile = timeoutPidFile, timeoutSec = 1),
        )
        assertTrue(timeoutResult.isFailure)
        val timeoutErr = timeoutResult.exceptionOrNull() as McpTransportException
        assertEquals(McpErrorCodes.MCP_EXECUTION_FAILED, timeoutErr.errorCode)
        assertTrue(timeoutErr.message.contains("timed out"))

        if (timeoutPidFile.exists()) {
            val pid = timeoutPidFile.readText().trim().toLong()
            waitUntilDead(pid)
            assertFalse("Timed-out MCP process $pid should be dead", isPidAlive(pid))
        }

        val cancelPidFile = File(workspaceDir, "cancel-mcp.pid")
        var cancelled = false
        val job = launch(Dispatchers.IO) {
            try {
                transport.callTool(
                    server = baseServer(mode = "hang", pidFile = cancelPidFile, timeoutSec = 60),
                    remoteToolName = "alpha",
                    arguments = buildJsonObject {},
                )
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }

        val deadline = System.currentTimeMillis() + 10_000L
        while (!cancelPidFile.exists() && System.currentTimeMillis() < deadline) {
            delay(50L)
        }
        assertTrue(cancelPidFile.exists())
        val cancelPid = cancelPidFile.readText().trim().toLong()
        assertTrue(isPidAlive(cancelPid))

        job.cancel()
        job.join()
        assertTrue(cancelled)
        waitUntilDead(cancelPid)
        assertFalse("Cancelled MCP process $cancelPid should be dead", isPidAlive(cancelPid))
    }

    @Test
    fun `validates command args workingDir confinement and transport type`() = runBlocking {
        val workspaceDir = tempFolder.newFolder("ws")
        val transport = ProcessBuilderStdioMcpTransport(workspaceDirProvider = { workspaceDir.absolutePath })

        val badTransport = baseServer().copy(transportType = McpTransportType.STREAMABLE_HTTP)
        assertEquals(
            McpErrorCodes.MCP_PROTOCOL_ERROR,
            (transport.listTools(badTransport).exceptionOrNull() as McpTransportException).errorCode,
        )

        val metacharCmd = baseServer().copy(stdioCommand = "node;rm -rf")
        assertEquals(
            McpErrorCodes.MCP_PROTOCOL_ERROR,
            (transport.listTools(metacharCmd).exceptionOrNull() as McpTransportException).errorCode,
        )

        val nulArg = baseServer().copy(stdioArgs = listOf("ok", "bad\u0000arg"))
        assertEquals(
            McpErrorCodes.MCP_PROTOCOL_ERROR,
            (transport.listTools(nulArg).exceptionOrNull() as McpTransportException).errorCode,
        )

        val traversalDir = baseServer().copy(stdioWorkingDir = "../escape")
        assertEquals(
            McpErrorCodes.UNSAFE_ENDPOINT,
            (transport.listTools(traversalDir).exceptionOrNull() as McpTransportException).errorCode,
        )
    }

    private fun isPidAlive(pid: Long): Boolean =
        ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    private fun waitUntilDead(pid: Long) {
        val handle = ProcessHandle.of(pid).orElse(null) ?: return
        runCatching { handle.onExit().get(5, TimeUnit.SECONDS) }
    }
}
