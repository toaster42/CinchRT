package com.cinchrt.shared.agent.context

import com.cinchrt.shared.agent.ToolCallStatus

internal data class Excerpt(val line: Int, val text: String)
internal data class Observation(
    val sourceId: String?,
    val facts: String,
    val excerpts: List<Excerpt>,
    val hasMore: Boolean,
    val sourceContinuation: Int?,
    val text: String
)

/** Select lines from captured data only. Narrative text never establishes an exit code or an edit. */
internal object ToolResultSummarizer {
    fun summarize(record: TraceRecord, maxChars: Int): Observation {
        val meta = record.metadata
        val end = meta["endLine"]?.toIntOrNull()
        val total = meta["totalLines"]?.toIntOrNull()
        val continuation = if (record.tool == "read_file" && end != null && total != null && end in 1 until total)
            end + 1 else null
        val facts = buildList {
            meta["path"]?.let { add("path=$it") }
            when (record.tool) {
                "run_command", "embedded" -> meta["exitCode"]?.let { add("exitCode=$it") }
                "read_file" -> {
                    meta["startLine"]?.let { start -> if (end != null) add("lines=$start..$end") }
                    if (continuation != null) add("next startLine=$continuation")
                }
                "search_files" -> meta["matchCount"]?.let { add("matches=$it") }
                "apply_patch" -> {
                    if (record.status == ToolCallStatus.SUCCEEDED) {
                        when {
                            meta["applied"] == "true" -> add("applied")
                            meta["dryRun"] == "true" -> add("validated")
                        }
                    }
                    meta["hunksApplied"]?.let { add("hunks=$it") }
                }
                "git_diff", "git_status", "list_files" -> Unit
                else -> add("format=unknown")
            }
        }.joinToString(" ")
        val text = record.text
        if (text.length <= maxChars) return Observation(record.id, facts, emptyList(), false, continuation, text)
        val candidates = mutableListOf<Excerpt>()
        var last: Excerpt? = null
        text.lineSequence().forEachIndexed { index, line ->
            if (line.isBlank()) return@forEachIndexed
            val excerpt = Excerpt(index + 1, line)
            last = excerpt
            val salient = when (record.tool) {
                "run_command", "embedded" -> line.contains("error", true) || line.contains("failed", true) ||
                    line.contains("successful", true) || line.contains("unresolved reference", true) ||
                    line.startsWith("e: ")
                "git_diff" -> line.startsWith("diff --git") || line.startsWith("@@") || line.startsWith("+++")
                else -> true
            }
            if (salient && candidates.size < 12) candidates.add(excerpt)
        }
        if (candidates.isEmpty()) candidates.add(Excerpt(1, text.lineSequence().first()))
        last?.let { if (it !in candidates) candidates.add(1, it) }
        val selected = mutableListOf<Excerpt>()
        val preview = buildString {
            for (excerpt in candidates) {
                val label = (if (isEmpty()) "" else "\n") + excerpt.line + " | "
                val allowance = minOf(512, maxChars - length - label.length)
                if (allowance <= 0) break
                val part = excerpt.text.take(allowance).dropLastWhile { it.isHighSurrogate() }
                if (part.isEmpty()) continue
                selected.add(excerpt.copy(text = part))
                append(label).append(part)
            }
        }
        return Observation(record.id, facts, selected, true, continuation, preview)
    }
}
