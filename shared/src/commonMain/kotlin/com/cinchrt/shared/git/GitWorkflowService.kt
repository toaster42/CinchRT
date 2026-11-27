package com.cinchrt.shared.git

import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import kotlinx.coroutines.CancellationException
import kotlin.io.encoding.Base64

/**
 * Secret-safe, non-shell Git workflow orchestrator over [CommandExecutor].
 *
 * Every Git command is invoked directly against [gitExecutablePath] with explicit argument
 * vectors (never via `sh -c`) and `--` terminators before user-controlled paths, URLs, or refs.
 */
class GitWorkflowService(
    private val executor: CommandExecutor,
    private val gitExecutablePath: String = DEFAULT_GIT_EXECUTABLE,
    private val workspacesBaseDir: String = DEFAULT_WORKSPACES_BASE_DIR,
    private val secretRedactor: (String) -> String = { it }
) {
    /**
     * Clones [repoUrl] into `[workspacesBaseDir]/[targetSlug]`.
     *
     * When [httpsPat] is provided, it is validated as printable non-whitespace ASCII, restricted
     * strictly to `https://` URLs, passed via `http.extraHeader` (never embedded in the clone URL),
     * and redacted in both raw and Base64 forms from all error/diagnostic output.
     */
    suspend fun cloneRepository(
        repoUrl: String,
        targetSlug: String,
        httpsPat: String? = null
    ): Result<String> {
        val validUrl = validateRepoUrl(repoUrl).getOrElse { return Result.failure(it) }
        val validSlug = validateSlug(targetSlug).getOrElse { return Result.failure(it) }
        val validBaseDir = validateWorkspaceDir(workspacesBaseDir).getOrElse { return Result.failure(it) }
            .let { if (it.length > 1) it.trimEnd('/') else it }

        var rawPat: String? = null
        var encodedPat: String? = null
        if (!httpsPat.isNullOrBlank()) {
            if (!validUrl.startsWith("https://", ignoreCase = true)) {
                return Result.failure(
                    IllegalArgumentException("HTTPS Personal Access Token can only be used with https:// repository URLs")
                )
            }
            if (!isValidPat(httpsPat)) {
                return Result.failure(
                    IllegalArgumentException("HTTPS Personal Access Token must contain printable non-whitespace ASCII characters only")
                )
            }
            rawPat = httpsPat
            encodedPat = Base64.Default.encode("x-access-token:$httpsPat".encodeToByteArray())
        }

        val targetDir = if (validBaseDir == "/") "/$validSlug" else "$validBaseDir/$validSlug"
        val baseParentDir = validBaseDir.substringBeforeLast('/').ifEmpty { "/" }

        val mkdirRequest = CommandRequest(
            executablePath = DEFAULT_MKDIR_EXECUTABLE,
            arguments = listOf("-p", validBaseDir),
            workingDir = baseParentDir,
            label = "Ensure workspaces directory"
        )
        val mkdirResult = executeSafely(mkdirRequest, rawPat, encodedPat).getOrElse {
            return Result.failure(it)
        }
        if (!mkdirResult.succeeded) {
            return Result.failure(
                IllegalStateException(formatFailure("mkdir", mkdirResult, rawPat, encodedPat))
            )
        }

        val cloneArgs = buildList {
            if (encodedPat != null) {
                add("-c")
                add("http.extraHeader=AUTHORIZATION: basic $encodedPat")
            }
            add("clone")
            add("--")
            add(validUrl)
            add(targetDir)
        }

        val cloneRequest = CommandRequest(
            executablePath = gitExecutablePath,
            arguments = cloneArgs,
            workingDir = validBaseDir,
            label = "Git clone $validSlug"
        )
        val cloneResult = executeSafely(cloneRequest, rawPat, encodedPat).getOrElse {
            return Result.failure(it)
        }
        if (!cloneResult.succeeded) {
            return Result.failure(
                IllegalStateException(formatFailure("git clone", cloneResult, rawPat, encodedPat))
            )
        }

        return Result.success(targetDir)
    }

    /**
     * Returns structured status for [workspaceDir] via `git status --porcelain=v1 -b`.
     */
    suspend fun status(workspaceDir: String): Result<GitStatusSnapshot> {
        val validDir = validateWorkspaceDir(workspaceDir).getOrElse { return Result.failure(it) }
        val result = executeGit(
            workingDir = validDir,
            arguments = listOf("status", "--porcelain=v1", "-b"),
            label = "Git status"
        ).getOrElse { return Result.failure(it) }

        return Result.success(GitPorcelainParser.parse(result.stdout))
    }

    /**
     * Returns unified diff output for [workspaceDir], optionally restricted to [staged] changes
     * and/or a validated [relativePath].
     */
    suspend fun diff(
        workspaceDir: String,
        staged: Boolean = false,
        relativePath: String? = null
    ): Result<String> {
        val validDir = validateWorkspaceDir(workspaceDir).getOrElse { return Result.failure(it) }
        val validPath = relativePath?.let {
            validateRelativePath(it).getOrElse { err -> return Result.failure(err) }
        }

        val args = buildList {
            add("diff")
            if (staged) add("--cached")
            if (validPath != null) {
                add("--")
                add(validPath)
            }
        }

        val result = executeGit(
            workingDir = validDir,
            arguments = args,
            label = "Git diff"
        ).getOrElse { return Result.failure(it) }

        return Result.success(redact(result.stdout))
    }

    /**
     * Lists local branch names in [workspaceDir] via `git branch --format=%(refname:short)`.
     */
    suspend fun listBranches(workspaceDir: String): Result<List<String>> {
        val validDir = validateWorkspaceDir(workspaceDir).getOrElse { return Result.failure(it) }
        val result = executeGit(
            workingDir = validDir,
            arguments = listOf("branch", "--format=%(refname:short)"),
            label = "Git branches"
        ).getOrElse { return Result.failure(it) }

        val branches = result.stdout
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        return Result.success(branches)
    }

    /**
     * Switches to [branchName] in [workspaceDir], creating it first when [create] is `true`.
     */
    suspend fun switchBranch(
        workspaceDir: String,
        branchName: String,
        create: Boolean = false
    ): Result<Unit> {
        val validDir = validateWorkspaceDir(workspaceDir).getOrElse { return Result.failure(it) }
        val validBranch = validateBranchName(branchName).getOrElse { return Result.failure(it) }

        val args = if (create) {
            listOf("checkout", "-b", validBranch)
        } else {
            listOf("checkout", validBranch)
        }

        executeGit(
            workingDir = validDir,
            arguments = args,
            label = "Git checkout"
        ).getOrElse { return Result.failure(it) }

        return Result.success(Unit)
    }

    /**
     * Stages either all changes (`relativePaths.isEmpty()`) or specific validated [relativePaths],
     * then creates a local commit with [message].
     */
    suspend fun stageAndCommit(
        workspaceDir: String,
        message: String,
        relativePaths: List<String> = emptyList()
    ): Result<String> {
        val validDir = validateWorkspaceDir(workspaceDir).getOrElse { return Result.failure(it) }
        if (message.isBlank() || message.contains('\u0000')) {
            return Result.failure(
                IllegalArgumentException("Commit message must not be blank or contain NUL bytes")
            )
        }

        val validatedPaths = relativePaths.map { path ->
            validateRelativePath(path).getOrElse { return Result.failure(it) }
        }

        val addArgs = if (validatedPaths.isEmpty()) {
            listOf("add", "-A")
        } else {
            listOf("add", "--") + validatedPaths
        }
        executeGit(
            workingDir = validDir,
            arguments = addArgs,
            label = "Git add"
        ).getOrElse { return Result.failure(it) }

        val commitResult = executeGit(
            workingDir = validDir,
            arguments = listOf("commit", "-m", message),
            label = "Git commit"
        ).getOrElse { return Result.failure(it) }

        return Result.success(redact(commitResult.stdout.trim()))
    }

    private suspend fun executeGit(
        workingDir: String,
        arguments: List<String>,
        label: String
    ): Result<CommandExecutionResult> {
        val request = CommandRequest(
            executablePath = gitExecutablePath,
            arguments = arguments,
            workingDir = workingDir,
            label = label
        )
        val result = executeSafely(request).getOrElse { return Result.failure(it) }
        if (!result.succeeded) {
            val operation = arguments.firstOrNull()?.let { "git $it" } ?: "git"
            return Result.failure(IllegalStateException(formatFailure(operation, result)))
        }
        return Result.success(result)
    }

    private suspend fun executeSafely(
        request: CommandRequest,
        rawPat: String? = null,
        encodedPat: String? = null
    ): Result<CommandExecutionResult> {
        return try {
            Result.success(executor.execute(request))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val msg = e.message?.takeIf { it.isNotBlank() } ?: "Command execution failed"
            Result.failure(IllegalStateException(redact(msg, rawPat, encodedPat)))
        }
    }

    private fun formatFailure(
        operation: String,
        result: CommandExecutionResult,
        rawPat: String? = null,
        encodedPat: String? = null
    ): String {
        val detail = when {
            result.timedOut -> "$operation timed out after ${result.durationMs}ms"
            result.internalErrorCode != -1 -> {
                val errMsg = result.internalErrorMessage?.takeIf { it.isNotBlank() }
                    ?: result.stderr.takeIf { it.isNotBlank() }
                    ?: "internal error ${result.internalErrorCode}"
                "$operation failed (bridge code ${result.internalErrorCode}): $errMsg"
            }
            else -> {
                val errOutput = result.stderr.ifBlank { result.stdout }.trim()
                if (errOutput.isNotEmpty()) {
                    "$operation failed (exit ${result.exitCode}): $errOutput"
                } else {
                    "$operation failed (exit ${result.exitCode})"
                }
            }
        }
        return redact(detail, rawPat, encodedPat)
    }

    private fun redact(
        text: String,
        rawPat: String? = null,
        encodedPat: String? = null
    ): String {
        var sanitized = text
        if (!rawPat.isNullOrEmpty()) {
            sanitized = sanitized.replace(rawPat, REDACTED_PLACEHOLDER)
        }
        if (!encodedPat.isNullOrEmpty()) {
            sanitized = sanitized.replace(encodedPat, REDACTED_PLACEHOLDER)
        }
        sanitized = AUTH_BASIC_HEADER_REGEX.replace(sanitized, "AUTHORIZATION: basic $REDACTED_PLACEHOLDER")
        sanitized = EMBEDDED_URL_CREDS_REGEX.replace(sanitized) { match ->
            "${match.groupValues[1]}$REDACTED_PLACEHOLDER@"
        }
        return secretRedactor(sanitized)
    }

    companion object {
        const val DEFAULT_GIT_EXECUTABLE = "/data/data/com.termux/files/usr/bin/git"
        const val DEFAULT_MKDIR_EXECUTABLE = "/data/data/com.termux/files/usr/bin/mkdir"
        const val DEFAULT_WORKSPACES_BASE_DIR = "/data/data/com.termux/files/home/cinchrt-workspaces"

        private const val MAX_SLUG_LENGTH = 64
        private const val REDACTED_PLACEHOLDER = "[REDACTED]"

        private val SLUG_REGEX = Regex("^[A-Za-z0-9._-]+$")
        private val SSH_USER_REGEX = Regex("^[A-Za-z0-9._-]+$")
        private val BRANCH_REGEX = Regex("^[A-Za-z0-9._/-]+$")
        private val SCP_URL_REGEX = Regex("^[A-Za-z0-9._-]+@[A-Za-z0-9.-]+:[A-Za-z0-9._/~-]+$")
        private val DRIVE_PREFIX_REGEX = Regex("^[A-Za-z]:")
        private val HOST_PORT_REGEX = Regex("^[A-Za-z0-9.-]+(:\\d+)?$")
        private val AUTH_BASIC_HEADER_REGEX = Regex("""AUTHORIZATION:\s*basic\s+\S+""", RegexOption.IGNORE_CASE)
        private val EMBEDDED_URL_CREDS_REGEX = Regex("""(https?://)[^:\s/@]+:[^@\s/]+@""", RegexOption.IGNORE_CASE)

        fun validateWorkspaceDir(workspaceDir: String): Result<String> {
            if (workspaceDir.isBlank()) {
                return Result.failure(IllegalArgumentException("Workspace directory must not be blank"))
            }
            if (hasControlOrNul(workspaceDir)) {
                return Result.failure(IllegalArgumentException("Workspace directory contains control characters"))
            }
            if (workspaceDir.trimStart().startsWith("-")) {
                return Result.failure(IllegalArgumentException("Workspace directory must not start with '-'"))
            }
            if (hasTraversalSegment(workspaceDir)) {
                return Result.failure(IllegalArgumentException("Workspace directory must not contain '..' traversal segments"))
            }
            return Result.success(workspaceDir)
        }

        fun validateSlug(targetSlug: String): Result<String> {
            if (targetSlug.isBlank()) {
                return Result.failure(IllegalArgumentException("Workspace slug must not be blank"))
            }
            if (hasControlOrNul(targetSlug)) {
                return Result.failure(IllegalArgumentException("Workspace slug contains control characters"))
            }
            if (targetSlug.length > MAX_SLUG_LENGTH) {
                return Result.failure(IllegalArgumentException("Workspace slug must not exceed $MAX_SLUG_LENGTH characters"))
            }
            if (targetSlug == "." || targetSlug == ".." || targetSlug.startsWith("-")) {
                return Result.failure(IllegalArgumentException("Workspace slug is reserved or starts with '-'"))
            }
            if (!SLUG_REGEX.matches(targetSlug)) {
                return Result.failure(IllegalArgumentException("Workspace slug contains unsupported characters"))
            }
            return Result.success(targetSlug)
        }

        fun validateRepoUrl(repoUrl: String): Result<String> {
            if (repoUrl.isBlank()) {
                return Result.failure(IllegalArgumentException("Repository URL must not be blank"))
            }
            if (hasControlOrNul(repoUrl) || repoUrl.any { it.isWhitespace() }) {
                return Result.failure(IllegalArgumentException("Repository URL must not contain whitespace or control characters"))
            }
            if (repoUrl.startsWith("-")) {
                return Result.failure(IllegalArgumentException("Repository URL must not start with '-'"))
            }
            if (repoUrl.startsWith("ext::", ignoreCase = true) || repoUrl.startsWith("file://", ignoreCase = true)) {
                return Result.failure(IllegalArgumentException("Unsupported or unsafe repository URL scheme"))
            }

            if (repoUrl.startsWith("https://", ignoreCase = true)) {
                val rest = repoUrl.substring("https://".length)
                val authority = rest.substringBefore('/')
                if (authority.isEmpty() || authority.contains('@') || authority.startsWith("-") || authority.startsWith(".")) {
                    return Result.failure(IllegalArgumentException("HTTPS repository URL must not embed credentials and must include a valid host"))
                }
                if (!HOST_PORT_REGEX.matches(authority)) {
                    return Result.failure(IllegalArgumentException("HTTPS repository URL has an invalid host"))
                }
                return Result.success(repoUrl)
            }

            if (repoUrl.startsWith("ssh://", ignoreCase = true)) {
                val rest = repoUrl.substring("ssh://".length)
                val authority = rest.substringBefore('/')
                if (authority.isEmpty()) {
                    return Result.failure(IllegalArgumentException("SSH repository URL must include a host"))
                }
                val hostPort = if (authority.contains('@')) {
                    val userInfo = authority.substringBefore('@')
                    val hp = authority.substringAfter('@')
                    if (
                        userInfo.isEmpty() ||
                        userInfo.startsWith("-") ||
                        !SSH_USER_REGEX.matches(userInfo) ||
                        hp.contains('@')
                    ) {
                        return Result.failure(IllegalArgumentException("SSH repository URL has invalid userinfo"))
                    }
                    hp
                } else {
                    authority
                }
                if (hostPort.isEmpty() || hostPort.startsWith("-") || hostPort.startsWith(".") || !HOST_PORT_REGEX.matches(hostPort)) {
                    return Result.failure(IllegalArgumentException("SSH repository URL has an invalid host"))
                }
                return Result.success(repoUrl)
            }

            if (SCP_URL_REGEX.matches(repoUrl)) {
                val host = repoUrl.substringAfter('@').substringBefore(':')
                val path = repoUrl.substringAfter(':')
                if (host.startsWith("-") || host.startsWith(".") || hasTraversalSegment(path)) {
                    return Result.failure(IllegalArgumentException("SCP repository URL has an invalid host or path"))
                }
                return Result.success(repoUrl)
            }

            return Result.failure(
                IllegalArgumentException("Repository URL must use https://, ssh://, or SCP-style git@host:path")
            )
        }

        fun validateBranchName(branchName: String): Result<String> {
            if (branchName.isBlank()) {
                return Result.failure(IllegalArgumentException("Branch name must not be blank"))
            }
            if (hasControlOrNul(branchName) || branchName.any { it.isWhitespace() }) {
                return Result.failure(IllegalArgumentException("Branch name must not contain whitespace or control characters"))
            }
            if (branchName.startsWith("-") || branchName.startsWith("/") || branchName.startsWith(".")) {
                return Result.failure(IllegalArgumentException("Branch name has an invalid leading character"))
            }
            if (branchName.contains("..") || branchName.contains("//") || branchName.contains("@{")) {
                return Result.failure(IllegalArgumentException("Branch name contains forbidden ref sequence"))
            }
            if (branchName.endsWith("/") || branchName.endsWith(".lock") || branchName.endsWith(".")) {
                return Result.failure(IllegalArgumentException("Branch name has an invalid trailing suffix"))
            }
            if (!BRANCH_REGEX.matches(branchName)) {
                return Result.failure(IllegalArgumentException("Branch name contains unsupported characters"))
            }
            return Result.success(branchName)
        }

        fun validateRelativePath(relativePath: String): Result<String> {
            if (relativePath.isBlank()) {
                return Result.failure(IllegalArgumentException("Relative path must not be blank"))
            }
            if (hasControlOrNul(relativePath)) {
                return Result.failure(IllegalArgumentException("Relative path contains control characters"))
            }
            if (relativePath.startsWith("/") || relativePath.startsWith("\\")) {
                return Result.failure(IllegalArgumentException("Relative path must not be absolute"))
            }
            if (DRIVE_PREFIX_REGEX.containsMatchIn(relativePath)) {
                return Result.failure(IllegalArgumentException("Relative path must not include a drive prefix"))
            }
            if (relativePath.trimStart().startsWith("-")) {
                return Result.failure(IllegalArgumentException("Relative path must not start with '-'"))
            }
            if (hasTraversalSegment(relativePath)) {
                return Result.failure(IllegalArgumentException("Relative path must not contain '..' traversal segments"))
            }
            return Result.success(relativePath)
        }

        private fun isValidPat(pat: String): Boolean {
            return pat.isNotEmpty() && pat.all { ch -> ch.code in 0x21..0x7E }
        }

        private fun hasControlOrNul(value: String): Boolean {
            return value.any { ch -> ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F }
        }

        private fun hasTraversalSegment(path: String): Boolean {
            return path.split('/', '\\').any { it == ".." }
        }
    }
}
