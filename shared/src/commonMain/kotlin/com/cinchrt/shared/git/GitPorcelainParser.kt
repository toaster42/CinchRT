package com.cinchrt.shared.git

import kotlinx.serialization.Serializable

/**
 * Single file entry parsed from `git status --porcelain=v1`.
 */
@Serializable
data class GitFileStatus(
    val path: String,
    val indexStatus: Char,
    val workTreeStatus: Char
)

/**
 * Structured snapshot parsed from `git status --porcelain=v1 -b`.
 */
@Serializable
data class GitStatusSnapshot(
    val branch: String,
    val ahead: Int = 0,
    val behind: Int = 0,
    val staged: List<GitFileStatus> = emptyList(),
    val unstaged: List<GitFileStatus> = emptyList(),
    val untracked: List<String> = emptyList()
)

/**
 * Pure-Kotlin parser for `git status --porcelain=v1 -b` output.
 */
object GitPorcelainParser {
    private val AHEAD_REGEX = Regex("""\bahead\s+(\d+)\b""")
    private val BEHIND_REGEX = Regex("""\bbehind\s+(\d+)\b""")

    private const val NO_COMMITS_YET_PREFIX = "No commits yet on "
    private const val INITIAL_COMMIT_PREFIX = "Initial commit on "
    private const val DETACHED_HEAD = "HEAD (no branch)"

    fun parse(porcelainOutput: String): GitStatusSnapshot {
        var branch = ""
        var ahead = 0
        var behind = 0
        val staged = mutableListOf<GitFileStatus>()
        val unstaged = mutableListOf<GitFileStatus>()
        val untracked = mutableListOf<String>()

        for (line in porcelainOutput.lineSequence()) {
            if (line.isEmpty()) continue

            if (line.startsWith("## ")) {
                val parsed = parseBranchHeader(line.removePrefix("## "))
                branch = parsed.branch
                ahead = parsed.ahead
                behind = parsed.behind
                continue
            }

            if (line.startsWith("?? ") && line.length >= 4) {
                untracked.add(line.substring(3))
                continue
            }

            if (line.startsWith("!! ")) {
                continue
            }

            if (line.length >= 4 && line[2] == ' ') {
                val x = line[0]
                val y = line[1]
                val path = line.substring(3)
                val status = GitFileStatus(
                    path = path,
                    indexStatus = x,
                    workTreeStatus = y
                )
                if (x != ' ' && x != '?') {
                    staged.add(status)
                }
                if (y != ' ' && y != '?') {
                    unstaged.add(status)
                }
            }
        }

        return GitStatusSnapshot(
            branch = branch,
            ahead = ahead,
            behind = behind,
            staged = staged,
            unstaged = unstaged,
            untracked = untracked
        )
    }

    private data class ParsedBranchHeader(
        val branch: String,
        val ahead: Int = 0,
        val behind: Int = 0
    )

    private fun parseBranchHeader(rawHeader: String): ParsedBranchHeader {
        if (rawHeader == DETACHED_HEAD) {
            return ParsedBranchHeader(branch = DETACHED_HEAD)
        }

        val effectiveHeader = when {
            rawHeader.startsWith(NO_COMMITS_YET_PREFIX) -> rawHeader.removePrefix(NO_COMMITS_YET_PREFIX)
            rawHeader.startsWith(INITIAL_COMMIT_PREFIX) -> rawHeader.removePrefix(INITIAL_COMMIT_PREFIX)
            else -> rawHeader
        }

        val ellipsisIndex = effectiveHeader.indexOf("...")
        if (ellipsisIndex == -1) {
            return ParsedBranchHeader(branch = effectiveHeader.trim())
        }

        val branchName = effectiveHeader.substring(0, ellipsisIndex).trim()
        val trackingPart = effectiveHeader.substring(ellipsisIndex + 3)

        val bracketStart = trackingPart.lastIndexOf('[')
        val bracketEnd = trackingPart.lastIndexOf(']')
        if (bracketStart == -1 || bracketEnd <= bracketStart) {
            return ParsedBranchHeader(branch = branchName)
        }

        val bracketBody = trackingPart.substring(bracketStart + 1, bracketEnd)
        val ahead = AHEAD_REGEX.find(bracketBody)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val behind = BEHIND_REGEX.find(bracketBody)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        return ParsedBranchHeader(branch = branchName, ahead = ahead, behind = behind)
    }
}
