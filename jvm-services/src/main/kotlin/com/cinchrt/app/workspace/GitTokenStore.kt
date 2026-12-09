package com.cinchrt.app.workspace

/**
 * Storage contract for an optional Git HTTPS Personal Access Token (PAT)
 * plus log/error secret redaction.
 */
interface GitTokenStore {
    fun saveToken(token: String)
    fun getToken(): String?
    fun clearToken()
    fun hasToken(): Boolean
    fun redactSecrets(text: String): String
}
