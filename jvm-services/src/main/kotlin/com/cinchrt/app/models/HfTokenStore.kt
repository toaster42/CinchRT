package com.cinchrt.app.models

/**
 * Storage contract for an optional Hugging Face Personal Access Token (PAT)
 * plus log/error secret redaction.
 */
interface HfTokenStore {
    fun saveToken(token: String)
    fun getToken(): String?
    fun clearToken()
    fun hasToken(): Boolean
    fun redactSecrets(text: String): String
}
