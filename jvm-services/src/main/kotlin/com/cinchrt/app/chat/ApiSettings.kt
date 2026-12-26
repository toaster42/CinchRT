package com.cinchrt.app.chat

import com.cinchrt.shared.chat.ApiConnection
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URI
import java.util.Base64
import java.util.UUID

interface ProtectedConnectionStore {
    fun read(): String?
    fun write(encoded: String?)
}

@Serializable
internal class SavedConnection(val root: String, val model: String, val revision: String, val key: String?) {
    fun descriptor() = ApiConnection(root, model, revision, key != null)
}

internal class ApiSettings(private val store: ProtectedConnectionStore) {
    @Synchronized
    fun read(): SavedConnection? = store.read()?.let { encoded ->
        val saved = Json.decodeFromString<SavedConnection>(Base64.getDecoder().decode(encoded).decodeToString())
        check(canonicalRoot(saved.root) == saved.root && saved.revision.isNotBlank())
        validate(saved.model, saved.key)
        saved
    }

    @Synchronized
    fun save(root: String, model: String, key: String?): ApiConnection {
        val canonical = canonicalRoot(root)
        val secret = if (key == null) read()?.takeIf { it.root == canonical }?.key else key.ifEmpty { null }
        validate(model, secret)
        val saved = SavedConnection(canonical, model.trim(), UUID.randomUUID().toString(), secret)
        store.write(Base64.getEncoder().encodeToString(Json.encodeToString(saved).encodeToByteArray()))
        return saved.descriptor()
    }

    @Synchronized
    fun forget() = store.write(null)

    private fun validate(model: String, key: String?) {
        require(model.isNotBlank() && model.none { it.isISOControl() })
        require(key == null || key.isNotEmpty() && key.all { it in '!'..'~' })
    }
}

private fun privateIpv4(host: String): Boolean {
    val octets = host.split('.').map { part ->
        val n = part.toIntOrNull() ?: return false
        if (n !in 0..255 || part != n.toString()) return false
        n
    }
    return octets.size == 4 && (octets[0] == 10 ||
        octets[0] == 172 && octets[1] in 16..31 ||
        octets[0] == 192 && octets[1] == 168)
}

fun isPrivateLanRoot(root: String): Boolean =
    root.startsWith("http://") && canonicalRoot(root) == root && privateIpv4(root.toHttpUrl().host)

internal fun canonicalRoot(raw: String): String {
    require(raw.none { it.isWhitespace() || it.isISOControl() || it == '\\' || it == '?' || it == '#' })
    val uri = try { URI(raw) } catch (_: Exception) { throw IllegalArgumentException() }
    val host = requireNotNull(uri.host)
    require(uri.rawUserInfo == null && uri.rawAuthority == host + if (uri.port == -1) "" else ":${uri.port}")
    require(uri.port == -1 || uri.port in 1..65535)
    val url = raw.toHttpUrl()
    require(url.isHttps || host.lowercase() in setOf("localhost", "127.0.0.1", "[::1]") || privateIpv4(host))
    require(uri.path.split('/').none { it == "." || it == ".." })
    require(!uri.path.trimEnd('/').endsWith("/chat/completions", ignoreCase = true))
    return url.toString().trimEnd('/') + "/"
}
