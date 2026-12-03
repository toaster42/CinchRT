package com.cinchrt.app.mcp

import com.cinchrt.app.tools.ToolSecretIds
import com.cinchrt.app.tools.ToolSecretStore
import com.cinchrt.app.web.DEFAULT_WEB_MAX_RAW_BYTES
import com.cinchrt.app.web.OkHttpWebPageFetcher
import com.cinchrt.app.web.readBoundedBodyText
import com.cinchrt.shared.mcp.McpClientTransport
import com.cinchrt.shared.mcp.McpDiscoveredTool
import com.cinchrt.shared.mcp.McpEndpointValidator
import com.cinchrt.shared.mcp.McpErrorCodes
import com.cinchrt.shared.mcp.McpJsonRpcCodec
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpSseParser
import com.cinchrt.shared.mcp.McpToolCallOutput
import com.cinchrt.shared.mcp.McpTransportException
import com.cinchrt.shared.mcp.McpTransportType
import com.cinchrt.shared.mcp.ValidatedMcpEndpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resumeWithException

/**
 * SSRF-hardened Android [McpClientTransport] backed by [OkHttpClient] for both
 * `STREAMABLE_HTTP` and `LEGACY_SSE` MCP servers.
 */
class OkHttpMcpHttpTransport(
    private val secretStore: ToolSecretStore,
    private val baseClient: OkHttpClient = defaultBaseClient(),
    private val dns: Dns = Dns.SYSTEM,
    private val testLoopbackServerPort: Int? = null,
) : McpClientTransport {

    override suspend fun listTools(server: McpServerConfig): Result<List<McpDiscoveredTool>> =
        executeSession(server) { session ->
            McpJsonRpcCodec.collectPaginatedTools(
                maxPages = McpJsonRpcCodec.MAX_LIST_PAGES,
                maxTools = McpJsonRpcCodec.MAX_TOOLS,
            ) { cursor ->
                session.listToolsPage(cursor)
            }.getOrThrow()
        }

    override suspend fun callTool(
        server: McpServerConfig,
        remoteToolName: String,
        arguments: JsonObject,
    ): Result<McpToolCallOutput> =
        executeSession(server) { session ->
            session.callTool(remoteToolName, arguments)
        }

    private suspend fun <T> executeSession(
        server: McpServerConfig,
        block: suspend (McpHttpSession) -> T,
    ): Result<T> {
        if (server.transportType != McpTransportType.STREAMABLE_HTTP &&
            server.transportType != McpTransportType.LEGACY_SSE
        ) {
            return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                    message = "OkHttpMcpHttpTransport does not support ${server.transportType}",
                ),
            )
        }

        val rawUrl = server.endpointUrl?.trim().orEmpty()
        val endpoint = validateEndpoint(rawUrl, server.allowLocalhostHttp).getOrElse { err ->
            return Result.failure(
                McpTransportException(
                    errorCode = McpErrorCodes.UNSAFE_ENDPOINT,
                    message = err.message ?: "Unsafe MCP endpoint URL",
                ),
            )
        }

        val authHeader = buildAuthHeader(server)
        val timeoutSec = server.timeoutSec.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC)
        val client = buildScopedClient(endpoint, timeoutSec)

        return try {
            val result = when (server.transportType) {
                McpTransportType.STREAMABLE_HTTP -> {
                    val session = StreamableHttpSession(
                        client = client,
                        endpoint = endpoint,
                        authHeader = authHeader,
                    )
                    session.initialize()
                    block(session)
                }

                McpTransportType.LEGACY_SSE -> {
                    runLegacySseSession(
                        client = client,
                        baseEndpoint = endpoint,
                        allowLocalhostHttp = server.allowLocalhostHttp,
                        authHeader = authHeader,
                        timeoutSec = timeoutSec,
                        block = block,
                    )
                }

                McpTransportType.TERMUX_STDIO -> {
                    throw McpTransportException(
                        errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                        message = "Unsupported transport ${server.transportType}",
                    )
                }
            }
            Result.success(result)
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(mapFailure(e, authHeader))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            Result.failure(mapFailure(e, authHeader))
        }
    }

    private fun buildScopedClient(
        endpoint: ValidatedMcpEndpoint,
        timeoutSec: Int,
    ): OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
        .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
        .writeTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
        .dns(
            McpSsrfSafeDns(
                delegate = dns,
                requireLoopbackOnly = endpoint.isLocalhost,
                allowTestLoopbackHost = testLoopbackServerPort != null,
            ),
        )
        .build()

    private fun validateEndpoint(
        rawUrl: String,
        allowLocalhostHttp: Boolean,
    ): Result<ValidatedMcpEndpoint> {
        val port = testLoopbackServerPort
        if (port != null) {
            val testLoopback = parsePermittedTestLoopbackUrl(rawUrl, port)
            if (testLoopback != null) {
                return Result.success(testLoopback)
            }
        }
        return McpEndpointValidator.validate(rawUrl, allowLocalhostHttp)
    }

    private fun parsePermittedTestLoopbackUrl(
        rawUrl: String,
        testPort: Int,
    ): ValidatedMcpEndpoint? {
        if (hasControlChars(rawUrl)) return null
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() } || trimmed.contains('\\')) {
            return null
        }
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps) return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (!parsed.host.equals("localhost", ignoreCase = true)) return null
        if (parsed.port != testPort) return null
        return ValidatedMcpEndpoint(
            normalizedUrl = parsed.toString(),
            scheme = "https",
            host = "localhost",
            port = testPort,
            isLocalhost = false,
        )
    }

    private fun buildAuthHeader(server: McpServerConfig): AuthHeader? {
        val rawSecret = try {
            secretStore.getSecret(ToolSecretIds.mcpServer(server.id))
        } catch (_: IllegalArgumentException) {
            return null
        }?.takeIf { it.isNotBlank() } ?: return null

        val headerName = server.authHeaderName
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_AUTH_HEADER_NAME
        val headerValue = "${server.authHeaderPrefix}$rawSecret"
        return AuthHeader(
            name = headerName,
            value = headerValue,
            rawSecret = rawSecret,
        )
    }

    private fun mapFailure(error: Throwable, authHeader: AuthHeader?): McpTransportException {
        val errorCode = when (error) {
            is McpTransportException -> error.errorCode
            is UnknownHostException -> McpErrorCodes.UNSAFE_ENDPOINT
            is TimeoutCancellationException -> McpErrorCodes.MCP_EXECUTION_FAILED
            is IllegalArgumentException -> McpErrorCodes.MCP_PROTOCOL_ERROR
            else -> McpErrorCodes.MCP_EXECUTION_FAILED
        }
        val rawMessage = error.message?.takeIf { it.isNotBlank() }
            ?: "MCP HTTP request failed"
        val safeMessage = redactMessage(rawMessage, authHeader)
        return McpTransportException(errorCode = errorCode, message = safeMessage)
    }

    private fun redactMessage(message: String, authHeader: AuthHeader?): String {
        var sanitized = message
        if (authHeader != null) {
            if (authHeader.value.isNotBlank()) {
                sanitized = sanitized.replace(authHeader.value, REDACTED_MARKER)
            }
            if (authHeader.rawSecret.isNotBlank()) {
                sanitized = sanitized.replace(authHeader.rawSecret, REDACTED_MARKER)
            }
        }
        return secretStore.redactSecrets(sanitized)
    }

    private interface McpHttpSession {
        suspend fun listToolsPage(cursor: String?): Result<com.cinchrt.shared.mcp.McpToolsListPage>
        suspend fun callTool(remoteToolName: String, arguments: JsonObject): McpToolCallOutput
    }

    private inner class StreamableHttpSession(
        private val client: OkHttpClient,
        private val endpoint: ValidatedMcpEndpoint,
        private val authHeader: AuthHeader?,
    ) : McpHttpSession {
        private val nextId = AtomicLong(1L)

        @Volatile
        private var sessionId: String? = null

        suspend fun initialize() {
            val initId = nextId.getAndIncrement()
            val initBody = McpJsonRpcCodec.buildInitializeRequest(initId)
            val initPayload = postJsonRpc(initBody, expectedId = initId)
            McpJsonRpcCodec.parseInitializeResponse(initPayload, expectedId = initId).getOrThrow()

            val initializedBody = McpJsonRpcCodec.buildInitializedNotification()
            postNotification(initializedBody)
        }

        override suspend fun listToolsPage(cursor: String?) = try {
            val reqId = nextId.getAndIncrement()
            val reqBody = McpJsonRpcCodec.buildToolsListRequest(reqId, cursor)
            val payload = postJsonRpc(reqBody, expectedId = reqId)
            McpJsonRpcCodec.parseToolsListResponse(payload, expectedId = reqId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }

        override suspend fun callTool(
            remoteToolName: String,
            arguments: JsonObject,
        ): McpToolCallOutput {
            val reqId = nextId.getAndIncrement()
            val reqBody = McpJsonRpcCodec.buildToolsCallRequest(reqId, remoteToolName, arguments)
            val payload = postJsonRpc(reqBody, expectedId = reqId)
            val output = McpJsonRpcCodec.parseToolsCallResponse(payload, expectedId = reqId).getOrThrow()
            return output.copy(text = redactMessage(output.text, authHeader))
        }

        private suspend fun postJsonRpc(jsonBody: String, expectedId: Long): String {
            val request = buildPostRequest(
                url = endpoint.normalizedUrl,
                jsonBody = jsonBody,
                authHeader = authHeader,
                sessionId = sessionId,
            )
            return withCancellableCall(client, request) { response ->
                checkHttpResponseStatus(response)
                response.header(MCP_SESSION_ID_HEADER)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && !hasControlChars(it) }
                    ?.let { sessionId = it }

                readJsonRpcPayloadFromResponse(response, expectedId)
            }
        }

        private suspend fun postNotification(jsonBody: String) {
            val request = buildPostRequest(
                url = endpoint.normalizedUrl,
                jsonBody = jsonBody,
                authHeader = authHeader,
                sessionId = sessionId,
            )
            withCancellableCall(client, request) { response ->
                checkHttpResponseStatus(response)
                response.header(MCP_SESSION_ID_HEADER)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && !hasControlChars(it) }
                    ?.let { sessionId = it }
            }
        }
    }

    private suspend fun <T> runLegacySseSession(
        client: OkHttpClient,
        baseEndpoint: ValidatedMcpEndpoint,
        allowLocalhostHttp: Boolean,
        authHeader: AuthHeader?,
        timeoutSec: Int,
        block: suspend (McpHttpSession) -> T,
    ): T = withContext(Dispatchers.IO) {
        val baseHttpUrl = baseEndpoint.normalizedUrl.toHttpUrlOrNull()
            ?: throw McpTransportException(McpErrorCodes.UNSAFE_ENDPOINT, "Invalid MCP SSE endpoint URL")

        val sseRequest = Request.Builder().apply {
            url(baseEndpoint.normalizedUrl)
            header("Accept", SSE_MEDIA_TYPE)
            header("User-Agent", USER_AGENT)
            attachAuthHeader(this, authHeader)
        }.get().build()

        val sseCall = client.newCall(sseRequest)
        val timeoutMs = timeoutSec * 1000L
        val coordinator = LegacySseCoordinator()

        val sseResponse = try {
            awaitCallResponse(sseCall)
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            throw e
        }

        var readerJob: Job? = null
        try {
            readerJob = launch(Dispatchers.IO) {
                try {
                    sseResponse.use { response ->
                        checkHttpResponseStatus(response)
                        val body = response.body ?: throw McpTransportException(
                            errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                            message = "Empty Legacy SSE response body",
                        )
                        val rawContentType = response.header("Content-Type")
                        val mediaType = body.contentType()
                        if (!isSseContentType(rawContentType, mediaType)) {
                            val label = mediaType?.toString() ?: rawContentType ?: "unknown"
                            throw McpTransportException(
                                errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                                message = "Expected text/event-stream for Legacy SSE but got $label",
                            )
                        }
                        val charset = mediaType?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                        readSseEventsIncrementally(body, charset) { event ->
                            if (event.event.equals("endpoint", ignoreCase = true)) {
                                val rawTarget = event.data.trim()
                                val validatedTarget = resolveAndValidateLegacyEndpoint(
                                    baseHttpUrl = baseHttpUrl,
                                    baseEndpoint = baseEndpoint,
                                    rawTarget = rawTarget,
                                    allowLocalhostHttp = allowLocalhostHttp,
                                )
                                coordinator.onEndpoint(validatedTarget)
                            } else {
                                val respId = McpJsonRpcCodec.extractResponseId(event.data)
                                if (respId != null) {
                                    coordinator.onMessage(respId, event.data)
                                }
                            }
                            false
                        }
                    }
                    coordinator.onStreamClosed(
                        McpTransportException(
                            errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                            message = "Legacy SSE stream closed before receiving expected response",
                        ),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    coordinator.onStreamClosed(mapFailure(e, authHeader))
                }
            }

            val postEndpoint = withTimeout(timeoutMs) {
                coordinator.awaitEndpoint()
            }
            val session = LegacySseSession(
                client = client,
                postEndpoint = postEndpoint,
                authHeader = authHeader,
                timeoutMs = timeoutMs,
                coordinator = coordinator,
            )
            session.initialize()
            block(session)
        } finally {
            withContext(NonCancellable) {
                sseCall.cancel()
                readerJob?.cancel()
                runCatching { readerJob?.join() }
                runCatching { sseResponse.close() }
            }
            currentCoroutineContext().ensureActive()
        }
    }

    private fun resolveAndValidateLegacyEndpoint(
        baseHttpUrl: okhttp3.HttpUrl,
        baseEndpoint: ValidatedMcpEndpoint,
        rawTarget: String,
        allowLocalhostHttp: Boolean,
    ): ValidatedMcpEndpoint {
        if (rawTarget.isEmpty() || hasControlChars(rawTarget)) {
            throw McpTransportException(
                errorCode = McpErrorCodes.UNSAFE_ENDPOINT,
                message = "Legacy SSE endpoint event is empty or contains control characters",
            )
        }
        val resolved = baseHttpUrl.resolve(rawTarget)
            ?: throw McpTransportException(
                errorCode = McpErrorCodes.UNSAFE_ENDPOINT,
                message = "Unable to resolve Legacy SSE endpoint URL",
            )
        val validated = validateEndpoint(resolved.toString(), allowLocalhostHttp).getOrElse { err ->
            throw McpTransportException(
                errorCode = McpErrorCodes.UNSAFE_ENDPOINT,
                message = err.message ?: "Legacy SSE endpoint failed safety validation",
            )
        }
        if (!McpEndpointValidator.isSameOrigin(baseEndpoint, validated)) {
            throw McpTransportException(
                errorCode = McpErrorCodes.UNSAFE_ENDPOINT,
                message = "Legacy SSE endpoint '${validated.host}:${validated.port}' is not same-origin with '${baseEndpoint.host}:${baseEndpoint.port}'",
            )
        }
        return validated
    }

    private inner class LegacySseSession(
        private val client: OkHttpClient,
        private val postEndpoint: ValidatedMcpEndpoint,
        private val authHeader: AuthHeader?,
        private val timeoutMs: Long,
        private val coordinator: LegacySseCoordinator,
    ) : McpHttpSession {
        private val nextId = AtomicLong(1L)

        suspend fun initialize() {
            val initId = nextId.getAndIncrement()
            val initPayload = postAndAwaitResponse(
                jsonBody = McpJsonRpcCodec.buildInitializeRequest(initId),
                expectedId = initId,
            )
            McpJsonRpcCodec.parseInitializeResponse(initPayload, expectedId = initId).getOrThrow()

            val initializedRequest = buildPostRequest(
                url = postEndpoint.normalizedUrl,
                jsonBody = McpJsonRpcCodec.buildInitializedNotification(),
                authHeader = authHeader,
                sessionId = null,
            )
            withCancellableCall(client, initializedRequest) { response ->
                checkHttpResponseStatus(response)
            }
        }

        override suspend fun listToolsPage(cursor: String?) = try {
            val reqId = nextId.getAndIncrement()
            val payload = postAndAwaitResponse(
                jsonBody = McpJsonRpcCodec.buildToolsListRequest(reqId, cursor),
                expectedId = reqId,
            )
            McpJsonRpcCodec.parseToolsListResponse(payload, expectedId = reqId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }

        override suspend fun callTool(
            remoteToolName: String,
            arguments: JsonObject,
        ): McpToolCallOutput {
            val reqId = nextId.getAndIncrement()
            val payload = postAndAwaitResponse(
                jsonBody = McpJsonRpcCodec.buildToolsCallRequest(reqId, remoteToolName, arguments),
                expectedId = reqId,
            )
            val output = McpJsonRpcCodec.parseToolsCallResponse(payload, expectedId = reqId).getOrThrow()
            return output.copy(text = redactMessage(output.text, authHeader))
        }

        private suspend fun postAndAwaitResponse(jsonBody: String, expectedId: Long): String {
            val waiter = coordinator.prepareWaiter(expectedId)
            val request = buildPostRequest(
                url = postEndpoint.normalizedUrl,
                jsonBody = jsonBody,
                authHeader = authHeader,
                sessionId = null,
            )

            val directPayload = try {
                withCancellableCall(client, request) { response ->
                    checkHttpResponseStatus(response)
                    val body = response.body
                    val rawContentType = response.header("Content-Type")
                    val mediaType = body?.contentType()
                    if (body != null && response.code == HTTP_OK) {
                        if (isSseContentType(rawContentType, mediaType)) {
                            readJsonRpcFromSseBody(body, mediaType, expectedId)
                        } else {
                            val text = readBoundedJsonBody(body, mediaType)
                            text.takeIf { it.isNotBlank() }
                        }
                    } else {
                        null
                    }
                }
            } catch (e: Throwable) {
                coordinator.cancelWaiter(expectedId, waiter)
                throw e
            }

            if (directPayload != null) {
                coordinator.cancelWaiter(expectedId, waiter)
                return directPayload
            }

            return try {
                withTimeout(timeoutMs) {
                    waiter.await()
                }
            } finally {
                coordinator.cancelWaiter(expectedId, waiter)
            }
        }
    }

    private class LegacySseCoordinator {
        private val lock = Any()
        private val endpointDeferred = CompletableDeferred<ValidatedMcpEndpoint>()
        private val pending = HashMap<Long, CompletableDeferred<String>>()
        private val buffered = HashMap<Long, String>()
        private var streamClosedError: Throwable? = null

        fun onEndpoint(endpoint: ValidatedMcpEndpoint) {
            endpointDeferred.complete(endpoint)
        }

        suspend fun awaitEndpoint(): ValidatedMcpEndpoint = endpointDeferred.await()

        fun prepareWaiter(id: Long): CompletableDeferred<String> = synchronized(lock) {
            val existing = buffered.remove(id)
            if (existing != null) {
                return CompletableDeferred(existing)
            }
            val closedError = streamClosedError
            if (closedError != null) {
                return CompletableDeferred<String>().apply { completeExceptionally(closedError) }
            }
            val deferred = CompletableDeferred<String>()
            pending[id] = deferred
            deferred
        }

        fun cancelWaiter(id: Long, waiter: CompletableDeferred<String>) {
            synchronized(lock) {
                if (pending[id] === waiter) {
                    pending.remove(id)
                }
            }
        }

        fun onMessage(id: Long, payloadJson: String) {
            val waiter = synchronized(lock) {
                val target = pending.remove(id)
                if (target == null) {
                    buffered[id] = payloadJson
                }
                target
            }
            waiter?.complete(payloadJson)
        }

        fun onStreamClosed(error: Throwable) {
            val remaining = synchronized(lock) {
                if (streamClosedError == null) {
                    streamClosedError = error
                }
                val copy = pending.values.toList()
                pending.clear()
                copy
            }
            if (!endpointDeferred.isCompleted) {
                endpointDeferred.completeExceptionally(error)
            }
            for (waiter in remaining) {
                waiter.completeExceptionally(error)
            }
        }
    }

    private fun buildPostRequest(
        url: String,
        jsonBody: String,
        authHeader: AuthHeader?,
        sessionId: String?,
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "$JSON_MEDIA_TYPE, $SSE_MEDIA_TYPE")
            .header("User-Agent", USER_AGENT)
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE_PARSED))

        if (!sessionId.isNullOrBlank()) {
            try {
                builder.header(MCP_SESSION_ID_HEADER, sessionId)
            } catch (_: IllegalArgumentException) {
                throw McpTransportException(
                    errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                    message = "Invalid Mcp-Session-Id header returned by server",
                )
            }
        }
        attachAuthHeader(builder, authHeader)
        return builder.build()
    }

    private fun attachAuthHeader(builder: Request.Builder, authHeader: AuthHeader?) {
        if (authHeader == null) return
        try {
            builder.header(authHeader.name, authHeader.value)
        } catch (_: IllegalArgumentException) {
            throw McpTransportException(
                errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                message = "Invalid MCP auth header name or secret characters",
            )
        }
    }

    private suspend fun awaitCallResponse(call: Call): Response {
        currentCoroutineContext().ensureActive()
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) {
                            cont.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (!cont.isActive) {
                            runCatching { response.close() }
                            return
                        }
                        cont.resume(response) { _, value, _ ->
                            call.cancel()
                            runCatching { value.close() }
                        }
                    }
                },
            )
        }
    }

    private suspend fun <T> withCancellableCall(
        client: OkHttpClient,
        request: Request,
        block: (Response) -> T,
    ): T {
        val call = client.newCall(request)
        val response = try {
            awaitCallResponse(call)
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            throw e
        }

        val completed = AtomicBoolean(false)
        val result = try {
            coroutineScope {
                val cancelWatcher = launch(
                    context = Dispatchers.Unconfined,
                    start = CoroutineStart.UNDISPATCHED,
                ) {
                    suspendCancellableCoroutine<Unit> { cont ->
                        cont.invokeOnCancellation {
                            if (!completed.get()) {
                                call.cancel()
                            }
                        }
                    }
                }
                try {
                    withContext(Dispatchers.IO) {
                        response.use { res ->
                            block(res)
                        }
                    }
                } finally {
                    completed.set(true)
                    cancelWatcher.cancel()
                }
            }
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            throw e
        } finally {
            if (!completed.get()) {
                call.cancel()
            }
            runCatching { response.close() }
        }
        currentCoroutineContext().ensureActive()
        return result
    }

    private fun checkHttpResponseStatus(response: Response) {
        if (response.code in 300..399) {
            throw McpTransportException(
                errorCode = McpErrorCodes.UNSAFE_ENDPOINT,
                message = "MCP endpoint attempted HTTP redirect (${response.code}), which is blocked",
            )
        }
        if (!response.isSuccessful) {
            throw McpTransportException(
                errorCode = McpErrorCodes.MCP_EXECUTION_FAILED,
                message = "MCP HTTP request failed with status ${response.code}",
            )
        }
    }

    private fun readJsonRpcPayloadFromResponse(response: Response, expectedId: Long): String {
        val body = response.body ?: throw McpTransportException(
            errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
            message = "Empty MCP HTTP response body",
        )
        val rawContentType = response.header("Content-Type")
        val mediaType = body.contentType()

        if (isSseContentType(rawContentType, mediaType)) {
            return readJsonRpcFromSseBody(body, mediaType, expectedId)
        }

        if (!isJsonOrEmptyContentType(rawContentType, mediaType)) {
            val label = mediaType?.toString() ?: rawContentType ?: "unknown"
            throw McpTransportException(
                errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                message = "Unsupported MCP response Content-Type: $label",
            )
        }

        val text = readBoundedJsonBody(body, mediaType)
        if (text.isBlank()) {
            throw McpTransportException(
                errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                message = "MCP HTTP response body was empty",
            )
        }
        return text
    }

    private fun readBoundedJsonBody(body: ResponseBody, mediaType: MediaType?): String {
        val contentLength = body.contentLength()
        if (contentLength > DEFAULT_WEB_MAX_RAW_BYTES) {
            throw McpTransportException(
                errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                message = "MCP response exceeded $DEFAULT_WEB_MAX_RAW_BYTES byte limit",
            )
        }
        val charset = mediaType?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        return readBoundedBodyText(body, DEFAULT_WEB_MAX_RAW_BYTES, charset)
    }

    private fun readJsonRpcFromSseBody(
        body: ResponseBody,
        mediaType: MediaType?,
        expectedId: Long,
    ): String {
        val charset = mediaType?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        var matchedPayload: String? = null
        var unattributedErrorPayload: String? = null
        readSseEventsIncrementally(body, charset) { event ->
            val id = McpJsonRpcCodec.extractResponseId(event.data)
            if (id == expectedId) {
                matchedPayload = event.data
                true
            } else {
                if (id == null && event.data.contains("\"error\"")) {
                    unattributedErrorPayload = event.data
                }
                false
            }
        }
        return matchedPayload
            ?: unattributedErrorPayload
            ?: throw McpTransportException(
                errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                message = "No matching JSON-RPC response (id=$expectedId) received in SSE stream",
            )
    }

    private fun readSseEventsIncrementally(
        body: ResponseBody,
        charset: Charset,
        onEvent: (com.cinchrt.shared.mcp.McpSseEvent) -> Boolean,
    ) {
        val limited = LimitedInputStream(body.byteStream(), DEFAULT_WEB_MAX_RAW_BYTES)
        val parser = McpSseParser()
        val charBuffer = CharArray(SSE_CHAR_BUFFER_SIZE)

        InputStreamReader(limited, charset).use { reader ->
            while (true) {
                val readCount = reader.read(charBuffer, 0, charBuffer.size)
                if (readCount == -1) break
                if (limited.limitExceeded) {
                    throw McpTransportException(
                        errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                        message = "MCP SSE response exceeded $DEFAULT_WEB_MAX_RAW_BYTES byte limit",
                    )
                }
                val chunk = String(charBuffer, 0, readCount)
                for (event in parser.feedChunk(chunk)) {
                    if (onEvent(event)) return
                }
            }
        }

        if (limited.limitExceeded) {
            throw McpTransportException(
                errorCode = McpErrorCodes.MCP_PROTOCOL_ERROR,
                message = "MCP SSE response exceeded $DEFAULT_WEB_MAX_RAW_BYTES byte limit",
            )
        }

        for (event in parser.finish()) {
            if (onEvent(event)) return
        }
    }

    private class LimitedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Int,
    ) : InputStream() {
        var totalRead: Int = 0
            private set
        var limitExceeded: Boolean = false
            private set

        override fun read(): Int {
            if (totalRead >= maxBytes) {
                val extra = delegate.read()
                if (extra != -1) limitExceeded = true
                return -1
            }
            val value = delegate.read()
            if (value != -1) totalRead++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val remaining = maxBytes - totalRead
            if (remaining <= 0) {
                val probe = delegate.read()
                if (probe != -1) limitExceeded = true
                return -1
            }
            val count = delegate.read(b, off, minOf(len, remaining))
            if (count > 0) {
                totalRead += count
            }
            return count
        }
    }

    private class McpSsrfSafeDns(
        private val delegate: Dns,
        private val requireLoopbackOnly: Boolean,
        private val allowTestLoopbackHost: Boolean,
    ) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = delegate.lookup(hostname)
            if (resolved.isEmpty()) {
                throw UnknownHostException("No addresses resolved for $hostname")
            }
            val allowLoopbackForTest =
                allowTestLoopbackHost && hostname.equals("localhost", ignoreCase = true)
            for (address in resolved) {
                if (requireLoopbackOnly) {
                    if (!address.isLoopbackAddress) {
                        throw UnknownHostException(
                            "Blocked non-loopback IP address resolved for localhost MCP host '$hostname'",
                        )
                    }
                } else {
                    if (allowLoopbackForTest && address.isLoopbackAddress) {
                        continue
                    }
                    if (!OkHttpWebPageFetcher.isPublicUnicastAddress(address)) {
                        throw UnknownHostException(
                            "Blocked non-public IP address resolved for MCP host '$hostname'",
                        )
                    }
                }
            }
            return resolved
        }
    }

    private data class AuthHeader(
        val name: String,
        val value: String,
        val rawSecret: String,
    )

    companion object {
        private const val MIN_TIMEOUT_SEC = 1
        private const val MAX_TIMEOUT_SEC = 120
        private const val CONNECT_TIMEOUT_SECONDS = 10L
        private const val READ_TIMEOUT_SECONDS = 30L
        private const val SSE_CHAR_BUFFER_SIZE = 4096
        private const val HTTP_OK = 200
        private const val USER_AGENT = "CinchRT/1.0 (Android)"
        private const val DEFAULT_AUTH_HEADER_NAME = "Authorization"
        private const val MCP_SESSION_ID_HEADER = "Mcp-Session-Id"
        private const val JSON_MEDIA_TYPE = "application/json"
        private const val SSE_MEDIA_TYPE = "text/event-stream"
        private const val REDACTED_MARKER = "[REDACTED]"

        private val JSON_MEDIA_TYPE_PARSED = "application/json; charset=utf-8".toMediaType()

        fun defaultBaseClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        private fun hasControlChars(value: String): Boolean =
            value.any { it == '\u0000' || it.code < 0x20 || it.code == 0x7F }

        private fun isSseContentType(rawHeader: String?, mediaType: MediaType?): Boolean {
            if (mediaType != null) {
                return mediaType.type.equals("text", ignoreCase = true) &&
                    mediaType.subtype.equals("event-stream", ignoreCase = true)
            }
            val mime = rawHeader?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return false
            return mime == SSE_MEDIA_TYPE
        }

        private fun isJsonOrEmptyContentType(rawHeader: String?, mediaType: MediaType?): Boolean {
            if (mediaType != null) {
                val type = mediaType.type.lowercase(Locale.ROOT)
                val subtype = mediaType.subtype.lowercase(Locale.ROOT)
                return type == "application" && (subtype == "json" || subtype.endsWith("+json"))
            }
            val trimmed = rawHeader?.trim().orEmpty()
            if (trimmed.isEmpty()) return true
            val mime = trimmed.substringBefore(';').trim().lowercase(Locale.ROOT)
            return mime == JSON_MEDIA_TYPE ||
                (mime.startsWith("application/") && mime.endsWith("+json"))
        }
    }
}

/**
 * Composite [McpClientTransport] routing HTTP/SSE servers to [OkHttpMcpHttpTransport]
 * and Termux stdio servers to [TermuxStdioMcpTransport].
 */
class CompositeMcpClientTransport(
    private val httpTransport: OkHttpMcpHttpTransport,
    private val stdioTransport: TermuxStdioMcpTransport,
) : McpClientTransport {
    override suspend fun listTools(server: McpServerConfig): Result<List<McpDiscoveredTool>> =
        delegateFor(server).listTools(server)

    override suspend fun callTool(
        server: McpServerConfig,
        remoteToolName: String,
        arguments: JsonObject,
    ): Result<McpToolCallOutput> =
        delegateFor(server).callTool(server, remoteToolName, arguments)

    private fun delegateFor(server: McpServerConfig): McpClientTransport =
        when (server.transportType) {
            McpTransportType.STREAMABLE_HTTP,
            McpTransportType.LEGACY_SSE -> httpTransport
            McpTransportType.TERMUX_STDIO -> stdioTransport
        }
}
