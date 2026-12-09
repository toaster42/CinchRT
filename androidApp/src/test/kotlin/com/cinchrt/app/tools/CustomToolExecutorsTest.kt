package com.cinchrt.app.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.cinchrt.app.models.AesGcmKeyProvider
import com.cinchrt.app.web.TestTlsSupport
import com.cinchrt.shared.customtools.CustomHttpMethod
import com.cinchrt.shared.customtools.CustomToolAdapter
import com.cinchrt.shared.customtools.CustomToolBackend
import com.cinchrt.shared.customtools.CustomToolDefinition
import com.cinchrt.shared.customtools.CustomToolErrorCodes
import com.cinchrt.shared.customtools.CustomToolExecutionException
import com.cinchrt.shared.customtools.CustomToolParamType
import com.cinchrt.shared.customtools.CustomToolParameter
import com.cinchrt.shared.customtools.RenderedShellCommand
import com.cinchrt.shared.customtools.RenderedWebhookRequest
import com.cinchrt.shared.customtools.TermuxShellCommandRenderer
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.web.NetworkConnectivityProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CustomToolExecutorsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var secretStore: KeystoreToolSecretStore
    private lateinit var server: MockWebServer
    private lateinit var tlsClient: OkHttpClient

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        secretStore = KeystoreToolSecretStore(
            context = context,
            keyAlias = TEST_KEY_ALIAS,
            prefsName = PREFS_NAME,
            keyProvider = InMemoryAesGcmKeyProvider(),
        )

        val tls = TestTlsSupport.createLocalhostTls()
        server = MockWebServer().apply {
            useHttps(tls.sslContext.socketFactory, false)
            start()
        }
        tlsClient = OkHttpClient.Builder()
            .sslSocketFactory(tls.sslContext.socketFactory, tls.trustManager)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun localhostUrl(path: String): String = "https://localhost:${server.port}$path"

    @Test
    fun `webhook executes HTTPS GET POST PUT and DELETE with headers and JSON body`() = runTest {
        val executor = newWebhookExecutor(
            secretStore = secretStore,
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
        )

        val methodsAndBodies = listOf(
            CustomHttpMethod.GET to null,
            CustomHttpMethod.POST to """{"action":"create","count":2}""",
            CustomHttpMethod.PUT to """{"action":"update"}""",
            CustomHttpMethod.DELETE to null,
        )

        for ((method, bodyJson) in methodsAndBodies) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody("""{"ok":true,"method":"${method.name}"}"""),
            )

            val backend = CustomToolBackend.HttpsWebhook(
                urlTemplate = localhostUrl("/items"),
                method = method,
                headers = mapOf("X-Custom-Tag" to "cinchrt"),
                bodyTemplateJson = bodyJson,
            )
            val tool = CustomToolDefinition(
                id = "tool-${method.name.lowercase()}",
                name = "Test ${method.name}",
                backend = backend,
            )
            val rendered = RenderedWebhookRequest(
                url = localhostUrl("/items"),
                method = method,
                headers = mapOf("X-Custom-Tag" to "cinchrt"),
                bodyJson = bodyJson,
                timeoutSec = 10,
                maxResponseChars = 2000,
            )

            val response = executor.execute(tool, backend, rendered).getOrThrow()
            assertEquals(200, response.statusCode)
            assertFalse(response.truncated)
            assertTrue(response.body.contains(method.name))

            val recorded = server.takeRequest()
            assertEquals(method.name, recorded.method)
            assertEquals("cinchrt", recorded.getHeader("X-Custom-Tag"))
            assertEquals(bodyJson.orEmpty(), recorded.body.readUtf8())
        }
    }

    @Test
    fun `webhook injects Keystore auth secret and redacts secrets from HTTP errors and exceptions`() = runTest {
        val toolId = "webhook-auth-1"
        val secret = "whk_super_secret_token_98765"
        secretStore.saveSecret(ToolSecretIds.customTool(toolId), secret)

        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":"Unauthorized token $secret in Authorization: Bearer $secret"}"""),
        )

        val executor = newWebhookExecutor(
            secretStore = secretStore,
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
        )
        val backend = CustomToolBackend.HttpsWebhook(
            urlTemplate = localhostUrl("/secure"),
            method = CustomHttpMethod.POST,
            authHeaderName = "Authorization",
            authHeaderPrefix = "Bearer ",
        )
        val tool = CustomToolDefinition(
            id = toolId,
            name = "Secure Webhook",
            backend = backend,
        )
        val rendered = RenderedWebhookRequest(
            url = localhostUrl("/secure"),
            method = CustomHttpMethod.POST,
            headers = mapOf("Accept" to "application/json"),
            bodyJson = """{"ping":true}""",
            timeoutSec = 10,
            maxResponseChars = 2000,
        )

        val response = executor.execute(tool, backend, rendered).getOrThrow()
        assertEquals(401, response.statusCode)
        assertFalse(response.body.contains(secret))
        assertTrue(response.body.contains(KeystoreToolSecretStore.REDACTED_MARKER))

        val recorded = server.takeRequest()
        assertEquals("Bearer $secret", recorded.getHeader("Authorization"))

        // Also ensure IllegalArgumentException from invalid header/secret never leaks transient secrets.
        val badSecret = "bad\nsecret_leak_check"
        val fakeStore = object : ToolSecretStore {
            override fun saveSecret(secretId: String, value: String) = Unit
            override fun getSecret(secretId: String): String = badSecret
            override fun clearSecret(secretId: String) = Unit
            override fun hasSecret(secretId: String): Boolean = true
            override fun maskedSecret(secretId: String): String = "••••"
            override fun redactSecrets(text: String): String = text
        }
        val fakeExecutor = newWebhookExecutor(
            secretStore = fakeStore,
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
        )
        val failure = fakeExecutor.execute(tool, backend, rendered).exceptionOrNull()
        assertNotNull(failure)
        assertFalse(failure!!.message.orEmpty().contains(badSecret))
    }

    @Test
    fun `webhook rejects 3xx redirects without following redirects`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", localhostUrl("/redirected")),
        )

        val executor = newWebhookExecutor(
            secretStore = secretStore,
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
        )
        val backend = CustomToolBackend.HttpsWebhook(
            urlTemplate = localhostUrl("/start"),
            method = CustomHttpMethod.GET,
        )
        val tool = CustomToolDefinition(id = "redir", name = "Redirect Check", backend = backend)
        val rendered = RenderedWebhookRequest(
            url = localhostUrl("/start"),
            method = CustomHttpMethod.GET,
            headers = emptyMap(),
            bodyJson = null,
            timeoutSec = 10,
            maxResponseChars = 1000,
        )

        val result = executor.execute(tool, backend, rendered)
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as? CustomToolExecutionException
        assertNotNull(error)
        assertEquals(CustomToolErrorCodes.UNSAFE_URL, error!!.errorCode)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `webhook caps raw body at 512 KB and truncates safely to maxResponseChars`() = runTest {
        val executor = newWebhookExecutor(
            secretStore = secretStore,
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
        )
        val backend = CustomToolBackend.HttpsWebhook(
            urlTemplate = localhostUrl("/big"),
            method = CustomHttpMethod.GET,
        )
        val tool = CustomToolDefinition(id = "big", name = "Big Response", backend = backend)

        // 1) Over 512 KB raw body with maxResponseChars = 524_288 -> capped at 512 KB and marked truncated.
        val oversizedBody = "A".repeat(600 * 1024)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(oversizedBody),
        )
        val largeMaxCharsReq = RenderedWebhookRequest(
            url = localhostUrl("/big"),
            method = CustomHttpMethod.GET,
            headers = emptyMap(),
            bodyJson = null,
            timeoutSec = 10,
            maxResponseChars = 524_288,
        )
        val largeResult = executor.execute(tool, backend, largeMaxCharsReq).getOrThrow()
        assertEquals(512 * 1024, largeResult.body.length)
        assertTrue(largeResult.truncated)

        // 2) Truncates safely to smaller maxResponseChars.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("0123456789".repeat(50)),
        )
        val smallMaxCharsReq = largeMaxCharsReq.copy(maxResponseChars = 42)
        val smallResult = executor.execute(tool, backend, smallMaxCharsReq).getOrThrow()
        assertEquals(42, smallResult.body.length)
        assertTrue(smallResult.truncated)
    }

    @Test
    fun `webhook blocks SSRF private DNS rebinding and unsafe URLs before connecting`() = runTest {
        val evilDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(10, 0, 0, 5)))
        }
        val executor = newWebhookExecutor(
            secretStore = secretStore,
            baseClient = tlsClient,
            dns = evilDns,
            testLoopbackServerPort = server.port,
        )
        val backend = CustomToolBackend.HttpsWebhook(urlTemplate = "https://example.com/hook")
        val tool = CustomToolDefinition(id = "ssrf", name = "SSRF", backend = backend)

        val blockedUrls = listOf(
            "http://example.com/hook",
            "https://127.0.0.1:${server.port}/hook",
            "https://169.254.169.254/latest/meta-data/",
            "https://localhost:${server.port + 1}/wrong-port",
            "https://example.com/hook",
        )
        for (url in blockedUrls) {
            val result = executor.execute(
                tool,
                backend,
                RenderedWebhookRequest(
                    url = url,
                    method = CustomHttpMethod.GET,
                    headers = emptyMap(),
                    bodyJson = null,
                    timeoutSec = 10,
                    maxResponseChars = 1000,
                ),
            )
            assertTrue("Expected failure for $url", result.isFailure)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `webhook adapter returns OFFLINE without network call when offline`() = runTest {
        val executor = newWebhookExecutor(
            secretStore = secretStore,
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
        )
        val definition = CustomToolDefinition(
            id = "offline-hook",
            name = "Offline Hook",
            backend = CustomToolBackend.HttpsWebhook(
                urlTemplate = "https://api.example.com/ping",
                method = CustomHttpMethod.GET,
            ),
        )
        val adapter = CustomToolAdapter(
            definition = definition,
            webhookExecutor = executor,
            connectivityProvider = NetworkConnectivityProvider { false },
        )

        val result = adapter.execute(buildJsonObject { })
        assertFalse(result.success)
        assertEquals(CustomToolErrorCodes.OFFLINE, result.errorCode)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `webhook cancels in-flight OkHttp call promptly when coroutine is cancelled`() = runBlocking {
        val requestReceived = CompletableDeferred<Unit>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestReceived.complete(Unit)
                return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            }
        }

        val executor = newWebhookExecutor(
            secretStore = secretStore,
            baseClient = tlsClient,
            testLoopbackServerPort = server.port,
        )
        val backend = CustomToolBackend.HttpsWebhook(
            urlTemplate = localhostUrl("/slow"),
            method = CustomHttpMethod.GET,
        )
        val tool = CustomToolDefinition(id = "slow-hook", name = "Slow Hook", backend = backend)
        val rendered = RenderedWebhookRequest(
            url = localhostUrl("/slow"),
            method = CustomHttpMethod.GET,
            headers = emptyMap(),
            bodyJson = null,
            timeoutSec = 60,
            maxResponseChars = 1000,
        )

        val failureRef = AtomicReference<Throwable?>(null)
        val completedNormally = AtomicBoolean(false)
        val job = launch {
            try {
                executor.execute(tool, backend, rendered)
                completedNormally.set(true)
            } catch (e: Throwable) {
                failureRef.set(e)
                throw e
            }
        }

        withTimeout(5_000) {
            requestReceived.await()
        }

        val startNanos = System.nanoTime()
        job.cancel()
        withTimeout(5_000) {
            job.join()
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertFalse(completedNormally.get())
        assertTrue(job.isCancelled)
        assertTrue(
            "Expected CancellationException on cancelled webhook call, got ${failureRef.get()}",
            failureRef.get() is CancellationException,
        )
        assertTrue(
            "Expected cancelled webhook call to abort well before 60s timeout (took ${elapsedMs}ms)",
            elapsedMs < 5_000L,
        )
    }

    @Test
    fun `webhook cancels in-flight streaming body read promptly when coroutine is cancelled`() = runBlocking {
        val bodyStarted = CompletableDeferred<Unit>()
        val callCanceled = CompletableDeferred<Unit>()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                // Large body + short throttle interval keeps uncancelled reads open >200s while
                // letting MockWebServer wake every 100ms to observe stream reset before shutdown().
                .setBody("0123456789abcdef".repeat(2048))
                .throttleBody(16, 100, TimeUnit.MILLISECONDS),
        )
        val instrumentedTlsClient = tlsClient.newBuilder()
            .eventListener(
                object : EventListener() {
                    override fun responseBodyStart(call: Call) {
                        bodyStarted.complete(Unit)
                    }

                    override fun canceled(call: Call) {
                        callCanceled.complete(Unit)
                    }
                },
            )
            .build()

        val executor = newWebhookExecutor(
            secretStore = secretStore,
            baseClient = instrumentedTlsClient,
            testLoopbackServerPort = server.port,
        )
        val backend = CustomToolBackend.HttpsWebhook(
            urlTemplate = localhostUrl("/slow-body"),
            method = CustomHttpMethod.GET,
        )
        val tool = CustomToolDefinition(id = "slow-body-hook", name = "Slow Body Hook", backend = backend)
        val rendered = RenderedWebhookRequest(
            url = localhostUrl("/slow-body"),
            method = CustomHttpMethod.GET,
            headers = emptyMap(),
            bodyJson = null,
            timeoutSec = 60,
            maxResponseChars = 1000,
        )

        val failureRef = AtomicReference<Throwable?>(null)
        val completedNormally = AtomicBoolean(false)
        val job = launch {
            try {
                executor.execute(tool, backend, rendered)
                completedNormally.set(true)
            } catch (e: Throwable) {
                failureRef.set(e)
                throw e
            }
        }

        withTimeout(5_000) {
            bodyStarted.await()
        }

        val startNanos = System.nanoTime()
        job.cancel()
        withTimeout(5_000) {
            job.join()
            callCanceled.await()
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertFalse(completedNormally.get())
        assertTrue(job.isCancelled)
        assertTrue(
            "Expected CancellationException on cancelled streaming body read, got ${failureRef.get()}",
            failureRef.get() is CancellationException,
        )
        assertTrue(
            "Expected cancelled streaming body read to abort well before 60s timeout (took ${elapsedMs}ms)",
            elapsedMs < 5_000L,
        )
    }

    @Test
    fun `termux shell executor requires workspace combines workingDir and redacts secrets`() = runTest {
        val secret = "tok_termux_secret_abc123"
        secretStore.saveSecret(ToolSecretIds.customTool("shell-tool"), secret)

        val param = CustomToolParameter(name = "msg", type = CustomToolParamType.STRING)
        val backend = CustomToolBackend.TermuxShell(
            executable = "echo",
            argsTemplate = listOf("{{msg}}"),
            workingDir = "scripts/sub",
            timeoutSec = 15,
        )
        val tool = CustomToolDefinition(
            id = "shell-tool",
            name = "Echo Script",
            parameters = listOf(param),
            backend = backend,
        )
        val rendered = TermuxShellCommandRenderer.render(
            parameters = tool.parameters,
            backend = backend,
            validatedArgs = mapOf("msg" to JsonPrimitive("hello; id")),
        ).getOrThrow()

        val fakeExecutor = FakeCommandExecutor { req ->
            CommandExecutionResult(
                exitCode = 0,
                stdout = "ran ${req.arguments[1]} with $secret",
                stderr = "warn $secret",
                internalErrorMessage = null,
            )
        }

        // Missing Termux workspace returns TERMUX_WORKSPACE_REQUIRED without invoking CommandExecutor.
        val missingDirExecutor = TermuxCustomShellExecutor(
            commandExecutor = fakeExecutor,
            termuxDirProvider = { "   " },
            secretRedactor = secretStore::redactSecrets,
        )
        val missingRes = missingDirExecutor.execute(tool, backend, rendered)
        assertTrue(missingRes.isFailure)
        val missingErr = missingRes.exceptionOrNull() as CustomToolExecutionException
        assertEquals(CustomToolErrorCodes.TERMUX_WORKSPACE_REQUIRED, missingErr.errorCode)
        assertTrue(fakeExecutor.requests.isEmpty())

        // Valid workspace executes with confined effective workingDir and redacts stdout/stderr.
        val readyExecutor = TermuxCustomShellExecutor(
            commandExecutor = fakeExecutor,
            termuxDirProvider = { "/data/data/com.termux/files/home/ws/" },
            secretRedactor = secretStore::redactSecrets,
        )
        val execResult = readyExecutor.execute(tool, backend, rendered).getOrThrow()
        assertEquals(1, fakeExecutor.requests.size)
        val req = fakeExecutor.requests.single()
        assertEquals("/data/data/com.termux/files/home/ws/scripts/sub", req.workingDir)
        assertEquals(listOf("-c", rendered.shellCommand), req.arguments)
        assertEquals(15_000L, req.timeoutMs)
        assertTrue(req.background)
        assertFalse(execResult.stdout.contains(secret))
        assertFalse(execResult.stderr.contains(secret))
        assertTrue(execResult.stdout.contains(KeystoreToolSecretStore.REDACTED_MARKER))
        assertTrue(execResult.stderr.contains(KeystoreToolSecretStore.REDACTED_MARKER))

        // Thrown exception messages from CommandExecutor are also redacted.
        val throwingExecutor = TermuxCustomShellExecutor(
            commandExecutor = FakeCommandExecutor { throw IllegalStateException("bridge crashed with $secret") },
            termuxDirProvider = { "/data/data/com.termux/files/home/ws" },
            secretRedactor = secretStore::redactSecrets,
        )
        val thrownRes = throwingExecutor.execute(tool, backend, rendered)
        assertTrue(thrownRes.isFailure)
        val errMsg = thrownRes.exceptionOrNull()!!.message.orEmpty()
        assertFalse(errMsg.contains(secret))
        assertTrue(errMsg.contains(KeystoreToolSecretStore.REDACTED_MARKER))
    }

    @Test
    fun `custom tools repository persists atomically forces untrusted imports and stores zero secrets on disk`() = runTest {
        val filesDir = tempFolder.newFolder("custom-repo-files")
        val webhookSecret = "whk_never_write_to_disk_445566"
        val webhookTool = CustomToolDefinition(
            id = "wh-1",
            name = "Deploy Hook",
            description = "Triggers deploy",
            enabled = true,
            trustedReadOnly = false,
            backend = CustomToolBackend.HttpsWebhook(
                urlTemplate = "https://api.example.com/deploy",
                method = CustomHttpMethod.POST,
                authHeaderName = "Authorization",
                authHeaderPrefix = "Bearer ",
            ),
        )
        secretStore.saveSecret(ToolSecretIds.customTool(webhookTool.id), webhookSecret)

        val repo1 = CustomToolsRepository(filesDir)
        assertTrue(repo1.tools.value.isEmpty())

        repo1.upsert(webhookTool)
        assertEquals(listOf(webhookTool), repo1.tools.value)

        val persistedFile = File(filesDir, CustomToolsRepository.FILE_NAME)
        assertTrue(persistedFile.exists())
        val leftoverTemps = filesDir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue(leftoverTemps.isEmpty())
        val rawJson = persistedFile.readText()
        assertFalse("Secret must never appear in custom_tools.json", rawJson.contains(webhookSecret))

        repo1.setEnabled("wh-1", enabled = false)
        repo1.setTrustedReadOnly("wh-1", trusted = true)
        assertFalse(repo1.getById("wh-1")!!.enabled)
        assertTrue(repo1.getById("wh-1")!!.trustedReadOnly)

        // Fresh instance reloads persisted state.
        val repo2 = CustomToolsRepository(filesDir)
        assertEquals(1, repo2.tools.value.size)
        assertFalse(repo2.getById("wh-1")!!.enabled)
        assertTrue(repo2.getById("wh-1")!!.trustedReadOnly)

        // importTools unconditionally forces trustedReadOnly = false.
        val imported = CustomToolDefinition(
            id = "imp-1",
            name = "Imported Script",
            enabled = true,
            trustedReadOnly = true,
            backend = CustomToolBackend.TermuxShell(executable = "ls"),
        )
        repo2.importTools(listOf(imported))
        val storedImported = repo2.getById("imp-1")
        assertNotNull(storedImported)
        assertFalse(storedImported!!.trustedReadOnly)

        assertNotNull(repo2.remove("wh-1"))
        assertNull(repo2.getById("wh-1"))
        assertEquals(1, repo2.tools.value.size)

        repo2.clear()
        assertTrue(repo2.tools.value.isEmpty())
        repo2.reload()
        assertTrue(repo2.tools.value.isEmpty())
    }

    private class FakeCommandExecutor(
        private val responder: (CommandRequest) -> CommandExecutionResult,
    ) : CommandExecutor {
        val requests = mutableListOf<CommandRequest>()

        override suspend fun checkEnvironment(): TermuxEnvironmentStatus = TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.READY,
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            externalAppsConfirmed = true,
            diagnosticMessage = "Ready",
        )

        override suspend fun execute(request: CommandRequest): CommandExecutionResult {
            requests.add(request)
            return responder(request)
        }
    }

    private class InMemoryAesGcmKeyProvider : AesGcmKeyProvider {
        private val keys = mutableMapOf<String, SecretKey>()

        override fun getOrCreateKey(alias: String): SecretKey =
            keys.getOrPut(alias) {
                val generator = KeyGenerator.getInstance("AES")
                generator.init(256)
                generator.generateKey()
            }

        override fun getKeyOrNull(alias: String): SecretKey? = keys[alias]

        override fun deleteKey(alias: String) {
            keys.remove(alias)
        }
    }

    private fun newWebhookExecutor(
        secretStore: ToolSecretStore,
        baseClient: OkHttpClient,
        dns: Dns = Dns.SYSTEM,
        testLoopbackServerPort: Int? = null,
        maxRawBytes: Int = com.cinchrt.app.web.DEFAULT_WEB_MAX_RAW_BYTES,
    ): OkHttpCustomWebhookExecutor {
        val ctor = OkHttpCustomWebhookExecutor::class.java.getDeclaredConstructor(
            ToolSecretStore::class.java,
            OkHttpClient::class.java,
            Dns::class.java,
            Integer::class.java,
            Int::class.javaPrimitiveType,
        )
        ctor.isAccessible = true
        return ctor.newInstance(
            secretStore,
            baseClient,
            dns,
            testLoopbackServerPort,
            maxRawBytes,
        )
    }

    private companion object {
        const val PREFS_NAME = "test_custom_executor_secrets"
        const val TEST_KEY_ALIAS = "test_custom_executor_alias"
    }
}
