package com.cinchrt.app.workspace

import com.cinchrt.app.storage.AtomicJsonStore
import com.cinchrt.shared.execution.CommandExecutionResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Persisted summary record for a workspace Termux command execution.
 */
@Serializable
data class CommandHistoryEntry(
    val id: String,
    val workspaceId: String,
    val commandSummary: String,
    val workingDir: String,
    val result: CommandExecutionResult,
    val executedAtUtc: String,
)

/**
 * Local atomic JSON store for recent Termux command runs per workspace
 * (`filesDir/workspace_command_history.json`).
 *
 * Sanitizes common credential patterns before writing so raw tokens/headers are never persisted.
 */
class CommandHistoryStore(
    filesDir: File,
    private val maxEntriesPerWorkspace: Int = DEFAULT_MAX_ENTRIES_PER_WORKSPACE,
    json: Json = AtomicJsonStore.DefaultJson,
    private val secretRedactor: (String) -> String = { it },
) {
    init {
        require(maxEntriesPerWorkspace > 0) {
            "maxEntriesPerWorkspace must be positive (got $maxEntriesPerWorkspace)"
        }
    }

    private val storeFile = File(filesDir, FILE_NAME)
    private val jsonStore = AtomicJsonStore(
        targetFile = storeFile,
        serializer = ListSerializer(CommandHistoryEntry.serializer()),
        json = json,
        defaultValue = { emptyList() },
    )
    private val mutex = Mutex()

    private val _history = MutableStateFlow(jsonStore.readSnapshot())
    val history: StateFlow<List<CommandHistoryEntry>> = _history.asStateFlow()

    fun historyForWorkspace(workspaceId: String): List<CommandHistoryEntry> =
        _history.value.filter { it.workspaceId == workspaceId }

    suspend fun append(entry: CommandHistoryEntry) {
        val sanitizedEntry = sanitizeEntry(entry)
        mutex.withLock {
            val updated = jsonStore.update { existing ->
                val deduplicated = listOf(sanitizedEntry) +
                    existing.filterNot { it.id == sanitizedEntry.id }
                enforcePerWorkspaceLimit(deduplicated)
            }
            _history.value = updated
        }
    }

    suspend fun clearForWorkspace(workspaceId: String) {
        mutex.withLock {
            val updated = jsonStore.update { existing ->
                existing.filterNot { it.workspaceId == workspaceId }
            }
            _history.value = updated
        }
    }

    suspend fun clear() {
        mutex.withLock {
            jsonStore.write(emptyList())
            _history.value = emptyList()
        }
    }

    fun reload() {
        _history.value = jsonStore.readSnapshot()
    }

    private fun enforcePerWorkspaceLimit(entries: List<CommandHistoryEntry>): List<CommandHistoryEntry> {
        val countsByWorkspace = HashMap<String, Int>()
        return entries.filter { item ->
            val currentCount = countsByWorkspace[item.workspaceId] ?: 0
            if (currentCount < maxEntriesPerWorkspace) {
                countsByWorkspace[item.workspaceId] = currentCount + 1
                true
            } else {
                false
            }
        }
    }

    private fun sanitizeEntry(entry: CommandHistoryEntry): CommandHistoryEntry = entry.copy(
        commandSummary = redactText(entry.commandSummary),
        workingDir = redactText(entry.workingDir),
        result = entry.result.copy(
            stdout = redactText(entry.result.stdout),
            stderr = redactText(entry.result.stderr),
            internalErrorMessage = entry.result.internalErrorMessage?.let(::redactText),
        ),
    )

    private fun redactText(text: String): String {
        if (text.isEmpty()) return text
        var sanitized = secretRedactor(text)
        sanitized = AUTH_HEADER_REGEX.replace(sanitized, "$1$REDACTED_MARKER")
        sanitized = BEARER_REGEX.replace(sanitized, "$1$REDACTED_MARKER")
        sanitized = EMBEDDED_URL_CREDS_REGEX.replace(sanitized) { match ->
            "${match.groupValues[1]}$REDACTED_MARKER@"
        }
        sanitized = KNOWN_TOKEN_PATTERN_REGEX.replace(sanitized, REDACTED_MARKER)
        return sanitized
    }

    companion object {
        const val FILE_NAME = "workspace_command_history.json"
        const val DEFAULT_MAX_ENTRIES_PER_WORKSPACE = 25
        private const val REDACTED_MARKER = "[REDACTED]"

        private val AUTH_HEADER_REGEX =
            Regex("(?i)(Authorization\\s*:\\s*(?:Basic|Bearer)\\s+)\\S+")
        private val BEARER_REGEX = Regex("(?i)(Bearer\\s+)\\S+")
        private val EMBEDDED_URL_CREDS_REGEX =
            Regex("(?i)(https?://)[^:\\s/@]+:[^@\\s/]+@")
        private val KNOWN_TOKEN_PATTERN_REGEX =
            Regex("(?:github_pat_[A-Za-z0-9_]{6,}|gh[pousr]_[A-Za-z0-9_]{6,}|glpat-[A-Za-z0-9_-]{6,}|hf_[A-Za-z0-9_-]{6,})")
    }
}
