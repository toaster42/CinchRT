package com.cinchrt.app.workspace

import com.cinchrt.app.storage.AtomicJsonStore
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Serializable snapshot of registered workspaces and the active workspace selection.
 */
@Serializable
data class WorkspacesStateSnapshot(
    val activeWorkspaceId: String? = null,
    val workspaces: List<WorkspaceRecord> = emptyList(),
)

/**
 * Local atomic JSON repository for registered workspaces (`filesDir/workspaces.json`).
 */
class WorkspacesRepository(
    filesDir: File,
    json: Json = AtomicJsonStore.DefaultJson,
) {
    private val storeFile = File(filesDir, FILE_NAME)
    private val jsonStore = AtomicJsonStore(
        targetFile = storeFile,
        serializer = WorkspacesStateSnapshot.serializer(),
        json = json,
        defaultValue = { WorkspacesStateSnapshot() },
    )
    private val mutex = Mutex()

    private val _workspaces = MutableStateFlow<List<WorkspaceRecord>>(emptyList())
    val workspaces: StateFlow<List<WorkspaceRecord>> = _workspaces.asStateFlow()

    private val _activeWorkspaceId = MutableStateFlow<String?>(null)
    val activeWorkspaceId: StateFlow<String?> = _activeWorkspaceId.asStateFlow()

    private val _activeWorkspace = MutableStateFlow<WorkspaceRecord?>(null)
    val activeWorkspace: StateFlow<WorkspaceRecord?> = _activeWorkspace.asStateFlow()

    init {
        applySnapshot(normalizeOnLoad(jsonStore.readSnapshot()))
    }

    fun getById(workspaceId: String): WorkspaceRecord? =
        _workspaces.value.firstOrNull { it.id == workspaceId }

    suspend fun upsert(record: WorkspaceRecord, setActive: Boolean = true) {
        mutex.withLock {
            val updated = jsonStore.update { existing ->
                val normalizedExisting = normalizeOnLoad(existing)
                val nextWorkspaces = listOf(record) +
                    normalizedExisting.workspaces.filterNot { it.id == record.id }
                val nextActiveId = if (setActive) {
                    record.id
                } else {
                    normalizedExisting.activeWorkspaceId
                        ?.takeIf { id -> nextWorkspaces.any { it.id == id } }
                }
                WorkspacesStateSnapshot(
                    activeWorkspaceId = nextActiveId,
                    workspaces = nextWorkspaces,
                )
            }
            applySnapshot(updated)
        }
    }

    suspend fun setActive(workspaceId: String) {
        mutex.withLock {
            val updated = jsonStore.update { existing ->
                val normalizedExisting = normalizeOnLoad(existing)
                require(normalizedExisting.workspaces.any { it.id == workspaceId }) {
                    "Workspace not found: $workspaceId"
                }
                normalizedExisting.copy(activeWorkspaceId = workspaceId)
            }
            applySnapshot(updated)
        }
    }

    suspend fun remove(workspaceId: String): WorkspaceRecord? = mutex.withLock {
        var removed: WorkspaceRecord? = null
        val updated = jsonStore.update { existing ->
            val normalizedExisting = normalizeOnLoad(existing)
            removed = normalizedExisting.workspaces.firstOrNull { it.id == workspaceId }
            val remaining = normalizedExisting.workspaces.filterNot { it.id == workspaceId }
            val nextActiveId = when {
                normalizedExisting.activeWorkspaceId == workspaceId ->
                    remaining.firstOrNull()?.id
                else ->
                    normalizedExisting.activeWorkspaceId
                        ?.takeIf { id -> remaining.any { it.id == id } }
            }
            WorkspacesStateSnapshot(
                activeWorkspaceId = nextActiveId,
                workspaces = remaining,
            )
        }
        applySnapshot(updated)
        removed
    }

    fun reload() {
        applySnapshot(normalizeOnLoad(jsonStore.readSnapshot()))
    }

    suspend fun clear() {
        mutex.withLock {
            val empty = WorkspacesStateSnapshot()
            jsonStore.write(empty)
            applySnapshot(empty)
        }
    }

    private fun applySnapshot(snapshot: WorkspacesStateSnapshot) {
        _workspaces.value = snapshot.workspaces
        _activeWorkspaceId.value = snapshot.activeWorkspaceId
        _activeWorkspace.value = snapshot.activeWorkspaceId?.let { activeId ->
            snapshot.workspaces.firstOrNull { it.id == activeId }
        }
    }

    private fun normalizeOnLoad(snapshot: WorkspacesStateSnapshot): WorkspacesStateSnapshot {
        val distinct = snapshot.workspaces.distinctBy { it.id }
        val validActiveId = when {
            snapshot.activeWorkspaceId == null -> null
            distinct.any { it.id == snapshot.activeWorkspaceId } -> snapshot.activeWorkspaceId
            else -> distinct.firstOrNull()?.id
        }
        return WorkspacesStateSnapshot(
            activeWorkspaceId = validActiveId,
            workspaces = distinct,
        )
    }

    companion object {
        const val FILE_NAME = "workspaces.json"
    }
}
