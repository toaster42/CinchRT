package com.cinchrt.app.tools

import com.cinchrt.app.storage.AtomicJsonStore
import com.cinchrt.shared.customtools.CustomToolDefinition
import com.cinchrt.shared.customtools.CustomToolNaming
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * Serializable snapshot of user-defined [CustomToolDefinition] entries persisted without secrets.
 */
@Serializable
data class CustomToolsStateSnapshot(
    val tools: List<CustomToolDefinition> = emptyList(),
)

/**
 * Local atomic JSON repository for user-defined Custom Tools (`filesDir/custom_tools.json`).
 *
 * Secret credentials are never persisted here; they live exclusively in [KeystoreToolSecretStore].
 */
class CustomToolsRepository(
    filesDir: File,
    json: Json = AtomicJsonStore.DefaultJson,
) {
    private val storeFile = File(filesDir, FILE_NAME)
    private val jsonStore = AtomicJsonStore(
        targetFile = storeFile,
        serializer = CustomToolsStateSnapshot.serializer(),
        json = json,
        defaultValue = { CustomToolsStateSnapshot() },
    )
    private val mutex = Mutex()

    private val _tools = MutableStateFlow<List<CustomToolDefinition>>(emptyList())
    val tools: StateFlow<List<CustomToolDefinition>> = _tools.asStateFlow()

    init {
        applySnapshot(normalizeOnLoad(jsonStore.readSnapshot()))
    }

    fun getById(toolId: String): CustomToolDefinition? =
        _tools.value.firstOrNull { it.id == toolId }

    suspend fun upsert(definition: CustomToolDefinition) {
        val resolved = assignIdIfBlank(definition)
        mutex.withLock {
            val updated = jsonStore.update { existing ->
                val normalized = normalizeOnLoad(existing)
                val index = normalized.tools.indexOfFirst { it.id == resolved.id }
                val nextTools = if (index >= 0) {
                    normalized.tools.toMutableList().apply { set(index, resolved) }
                } else {
                    normalized.tools + resolved
                }
                CustomToolsStateSnapshot(tools = nextTools)
            }
            applySnapshot(updated)
        }
    }

    suspend fun remove(toolId: String): CustomToolDefinition? = mutex.withLock {
        var removed: CustomToolDefinition? = null
        val updated = jsonStore.update { existing ->
            val normalized = normalizeOnLoad(existing)
            removed = normalized.tools.firstOrNull { it.id == toolId }
            CustomToolsStateSnapshot(
                tools = normalized.tools.filterNot { it.id == toolId },
            )
        }
        applySnapshot(updated)
        removed
    }

    suspend fun setEnabled(toolId: String, enabled: Boolean) {
        mutex.withLock {
            val updated = jsonStore.update { existing ->
                val normalized = normalizeOnLoad(existing)
                if (normalized.tools.none { it.id == toolId }) {
                    normalized
                } else {
                    CustomToolsStateSnapshot(
                        tools = normalized.tools.map { tool ->
                            if (tool.id == toolId) tool.copy(enabled = enabled) else tool
                        },
                    )
                }
            }
            applySnapshot(updated)
        }
    }

    suspend fun setTrustedReadOnly(toolId: String, trusted: Boolean) {
        mutex.withLock {
            val updated = jsonStore.update { existing ->
                val normalized = normalizeOnLoad(existing)
                if (normalized.tools.none { it.id == toolId }) {
                    normalized
                } else {
                    CustomToolsStateSnapshot(
                        tools = normalized.tools.map { tool ->
                            if (tool.id == toolId) tool.copy(trustedReadOnly = trusted) else tool
                        },
                    )
                }
            }
            applySnapshot(updated)
        }
    }

    suspend fun importTools(definitions: List<CustomToolDefinition>) {
        if (definitions.isEmpty()) return
        mutex.withLock {
            val updated = jsonStore.update { existing ->
                val normalized = normalizeOnLoad(existing)
                val nextTools = normalized.tools.toMutableList()
                for (rawDefinition in definitions) {
                    val sanitized = assignIdIfBlank(rawDefinition).copy(trustedReadOnly = false)
                    val existingIdx = nextTools.indexOfFirst { it.id == sanitized.id }
                    if (existingIdx >= 0) {
                        nextTools[existingIdx] = sanitized
                    } else {
                        nextTools.add(sanitized)
                    }
                }
                CustomToolsStateSnapshot(tools = nextTools)
            }
            applySnapshot(updated)
        }
    }

    fun reload() {
        applySnapshot(normalizeOnLoad(jsonStore.readSnapshot()))
    }

    suspend fun clear() {
        mutex.withLock {
            val empty = CustomToolsStateSnapshot()
            jsonStore.write(empty)
            applySnapshot(empty)
        }
    }

    private fun assignIdIfBlank(definition: CustomToolDefinition): CustomToolDefinition {
        val trimmedId = definition.id.trim()
        if (trimmedId.isNotEmpty()) {
            return if (trimmedId == definition.id) definition else definition.copy(id = trimmedId)
        }
        val slug = CustomToolNaming.sanitizeToolSlug(definition.name)
        val generatedId = "custom_${slug}_${UUID.randomUUID().toString().take(8)}"
        return definition.copy(id = generatedId)
    }

    private fun applySnapshot(snapshot: CustomToolsStateSnapshot) {
        _tools.value = snapshot.tools
    }

    private fun normalizeOnLoad(snapshot: CustomToolsStateSnapshot): CustomToolsStateSnapshot =
        CustomToolsStateSnapshot(tools = snapshot.tools.distinctBy { it.id })

    companion object {
        const val FILE_NAME = "custom_tools.json"
    }
}
