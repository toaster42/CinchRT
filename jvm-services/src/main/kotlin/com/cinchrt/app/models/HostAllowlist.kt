package com.cinchrt.app.models

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * Host allowlist restricting Hugging Face bearer token transmission exclusively to
 * HTTPS Hugging Face domains (`huggingface.co`, `hf.co`, and `*.huggingface.co`).
 */
object HostAllowlist {
    private const val HF_PRIMARY_HOST = "huggingface.co"
    private const val HF_SHORT_HOST = "hf.co"
    private const val HF_SUBDOMAIN_SUFFIX = ".huggingface.co"

    fun isAllowlistedHost(url: HttpUrl): Boolean {
        if (!url.isHttps) return false
        val host = url.host.lowercase(Locale.ROOT)
        return host == HF_PRIMARY_HOST ||
            host == HF_SHORT_HOST ||
            (host.length > HF_SUBDOMAIN_SUFFIX.length && host.endsWith(HF_SUBDOMAIN_SUFFIX))
    }

    fun isAllowlistedHost(url: String): Boolean =
        url.toHttpUrlOrNull()?.let(::isAllowlistedHost) ?: false
}
