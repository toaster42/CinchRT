package com.cinchrt.shared.workspace

/**
 * Pure-Kotlin path confinement and workspace slug sanitization utilities.
 *
 * All workspace filesystem operations, search roots, and patch targets must normalize paths
 * through [WorkspacePathConfiner] before touching storage.
 */
object WorkspacePathConfiner {
    private const val MAX_SLUG_LENGTH = 64

    private val windowsDrivePrefixRegex = Regex("^[A-Za-z]:.*")
    private val disallowedSlugCharsRegex = Regex("[^A-Za-z0-9._-]+")
    private val multiHyphenRegex = Regex("-+")

    /**
     * Normalizes a workspace-relative path using `/` separators and rejects traversal (`..`),
     * absolute paths (`/`, `\`, `C:\`), NUL bytes, and ASCII control characters.
     *
     * When [allowRoot] is `true`, empty or `.` paths normalize to `""`; otherwise an empty
     * normalized path returns a failure.
     */
    fun normalizeRelativePath(rawPath: String, allowRoot: Boolean = false): Result<String> = runCatching {
        require(!hasControlChars(rawPath)) {
            "Path contains NUL byte or ASCII control characters"
        }

        val trimmed = rawPath.trim()
        require(!trimmed.startsWith('/') && !trimmed.startsWith('\\')) {
            "Absolute paths are not allowed inside a workspace"
        }
        require(!windowsDrivePrefixRegex.matches(trimmed)) {
            "Drive-qualified paths are not allowed inside a workspace"
        }

        val segments = trimmed.split('/', '\\')
        val normalizedSegments = ArrayList<String>(segments.size)
        for (segment in segments) {
            require(segment != "..") {
                "Path traversal ('..') is not allowed"
            }
            if (segment.isEmpty() || segment == ".") {
                continue
            }
            normalizedSegments.add(segment)
        }

        if (normalizedSegments.isEmpty()) {
            require(allowRoot) { "Workspace-relative path must not be empty" }
            return@runCatching ""
        }

        normalizedSegments.joinToString("/")
    }

    /**
     * Validates and sanitizes a workspace slug suitable for `~/cinchrt-workspaces/<slug>`.
     *
     * Rejects blank input, NUL/control chars, `/`, `\`, `..`, and reserved `.`/`..` segments,
     * replaces disallowed characters with `-`, collapses repeated `-`, trims leading/trailing
     * `.`, `-`, and `_`, and enforces length `<= 64` without a leading `-`.
     */
    fun sanitizeWorkspaceSlug(rawName: String): Result<String> = runCatching {
        require(!hasControlChars(rawName)) {
            "Workspace name contains NUL byte or ASCII control characters"
        }

        val trimmed = rawName.trim()
        require(trimmed.isNotEmpty()) { "Workspace name must not be blank" }
        require(!trimmed.contains('/') && !trimmed.contains('\\') && !trimmed.contains("..")) {
            "Workspace name contains unsafe path separators or traversal sequence"
        }
        require(trimmed != "." && trimmed != "..") {
            "Workspace name must not be a reserved directory segment"
        }

        val replaced = disallowedSlugCharsRegex.replace(trimmed, "-")
        val collapsed = multiHyphenRegex.replace(replaced, "-")
        var slug = collapsed.trim('.', '-', '_')
        if (slug.length > MAX_SLUG_LENGTH) {
            slug = slug.substring(0, MAX_SLUG_LENGTH).trim('.', '-', '_')
        }

        require(slug.isNotEmpty() && slug != "." && slug != ".." && !slug.startsWith('-')) {
            "Workspace name yields an invalid or empty slug"
        }

        slug
    }

    private fun hasControlChars(value: String): Boolean =
        value.any { ch -> ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F }
}
