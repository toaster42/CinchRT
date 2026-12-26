package com.cinchrt.shared.agent.context

import com.cinchrt.shared.agent.ToolCallStatus
import com.cinchrt.shared.tools.ToolExecutionResult
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.serialization.Serializable

@Serializable
enum class StoreCoverage { COMPLETE, LIMITED_BY_STORE }

data class StoredStreamCoverage(
    val retainedBytes: Long,
    val storeCoverage: StoreCoverage,
    val previewShortened: Boolean = false
)

/** A null id is a status-only response when the record allowance has been spent. */
data class TraceRecord(
    val id: String?,
    val callId: String,
    val tool: String,
    val status: ToolCallStatus,
    val errorCode: String?,
    val metadata: Map<String, String>,
    val text: String,
    val coverage: ProducerCoverage,
    val stored: StoredStreamCoverage,
    val revision: Long
)

/** Confined to one serial agent turn. No workspace, file or global fallback for a missing id. */
class TraceStore(
    private val maxBytes: Int = 1_048_576,
    private val maxRecords: Int = 128,
    private val secretRedactor: (String) -> String = { it }
) {
    init {
        require(maxBytes >= 0 && maxRecords >= 0)
    }

    private val records = mutableMapOf<String, TraceRecord>()
    // NONE executions also have an identity, even though they create no stream records.
    private val executionIds = mutableSetOf<String>()
    private val stale = mutableSetOf<String>()
    private var remaining = maxBytes
    private var closed = false
    var revision: Long = 0
        private set

    fun describe(id: String): TraceRecord? = records[id]
    fun isStale(id: String): Boolean = id in stale

    fun append(
        callId: String,
        result: ToolExecutionResult,
        status: ToolCallStatus = if (result.success) ToolCallStatus.SUCCEEDED else ToolCallStatus.FAILED,
        coverage: ProducerCoverage = inferCoverage(result.metadata)
    ): TraceRecord {
        check(!closed)
        require(callId.isNotBlank() && !hasCall(callId))
        val id = if (records.size < maxRecords) "T${records.size + 1}" else null
        val safe = if (id == null || remaining == 0) "" else sanitize(result.output)
        // Each UTF-16 unit costs at least one UTF-8 byte. Include one unit of lookahead
        // so even a surrogate pair straddling the character bound is encoded together.
        val bytes = safe.encodeToByteArray(endIndex = if (safe.length > remaining) remaining + 1 else safe.length)
        var end = minOf(bytes.size, remaining)
        while (end < bytes.size && (bytes[end].toInt() and 0xc0) == 0x80) end--
        val text = if (end == bytes.size) safe else bytes.decodeToString(endIndex = end)
        val limited = id == null || text.length < safe.length || (remaining == 0 && result.output.isNotEmpty())
        val record = TraceRecord(
            id, callId, result.toolName, status, result.errorCode?.takeIf { ERROR_CODE.matches(it) },
            safeMetadata(result.metadata), text, coverage,
            StoredStreamCoverage(end.toLong(), if (limited) StoreCoverage.LIMITED_BY_STORE else StoreCoverage.COMPLETE),
            revision
        )
        if (id != null) {
            records[id] = record
            remaining -= end
        }
        return record
    }

    private fun hasCall(id: String) = id in executionIds || records.values.any { it.callId == id }

    /** Adapter streams retain independent producer and local limits. NONE creates no synthetic output. */
    fun appendExecution(result: ExecutionResult): Map<String, TraceRecord> {
        check(!closed)
        val streams = mapOf("stdout" to result.stdout, "stderr" to result.stderr, "combined" to result.combined)
        require(!hasCall(result.callId))
        require(streams.none { (key, stream) -> stream != null && hasCall("${result.callId}:$key") })
        // Keep the identity index bounded separately from the payload and stream record caps.
        check(executionIds.size < maxOf(128, maxRecords)) { "Execution identity limit reached" }
        executionIds.add(result.callId)
        applyEffect(result.workspaceEffect, result.mutatedPaths)
        val success = result.status == ExecutionStatus.EXITED && result.exitCode == 0
        return buildMap {
            for ((key, stream) in streams) {
                if (stream == null) continue
                val tool = ToolExecutionResult(
                    "embedded", success, stream.text, if (success) null else result.status.name,
                    result.exitCode?.let { mapOf("exitCode" to it.toString()) }.orEmpty()
                )
                val status = when {
                    success -> ToolCallStatus.SUCCEEDED
                    result.status == ExecutionStatus.CANCELLED -> ToolCallStatus.CANCELLED
                    else -> ToolCallStatus.FAILED
                }
                put(key, append("${result.callId}:$key", tool, status, stream.coverage))
            }
        }
    }

    /** Call only for actual effects, never for a preview or a rejected proposal. */
    fun applyEffect(effect: WorkspaceEffect, mutatedPaths: List<String> = emptyList()) {
        check(!closed)
        require((effect == WorkspaceEffect.KNOWN_PATHS) == mutatedPaths.isNotEmpty())
        require(mutatedPaths.all { WorkspacePathConfiner.normalizeRelativePath(it).getOrNull() == it })
        if (effect == WorkspaceEffect.ISOLATED) return
        revision++
        for ((id, record) in records) {
            val path = record.metadata["path"]
            if (effect == WorkspaceEffect.UNKNOWN_MUTATION || path == null || path == "." ||
                mutatedPaths.any { it.equals(path, ignoreCase = true) || it.startsWith("$path/", ignoreCase = true) }
            ) stale.add(id)
        }
    }

    fun close() {
        closed = true
        records.clear()
        executionIds.clear()
        stale.clear()
    }

    private fun sanitize(text: String): String {
        val safe = secretRedactor(text)
        return safe.replace(HIDDEN, "[REDACTED]")
            .replace(CREDENTIAL, "[REDACTED]")
            .replace(URL_AUTH, "[REDACTED]@")
    }

    private fun safeMetadata(metadata: Map<String, String>): Map<String, String> = buildMap {
        var allowance = 1024
        for (key in COUNT_KEYS + listOf("exitCode", "dryRun", "applied", "path")) {
            val raw = metadata[key]?.takeIf { it.length <= allowance } ?: continue
            val value = when (key) {
                "path" -> WorkspacePathConfiner.normalizeRelativePath(raw, allowRoot = true).getOrNull()
                    ?.takeIf { sanitize(it) == it }?.ifEmpty { "." }
                "exitCode" -> raw.toIntOrNull()?.toString()
                "dryRun", "applied" -> raw.toBooleanStrictOrNull()?.toString()
                else -> raw.toIntOrNull()?.takeIf { it >= 0 }?.toString()
            } ?: continue
            val size = key.length + value.encodeToByteArray().size
            if (size <= allowance) {
                put(key, value)
                allowance -= size
            }
        }
    }

    private companion object {
        val COUNT_KEYS = listOf(
            "startLine", "endLine", "totalLines", "returnedLines", "matchCount", "count",
            "hunksApplied", "linesAdded", "linesRemoved"
        )
        val ERROR_CODE = Regex("[A-Z][A-Z0-9_]{0,63}")
        val HIDDEN = Regex("""(?is)<(think|thinking|reasoning|approval)\b[^>]*>.*?(?:</\1>|$)|<\|thought\|>.*?(?:<\|/thought\|>|$)""")
        val CREDENTIAL = Regex(
            """(?i)\b(?:(?:[\w.-]+[_-])?(?:authorization|api[_-]?key|password|secret|token|cookie)["']?\s*[:=]\s*[^\r\n]*|(?:basic|bearer)\s+\S+|(?:hf_|ghp_|github_pat_|sk-)[\w.-]+)"""
        )
        val URL_AUTH = Regex("""(?i)https?://[^/\s@]+@""")

        fun inferCoverage(metadata: Map<String, String>): ProducerCoverage = when {
            listOf("truncated", "stdoutTruncated", "stderrTruncated").any { metadata[it] == "true" } ->
                ProducerCoverage.LIMITED_BY_PRODUCER
            metadata["truncated"] == "false" ||
                (metadata["stdoutTruncated"] == "false" && metadata["stderrTruncated"] == "false") ->
                ProducerCoverage.COMPLETE
            else -> ProducerCoverage.UNKNOWN
        }
    }
}
