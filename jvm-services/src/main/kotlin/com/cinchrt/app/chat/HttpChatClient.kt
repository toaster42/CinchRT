package com.cinchrt.app.chat

import com.cinchrt.shared.chat.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.Proxy
import javax.net.SocketFactory
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resumeWithException

// Socket() can independently consult the JVM SOCKS proxy even with a direct HTTP route.
private object DirectSockets : SocketFactory() {
    override fun createSocket() = Socket(Proxy.NO_PROXY)
    override fun createSocket(host: String, port: Int) = connect(InetSocketAddress(host, port))
    override fun createSocket(host: InetAddress, port: Int) = connect(InetSocketAddress(host, port))
    override fun createSocket(host: String, port: Int, local: InetAddress?, localPort: Int) =
        connect(InetSocketAddress(host, port), InetSocketAddress(local, localPort))
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress?, localPort: Int) =
        connect(InetSocketAddress(host, port), InetSocketAddress(local, localPort))

    private fun connect(remote: InetSocketAddress, local: InetSocketAddress? = null): Socket {
        val socket = createSocket()
        try {
            if (local != null) socket.bind(local)
            socket.connect(remote, 15_000)
            return socket
        } catch (e: IOException) {
            socket.close()
            throw e
        }
    }
}

typealias StreamConsumer = suspend (Int, String?, InputStream) -> Unit

class CompletionRequest internal constructor(
    val connection: ApiConnection, val bytes: ByteArray, val authorization: String?
) {
    val url get() = connection.baseUrl + "chat/completions"
}

fun interface LanTransport {
    suspend fun post(request: CompletionRequest, consume: StreamConsumer)
}

class HttpChatClient(
    store: ProtectedConnectionStore,
    private val lan: LanTransport? = null,
    idleMillis: Long = 90_000,
) : ChatCompletionClient {
    private val settings = ApiSettings(store)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(idleMillis, TimeUnit.MILLISECONDS)
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).cache(null).proxy(Proxy.NO_PROXY)
        .socketFactory(DirectSockets)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                if (hostname == "localhost") listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                else Dns.SYSTEM.lookup(hostname)
        }).build()

    override fun connection() = settings.read()?.descriptor()
    override fun save(root: String, model: String, key: String?) = settings.save(root, model, key)
    override fun forget() = settings.forget()

    override fun stream(connection: ApiConnection, messages: List<ApiMessage>): Flow<ApiEvent> = channelFlow {
        try {
            val saved = runCatching { settings.read() }.getOrNull()
            if (saved == null || connection != saved.descriptor()) throw Failed(ApiFailure.SETTINGS)
            val json = buildJsonObject {
                put("model", saved.model)
                put("stream", true)
                putJsonArray("messages") {
                    for (message in messages) addJsonObject {
                        put("role", message.role.name.lowercase())
                        put("content", message.content)
                    }
                }
            }
            val bytes = json.toString().encodeToByteArray()
            if (bytes.size > 1024 * 1024) throw Failed(ApiFailure.SIZE)
            val request = CompletionRequest(connection, bytes, saved.key?.let { "Bearer $it" })
            val consume: StreamConsumer = { code, media, source ->
                when (code) {
                    200 -> Unit
                    401, 403 -> throw Failed(ApiFailure.AUTH)
                    404 -> throw Failed(ApiFailure.MISSING)
                    429 -> throw Failed(ApiFailure.RATE)
                    in 500..599 -> throw Failed(ApiFailure.SERVER)
                    else -> throw Failed(ApiFailure.PROTOCOL)
                }
                require(media?.substringBefore(';')?.trim().equals("text/event-stream", true))
                readCompletion(source) { send(it) }
            }
            if (lan != null && isPrivateLanRoot(saved.root)) lan.post(request, consume)
            else post(request, consume)
            send(ApiEvent.Complete)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            val reason = when (error) {
                is Failed -> error.reason
                is SSLException -> ApiFailure.TLS
                is SocketTimeoutException, is TimeoutCancellationException -> ApiFailure.TIMEOUT
                is java.nio.charset.CharacterCodingException -> ApiFailure.PROTOCOL
                is IOException, is SecurityException -> ApiFailure.NETWORK
                else -> ApiFailure.PROTOCOL
            }
            send(ApiEvent.Failed(reason))
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun post(request: CompletionRequest, consume: StreamConsumer) {
        val body = object : RequestBody() {
            override fun isOneShot() = true
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = request.bytes.size.toLong()
            override fun writeTo(sink: BufferedSink) { sink.write(request.bytes) }
        }
        val call = http.newCall(Request.Builder().url(request.url).post(body)
            .header("Accept", "text/event-stream")
            .apply { request.authorization?.let { header("Authorization", it) } }.build())
        val response = suspendCancellableCoroutine<Response> { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    cont.resume(response) { _, value, _ -> value.close() }
                }
            })
        }
        response.use {
            coroutineScope {
                val watcher = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { call.cancel() }
                }
                try {
                    consume(it.code, it.header("Content-Type"), requireNotNull(it.body).byteStream())
                } finally {
                    watcher.cancel()
                }
            }
        }
    }
}
