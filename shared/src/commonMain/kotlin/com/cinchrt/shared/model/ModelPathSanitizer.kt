package com.cinchrt.shared.model

/**
 * Pure-Kotlin path and filename validation/sanitization helpers shared by the
 * model downloader and SAF local importer to prevent path traversal and unsafe filenames.
 */
object ModelPathSanitizer {
    const val MODEL_FILE_EXTENSION = ".litertlm"
    private const val MAX_SEGMENT_LENGTH = 128

    private val unsafeCharsRegex = Regex("[^A-Za-z0-9._-]+")
    private val multiUnderscoreRegex = Regex("_+")

    /**
     * Returns `true` when [raw] is a non-blank single path segment without traversal
     * sequences (`..`), path separators (`/`, `\`), null bytes, or control characters.
     */
    fun isValidIdentifier(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        if (hasUnsafePathMarkers(trimmed)) return false
        return trimmed != "." && trimmed != ".."
    }

    /**
     * Validates and normalizes a model identifier into a single safe filesystem segment.
     *
     * Rejects blank inputs, path traversal (`..`), path separators (`/`, `\`), null bytes,
     * and control characters, then normalizes remaining unsafe characters to `_`.
     *
     * @throws IllegalArgumentException if [raw] contains traversal/separator/control characters
     * or yields an empty segment after normalization.
     */
    fun sanitizeIdentifier(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Model identifier must not be blank" }
        require(!hasUnsafePathMarkers(trimmed)) {
            "Model identifier contains unsafe path characters or traversal sequence"
        }

        val normalized = normalizeSegment(trimmed)
        require(normalized.isNotEmpty() && normalized != "." && normalized != "..") {
            "Model identifier yields an empty or reserved filesystem segment"
        }
        return normalized
    }

    /**
     * Validates and sanitizes a user-supplied SAF filename for `.litertlm` import.
     *
     * Requires a case-insensitive `.litertlm` extension with a non-empty stem, rejects
     * traversal sequences (`..`), path separators (`/`, `\`), null bytes, and control
     * characters, and normalizes unsafe stem characters to `_`.
     */
    fun sanitizeImportedFilename(rawName: String): Result<String> = runCatching {
        val trimmed = rawName.trim()
        require(trimmed.isNotEmpty()) { "Imported filename must not be empty" }
        require(!hasUnsafePathMarkers(trimmed)) {
            "Imported filename contains unsafe path separators or traversal sequence"
        }
        require(trimmed.endsWith(MODEL_FILE_EXTENSION, ignoreCase = true)) {
            "Imported file must have a $MODEL_FILE_EXTENSION extension"
        }

        val rawStem = trimmed.substring(0, trimmed.length - MODEL_FILE_EXTENSION.length)
        require(rawStem.isNotBlank()) {
            "Imported filename must include a non-empty name before $MODEL_FILE_EXTENSION"
        }

        val normalizedStem = normalizeSegment(rawStem)
        require(normalizedStem.isNotEmpty() && normalizedStem != "." && normalizedStem != "..") {
            "Imported filename stem yields an empty or reserved segment"
        }

        "$normalizedStem$MODEL_FILE_EXTENSION"
    }

    private fun hasUnsafePathMarkers(value: String): Boolean {
        if (value.contains('/') || value.contains('\\') || value.contains("..")) {
            return true
        }
        return value.any { ch -> ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F }
    }

    private fun normalizeSegment(segment: String): String {
        val replaced = unsafeCharsRegex.replace(segment, "_")
        val collapsed = multiUnderscoreRegex.replace(replaced, "_")
        val trimmed = collapsed.trim('_', '.', '-')
        if (trimmed.length <= MAX_SEGMENT_LENGTH) {
            return trimmed
        }
        return trimmed.substring(0, MAX_SEGMENT_LENGTH).trim('_', '.', '-')
    }
}
