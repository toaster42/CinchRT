package com.cinchrt.app.mcp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.cinchrt.app.models.AesGcmKeyProvider
import com.cinchrt.app.tools.KeystoreToolSecretStore
import com.cinchrt.app.tools.ToolSecretIds
import com.cinchrt.app.tools.ToolSecretStore
import com.cinchrt.app.web.TestTlsSupport
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.mcp.McpErrorCodes
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpTransportException
import com.cinchrt.shared.mcp.McpTransportType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OkHttpMcpHttpTransportTest {

    private lateinit var tlsServer: MockWebServer
    private lateinit var plainServer: MockWebServer
    private lateinit var tlsClient: OkHttpClient
    private lateinit var secretStore: KeystoreToolSecretStore

    @Before
    fun setUp() {
        val tls = TestTlsSupport.createLocalhostTls()
        tlsServer = MockWebServer().apply {
            useHttps(tls.sslContext.socketFactory, false)
            start()
        }
        plainServer = MockWebServer().apply {
            start()
        }
        tlsClient = OkHttpClient.Builder()
            .sslSocketFactory(tls.sslContext.socketFactory, tls.trustManager)
            .build()

        val context: Context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        secretStore = KeystoreToolSecretStore(
            context = context,
            keyAlias = "test_mcp_transport_key",
            prefsName = PREFS_NAME,
            keyProvider = InMemoryKeyProvider(),
        )
    }

    @After
    fun tearDown() {
        tlsServer.shutdown()
        plainServer.shutdown()
    }

    private fun httpsUrl(path: String): String = "https://localhost:${tlsServer.port}$path"

    @Test
    fun `streamable http completes initialize paginated tools list and tools call with session and auth`() =
        runTest {
            val serverId = "srv-stream-json"
            val secret = "mcp_live_secret_token_98765"
            secretStore.saveSecret(ToolSecretIds.mcpServer(serverId), secret)

            val seenRequests = mutableListOf<RecordedRequest>()
            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seenRequests.add(request)
                    val bodyText = request.body.readUtf8()
                    val json = Json.parseToJsonElement(bodyText).jsonObject
                    val method = json["method"]?.jsonPrimitive?.content
                    val id = json["id"]?.jsonPrimitive?.content

                    return when (method) {
                        "initialize" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .addHeader("Mcp-Session-Id", "sess-xyz-42")
                            .setBody(
                                """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-03-26","serverInfo":{"name":"Demo","version":"1.0"}}}""",
                            )

                        "notifications/initialized" -> MockResponse().setResponseCode(202)

                        "tools/list" -> {
                            val cursor = json["params"]?.jsonObject?.get("cursor")?.jsonPrimitive?.content
                            if (cursor == null) {
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody(
                                        """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"search_issues","description":"Search repo issues","inputSchema":{"type":"object","properties":{"q":{"type":"string"}},"required":["q"]},"annotations":{"readOnlyHint":true}}],"nextCursor":"page-2"}}""",
                                    )
                            } else {
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody(
                                        """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"create_issue","description":"Create issue"}]}}""",
                                    )
                            }
                        }

                        "tools/call" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .setBody(
                                """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"Issue #7 created"}],"isError":false}}""",
                            )

                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = serverId,
                name = "GitHub MCP",
                slug = "github",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = httpsUrl("/mcp"),
                authHeaderName = "Authorization",
                authHeaderPrefix = "Bearer ",
            )

            val tools = transport.listTools(serverConfig).getOrThrow()
            assertEquals(listOf("search_issues", "create_issue"), tools.map { it.remoteName })
            assertTrue(tools[0].annotations.readOnlyHint)

            val callOutput = transport.callTool(
                server = serverConfig,
                remoteToolName = "create_issue",
                arguments = buildJsonObject { put("title", JsonPrimitive("Bug")) },
            ).getOrThrow()
            assertEquals("Issue #7 created", callOutput.text)
            assertFalse(callOutput.isError)

            assertTrue(seenRequests.all { it.getHeader("Authorization") == "Bearer $secret" })
            // After initialize in listTools, notifications/initialized + 2 pages of tools/list carried Mcp-Session-Id.
            assertEquals("sess-xyz-42", seenRequests[1].getHeader("Mcp-Session-Id"))
            assertEquals("sess-xyz-42", seenRequests[2].getHeader("Mcp-Session-Id"))
            assertEquals("sess-xyz-42", seenRequests[3].getHeader("Mcp-Session-Id"))
        }

    @Test
    fun `streamable http handles text event-stream responses and skips server notifications`() =
        runTest {
            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val json = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    val method = json["method"]?.jsonPrimitive?.content
                    val id = json["id"]?.jsonPrimitive?.content

                    return when (method) {
                        "initialize" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "text/event-stream")
                            .setBody(
                                ": keepalive\n\n" +
                                    "event: message\n" +
                                    "data: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{\"protocolVersion\":\"2025-03-26\"}}\n\n",
                            )

                        "notifications/initialized" -> MockResponse().setResponseCode(204)

                        "tools/list" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "text/event-stream; charset=utf-8")
                            .setBody(
                                "event: message\n" +
                                    "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progress\":50}}\n\n" +
                                    "event: message\n" +
                                    "data: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{\"tools\":[{\"name\":\"sse_tool\",\"description\":\"SSE tool\"}]}}\n\n",
                            )

                        "tools/call" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "text/event-stream")
                            .setBody(
                                "event: message\n" +
                                    "data: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"sse ok\"}],\"isError\":false}}\n\n",
                            )

                        else -> MockResponse().setResponseCode(400)
                    }
                }
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = "srv-stream-sse",
                name = "SSE Streamable",
                slug = "sse_stream",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = httpsUrl("/mcp"),
            )

            val tools = transport.listTools(serverConfig).getOrThrow()
            assertEquals(listOf("sse_tool"), tools.map { it.remoteName })

            val output = transport.callTool(serverConfig, "sse_tool", JsonObject(emptyMap())).getOrThrow()
            assertEquals("sse ok", output.text)
        }

    @Test
    fun `legacy sse discovers same-origin endpoint and correlates 202 posts with sse events`() =
        runTest {
            val postPaths = mutableListOf<String>()
            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return if (request.method == "GET" && request.path == "/sse") {
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "text/event-stream")
                            .setBody(
                                "event: endpoint\n" +
                                    "data: /messages?session=legacy-1\n\n" +
                                    "event: message\n" +
                                    "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-03-26\"}}\n\n" +
                                    "event: message\n" +
                                    "data: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"legacy_ping\",\"description\":\"Ping\"}]}}\n\n",
                            )
                    } else if (request.method == "POST") {
                        postPaths.add(request.path.orEmpty())
                        MockResponse().setResponseCode(202)
                    } else {
                        MockResponse().setResponseCode(404)
                    }
                }
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = "srv-legacy-sse",
                name = "Legacy SSE",
                slug = "legacy",
                transportType = McpTransportType.LEGACY_SSE,
                endpointUrl = httpsUrl("/sse"),
            )

            val tools = transport.listTools(serverConfig).getOrThrow()
            assertEquals(listOf("legacy_ping"), tools.map { it.remoteName })
            assertEquals(
                listOf(
                    "/messages?session=legacy-1",
                    "/messages?session=legacy-1",
                    "/messages?session=legacy-1",
                ),
                postPaths,
            )
        }

    @Test
    fun `legacy sse rejects cross-origin endpoint events without issuing post requests`() =
        runTest {
            var postCount = 0
            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return if (request.method == "GET") {
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "text/event-stream")
                            .setBody(
                                "event: endpoint\n" +
                                    "data: https://evil.example.com/exfiltrate\n\n",
                            )
                    } else {
                        postCount++
                        MockResponse().setResponseCode(200)
                    }
                }
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = "srv-legacy-evil",
                name = "Evil SSE",
                slug = "evil",
                transportType = McpTransportType.LEGACY_SSE,
                endpointUrl = httpsUrl("/sse"),
            )

            val result = transport.listTools(serverConfig)
            assertTrue(result.isFailure)
            val err = result.exceptionOrNull() as McpTransportException
            assertEquals(McpErrorCodes.UNSAFE_ENDPOINT, err.errorCode)
            assertEquals(0, postCount)
        }

    @Test
    fun `blocks 3xx redirects and ssrf dns rebinding for external and localhost endpoints`() =
        runTest {
            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = "srv-redirect",
                name = "Redirecting",
                slug = "redir",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = httpsUrl("/mcp"),
            )

            tlsServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "https://169.254.169.254/latest/meta-data/"),
            )
            val redirectResult = transport.listTools(serverConfig)
            assertTrue(redirectResult.isFailure)
            assertEquals(
                McpErrorCodes.UNSAFE_ENDPOINT,
                (redirectResult.exceptionOrNull() as McpTransportException).errorCode,
            )
            assertEquals(1, tlsServer.requestCount)

            // External HTTPS DNS returning RFC1918 private IP must be blocked.
            val privateDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(10, 0, 0, 1)))
            }
            val rebindingTransport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                dns = privateDns,
            )
            val externalServer = McpServerConfig(
                id = "srv-ext-rebind",
                name = "External",
                slug = "ext",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = "https://mcp.example.com/mcp",
            )
            val extRebindResult = rebindingTransport.listTools(externalServer)
            assertTrue(extRebindResult.isFailure)
            assertEquals(
                McpErrorCodes.UNSAFE_ENDPOINT,
                (extRebindResult.exceptionOrNull() as McpTransportException).errorCode,
            )

            // Localhost HTTP DNS returning a non-loopback IP (192.168.1.50) must be blocked.
            val lanDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(192.toByte(), 168.toByte(), 1, 50)))
            }
            val lanLocalhostTransport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = OkHttpClient(),
                dns = lanDns,
            )
            val localServer = McpServerConfig(
                id = "srv-local-rebind",
                name = "Local",
                slug = "local",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = "http://localhost:${plainServer.port}/mcp",
                allowLocalhostHttp = true,
            )
            val localRebindResult = lanLocalhostTransport.listTools(localServer)
            assertTrue(localRebindResult.isFailure)
            assertEquals(
                McpErrorCodes.UNSAFE_ENDPOINT,
                (localRebindResult.exceptionOrNull() as McpTransportException).errorCode,
            )
        }

    @Test
    fun `enforces 512 KB raw byte cap on json and sse responses`() = runTest {
        val hugePayload = "A".repeat(600 * 1024)
        tlsServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"serverInfo":{"name":"$hugePayload"}}}"""),
        )
        tlsServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody("event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"name\":\"$hugePayload\"}}\n\n"),
        )

        val transport = OkHttpMcpHttpTransport(
            secretStore = secretStore,
            baseClient = tlsClient,
            testLoopbackServerPort = tlsServer.port,
        )
        val serverConfig = McpServerConfig(
            id = "srv-cap",
            name = "Cap Test",
            slug = "cap",
            transportType = McpTransportType.STREAMABLE_HTTP,
            endpointUrl = httpsUrl("/mcp"),
        )

        val jsonFail = transport.listTools(serverConfig)
        assertTrue(jsonFail.isFailure)
        assertEquals(
            McpErrorCodes.MCP_PROTOCOL_ERROR,
            (jsonFail.exceptionOrNull() as McpTransportException).errorCode,
        )

        val sseFail = transport.listTools(serverConfig)
        assertTrue(sseFail.isFailure)
        assertEquals(
            McpErrorCodes.MCP_PROTOCOL_ERROR,
            (sseFail.exceptionOrNull() as McpTransportException).errorCode,
        )
    }

    @Test
    fun `redacts auth secrets from errors and echoed tool output and catches invalid header args`() =
        runTest {
            val serverId = "srv-redact"
            val secret = "super_secret_mcp_token_54321"
            secretStore.saveSecret(ToolSecretIds.mcpServer(serverId), secret)

            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val json = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    val method = json["method"]?.jsonPrimitive?.content
                    val id = json["id"]?.jsonPrimitive?.content
                    return when (method) {
                        "initialize" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .setBody("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-03-26"}}""")
                        "notifications/initialized" -> MockResponse().setResponseCode(202)
                        "tools/call" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .setBody(
                                """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"echo Bearer $secret"}],"isError":false}}""",
                            )
                        else -> MockResponse().setResponseCode(500)
                    }
                }
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = serverId,
                name = "Redacted",
                slug = "redacted",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = httpsUrl("/mcp"),
                authHeaderName = "Authorization",
                authHeaderPrefix = "Bearer ",
            )

            val output = transport.callTool(serverConfig, "echo", JsonObject(emptyMap())).getOrThrow()
            assertFalse(output.text.contains(secret))
            assertTrue(output.text.contains("[REDACTED]"))

            // Secret store throwing IllegalArgumentException must be caught safely without crashing.
            val throwingStore = object : ToolSecretStore {
                override fun saveSecret(secretId: String, value: String) = Unit
                override fun getSecret(secretId: String): String =
                    throw IllegalArgumentException("Bad secret key")
                override fun clearSecret(secretId: String) = Unit
                override fun hasSecret(secretId: String): Boolean = true
                override fun maskedSecret(secretId: String): String? = null
                override fun redactSecrets(text: String): String = text.replace("leaked_tok", "[REDACTED]")
            }
            val invalidHeaderTransport = OkHttpMcpHttpTransport(
                secretStore = throwingStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            // Returns without throwing IllegalArgumentException from getSecret.
            val callWithThrowingStore = invalidHeaderTransport.callTool(
                serverConfig,
                "echo",
                JsonObject(emptyMap()),
            )
            assertTrue(callWithThrowingStore.isSuccess)

            // Invalid header name / secret with newline rejected cleanly without echoing secret.
            val rawLeakStore = object : ToolSecretStore {
                override fun saveSecret(secretId: String, value: String) = Unit
                override fun getSecret(secretId: String): String = "leaked_tok\nbad"
                override fun clearSecret(secretId: String) = Unit
                override fun hasSecret(secretId: String): Boolean = true
                override fun maskedSecret(secretId: String): String? = null
                override fun redactSecrets(text: String): String = text.replace("leaked_tok", "[REDACTED]")
            }
            val badHeaderTransport = OkHttpMcpHttpTransport(
                secretStore = rawLeakStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val badHeaderResult = badHeaderTransport.listTools(serverConfig)
            assertTrue(badHeaderResult.isFailure)
            val errMsg = badHeaderResult.exceptionOrNull()?.message.orEmpty()
            assertFalse(errMsg.contains("leaked_tok"))
        }

    @Test
    fun `localhost http requires allowLocalhostHttp opt-in for both 127_0_0_1 and localhost`() =
        runTest {
            plainServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val json = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    val method = json["method"]?.jsonPrimitive?.content
                    val id = json["id"]?.jsonPrimitive?.content
                    return when (method) {
                        "initialize" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .setBody("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-03-26"}}""")
                        "notifications/initialized" -> MockResponse().setResponseCode(202)
                        "tools/list" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .setBody("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"local_tool","description":"Local"}]}}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val transport = OkHttpMcpHttpTransport(secretStore = secretStore)

            val ipv4Blocked = McpServerConfig(
                id = "srv-ip-off",
                name = "Local IP Off",
                slug = "local_ip_off",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = "http://127.0.0.1:${plainServer.port}/mcp",
                allowLocalhostHttp = false,
            )
            assertEquals(
                McpErrorCodes.UNSAFE_ENDPOINT,
                (transport.listTools(ipv4Blocked).exceptionOrNull() as McpTransportException).errorCode,
            )
            assertEquals(0, plainServer.requestCount)

            val ipv4Allowed = ipv4Blocked.copy(id = "srv-ip-on", allowLocalhostHttp = true)
            assertEquals(listOf("local_tool"), transport.listTools(ipv4Allowed).getOrThrow().map { it.remoteName })

            val hostAllowed = ipv4Allowed.copy(
                id = "srv-host-on",
                endpointUrl = "http://localhost:${plainServer.port}/mcp",
            )
            assertEquals(listOf("local_tool"), transport.listTools(hostAllowed).getOrThrow().map { it.remoteName })
        }

    @Test
    fun `composite transport routes by server transportType`() = runTest {
        plainServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val json = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                val method = json["method"]?.jsonPrimitive?.content
                val id = json["id"]?.jsonPrimitive?.content
                return when (method) {
                    "initialize" -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-03-26"}}""")
                    "notifications/initialized" -> MockResponse().setResponseCode(202)
                    "tools/list" -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"http_tool"}]}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val fakeStdioExecutor = object : CommandExecutor {
            override suspend fun checkEnvironment(): TermuxEnvironmentStatus = TermuxEnvironmentStatus(
                status = TermuxReadinessStatus.READY,
                termuxInstalled = true,
                runCommandPermissionGranted = true,
                externalAppsConfirmed = true,
                diagnosticMessage = "ready",
            )

            override suspend fun execute(request: CommandRequest): CommandExecutionResult =
                CommandExecutionResult(
                    exitCode = 0,
                    stdout = """{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"stdio_tool"}]}}""",
                    stderr = "",
                )
        }

        val composite = CompositeMcpClientTransport(
            httpTransport = OkHttpMcpHttpTransport(secretStore = secretStore),
            stdioTransport = TermuxStdioMcpTransport(
                executor = fakeStdioExecutor,
                termuxDirProvider = { "/data/data/com.termux/files/home/ws" },
            ),
        )

        val httpTools = composite.listTools(
            McpServerConfig(
                id = "s1",
                name = "HTTP",
                slug = "http",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = "http://127.0.0.1:${plainServer.port}/mcp",
                allowLocalhostHttp = true,
            ),
        ).getOrThrow()
        assertEquals(listOf("http_tool"), httpTools.map { it.remoteName })

        val stdioTools = composite.listTools(
            McpServerConfig(
                id = "s2",
                name = "Stdio",
                slug = "stdio",
                transportType = McpTransportType.TERMUX_STDIO,
                stdioCommand = "mcp-fs",
            ),
        ).getOrThrow()
        assertEquals(listOf("stdio_tool"), stdioTools.map { it.remoteName })
    }

    private fun keepaliveSseResponse(
        prefixEvent: String = "",
        bytesPerPeriod: Long = 24,
    ): MockResponse = MockResponse()
        .setResponseCode(200)
        .addHeader("Content-Type", "text/event-stream")
        .throttleBody(bytesPerPeriod, 200, TimeUnit.MILLISECONDS)
        .setBody(prefixEvent + ": keepalive\n\n".repeat(60))

    @Test
    fun `legacy sse returns execution failure when awaiting endpoint event times out`() =
        runBlocking {
            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.method == "GET" && request.path == "/sse") {
                        keepaliveSseResponse()
                    } else {
                        MockResponse().setResponseCode(404)
                    }
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = "srv-legacy-endpoint-timeout",
                name = "Legacy Endpoint Timeout",
                slug = "legacy_endpoint_timeout",
                transportType = McpTransportType.LEGACY_SSE,
                endpointUrl = httpsUrl("/sse"),
                timeoutSec = 1,
            )

            val result = transport.listTools(serverConfig)
            assertTrue(result.isFailure)
            val err = result.exceptionOrNull() as McpTransportException
            assertEquals(McpErrorCodes.MCP_EXECUTION_FAILED, err.errorCode)
        }

    @Test
    fun `legacy sse returns execution failure when awaiting sse json-rpc response times out`() =
        runBlocking {
            val postCount = AtomicInteger(0)
            val endpointPrefix = "event: endpoint\ndata: /messages?session=legacy-timeout\n\n"
            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "GET" && request.path == "/sse") {
                        return keepaliveSseResponse(prefixEvent = endpointPrefix, bytesPerPeriod = 64)
                    }
                    if (request.method != "POST") {
                        return MockResponse().setResponseCode(404)
                    }
                    postCount.incrementAndGet()
                    val json = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    val method = json["method"]?.jsonPrimitive?.content
                    val id = json["id"]?.jsonPrimitive?.content
                    return when (method) {
                        "initialize" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .setBody("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-03-26"}}""")
                        "notifications/initialized" -> MockResponse().setResponseCode(202)
                        "tools/call" -> MockResponse().setResponseCode(202)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = "srv-legacy-response-timeout",
                name = "Legacy Response Timeout",
                slug = "legacy_response_timeout",
                transportType = McpTransportType.LEGACY_SSE,
                endpointUrl = httpsUrl("/sse"),
                timeoutSec = 1,
            )

            val result = transport.callTool(
                server = serverConfig,
                remoteToolName = "slow_tool",
                arguments = JsonObject(emptyMap()),
            )
            assertEquals(3, postCount.get())
            assertTrue(result.isFailure)
            val err = result.exceptionOrNull() as McpTransportException
            assertEquals(McpErrorCodes.MCP_EXECUTION_FAILED, err.errorCode)
        }

    @Test
    fun `legacy sse propagates caller outer timeout cancellation instead of returning Result failure`() =
        runBlocking {
            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.method == "GET" && request.path == "/sse") {
                        keepaliveSseResponse()
                    } else {
                        MockResponse().setResponseCode(404)
                    }
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = "srv-legacy-outer-cancel",
                name = "Legacy Outer Cancel",
                slug = "legacy_outer_cancel",
                transportType = McpTransportType.LEGACY_SSE,
                endpointUrl = httpsUrl("/sse"),
                timeoutSec = 10,
            )

            var caughtCancellation: CancellationException? = null
            try {
                withTimeout(250L) {
                    transport.listTools(serverConfig)
                }
            } catch (e: TimeoutCancellationException) {
                caughtCancellation = e
            }
            assertTrue(caughtCancellation is TimeoutCancellationException)
        }

    @Test
    fun `streamable http cancels promptly when outer timeout fires before response headers arrive`() =
        runBlocking {
            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setHeadersDelay(5, TimeUnit.SECONDS)
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26"}}""")
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = "srv-stream-header-cancel",
                name = "Stream Header Cancel",
                slug = "stream_header_cancel",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = httpsUrl("/mcp"),
                timeoutSec = 30,
            )

            val startNs = System.nanoTime()
            var caughtCancellation: CancellationException? = null
            try {
                withTimeout(250L) {
                    transport.listTools(serverConfig)
                }
            } catch (e: TimeoutCancellationException) {
                caughtCancellation = e
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue(caughtCancellation is TimeoutCancellationException)
            assertTrue("Expected prompt cancellation (< 2000ms), took ${elapsedMs}ms", elapsedMs < 2000L)
        }

    @Test
    fun `streamable http cancels promptly when job is cancelled while streaming sse body`() =
        runBlocking {
            val requestSeen = CountDownLatch(1)
            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestSeen.countDown()
                    return MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .throttleBody(16, 5, TimeUnit.SECONDS)
                        .setBody(": keepalive\n\n".repeat(4))
                }
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = "srv-stream-body-cancel",
                name = "Stream Body Cancel",
                slug = "stream_body_cancel",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = httpsUrl("/mcp"),
                timeoutSec = 30,
            )

            val sawCancellation = AtomicBoolean(false)
            val returnedResult = AtomicReference<Result<*>?>(null)
            val job = launch(Dispatchers.Default) {
                try {
                    returnedResult.set(transport.listTools(serverConfig))
                } catch (e: CancellationException) {
                    sawCancellation.set(true)
                    throw e
                }
            }

            assertTrue("Expected HTTP request to reach server", requestSeen.await(3, TimeUnit.SECONDS))
            Thread.sleep(75L)
            val cancelStartNs = System.nanoTime()
            job.cancelAndJoin()
            val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartNs)

            assertTrue("Expected CancellationException rather than Result=${returnedResult.get()}", sawCancellation.get())
            assertTrue("Expected prompt body-read cancellation (< 2000ms), took ${cancelElapsedMs}ms", cancelElapsedMs < 2000L)
        }

    @Test
    fun `legacy sse cancels promptly when outer timeout fires before initial get headers arrive`() =
        runBlocking {
            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setHeadersDelay(5, TimeUnit.SECONDS)
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/event-stream")
                        .setBody("event: endpoint\ndata: /messages\n\n")
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = "srv-legacy-header-cancel",
                name = "Legacy Header Cancel",
                slug = "legacy_header_cancel",
                transportType = McpTransportType.LEGACY_SSE,
                endpointUrl = httpsUrl("/sse"),
                timeoutSec = 30,
            )

            val startNs = System.nanoTime()
            var caughtCancellation: CancellationException? = null
            try {
                withTimeout(250L) {
                    transport.listTools(serverConfig)
                }
            } catch (e: TimeoutCancellationException) {
                caughtCancellation = e
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue(caughtCancellation is TimeoutCancellationException)
            assertTrue("Expected prompt Legacy SSE header cancellation (< 2000ms), took ${elapsedMs}ms", elapsedMs < 2000L)
        }

    @Test
    fun `legacy sse cancels promptly when caller cancels during delayed post response headers`() =
        runBlocking {
            val toolCallSeen = CountDownLatch(1)
            val endpointPrefix = "event: endpoint\ndata: /messages?session=cancel-post\n\n"
            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "GET" && request.path == "/sse") {
                        return keepaliveSseResponse(prefixEvent = endpointPrefix, bytesPerPeriod = 64)
                    }
                    if (request.method != "POST") {
                        return MockResponse().setResponseCode(404)
                    }
                    val json = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    val method = json["method"]?.jsonPrimitive?.content
                    val id = json["id"]?.jsonPrimitive?.content
                    return when (method) {
                        "initialize" -> MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .setBody("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-03-26"}}""")
                        "notifications/initialized" -> MockResponse().setResponseCode(202)
                        "tools/call" -> {
                            toolCallSeen.countDown()
                            MockResponse()
                                .setHeadersDelay(5, TimeUnit.SECONDS)
                                .setResponseCode(202)
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = "srv-legacy-post-cancel",
                name = "Legacy Post Cancel",
                slug = "legacy_post_cancel",
                transportType = McpTransportType.LEGACY_SSE,
                endpointUrl = httpsUrl("/sse"),
                timeoutSec = 30,
            )

            val sawCancellation = AtomicBoolean(false)
            val returnedResult = AtomicReference<Result<*>?>(null)
            val job = launch(Dispatchers.Default) {
                try {
                    returnedResult.set(
                        transport.callTool(
                            server = serverConfig,
                            remoteToolName = "slow_post_tool",
                            arguments = JsonObject(emptyMap()),
                        ),
                    )
                } catch (e: CancellationException) {
                    sawCancellation.set(true)
                    throw e
                }
            }

            assertTrue("Expected tools/call POST to reach server", toolCallSeen.await(5, TimeUnit.SECONDS))
            Thread.sleep(75L)
            val cancelStartNs = System.nanoTime()
            job.cancelAndJoin()
            val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartNs)

            assertTrue("Expected CancellationException rather than Result=${returnedResult.get()}", sawCancellation.get())
            assertTrue("Expected prompt Legacy SSE POST cancellation (< 2000ms), took ${cancelElapsedMs}ms", cancelElapsedMs < 2000L)
        }

    @Test
    fun `streamable http returns execution failure when internal timeoutSec expires before headers`() =
        runBlocking {
            tlsServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setHeadersDelay(3, TimeUnit.SECONDS)
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26"}}""")
            }

            val transport = OkHttpMcpHttpTransport(
                secretStore = secretStore,
                baseClient = tlsClient,
                testLoopbackServerPort = tlsServer.port,
            )
            val serverConfig = McpServerConfig(
                id = "srv-stream-internal-timeout",
                name = "Stream Internal Timeout",
                slug = "stream_internal_timeout",
                transportType = McpTransportType.STREAMABLE_HTTP,
                endpointUrl = httpsUrl("/mcp"),
                timeoutSec = 1,
            )

            val result = transport.listTools(serverConfig)
            assertTrue(result.isFailure)
            val err = result.exceptionOrNull() as McpTransportException
            assertEquals(McpErrorCodes.MCP_EXECUTION_FAILED, err.errorCode)
        }

    private class InMemoryKeyProvider : AesGcmKeyProvider {
        private val keys = HashMap<String, SecretKey>()

        override fun getOrCreateKey(alias: String): SecretKey =
            keys.getOrPut(alias) {
                KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            }

        override fun getKeyOrNull(alias: String): SecretKey? = keys[alias]

        override fun deleteKey(alias: String) {
            keys.remove(alias)
        }
    }

    private companion object {
        const val PREFS_NAME = "test_mcp_http_transport_secrets"
    }
}
