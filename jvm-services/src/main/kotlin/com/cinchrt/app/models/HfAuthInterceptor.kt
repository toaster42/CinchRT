package com.cinchrt.app.models

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Defense-in-depth OkHttp interceptor that guarantees `Authorization: Bearer <token>`
 * is attached ONLY to allowlisted Hugging Face hosts and explicitly stripped for all
 * non-allowlisted hosts (such as third-party CDN/S3 pre-signed URLs).
 */
class HfAuthInterceptor(
    private val tokenStore: HfTokenStore,
    private val allowlistPredicate: (HttpUrl) -> Boolean = HostAllowlist::isAllowlistedHost,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val authorizedRequest = prepareAuthorizedRequest(
            request = chain.request(),
            tokenStore = tokenStore,
            allowlistPredicate = allowlistPredicate,
        )

        return try {
            chain.proceed(authorizedRequest)
        } catch (e: IOException) {
            throw redactIoException(e, tokenStore, "HTTP request failed")
        } catch (e: IllegalArgumentException) {
            throw redactIllegalArgumentException(e, tokenStore)
        }
    }

    companion object {
        const val AUTHORIZATION_HEADER = "Authorization"
    }
}

/**
 * HTTP client wrapper configured with `followRedirects(false)` and an explicit bounded
 * redirect loop that strips `Authorization` headers across cross-domain redirects
 * and redacts secrets from any surfaced error messages.
 */
class HfAuthClient(
    private val tokenStore: HfTokenStore,
    baseClient: OkHttpClient = defaultBaseClient(),
    private val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
    private val allowlistPredicate: (HttpUrl) -> Boolean = HostAllowlist::isAllowlistedHost,
) {
    val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor(HfAuthInterceptor(tokenStore, allowlistPredicate))
        .build()

    @Throws(IOException::class)
    fun execute(request: Request): Response {
        var currentRequest = prepareHopRequest(request)
        var redirectCount = 0

        while (true) {
            val response = executeSingleHop(currentRequest)
            if (response.code !in REDIRECT_STATUS_CODES) {
                return response
            }

            val location = response.header("Location")
            if (location.isNullOrBlank()) {
                return response
            }

            val nextUrl = currentRequest.url.resolve(location) ?: return response
            response.close()

            redirectCount += 1
            if (redirectCount > maxRedirects) {
                throw IOException("Exceeded maximum redirects ($maxRedirects) for ${currentRequest.url.host}")
            }

            val nextMethod = when {
                response.code == 307 || response.code == 308 -> currentRequest.method
                currentRequest.method == "HEAD" -> "HEAD"
                else -> "GET"
            }
            val nextBody = if (nextMethod == currentRequest.method) currentRequest.body else null

            val nextBuilder = currentRequest.newBuilder()
                .url(nextUrl)
                .method(nextMethod, nextBody)
                .removeHeader(HfAuthInterceptor.AUTHORIZATION_HEADER)

            currentRequest = prepareHopRequest(nextBuilder.build())
        }
    }

    fun redactSecrets(text: String): String = tokenStore.redactSecrets(text)

    private fun prepareHopRequest(request: Request): Request =
        prepareAuthorizedRequest(
            request = request,
            tokenStore = tokenStore,
            allowlistPredicate = allowlistPredicate,
        )

    private fun executeSingleHop(request: Request): Response {
        return try {
            client.newCall(request).execute()
        } catch (e: IOException) {
            throw redactIoException(e, tokenStore, "Network request failed")
        } catch (e: IllegalArgumentException) {
            throw redactIllegalArgumentException(e, tokenStore)
        }
    }

    companion object {
        const val DEFAULT_MAX_REDIRECTS = 10
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        fun defaultBaseClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

private fun prepareAuthorizedRequest(
    request: Request,
    tokenStore: HfTokenStore,
    allowlistPredicate: (HttpUrl) -> Boolean,
): Request {
    val builder = request.newBuilder().removeHeader(HfAuthInterceptor.AUTHORIZATION_HEADER)
    var activeToken: String? = null
    if (allowlistPredicate(request.url)) {
        val token = tokenStore.getToken()?.takeIf { it.isNotBlank() }
        if (token != null) {
            activeToken = token
            try {
                builder.header(HfAuthInterceptor.AUTHORIZATION_HEADER, "Bearer $token")
            } catch (e: IllegalArgumentException) {
                throw redactIllegalArgumentException(e, tokenStore, token)
            }
        }
    }
    return try {
        builder.build()
    } catch (e: IllegalArgumentException) {
        throw redactIllegalArgumentException(e, tokenStore, activeToken)
    }
}

private fun redactIoException(
    e: IOException,
    tokenStore: HfTokenStore,
    fallbackMessage: String,
): IOException {
    val rawMessage = e.message.orEmpty()
    val redactedMessage = tokenStore.redactSecrets(rawMessage)
    return if (redactedMessage != rawMessage) {
        IOException(redactedMessage.ifBlank { fallbackMessage })
    } else {
        e
    }
}

private fun redactIllegalArgumentException(
    e: IllegalArgumentException,
    tokenStore: HfTokenStore,
    token: String? = null,
): IllegalArgumentException {
    val rawMessage = e.message.orEmpty()
    val withoutToken = if (!token.isNullOrEmpty()) {
        rawMessage.replace(token, SecretTokenValidator.REDACTED_MARKER)
    } else {
        rawMessage
    }
    val redactedMessage = tokenStore.redactSecrets(withoutToken)
    return if (redactedMessage != rawMessage) {
        IllegalArgumentException(redactedMessage.ifBlank { "Invalid Authorization header" })
    } else {
        e
    }
}
