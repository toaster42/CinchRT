package com.cinchrt.app.models

/**
 * Shared token validation (`[!..~]` printable non-whitespace ASCII) and common
 * HTTP header / credential pattern redaction helpers across Android and Desktop secret stores.
 */
object SecretTokenValidator {
    const val REDACTED_MARKER: String = "[REDACTED]"
    const val DEFAULT_INVALID_TOKEN_MESSAGE: String =
        "Token must contain only printable non-whitespace ASCII characters."

    val AUTHORIZATION_HEADER_REGEX: Regex =
        Regex("(?i)(Authorization\\s*:\\s*(?:Basic|Bearer)\\s+)\\S+")
    val BEARER_HEADER_REGEX: Regex =
        Regex("(?i)(Bearer\\s+)\\S+")
    val X_API_KEY_HEADER_REGEX: Regex =
        Regex("(?i)(X-API-Key\\s*:\\s*)\\S+")
    val X_SUBSCRIPTION_TOKEN_HEADER_REGEX: Regex =
        Regex("(?i)(X-Subscription-Token\\s*:\\s*)\\S+")
    val EMBEDDED_URL_CREDS_REGEX: Regex =
        Regex("(?i)(https?://)[^:\\s/@]+:[^@\\s/]+@")
    val HF_TOKEN_PATTERN_REGEX: Regex =
        Regex("hf_[A-Za-z0-9_-]{8,}")
    val GIT_PAT_PATTERN_REGEX: Regex =
        Regex("(?:github_pat_[A-Za-z0-9_]{6,}|gh[pousr]_[A-Za-z0-9_]{6,}|glpat-[A-Za-z0-9_-]{6,})")
    val KNOWN_TOKEN_PATTERN_REGEX: Regex =
        Regex("(?:github_pat_[A-Za-z0-9_]{6,}|gh[pousr]_[A-Za-z0-9_]{6,}|glpat-[A-Za-z0-9_-]{6,}|hf_[A-Za-z0-9_-]{6,})")

    /**
     * Trims [rawToken] and validates that every character is printable non-whitespace ASCII
     * (`\u0021`..`\u007e`). Returns `null` if blank after trimming, or throws
     * [IllegalArgumentException] with [invalidMessage] (never echoing [rawToken]) if invalid.
     */
    fun normalizeOrNull(
        rawToken: String,
        invalidMessage: String = DEFAULT_INVALID_TOKEN_MESSAGE,
    ): String? {
        val normalized = rawToken.trim()
        if (normalized.isEmpty()) return null
        require(isPrintableNonWhitespaceAscii(normalized)) { invalidMessage }
        return normalized
    }

    fun isPrintableNonWhitespaceAscii(value: String): Boolean =
        value.isNotEmpty() && value.all { it in '\u0021'..'\u007e' }

    fun redactLiteralSecrets(
        text: String,
        secrets: Iterable<String>,
    ): String {
        if (text.isEmpty()) return text
        var sanitized = text
        val ordered = secrets
            .asSequence()
            .filter { it.isNotBlank() }
            .distinct()
            .sortedByDescending { it.length }
        for (secret in ordered) {
            sanitized = sanitized.replace(secret, REDACTED_MARKER)
        }
        return sanitized
    }

    fun redactCommonPatterns(
        text: String,
        includeUrlCreds: Boolean = true,
        includeApiKeyHeaders: Boolean = true,
        includeKnownTokenPatterns: Boolean = true,
    ): String {
        if (text.isEmpty()) return text
        var sanitized = AUTHORIZATION_HEADER_REGEX.replace(text, "$1$REDACTED_MARKER")
        sanitized = BEARER_HEADER_REGEX.replace(sanitized, "$1$REDACTED_MARKER")
        if (includeApiKeyHeaders) {
            sanitized = X_API_KEY_HEADER_REGEX.replace(sanitized, "$1$REDACTED_MARKER")
            sanitized = X_SUBSCRIPTION_TOKEN_HEADER_REGEX.replace(sanitized, "$1$REDACTED_MARKER")
        }
        if (includeUrlCreds) {
            sanitized = EMBEDDED_URL_CREDS_REGEX.replace(sanitized) { match ->
                "${match.groupValues[1]}$REDACTED_MARKER@"
            }
        }
        if (includeKnownTokenPatterns) {
            sanitized = KNOWN_TOKEN_PATTERN_REGEX.replace(sanitized, REDACTED_MARKER)
        }
        return sanitized
    }

    fun redactSecrets(
        text: String,
        activeSecrets: Iterable<String> = emptyList(),
        includeUrlCreds: Boolean = true,
        includeApiKeyHeaders: Boolean = true,
        includeKnownTokenPatterns: Boolean = true,
    ): String {
        if (text.isEmpty()) return text
        val literalsRedacted = redactLiteralSecrets(text, activeSecrets)
        return redactCommonPatterns(
            text = literalsRedacted,
            includeUrlCreds = includeUrlCreds,
            includeApiKeyHeaders = includeApiKeyHeaders,
            includeKnownTokenPatterns = includeKnownTokenPatterns,
        )
    }

    fun maskSecret(secret: String?): String? {
        if (secret.isNullOrBlank()) return null
        return if (secret.length <= 8) {
            "••••••••"
        } else {
            "${secret.take(3)}••••••${secret.takeLast(4)}"
        }
    }
}
