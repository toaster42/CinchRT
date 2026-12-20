package com.cinchrt.app.storage

import com.cinchrt.shared.model.InstalledModelRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Local atomic JSON repository for installed `.litertlm` models (`filesDir/installed_models.json`).
 */
class InstalledModelsRepository(
    filesDir: File,
    json: Json = AtomicJsonStore.DefaultJson,
) {
    private val storeFile = File(filesDir, FILE_NAME)
    private val jsonStore = AtomicJsonStore(
        targetFile = storeFile,
        serializer = ListSerializer(InstalledModelRecord.serializer()),
        json = json,
        defaultValue = { emptyList() },
    )

    private val _models = MutableStateFlow(jsonStore.readSnapshot())
    val models: StateFlow<List<InstalledModelRecord>> = _models.asStateFlow()

    fun getById(modelId: String): InstalledModelRecord? =
        _models.value.firstOrNull { it.id == modelId }

    suspend fun upsert(record: InstalledModelRecord) {
        val updated = jsonStore.update { existing ->
            (existing.filterNot { it.id == record.id } + record)
                .sortedByDescending { it.installedAtEpochMs }
        }
        _models.value = updated
    }

    suspend fun updateThinkingTokenBudget(modelId: String, budget: Int) {
        val updated = jsonStore.update { existing ->
            var changed = false
            val next = existing.map { record ->
                if (record.id == modelId && record.preferredThinkingTokenBudget != budget) {
                    changed = true
                    record.copy(preferredThinkingTokenBudget = budget)
                } else {
                    record
                }
            }
            if (changed) next else existing
        }
        _models.value = updated
    }

    suspend fun remove(modelId: String): InstalledModelRecord? {
        var removed: InstalledModelRecord? = null
        val updated = jsonStore.update { existing ->
            removed = existing.firstOrNull { it.id == modelId }
            existing.filterNot { it.id == modelId }
        }
        _models.value = updated
        return removed
    }

    suspend fun clear() {
        jsonStore.write(emptyList())
        _models.value = emptyList()
    }

    fun reload() {
        _models.value = jsonStore.readSnapshot()
    }

    companion object {
        const val FILE_NAME = "installed_models.json"
    }
}
