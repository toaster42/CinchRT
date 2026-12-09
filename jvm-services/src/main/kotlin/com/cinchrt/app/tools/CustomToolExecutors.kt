package com.cinchrt.app.tools

import com.cinchrt.app.models.SecretTokenValidator
import com.cinchrt.app.web.DEFAULT_WEB_MAX_RAW_BYTES
import com.cinchrt.app.web.OkHttpWebPageFetcher
import com.cinchrt.app.web.readBoundedBodyText
import com.cinchrt.shared.customtools.CustomHttpMethod
import com.cinchrt.shared.customtools.CustomShellExecutor
import com.cinchrt.shared.customtools.CustomToolBackend
import com.cinchrt.shared.customtools.CustomToolDefinition
import com.cinchrt.shared.customtools.CustomToolErrorCodes
import com.cinchrt.shared.customtools.CustomToolExecutionException
import com.cinchrt.shared.customtools.CustomWebhookExecutor
import com.cinchrt.shared.customtools.CustomWebhookResponse
import com.cinchrt.shared.customtools.HttpsWebhookRequestRenderer
import com.cinchrt.shared.customtools.RenderedShellCommand
import com.cinchrt.shared.customtools.RenderedWebhookRequest
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.tools.RunCommandTool
import com.cinchrt.shared.web.UrlSafetyValidator
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/**
 * Executes pre-rendered, POSIX-single-quoted [CustomToolBackend.TermuxShell] commands inside
 * the active Termux workspace directory via [CommandExecutor], redacting secrets from outputs
 * and error messages.
 */
