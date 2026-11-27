package com.cinchrt.shared.workspace

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable

/**
 * A single matching line discovered by [WorkspaceSearchEngine].
 */
@Serializable
data class SearchMatch(
    val relativePath: String,
    val lineNumber: Int,
    val lineText: String
)

/**
 * Bounded literal and regex text search over a [WorkspaceFileSystem].
 *
 * Skips directories, ignored build/VCS folders, oversized files, and binary files (detected via
 * NUL bytes in the sampled file prefix).
 */
object WorkspaceSearchEngine {
    private const val MAX_QUERY_LENGTH = 512
    private const val MAX_RESULTS_CAP = 200
    private const val SEARCH_MAX_DEPTH = 16
    private const val BINARY_SAMPLE_BYTES = 8 * 1024
    private const val MAX_SNIPPET_LENGTH = 512

    /**
     * Searches files under [relativeRoot] for [query] using literal substring matching or
     * bounded regular expressions when [isRegex] is `true`.
     */
    suspend fun search(
        fileSystem: WorkspaceFileSystem,
        query: String,
        relativeRoot: String = "",
        isRegex: Boolean = false,
        maxResults: Int = 100
    ): Result<List<SearchMatch>> {
        if (query.isBlank()) {
            return Result.failure(IllegalArgumentException("Search query must not be blank"))
        }
        if (query.length > MAX_QUERY_LENGTH) {
            return Result.failure(
                IllegalArgumentException("Search query exceeds maximum length of $MAX_QUERY_LENGTH characters")
            )
        }

        val normalizedRoot = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = relativeRoot,
            allowRoot = true
        ).getOrElse { return Result.failure(it) }

        val compiledRegex = if (isRegex) {
            runCatching { Regex(query) }.getOrElse { error ->
                return Result.failure(IllegalArgumentException("Invalid regular expression: ${error.message}", error))
            }
        } else {
            null
        }

        val clampedMaxResults = maxResults.coerceIn(1, MAX_RESULTS_CAP)
        val entries = fileSystem.listFiles(
            relativePath = normalizedRoot,
            maxDepth = SEARCH_MAX_DEPTH,
            includeHidden = false
        ).getOrElse { return Result.failure(it) }

        val matches = ArrayList<SearchMatch>()
        val sortedFiles = entries
            .asSequence()
            .filter { !it.isDirectory }
            .filter { !hasIgnoredSegment(it.relativePath) }
            .filter { it.sizeBytes <= WorkspaceDefaults.DEFAULT_MAX_READ_BYTES }
            .sortedBy { it.relativePath }

        for (entry in sortedFiles) {
            currentCoroutineContext().ensureActive()
            if (matches.size >= clampedMaxResults) {
                break
            }

            val bytes = fileSystem.readFileBytes(
                relativePath = entry.relativePath,
                maxBytes = WorkspaceDefaults.DEFAULT_MAX_READ_BYTES
            ).getOrNull() ?: continue

            if (isProbablyBinary(bytes)) {
                continue
            }

            val text = bytes.decodeToString()
            if (text.isEmpty()) {
                continue
            }

            val lines = splitLinesForSearch(text)
            for ((zeroBasedIndex, line) in lines.withIndex()) {
                val matched = if (compiledRegex != null) {
                    compiledRegex.containsMatchIn(line)
                } else {
                    line.contains(query)
                }
                if (matched) {
                    matches.add(
                        SearchMatch(
                            relativePath = entry.relativePath,
                            lineNumber = zeroBasedIndex + 1,
                            lineText = line.take(MAX_SNIPPET_LENGTH)
                        )
                    )
                    if (matches.size >= clampedMaxResults) {
                        break
                    }
                }
            }
        }

        return Result.success(matches)
    }

    private fun hasIgnoredSegment(relativePath: String): Boolean {
        val segments = relativePath.split('/')
        return segments.any { segment -> segment in WorkspaceDefaults.IGNORED_DIRECTORIES }
    }

    private fun isProbablyBinary(bytes: ByteArray): Boolean {
        val limit = minOf(bytes.size, BINARY_SAMPLE_BYTES)
        for (i in 0 until limit) {
            if (bytes[i] == 0.toByte()) {
                return true
            }
        }
        return false
    }

    private fun splitLinesForSearch(text: String): List<String> {
        val normalized = text.replace("\r\n", "\n")
        val withoutTrailingNewline = if (normalized.endsWith('\n')) {
            normalized.dropLast(1)
        } else {
            normalized
        }
        return if (withoutTrailingNewline.isEmpty() && !normalized.endsWith('\n')) {
            emptyList()
        } else {
            withoutTrailingNewline.split('\n')
        }
    }
}
