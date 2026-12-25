package com.cinchrt.app.chat

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job

/** Only canonical private IPv4 destinations. Platform cleartext policy stays unchanged. */
internal object AndroidLanTransport : LanTransport {
    override suspend fun post(request: CompletionRequest, consume: StreamConsumer) {
        require(isPrivateLanRoot(request.connection.baseUrl))
        HttpClient(CIO) {
            followRedirects = false
            engine {
                proxy = null
                requestTimeout = 0
                endpoint.apply {
                    connectTimeout = 15_000
                    socketTimeout = 90_000
                    connectAttempts = 1
                }
            }
        }.use { client ->
            client.preparePost(request.url) {
                header(HttpHeaders.Accept, "text/event-stream")
                header(HttpHeaders.ContentType, "application/json")
                request.authorization?.let { header(HttpHeaders.Authorization, it) }
                setBody(request.bytes)
            }.execute { response ->
                response.bodyAsChannel().toInputStream(currentCoroutineContext().job).use {
                    consume(response.status.value, response.headers[HttpHeaders.ContentType], it)
                }
            }
        }
    }
}