class TermuxCustomShellExecutor(
    private val commandExecutor: CommandExecutor,
    private val termuxDirProvider: () -> String?,
    private val shellExecutablePath: String = RunCommandTool.DEFAULT_SHELL_EXECUTABLE,
    private val secretRedactor: (String) -> String = { it },
) : CustomShellExecutor {

    override suspend fun execute(
        tool: CustomToolDefinition,
        backend: CustomToolBackend.TermuxShell,
        rendered: RenderedShellCommand,
    ): Result<CommandExecutionResult> {
        val baseTermuxDir = termuxDirProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Result.failure(
                CustomToolExecutionException(
                    errorCode = CustomToolErrorCodes.TERMUX_WORKSPACE_REQUIRED,
                    message = "Active Termux workspace directory is required to run custom tool '${tool.name}'.",
                ),
            )

        val normalizedSubdir = WorkspacePathConfiner
            .normalizeRelativePath(rendered.workingDir, allowRoot = true)
            .getOrElse { err ->
                return Result.failure(
                    CustomToolExecutionException(
                        errorCode = CustomToolErrorCodes.INVALID_ARGUMENTS,
                        message = secretRedactor(err.message ?: "Invalid workingDir for custom tool '${tool.name}'"),
                        cause = err,
                    ),
                )
            }

        val trimmedBase = if (baseTermuxDir.length > 1) baseTermuxDir.trimEnd('/') else baseTermuxDir
        val effectiveWorkingDir = when {
            normalizedSubdir.isEmpty() -> trimmedBase
            trimmedBase == "/" -> "/$normalizedSubdir"
            else -> "$trimmedBase/$normalizedSubdir"
        }

        val request = CommandRequest(
            executablePath = shellExecutablePath,
            arguments = listOf("-c", rendered.shellCommand),
            workingDir = effectiveWorkingDir,
            background = true,
            timeoutMs = rendered.timeoutMs,
            label = "Custom tool ${tool.name}",
        )

        val execResult = try {
            commandExecutor.execute(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val safeMessage = secretRedactor(
                e.message?.takeIf { it.isNotBlank() } ?: "Custom Termux tool '${tool.name}' failed",
            )
            return Result.failure(
                CustomToolExecutionException(
                    errorCode = CustomToolErrorCodes.COMMAND_FAILED,
                    message = safeMessage,
                    cause = e,
                ),
            )
        }

        return Result.success(
            execResult.copy(
                stdout = secretRedactor(execResult.stdout),
                stderr = secretRedactor(execResult.stderr),
                internalErrorMessage = execResult.internalErrorMessage?.let(secretRedactor),
            ),
        )
    }
}

/**
 * SSRF-hardened [CustomWebhookExecutor] backed by [OkHttpClient] and [ToolSecretStore].
 *
 * Enforces HTTPS-only requests, disables redirects (`followRedirects = false`), verifies resolved
 * DNS addresses against private/loopback/link-local/CGNAT/ULA ranges, injects optional stored
 * credentials without persistence, caps response bodies at 512 KB, truncates safely to
 * `rendered.maxResponseChars`, and redacts secrets from all responses and errors.
 */
class OkHttpCustomWebhookExecutor internal constructor(
    private val secretStore: ToolSecretStore,
    baseClient: OkHttpClient = defaultBaseClient(),
    private val dns: Dns = Dns.SYSTEM,
    private val testLoopbackServerPort: Int? = null,
    private val maxRawBytes: Int = DEFAULT_WEB_MAX_RAW_BYTES,
) : CustomWebhookExecutor {

    @JvmOverloads
    constructor(
        secretStore: ToolSecretStore,
        baseClient: OkHttpClient = defaultBaseClient(),
    ) : this(
        secretStore = secretStore,
        baseClient = baseClient,
        dns = Dns.SYSTEM,
        testLoopbackServerPort = null,
        maxRawBytes = DEFAULT_WEB_MAX_RAW_BYTES,
    )

    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .dns(SsrfSafeDns(delegate = dns, allowTestLoopbackHost = testLoopbackServerPort != null))
        .build()

    override suspend fun execute(
        tool: CustomToolDefinition,
        backend: CustomToolBackend.HttpsWebhook,
        rendered: RenderedWebhookRequest,
    ): Result<CustomWebhookResponse> = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()

        val authHeaderName = backend.authHeaderName?.trim()?.takeIf { it.isNotEmpty() }
        val authSecret = if (authHeaderName != null) {
            runCatching { secretStore.getSecret(ToolSecretIds.customTool(tool.id)) }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
        } else {
            null
        }

        val validatedUrl = validateRequestUrl(rendered.url).getOrElse { err ->
            return@withContext Result.failure(
                CustomToolExecutionException(
                    errorCode = CustomToolErrorCodes.UNSAFE_URL,
                    message = redact(
                        err.message?.takeIf { it.isNotBlank() } ?: "Unsafe webhook URL",
                        authSecret,
                    ),
                    cause = err,
                ),
            )
        }

        val request = try {
            buildOkHttpRequest(
                validatedUrl = validatedUrl,
                rendered = rendered,
                authHeaderName = authHeaderName,
                authHeaderPrefix = backend.authHeaderPrefix,
                authSecret = authSecret,
            )
        } catch (e: IllegalArgumentException) {
            return@withContext Result.failure(
                CustomToolExecutionException(
                    errorCode = CustomToolErrorCodes.INVALID_ARGUMENTS,
                    message = redact(
                        e.message?.takeIf { it.isNotBlank() } ?: "Invalid custom webhook HTTP request",
                        authSecret,
                    ),
                    cause = e,
                ),
            )
        }

        val timeoutSec = rendered.timeoutSec.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS).toLong()
        val requestClient = client.newBuilder()
            .connectTimeout(timeoutSec, TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .writeTimeout(timeoutSec, TimeUnit.SECONDS)
            .build()

        val call = requestClient.newCall(request)
        var response: Response? = null
        try {
            currentCoroutineContext().ensureActive()
            response = awaitCallResponse(call)
            currentCoroutineContext().ensureActive()
            readWebhookResponseOnIo(
                call = call,
                response = response,
                rendered = rendered,
                authSecret = authSecret,
            )
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // Covers IOException, IllegalArgumentException (e.g., header validation), and transport failures.
            Result.failure(
                CustomToolExecutionException(
                    errorCode = CustomToolErrorCodes.WEBHOOK_FAILED,
                    message = redact(
                        e.message?.takeIf { it.isNotBlank() } ?: "Custom webhook request failed",
                        authSecret,
                    ),
                    cause = e,
                ),
            )
        } finally {
            runCatching { response?.close() }
        }
    }

    private suspend fun awaitCallResponse(call: Call): Response =
        suspendCancellableCoroutine { cont ->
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
                        cont.resume(response) { _, value, _ ->
                            runCatching { value.close() }
                            call.cancel()
                        }
                    }
                },
            )
        }

    private suspend fun readWebhookResponseOnIo(
        call: Call,
        response: Response,
        rendered: RenderedWebhookRequest,
        authSecret: String?,
    ): Result<CustomWebhookResponse> = coroutineScope {
        val ioScope = this
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                call.cancel()
            }
            ioScope.launch(Dispatchers.IO) {
                try {
                    val result = processWebhookResponse(
                        response = response,
                        rendered = rendered,
                        authSecret = authSecret,
                    )
                    if (cont.isActive) {
                        cont.resume(result) { _, _, _ ->
                            call.cancel()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                } catch (t: Throwable) {
                    if (cont.isActive) {
                        cont.resumeWithException(t)
                    } else {
                        throw t
                    }
                } finally {
                    runCatching { response.close() }
                }
            }
        }
    }

    private fun processWebhookResponse(
        response: Response,
        rendered: RenderedWebhookRequest,
        authSecret: String?,
    ): Result<CustomWebhookResponse> {
        if (response.code in REDIRECT_STATUS_MIN..REDIRECT_STATUS_MAX) {
            return Result.failure(
                CustomToolExecutionException(
                    errorCode = CustomToolErrorCodes.UNSAFE_URL,
                    message = "Custom webhook rejected HTTP ${response.code} redirect without following",
                ),
            )
        }

        val body = response.body
            ?: return Result.success(
                CustomWebhookResponse(
                    statusCode = response.code,
                    body = "",
                    truncated = false,
                ),
            )

        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        val contentLength = body.contentLength()
        val rawBody = readBoundedBodyText(body, maxRawBytes, charset)
        val redactedBody = redact(rawBody, authSecret)
        val maxChars = rendered.maxResponseChars.coerceIn(
            HttpsWebhookRequestRenderer.MIN_RESPONSE_CHARS,
            HttpsWebhookRequestRenderer.MAX_RESPONSE_CHARS,
        )
        val truncatedByBytes = contentLength > maxRawBytes.toLong()
        val truncatedByChars = redactedBody.length > maxChars
        val finalBody = if (truncatedByChars) redactedBody.take(maxChars) else redactedBody

        return Result.success(
            CustomWebhookResponse(
                statusCode = response.code,
                body = finalBody,
                truncated = truncatedByBytes || truncatedByChars,
            ),
        )
    }

    private fun buildOkHttpRequest(
        validatedUrl: String,
        rendered: RenderedWebhookRequest,
        authHeaderName: String?,
        authHeaderPrefix: String,
        authSecret: String?,
    ): Request {
        val builder = Request.Builder()
            .url(validatedUrl)
            .header("User-Agent", USER_AGENT)

        for ((headerName, headerValue) in rendered.headers) {
            builder.header(headerName, headerValue)
        }

        if (authHeaderName != null && authSecret != null) {
            builder.header(authHeaderName, "$authHeaderPrefix$authSecret")
        }

        val bodyText = rendered.bodyJson
        when (rendered.method) {
            CustomHttpMethod.GET -> builder.get()
            CustomHttpMethod.POST -> {
                val requestBody = bodyText?.toRequestBody(JSON_MEDIA_TYPE)
                    ?: ByteArray(0).toRequestBody(null)
                builder.post(requestBody)
            }
            CustomHttpMethod.PUT -> {
                val requestBody = bodyText?.toRequestBody(JSON_MEDIA_TYPE)
                    ?: ByteArray(0).toRequestBody(null)
                builder.put(requestBody)
            }
            CustomHttpMethod.DELETE -> {
                if (bodyText != null) {
                    builder.delete(bodyText.toRequestBody(JSON_MEDIA_TYPE))
                } else {
                    builder.delete()
                }
            }
        }

        return builder.build()
    }

    private fun validateRequestUrl(rawUrl: String): Result<String> {
        val port = testLoopbackServerPort
        if (port != null) {
            val testLoopbackUrl = parsePermittedTestLoopbackUrl(rawUrl, port)
            if (testLoopbackUrl != null) {
                return Result.success(testLoopbackUrl)
            }
        }
        return UrlSafetyValidator.validateHttpsUrl(rawUrl).map { it.normalizedUrl }
    }

    private fun parsePermittedTestLoopbackUrl(rawUrl: String, testPort: Int): String? {
        if (rawUrl.any { it == '\u0000' || it.code < 0x20 || it.code == 0x7F }) return null
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() } || trimmed.contains('\\')) {
            return null
        }
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps) return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (!parsed.host.equals("localhost", ignoreCase = true)) return null
        if (parsed.port != testPort) return null
        return parsed.toString()
    }

    private fun redact(text: String, transientSecret: String?): String {
        var sanitized = secretStore.redactSecrets(text)
        if (!transientSecret.isNullOrEmpty()) {
            sanitized = sanitized.replace(transientSecret, SecretTokenValidator.REDACTED_MARKER)
        }
        return sanitized
    }

    private class SsrfSafeDns(
        private val delegate: Dns,
        private val allowTestLoopbackHost: Boolean,
    ) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = delegate.lookup(hostname)
            if (resolved.isEmpty()) {
                throw UnknownHostException("No addresses resolved for $hostname")
            }
            val allowLoopbackForTest = allowTestLoopbackHost && hostname.equals("localhost", ignoreCase = true)
            for (address in resolved) {
                if (allowLoopbackForTest && address.isLoopbackAddress) {
                    continue
                }
                if (!OkHttpWebPageFetcher.isPublicUnicastAddress(address)) {
                    throw UnknownHostException(
                        "Blocked non-public IP address resolved for host '$hostname'",
                    )
                }
            }
            return resolved
        }
    }

    companion object {
        private const val MIN_TIMEOUT_SECONDS = 1
        private const val MAX_TIMEOUT_SECONDS = 120
        private const val DEFAULT_TIMEOUT_SECONDS = 20L
        private const val REDIRECT_STATUS_MIN = 300
        private const val REDIRECT_STATUS_MAX = 399
        private const val USER_AGENT = "CinchRT/1.0 (Android)"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultBaseClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
