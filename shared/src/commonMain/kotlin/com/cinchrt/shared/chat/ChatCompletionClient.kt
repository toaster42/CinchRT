package com.cinchrt.shared.chat

import kotlinx.coroutines.flow.Flow

data class ApiConnection(val baseUrl: String, val model: String, val revision: String, val hasKey: Boolean)
data class ApiMessage(val role: ChatRole, val content: String)

enum class ApiFailure(val explanation: String) {
    AUTH("Check the API key and access to this model."),
    MISSING("Check the API base URL and model ID."),
    RATE("Rate limit reached. Wait before sending again."),
    SERVER("Server unavailable. Check the service before sending again."),
    TLS("Check the server certificate and HTTPS address."),
    NETWORK("Check the address, network and local network permissions."),
    TIMEOUT("Request timed out. Check the server before sending again."),
    SIZE("Conversation exceeds 1 MiB. Clear Chat or shorten your message."),
    LIMIT("Response limit reached. Ask for a shorter answer."),
    PROTOCOL("Incomplete or unsupported stream. Check Chat Completions compatibility."),
    SETTINGS("Reconfigure API settings and confirm the destination again."),
}

sealed interface ApiEvent {
    data class Text(val delta: String) : ApiEvent
    data class Failed(val reason: ApiFailure) : ApiEvent
    data object Complete : ApiEvent
}

interface ChatCompletionClient {
    fun connection(): ApiConnection?
    /** null keeps an existing key at the same root. Empty explicitly clears it. */
    fun save(root: String, model: String, key: String?): ApiConnection
    fun forget()
    fun stream(connection: ApiConnection, messages: List<ApiMessage>): Flow<ApiEvent>
}
