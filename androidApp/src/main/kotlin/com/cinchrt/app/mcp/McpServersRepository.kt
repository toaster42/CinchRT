package com.cinchrt.app.mcp

import com.cinchrt.app.storage.AtomicJsonStore
import com.cinchrt.shared.mcp.McpDiscoveredTool
import com.cinchrt.shared.mcp.McpServerConfig
import com.cinchrt.shared.mcp.McpToolNaming
import com.cinchrt.shared.mcp.McpToolPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Local atomic JSON repository for configured MCP servers (`filesDir/mcp_servers.json`).
 *
 * Persists only non-secret configuration, cached tool schemas, and per-tool HITL/exposure
 * policies. Secret credentials live exclusively in `KeystoreToolSecretStore`.
 */
class McpServersRepository(
    filesDir: File,
    json: Json = AtomicJsonStore.DefaultJson,
) {
    private val storeFile = File(filesDir, FILE_NAME)
    private val jsonStore = AtomicJsonStore(
        targetFile = storeFile,
        serializer = ListSerializer(McpServerConfig.serializer()),
        json = json,
        defaultValue = { emptyList() },
    )
    private val mutex = Mutex()

    private val _servers = MutableStateFlow(normalizeOnLoad(jsonStore.readSnapshot()))
    val servers: StateFlow<List<McpServerConfig>> = _servers.asStateFlow()

    fun getById(serverId: String): McpServerConfig? =
        _servers.value.firstOrNull { it.id == serverId }

    suspend fun upsert(server: McpServerConfig): McpServerConfig {
        require(server.id.isNotBlank()) { "MCP server id must not be blank" }
        val normalized = server.copy(
            slug = McpToolNaming.sanitizeServerSlug(server.slug.ifBlank { server.name }),
        )
        return mutex.withLock {
            val updated = jsonStore.update { existing ->
                val cleanExisting = normalizeOnLoad(existing)
                if (cleanExisting.any { it.id == normalized.id }) {
                    cleanExisting.map { item -> if (item.id == normalized.id) normalized else item }
                } else {
                    cleanExisting + normalized
                }
            }
            _servers.value = updated
            normalized
        }
    }

    suspend fun remove(serverId: String): McpServerConfig? = mutex.withLock {
        var removed: McpServerConfig? = null
        val updated = jsonStore.update { existing ->
            val cleanExisting = normalizeOnLoad(existing)
            removed = cleanExisting.firstOrNull { it.id == serverId }
            cleanExisting.filterNot { it.id == serverId }
        }
        _servers.value = updated
        removed
    }

    suspend fun setServerEnabled(serverId: String, enabled: Boolean): McpServerConfig? =
        updateServer(serverId) { it.copy(enabled = enabled) }

    suspend fun setToolPolicy(
        serverId: String,
        remoteToolName: String,
        policy: McpToolPolicy,
    ): McpServerConfig? {
        require(remoteToolName.isNotBlank()) { "remoteToolName must not be blank" }
        return updateServer(serverId) { existing ->
            existing.copy(toolPolicies = existing.toolPolicies + (remoteToolName to policy))
        }
    }

    suspend fun updateSyncResult(
        serverId: String,
        tools: List<McpDiscoveredTool>,
        syncEpochMs: Long = System.currentTimeMillis(),
    ): McpServerConfig? = updateServer(serverId) { existing ->
        existing.copy(
            cachedTools = tools,
            lastSyncEpochMs = syncEpochMs,
            lastError = null,
        )
    }

    suspend fun updateSyncError(
        serverId: String,
        errorMessage: String?,
    ): McpServerConfig? = updateServer(serverId) { existing ->
        existing.copy(
            lastError = errorMessage?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    fun reload() {
        _servers.value = normalizeOnLoad(jsonStore.readSnapshot())
    }

    suspend fun clear() {
        mutex.withLock {
            jsonStore.write(emptyList())
            _servers.value = emptyList()
        }
    }

    private suspend fun updateServer(
        serverId: String,
        transform: (McpServerConfig) -> McpServerConfig,
    ): McpServerConfig? = mutex.withLock {
        var target: McpServerConfig? = null
        val updated = jsonStore.update { existing ->
            val cleanExisting = normalizeOnLoad(existing)
            cleanExisting.map { item ->
                if (item.id == serverId) {
                    transform(item).also { target = it }
                } else {
                    item
                }
            }
        }
        _servers.value = updated
        target
    }

    private fun normalizeOnLoad(servers: List<McpServerConfig>): List<McpServerConfig> =
        servers.distinctBy { it.id }

    companion object {
        const val FILE_NAME = "mcp_servers.json"
    }
}
