package com.cinchrt.shared.workspace

import kotlinx.serialization.Serializable

/**
 * Summary statistics for a single parsed unified diff hunk.
 */
@Serializable
data class PatchHunkPreview(
    val oldStart: Int,
    val oldCount: Int,
    val newStart: Int,
    val newCount: Int,
    val additions: Int,
    val deletions: Int
)

/**
 * Result of validating or applying a unified diff patch against in-memory file text.
 */
@Serializable
data class PatchApplyResult(
    val path: String,
    val dryRun: Boolean,
    val applied: Boolean,
    val hunksApplied: Int,
    val linesAdded: Int,
    val linesRemoved: Int,
    val hunks: List<PatchHunkPreview>,
    val previewContent: String? = null
)

/**
 * Pure-Kotlin strict unified diff parser and applier.
 *
 * Never performs disk I/O directly; callers are responsible for persisting [PatchApplyResult.previewContent]
 * when `!dryRun && result.isSuccess`.
 */
object UnifiedDiffApplier {
    private val hunkHeaderRegex = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@(.*)$""")

    private val leadingHeaderPrefixes = listOf(
        "diff --git ",
        "index ",
        "--- ",
        "+++ ",
        "new file mode ",
        "deleted file mode ",
        "old mode ",
        "new mode ",
        "similarity index ",
        "rename from ",
        "rename to "
    )

    private val multiFileHeaderPrefixes = listOf(
        "diff --git ",
        "index ",
        "--- ",
        "+++ "
    )

    /**
     * Validates and applies [unifiedPatch] to [originalText] for workspace-relative [path].
     *
     * When [dryRun] is `true`, returns [PatchApplyResult] with `applied = false` and computed
     * [PatchApplyResult.previewContent]; when [dryRun] is `false`, returns `applied = true`.
     */
    fun apply(
        originalText: String,
        unifiedPatch: String,
        path: String,
        dryRun: Boolean
    ): Result<PatchApplyResult> = runCatching {
        val normalizedPath = WorkspacePathConfiner.normalizeRelativePath(path).getOrThrow()
        require(unifiedPatch.isNotBlank()) { "Unified patch must not be blank" }

        val splitOriginal = splitOriginalText(originalText)
        val originalLines = splitOriginal.lines
        val patchLines = splitPatchLines(unifiedPatch)

        var idx = skipLeadingFileHeaders(patchLines)
        require(idx < patchLines.size) { "Unified patch contains no @@ hunk headers" }

        val outputLines = ArrayList<String>(originalLines.size + 16)
        val hunkPreviews = ArrayList<PatchHunkPreview>()
        var cursorOldIndex = 0
        var totalAdded = 0
        var totalRemoved = 0
        var outputTrailingNewline = if (originalLines.isEmpty()) true else splitOriginal.hasTrailingNewline

        while (idx < patchLines.size) {
            if (isRemainingBlank(patchLines, idx)) {
                break
            }

            val headerLine = patchLines[idx]
            require(!hasAnyPrefix(headerLine, multiFileHeaderPrefixes)) {
                "Unexpected file diff header after hunks began: '$headerLine'"
            }

            val match = hunkHeaderRegex.matchEntire(headerLine)
                ?: throw IllegalArgumentException("Malformed unified diff hunk header: '$headerLine'")

            val oldStart = match.groupValues[1].toInt()
            val oldCount = match.groupValues[2].ifEmpty { "1" }.toInt()
            val newStart = match.groupValues[3].toInt()
            val newCount = match.groupValues[4].ifEmpty { "1" }.toInt()

            require(oldCount == 0 || oldStart >= 1) {
                "Invalid hunk oldStart=$oldStart for oldCount=$oldCount"
            }
            require(newCount == 0 || newStart >= 1) {
                "Invalid hunk newStart=$newStart for newCount=$newCount"
            }

            val targetOldIndex = if (oldCount == 0) oldStart else oldStart - 1
            require(targetOldIndex >= cursorOldIndex) {
                "Overlapping or out-of-order hunk at oldStart=$oldStart (cursor=$cursorOldIndex)"
            }
            require(targetOldIndex + oldCount <= originalLines.size) {
                "Hunk at oldStart=$oldStart, oldCount=$oldCount extends beyond end of file (${originalLines.size} lines)"
            }

            while (cursorOldIndex < targetOldIndex) {
                outputLines.add(originalLines[cursorOldIndex])
                cursorOldIndex++
            }

            idx++

            val hunkState = applySingleHunk(
                patchLines = patchLines,
                startIdx = idx,
                originalLines = originalLines,
                startOldIndex = cursorOldIndex,
                oldCount = oldCount,
                newCount = newCount,
                outputLines = outputLines
            )

            idx = hunkState.nextPatchIndex
            cursorOldIndex = hunkState.nextOldIndex
            totalAdded += hunkState.additions
            totalRemoved += hunkState.deletions

            if (cursorOldIndex == originalLines.size) {
                if (hunkState.sawNoNewlineOnAddedOrContext) {
                    outputTrailingNewline = false
                } else if (hunkState.sawNoNewlineOnDeleted && hunkState.lastOp == '+') {
                    outputTrailingNewline = true
                }
            }

            hunkPreviews.add(
                PatchHunkPreview(
                    oldStart = oldStart,
                    oldCount = oldCount,
                    newStart = newStart,
                    newCount = newCount,
                    additions = hunkState.additions,
                    deletions = hunkState.deletions
                )
            )
        }

        require(hunkPreviews.isNotEmpty()) { "Unified patch contains no @@ hunk headers" }

        if (cursorOldIndex < originalLines.size) {
            while (cursorOldIndex < originalLines.size) {
                outputLines.add(originalLines[cursorOldIndex])
                cursorOldIndex++
            }
            outputTrailingNewline = splitOriginal.hasTrailingNewline
        }

        val patchedText = if (outputLines.isEmpty()) {
            ""
        } else {
            val joined = outputLines.joinToString(splitOriginal.lineSeparator)
            if (outputTrailingNewline) "$joined${splitOriginal.lineSeparator}" else joined
        }

        PatchApplyResult(
            path = normalizedPath,
            dryRun = dryRun,
            applied = !dryRun,
            hunksApplied = hunkPreviews.size,
            linesAdded = totalAdded,
            linesRemoved = totalRemoved,
            hunks = hunkPreviews,
            previewContent = patchedText
        )
    }

    private data class SplitText(
        val lines: List<String>,
        val lineSeparator: String,
        val hasTrailingNewline: Boolean
    )

    private data class HunkExecutionResult(
        val nextPatchIndex: Int,
        val nextOldIndex: Int,
        val additions: Int,
        val deletions: Int,
        val lastOp: Char?,
        val sawNoNewlineOnAddedOrContext: Boolean,
        val sawNoNewlineOnDeleted: Boolean
    )

    private fun splitOriginalText(text: String): SplitText {
        if (text.isEmpty()) {
            return SplitText(lines = emptyList(), lineSeparator = "\n", hasTrailingNewline = false)
        }
        val hasCrlf = text.contains("\r\n")
        val hasBareLf = text.replace("\r\n", "").contains('\n')
        val lineSeparator = if (hasCrlf && !hasBareLf) "\r\n" else "\n"
        val normalized = if (lineSeparator == "\r\n") text.replace("\r\n", "\n") else text
        val hasTrailingNewline = normalized.endsWith('\n')
        val body = if (hasTrailingNewline) normalized.dropLast(1) else normalized
        val lines = if (body.isEmpty() && !hasTrailingNewline) emptyList() else body.split('\n')
        return SplitText(lines = lines, lineSeparator = lineSeparator, hasTrailingNewline = hasTrailingNewline)
    }

    private fun splitPatchLines(unifiedPatch: String): List<String> {
        val normalized = unifiedPatch.replace("\r\n", "\n")
        return if (normalized.endsWith('\n')) {
            normalized.dropLast(1).split('\n')
        } else {
            normalized.split('\n')
        }
    }

    private fun skipLeadingFileHeaders(patchLines: List<String>): Int {
        var idx = 0
        var seenHeaderBlock = false
        var seenPlusPlusPlus = false

        while (idx < patchLines.size) {
            val line = patchLines[idx]
            if (line.startsWith("@@")) {
                return idx
            }
            if (line.isEmpty()) {
                idx++
                continue
            }
            require(hasAnyPrefix(line, leadingHeaderPrefixes)) {
                "Unexpected line before first hunk header: '$line'"
            }
            if (seenPlusPlusPlus && (line.startsWith("diff --git ") || line.startsWith("--- "))) {
                throw IllegalArgumentException("Multiple file headers before first hunk are not supported")
            }
            if (line.startsWith("+++ ")) {
                seenPlusPlusPlus = true
            }
            seenHeaderBlock = true
            idx++
        }

        if (seenHeaderBlock) {
            throw IllegalArgumentException("Unified patch contains file headers but no @@ hunk headers")
        }
        return idx
    }

    private fun applySingleHunk(
        patchLines: List<String>,
        startIdx: Int,
        originalLines: List<String>,
        startOldIndex: Int,
        oldCount: Int,
        newCount: Int,
        outputLines: MutableList<String>
    ): HunkExecutionResult {
        var idx = startIdx
        var oldIndex = startOldIndex
        var consumedOld = 0
        var consumedNew = 0
        var additions = 0
        var deletions = 0
        var lastOp: Char? = null
        var sawNoNewlineOnAddedOrContext = false
        var sawNoNewlineOnDeleted = false

        while (idx < patchLines.size) {
            val line = patchLines[idx]
            if (line.startsWith("\\")) {
                require(line.startsWith("\\ No newline")) {
                    "Unsupported diff metadata line: '$line'"
                }
                require(lastOp != null) {
                    "Unexpected no-newline marker before any hunk line"
                }
                when (lastOp) {
                    '-' -> sawNoNewlineOnDeleted = true
                    '+', ' ' -> sawNoNewlineOnAddedOrContext = true
                }
                idx++
                continue
            }

            if (consumedOld == oldCount && consumedNew == newCount) {
                break
            }

            require(line.isNotEmpty()) {
                "Unexpected empty line inside hunk (expected ' ', '+', or '-' prefix)"
            }

            val op = line[0]
            val content = line.substring(1)
            when (op) {
                ' ' -> {
                    consumedOld++
                    consumedNew++
                    require(consumedOld <= oldCount && consumedNew <= newCount) {
                        "Hunk line count exceeds header (-$oldCount +$newCount)"
                    }
                    require(oldIndex < originalLines.size && originalLines[oldIndex] == content) {
                        "Context line mismatch at line ${oldIndex + 1}: expected '${originalLines.getOrNull(oldIndex)}', got '$content'"
                    }
                    outputLines.add(content)
                    oldIndex++
                    lastOp = ' '
                }
                '-' -> {
                    consumedOld++
                    deletions++
                    require(consumedOld <= oldCount) {
                        "Hunk deletion count exceeds header (-$oldCount)"
                    }
                    require(oldIndex < originalLines.size && originalLines[oldIndex] == content) {
                        "Deletion line mismatch at line ${oldIndex + 1}: expected '${originalLines.getOrNull(oldIndex)}', got '$content'"
                    }
                    oldIndex++
                    lastOp = '-'
                }
                '+' -> {
                    consumedNew++
                    additions++
                    require(consumedNew <= newCount) {
                        "Hunk addition count exceeds header (+$newCount)"
                    }
                    outputLines.add(content)
                    lastOp = '+'
                }
                else -> throw IllegalArgumentException("Invalid hunk line prefix '$op' in line '$line'")
            }

            idx++
        }

        require(consumedOld == oldCount && consumedNew == newCount) {
            "Hunk line count mismatch: expected -$oldCount +$newCount, got -$consumedOld +$consumedNew"
        }

        return HunkExecutionResult(
            nextPatchIndex = idx,
            nextOldIndex = oldIndex,
            additions = additions,
            deletions = deletions,
            lastOp = lastOp,
            sawNoNewlineOnAddedOrContext = sawNoNewlineOnAddedOrContext,
            sawNoNewlineOnDeleted = sawNoNewlineOnDeleted
        )
    }

    private fun hasAnyPrefix(line: String, prefixes: List<String>): Boolean =
        prefixes.any { prefix -> line.startsWith(prefix) }

    private fun isRemainingBlank(lines: List<String>, startIdx: Int): Boolean =
        (startIdx until lines.size).all { idx -> lines[idx].isEmpty() }
}
