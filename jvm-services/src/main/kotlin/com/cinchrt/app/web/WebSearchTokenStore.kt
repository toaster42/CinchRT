package com.cinchrt.app.web

/**
 * Storage contract for an optional Brave Search API key plus log/error secret redaction.
 */
interface WebSearchTokenStore {
    fun saveToken(token: String)
    fun getToken(): String?
    fun clearToken()
    fun hasToken(): Boolean
    fun redactSecrets(text: String): String
}
