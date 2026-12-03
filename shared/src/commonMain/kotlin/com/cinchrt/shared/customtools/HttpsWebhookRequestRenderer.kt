package com.cinchrt.shared.customtools

import com.cinchrt.shared.web.UrlSafetyValidator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/**
 * Validates and renders [CustomToolBackend.HttpsWebhook] definitions with strict static-host
 * SSRF validation, RFC 3986 percent-encoding of URL placeholders, HTTP header injection defense,
 * and JSON-structure-preserving body template rendering.
 */
object HttpsWebhookRequestRenderer {
    const val MIN_TIMEOUT_SEC: Int = 1
    const val MAX_TIMEOUT_SEC: Int = 300
    const val MIN_RESPONSE_CHARS: Int = 1
    const val MAX_RESPONSE_CHARS: Int = 524_288

    private val placeholderRegex = Regex("\\{\\{([^{}]*)\\}\\}")
    private val hexDigits = "0123456789ABCDEF".toCharArray()

    /**
     * Percent-encodes [value] according to RFC 3986 unreserved characters (`[A-Za-z0-9._~-]`),
     * encoding all other UTF-8 bytes as `%XX`.
     */
    fun urlPercentEncode(value: String): String {
        val bytes = value.encodeToByteArray()
        val sb = StringBuilder(bytes.size * 3)
        for (byte in bytes) {
            val b = byte.toInt() and 0xFF
            val ch = b.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '.' || ch == '_' || ch == '~'
            ) {
                sb.append(ch)
            } else {
                sb.append('%')
                sb.append(hexDigits[(b ushr 4) and 0x0F])
                sb.append(hexDigits[b and 0x0F])
            }
        }
        return sb.toString()
    }

    /**
     * Validates [backend] statically against [parameters] before runtime arguments are supplied.
     */
    fun validateBackend(
        parameters: List<CustomToolParameter>,
        backend: CustomToolBackend.HttpsWebhook
    ): Result<Unit> = runCatching {
        val declaredParams = parameters.map { it.name }.toSet()
        validateUrlTemplateStatic(backend.urlTemplate, declaredParams)
        validateStaticHeaders(backend)
        require(backend.timeoutSec in MIN_TIMEOUT_SEC..MAX_TIMEOUT_SEC) {
            "timeoutSec must be in $MIN_TIMEOUT_SEC..$MAX_TIMEOUT_SEC (got ${backend.timeoutSec})"
        }
        require(backend.maxResponseChars in MIN_RESPONSE_CHARS..MAX_RESPONSE_CHARS) {
            "maxResponseChars must be in $MIN_RESPONSE_CHARS..$MAX_RESPONSE_CHARS (got ${backend.maxResponseChars})"
        }
        val bodyTemplate = backend.bodyTemplateJson?.takeIf { it.isNotBlank() }
        if (bodyTemplate != null) {
            validateBodyTemplateStatic(bodyTemplate, declaredParams)
        }
    }

    /**
     * Renders [backend] using [validatedArgs] into a safe [RenderedWebhookRequest].
     *
     * Throws [CustomToolExecutionException] with [CustomToolErrorCodes.UNSAFE_URL] when URL
     * safety validation fails, or [CustomToolErrorCodes.INVALID_ARGUMENTS] when template
     * substitution or JSON body validation fails.
     */
    fun render(
        parameters: List<CustomToolParameter>,
        backend: CustomToolBackend.HttpsWebhook,
        validatedArgs: Map<String, JsonPrimitive>
    ): Result<RenderedWebhookRequest> = runCatching {
        val declaredParams = parameters.map { it.name }.toSet()

        validateUrlTemplateStatic(backend.urlTemplate, declaredParams)

        validateStaticHeaders(backend)
        require(backend.timeoutSec in MIN_TIMEOUT_SEC..MAX_TIMEOUT_SEC) {
            "timeoutSec must be in $MIN_TIMEOUT_SEC..$MAX_TIMEOUT_SEC (got ${backend.timeoutSec})"
        }
        require(backend.maxResponseChars in MIN_RESPONSE_CHARS..MAX_RESPONSE_CHARS) {
            "maxResponseChars must be in $MIN_RESPONSE_CHARS..$MAX_RESPONSE_CHARS (got ${backend.maxResponseChars})"
        }

        val renderedUrl = renderAndValidateUrl(backend.urlTemplate, validatedArgs)
        val bodyTemplate = backend.bodyTemplateJson?.takeIf { it.isNotBlank() }
        val renderedBody = if (bodyTemplate != null) {
            renderAndValidateBodyJson(bodyTemplate, validatedArgs)
        } else {
            null
        }

        RenderedWebhookRequest(
            url = renderedUrl,
            method = backend.method,
            headers = LinkedHashMap(backend.headers),
            bodyJson = renderedBody,
            timeoutSec = backend.timeoutSec,
            maxResponseChars = backend.maxResponseChars
        )
    }

    private fun validateUrlTemplateStatic(
        urlTemplate: String,
        declaredParams: Set<String>
    ) {
        if (hasControlChars(urlTemplate)) {
            throw CustomToolExecutionException(
                errorCode = CustomToolErrorCodes.UNSAFE_URL,
                message = "Webhook URL template must not contain NUL or control characters"
            )
        }

        val trimmed = urlTemplate.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) {
            throw CustomToolExecutionException(
                errorCode = CustomToolErrorCodes.UNSAFE_URL,
                message = "Webhook URL template must not be blank or contain whitespace"
            )
        }
        if (!trimmed.startsWith("https://", ignoreCase = true)) {
            throw CustomToolExecutionException(
                errorCode = CustomToolErrorCodes.UNSAFE_URL,
                message = "Webhook URL template must use https://"
            )
        }

        val scheme = trimmed.substring(0, 8)
        if ("{{" in scheme || "}}" in scheme || "{" in scheme || "}" in scheme) {
            throw CustomToolExecutionException(
                errorCode = CustomToolErrorCodes.UNSAFE_URL,
                message = "Template placeholders are not allowed in URL scheme"
            )
        }

        val afterScheme = trimmed.substring(8)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = if (authorityEnd == -1) afterScheme else afterScheme.substring(0, authorityEnd)
        val suffix = if (authorityEnd == -1) "" else afterScheme.substring(authorityEnd)

        if ("{{" in authority || "}}" in authority || "{" in authority || "}" in authority) {
            throw CustomToolExecutionException(
                errorCode = CustomToolErrorCodes.UNSAFE_URL,
                message = "Template placeholders are not allowed in URL authority or host"
            )
        }

        validatePlaceholders(suffix, declaredParams, "urlTemplate")

        val staticProbeUrl = "https://$authority" + placeholderRegex.replace(suffix, "x")
        UrlSafetyValidator.validateHttpsUrl(staticProbeUrl).getOrElse { err ->
            throw CustomToolExecutionException(
                errorCode = CustomToolErrorCodes.UNSAFE_URL,
                message = err.message ?: "Unsafe webhook URL",
                cause = err
            )
        }
    }

    private fun renderAndValidateUrl(
        urlTemplate: String,
        validatedArgs: Map<String, JsonPrimitive>
    ): String {
        val trimmed = urlTemplate.trim()
        val afterScheme = trimmed.substring(8)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = if (authorityEnd == -1) afterScheme else afterScheme.substring(0, authorityEnd)
        val suffix = if (authorityEnd == -1) "" else afterScheme.substring(authorityEnd)

        val renderedSuffix = placeholderRegex.replace(suffix) { match ->
            val paramName = match.groupValues[1]
            val primitive = validatedArgs[paramName]
                ?: throw CustomToolExecutionException(
                    errorCode = CustomToolErrorCodes.INVALID_ARGUMENTS,
                    message = "Unresolved template placeholder '{{$paramName}}' in urlTemplate"
                )
            urlPercentEncode(primitive.content)
        }

        val candidateUrl = "https://$authority$renderedSuffix"
        return UrlSafetyValidator.validateHttpsUrl(candidateUrl).getOrElse { err ->
            throw CustomToolExecutionException(
                errorCode = CustomToolErrorCodes.UNSAFE_URL,
                message = err.message ?: "Rendered webhook URL failed safety validation",
                cause = err
            )
        }.normalizedUrl
    }

    private fun validateStaticHeaders(backend: CustomToolBackend.HttpsWebhook) {
        for ((name, value) in backend.headers) {
            validateHeaderName(name)
            validateHeaderValue(name, value)
        }
        val authHeaderName = backend.authHeaderName
        if (authHeaderName != null) {
            validateHeaderName(authHeaderName)
            validateHeaderValue("authHeaderPrefix", backend.authHeaderPrefix)
        }
    }

    private fun validateHeaderName(name: String) {
        require(name.isNotBlank()) {
            "HTTP header name must not be blank"
        }
        for (ch in name) {
            require(ch != '\u0000' && ch.code > 0x20 && ch.code != 0x7F && ch != ':') {
                "HTTP header name '$name' contains invalid character"
            }
        }
    }

    private fun validateHeaderValue(name: String, value: String) {
        for (ch in value) {
            require(ch != '\u0000' && ch != '\r' && ch != '\n' && (ch.code >= 0x20 || ch == '\t') && ch.code != 0x7F) {
                "HTTP header '$name' value contains disallowed control or newline characters"
            }
        }
    }

    private fun validateBodyTemplateStatic(
        bodyTemplateJson: String,
        declaredParams: Set<String>
    ) {
        require('\u0000' !in bodyTemplateJson) {
            "bodyTemplateJson must not contain NUL bytes"
        }

        val probeJson = transformJsonTemplate(bodyTemplateJson) { paramName, inString ->
            require(paramName in declaredParams) {
                "Unknown template placeholder '{{$paramName}}' in bodyTemplateJson"
            }
            if (inString) "x" else "0"
        }

        runCatching { Json.parseToJsonElement(probeJson) }.getOrElse { err ->
            throw IllegalArgumentException(
                "bodyTemplateJson is not valid JSON: ${err.message}",
                err
            )
        }
    }

    private fun renderAndValidateBodyJson(
        bodyTemplateJson: String,
        validatedArgs: Map<String, JsonPrimitive>
    ): String {
        val renderedJson = transformJsonTemplate(bodyTemplateJson) { paramName, inString ->
            val primitive = validatedArgs[paramName]
                ?: throw IllegalArgumentException(
                    "Unresolved template placeholder '{{$paramName}}' in bodyTemplateJson"
                )
            if (inString) {
                val encodedString = Json.encodeToString(
                    JsonPrimitive.serializer(),
                    JsonPrimitive(primitive.content)
                )
                encodedString.substring(1, encodedString.length - 1)
            } else {
                Json.encodeToString(JsonPrimitive.serializer(), primitive)
            }
        }

        runCatching { Json.parseToJsonElement(renderedJson) }.getOrElse { err ->
            throw IllegalArgumentException(
                "Rendered JSON body is invalid: ${err.message}",
                err
            )
        }
        return renderedJson
    }

    private fun transformJsonTemplate(
        template: String,
        resolvePlaceholder: (paramName: String, inString: Boolean) -> String
    ): String {
        val sb = StringBuilder(template.length + 16)
        var inString = false
        var escaped = false
        var i = 0
        while (i < template.length) {
            val ch = template[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                    sb.append(ch)
                    i++
                } else if (ch == '\\') {
                    escaped = true
                    sb.append(ch)
                    i++
                } else if (ch == '"') {
                    inString = false
                    sb.append(ch)
                    i++
                } else if (template.startsWith("{{", i)) {
                    val closeIdx = template.indexOf("}}", i + 2)
                    require(closeIdx != -1) {
                        "Unclosed '{{' template placeholder in bodyTemplateJson"
                    }
                    val paramName = template.substring(i + 2, closeIdx)
                    require(CustomToolParameterValidator.isValidParameterName(paramName)) {
                        "Invalid template placeholder '{{$paramName}}' in bodyTemplateJson"
                    }
                    sb.append(resolvePlaceholder(paramName, true))
                    i = closeIdx + 2
                } else {
                    sb.append(ch)
                    i++
                }
            } else {
                if (ch == '"') {
                    inString = true
                    sb.append(ch)
                    i++
                } else if (template.startsWith("{{", i)) {
                    val closeIdx = template.indexOf("}}", i + 2)
                    require(closeIdx != -1) {
                        "Unclosed '{{' template placeholder in bodyTemplateJson"
                    }
                    val paramName = template.substring(i + 2, closeIdx)
                    require(CustomToolParameterValidator.isValidParameterName(paramName)) {
                        "Invalid template placeholder '{{$paramName}}' in bodyTemplateJson"
                    }
                    sb.append(resolvePlaceholder(paramName, false))
                    i = closeIdx + 2
                } else {
                    require(!template.startsWith("}}", i)) {
                        "Unmatched '}}' in bodyTemplateJson"
                    }
                    sb.append(ch)
                    i++
                }
            }
        }
        return sb.toString()
    }

    private fun validatePlaceholders(
        template: String,
        declaredParams: Set<String>,
        contextLabel: String
    ) {
        var cursor = 0
        for (match in placeholderRegex.findAll(template)) {
            val between = template.substring(cursor, match.range.first)
            require("{{" !in between && "}}" !in between) {
                "Malformed template placeholder braces in $contextLabel"
            }
            val paramName = match.groupValues[1]
            require(paramName in declaredParams) {
                "Unknown template placeholder '{{$paramName}}' in $contextLabel"
            }
            cursor = match.range.last + 1
        }
        val tail = template.substring(cursor)
        require("{{" !in tail && "}}" !in tail) {
            "Malformed template placeholder braces in $contextLabel"
        }
    }

    private fun hasControlChars(value: String): Boolean =
        value.any { ch -> ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F }
}
