package com.cinchrt.app.workspace

import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.workspace.WorkspaceDefaults
import com.cinchrt.shared.workspace.WorkspaceFileEntry
import com.cinchrt.shared.workspace.WorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.coroutines.CancellationException
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.io.encoding.Base64

/**
 * Fallback [WorkspaceFileSystem] for `TERMUX_POSIX` workspaces that do not have a linked SAF tree URI.
 *
 * Every path is validated through [WorkspacePathConfiner.normalizeRelativePath] before dispatching
 * via [CommandExecutor]. All path and payload values are passed strictly as positional arguments
 * (`_ "$1" "$2"`) to `/data/data/com.termux/files/usr/bin/sh` with zero shell interpolation.
 */
class TermuxBridgeWorkspaceFileSystem(
    private val workspaceDir: String,
    private val executor: CommandExecutor,
    private val shExecutablePath: String = DEFAULT_SH_EXECUTABLE,
    private val maxListEntries: Int = WorkspaceDefaults.DEFAULT_MAX_LIST_ENTRIES,
    private val maxBridgeReadBytes: Int = DEFAULT_MAX_BRIDGE_READ_BYTES,
    private val maxBridgeWriteBytes: Int = DEFAULT_MAX_BRIDGE_WRITE_BYTES,
) : WorkspaceFileSystem {

    init {
        require(maxListEntries > 0) { "maxListEntries must be positive (got $maxListEntries)" }
        require(maxBridgeReadBytes > 0) { "maxBridgeReadBytes must be positive" }
        require(maxBridgeWriteBytes > 0) { "maxBridgeWriteBytes must be positive" }
    }

    override suspend fun listFiles(
        relativePath: String,
        maxDepth: Int,
        includeHidden: Boolean,
    ): Result<List<WorkspaceFileEntry>> = runCancellableCatching {
        require(maxDepth >= 0) { "maxDepth must be >= 0 (got $maxDepth)" }
        val validRoot = validateWorkspaceDir(workspaceDir)
        val normalized = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = relativePath,
            allowRoot = true,
        ).getOrThrow()

        val targetArg = if (normalized.isEmpty()) "." else normalized
        val includeHiddenArg = if (includeHidden) "1" else "0"
        val result = executeShell(
            workingDir = validRoot,
            script = LIST_FILES_SCRIPT,
            positionalArgs = listOf(targetArg, maxDepth.toString(), includeHiddenArg),
            label = "List workspace files",
        )

        if (!result.succeeded) {
            when (result.exitCode) {
                EXIT_NOT_FOUND -> throw FileNotFoundException("Directory not found: $normalized")
                EXIT_NOT_A_DIR_OR_FILE -> throw IllegalArgumentException("Path is not a directory: $normalized")
                EXIT_CONFINEMENT -> throw IllegalArgumentException(
                    formatConfinementFailure(normalized, result),
                )
                else -> throw IllegalStateException(formatExecutionFailure("listFiles", result))
            }
        }

        if (maxDepth == 0) {
            return@runCancellableCatching emptyList()
        }

        parseListOutput(
            stdout = result.stdout,
            includeHidden = includeHidden,
        )
    }

    override suspend fun readFileBytes(
        relativePath: String,
        maxBytes: Int,
    ): Result<ByteArray> = runCancellableCatching {
        require(maxBytes > 0) { "maxBytes must be positive (got $maxBytes)" }
        val validRoot = validateWorkspaceDir(workspaceDir)
        val normalized = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = relativePath,
            allowRoot = false,
        ).getOrThrow()

        val effectiveMaxBytes = minOf(maxBytes, maxBridgeReadBytes)
        val result = executeShell(
            workingDir = validRoot,
            script = READ_FILE_SCRIPT,
            positionalArgs = listOf(normalized, effectiveMaxBytes.toString()),
            label = "Read workspace file",
        )

        if (!result.succeeded) {
            when (result.exitCode) {
                EXIT_NOT_FOUND -> throw FileNotFoundException("File not found: $normalized")
                EXIT_NOT_A_DIR_OR_FILE -> throw IllegalArgumentException("Path is not a regular file: $normalized")
                EXIT_SIZE_LIMIT -> throw IllegalArgumentException(
                    "File '$normalized' exceeds maxBytes ($effectiveMaxBytes)",
                )
                EXIT_CONFINEMENT -> throw IllegalArgumentException(
                    formatConfinementFailure(normalized, result),
                )
                else -> throw IllegalStateException(formatExecutionFailure("readFileBytes", result))
            }
        }

        if (result.stdoutTruncated) {
            throw IllegalStateException(
                "Termux bridge output truncated while reading '$normalized' (exceeds binder limit)",
            )
        }

        val cleanedBase64 = result.stdout.filterNot { it.isWhitespace() }
        val decoded = if (cleanedBase64.isEmpty()) {
            ByteArray(0)
        } else {
            runCatching { Base64.Default.decode(cleanedBase64) }.getOrElse { err ->
                throw IOException("Failed to decode Base64 payload for '$normalized'", err)
            }
        }

        require(decoded.size <= effectiveMaxBytes) {
            "File '$normalized' size (${decoded.size} bytes) exceeds maxBytes ($effectiveMaxBytes)"
        }
        decoded
    }

    override suspend fun writeFileBytes(
        relativePath: String,
        bytes: ByteArray,
    ): Result<Unit> = runCancellableCatching {
        val validRoot = validateWorkspaceDir(workspaceDir)
        val normalized = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = relativePath,
            allowRoot = false,
        ).getOrThrow()

        require(bytes.size <= maxBridgeWriteBytes) {
            "Payload (${bytes.size} bytes) exceeds Termux bridge write limit ($maxBridgeWriteBytes bytes)"
        }

        val encodedPayload = Base64.Default.encode(bytes)
        val result = executeShell(
            workingDir = validRoot,
            script = WRITE_FILE_SCRIPT,
            positionalArgs = listOf(normalized, encodedPayload),
            label = "Write workspace file",
        )

        if (!result.succeeded) {
            when (result.exitCode) {
                EXIT_NOT_A_DIR_OR_FILE -> throw IllegalArgumentException(
                    "Cannot overwrite a directory with file bytes: $normalized",
                )
                EXIT_CONFINEMENT -> throw IllegalArgumentException(
                    formatConfinementFailure(normalized, result),
                )
                else -> throw IllegalStateException(formatExecutionFailure("writeFileBytes", result))
            }
        }
    }

    override suspend fun exists(relativePath: String): Boolean {
        val validRoot = runCatching { validateWorkspaceDir(workspaceDir) }.getOrNull() ?: return false
        val normalized = WorkspacePathConfiner.normalizeRelativePath(
            rawPath = relativePath,
            allowRoot = true,
        ).getOrNull() ?: return false

        val targetArg = if (normalized.isEmpty()) "." else normalized
        val result = try {
            executeShell(
                workingDir = validRoot,
                script = EXISTS_SCRIPT,
                positionalArgs = listOf(targetArg),
                label = "Check workspace path existence",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return false
        }
        return result.succeeded
    }

    private suspend fun executeShell(
        workingDir: String,
        script: String,
        positionalArgs: List<String>,
        label: String,
    ): CommandExecutionResult {
        val request = CommandRequest(
            executablePath = shExecutablePath,
            arguments = listOf("-c", script, "_") + positionalArgs,
            workingDir = workingDir,
            label = label,
        )
        return executor.execute(request)
    }

    private fun parseListOutput(
        stdout: String,
        includeHidden: Boolean,
    ): List<WorkspaceFileEntry> {
        val entries = ArrayList<WorkspaceFileEntry>()
        for (rawLine in stdout.lineSequence()) {
            if (rawLine.isBlank()) continue
            val parts = rawLine.split('\t', limit = 3)
            if (parts.size != 3) continue

            val typeCode = parts[0].trim()
            if (typeCode != "d" && typeCode != "f") continue
            val sizeBytes = parts[1].trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val candidatePath = parts[2].trim().removePrefix("./")
            if (candidatePath.isEmpty() || candidatePath == ".") continue

            val normalized = WorkspacePathConfiner.normalizeRelativePath(
                rawPath = candidatePath,
                allowRoot = false,
            ).getOrNull() ?: continue

            val segments = normalized.split('/')
            if (segments.any { it in WorkspaceDefaults.IGNORED_DIRECTORIES }) continue
            if (!includeHidden && segments.any { it.startsWith(".") }) continue

            val isDirectory = typeCode == "d"
            entries.add(
                WorkspaceFileEntry(
                    relativePath = normalized,
                    isDirectory = isDirectory,
                    sizeBytes = if (isDirectory) 0L else sizeBytes,
                ),
            )
            if (entries.size >= maxListEntries) break
        }
        entries.sortBy { it.relativePath }
        return entries
    }

    private fun validateWorkspaceDir(dir: String): String {
        require(dir.isNotBlank()) { "Termux workspace directory must not be blank" }
        require(dir.none { ch -> ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F }) {
            "Termux workspace directory contains control characters"
        }
        require(!dir.trimStart().startsWith("-")) {
            "Termux workspace directory must not start with '-'"
        }
        require(dir.split('/', '\\').none { it == ".." }) {
            "Termux workspace directory must not contain '..' traversal segments"
        }
        return dir
    }

    private fun formatConfinementFailure(
        normalizedPath: String,
        result: CommandExecutionResult,
    ): String {
        val detail = result.stderr.trim().ifEmpty { "Symlink or workspace root confinement violation" }
        return "$detail: $normalizedPath"
    }

    private fun formatExecutionFailure(
        operation: String,
        result: CommandExecutionResult,
    ): String {
        val detail = when {
            result.timedOut -> "$operation timed out after ${result.durationMs}ms"
            result.internalErrorCode != -1 -> {
                result.internalErrorMessage?.takeIf { it.isNotBlank() }
                    ?: result.stderr.takeIf { it.isNotBlank() }
                    ?: "bridge error ${result.internalErrorCode}"
            }
            else -> {
                val err = result.stderr.ifBlank { result.stdout }.trim()
                if (err.isNotEmpty()) "exit ${result.exitCode}: $err" else "exit ${result.exitCode}"
            }
        }
        return "Termux $operation failed ($detail)"
    }

    private inline fun <T> runCancellableCatching(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }

    companion object {
        const val DEFAULT_SH_EXECUTABLE = "/data/data/com.termux/files/usr/bin/sh"
        const val DEFAULT_MAX_BRIDGE_READ_BYTES = 72 * 1024
        const val DEFAULT_MAX_BRIDGE_WRITE_BYTES = 64 * 1024

        private const val EXIT_NOT_FOUND = 2
        private const val EXIT_NOT_A_DIR_OR_FILE = 3
        private const val EXIT_SIZE_LIMIT = 4
        private const val EXIT_CONFINEMENT = 5

        private const val ROOT_CONFINEMENT_HELPERS =
            "_cr_init_root() {\n" +
                "  _cr_root=\$(cd -P -- . && pwd -P)\n" +
                "  case \"\$_cr_root\" in\n" +
                "    /) _cr_prefix=\"/\" ;;\n" +
                "    *) _cr_prefix=\"\$_cr_root/\" ;;\n" +
                "  esac\n" +
                "}\n" +
                "_cr_is_inside_root() {\n" +
                "  case \"\$1\" in\n" +
                "    \"\$_cr_root\"|\"\$_cr_prefix\"*) return 0 ;;\n" +
                "    *) return 1 ;;\n" +
                "  esac\n" +
                "}\n" +
                "_cr_verify_parent_ancestors() {\n" +
                "  _cr_probe=\$(dirname -- \"\$1\")\n" +
                "  while [ \"\$_cr_probe\" != \".\" ] && [ ! -e \"\$_cr_probe\" ] && [ ! -L \"\$_cr_probe\" ]; do\n" +
                "    _cr_probe=\$(dirname -- \"\$_cr_probe\")\n" +
                "  done\n" +
                "  if [ -L \"\$_cr_probe\" ] && [ ! -e \"\$_cr_probe\" ]; then\n" +
                "    echo \"Broken symbolic link in parent path\" >&2\n" +
                "    exit 5\n" +
                "  fi\n" +
                "  if [ ! -d \"\$_cr_probe\" ]; then\n" +
                "    echo \"Parent path is not a directory\" >&2\n" +
                "    exit 3\n" +
                "  fi\n" +
                "  _cr_probe_real=\$(cd -P -- \"\$_cr_probe\" && pwd -P)\n" +
                "  if ! _cr_is_inside_root \"\$_cr_probe_real\"; then\n" +
                "    echo \"Path escapes workspace root\" >&2\n" +
                "    exit 5\n" +
                "  fi\n" +
                "}\n"

        internal const val EXISTS_SCRIPT =
            "set -eu\n" +
                ROOT_CONFINEMENT_HELPERS +
                "target=\"\$1\"\n" +
                "_cr_init_root\n" +
                "if [ \"\$target\" != \".\" ]; then\n" +
                "  if [ -L \"\$target\" ]; then\n" +
                "    exit 1\n" +
                "  fi\n" +
                "  ( _cr_verify_parent_ancestors \"\$target\" ) >/dev/null 2>&1 || exit 1\n" +
                "fi\n" +
                "if [ ! -e \"\$target\" ]; then\n" +
                "  exit 1\n" +
                "fi\n" +
                "if [ -d \"\$target\" ]; then\n" +
                "  target_real=\$(cd -P -- \"\$target\" && pwd -P)\n" +
                "  _cr_is_inside_root \"\$target_real\" || exit 1\n" +
                "fi\n"

        internal const val LIST_FILES_SCRIPT =
            "set -eu\n" +
                ROOT_CONFINEMENT_HELPERS +
                "target=\"\$1\"\n" +
                "depth=\"\$2\"\n" +
                "include_hidden=\"\$3\"\n" +
                "_cr_init_root\n" +
                "if [ \"\$target\" != \".\" ]; then\n" +
                "  if [ -L \"\$target\" ]; then\n" +
                "    echo \"Refusing to list symbolic link\" >&2\n" +
                "    exit 5\n" +
                "  fi\n" +
                "  _cr_verify_parent_ancestors \"\$target\"\n" +
                "fi\n" +
                "if [ ! -e \"\$target\" ]; then\n" +
                "  echo \"Directory not found\" >&2\n" +
                "  exit 2\n" +
                "fi\n" +
                "if [ ! -d \"\$target\" ]; then\n" +
                "  echo \"Path is not a directory\" >&2\n" +
                "  exit 3\n" +
                "fi\n" +
                "target_real=\$(cd -P -- \"\$target\" && pwd -P)\n" +
                "if ! _cr_is_inside_root \"\$target_real\"; then\n" +
                "  echo \"Target directory escapes workspace root\" >&2\n" +
                "  exit 5\n" +
                "fi\n" +
                "if [ \"\$depth\" -eq 0 ]; then\n" +
                "  exit 0\n" +
                "fi\n" +
                "case \"\$target\" in\n" +
                "  .|./*) find_target=\"\$target\" ;;\n" +
                "  *) find_target=\"./\$target\" ;;\n" +
                "esac\n" +
                "if [ \"\$include_hidden\" = \"1\" ]; then\n" +
                "  find \"\$find_target\" -mindepth 1 -maxdepth \"\$depth\" \\( -name .git -o -name build -o -name .gradle -o -name node_modules -o -type l \\) -prune -o \\( -type d -o -type f \\) -printf '%y\\t%s\\t%p\\n'\n" +
                "else\n" +
                "  find \"\$find_target\" -mindepth 1 -maxdepth \"\$depth\" \\( -name .git -o -name build -o -name .gradle -o -name node_modules -o -name '.*' -o -type l \\) -prune -o \\( -type d -o -type f \\) -printf '%y\\t%s\\t%p\\n'\n" +
                "fi\n"

        internal const val READ_FILE_SCRIPT =
            "set -eu\n" +
                ROOT_CONFINEMENT_HELPERS +
                "target=\"\$1\"\n" +
                "max_bytes=\"\$2\"\n" +
                "_cr_init_root\n" +
                "if [ -L \"\$target\" ]; then\n" +
                "  echo \"Refusing to read symbolic link\" >&2\n" +
                "  exit 5\n" +
                "fi\n" +
                "_cr_verify_parent_ancestors \"\$target\"\n" +
                "if [ ! -e \"\$target\" ]; then\n" +
                "  echo \"File not found\" >&2\n" +
                "  exit 2\n" +
                "fi\n" +
                "if [ ! -f \"\$target\" ]; then\n" +
                "  echo \"Path is not a regular file\" >&2\n" +
                "  exit 3\n" +
                "fi\n" +
                "size=\$(wc -c < \"\$target\")\n" +
                "if [ \"\$size\" -gt \"\$max_bytes\" ]; then\n" +
                "  echo \"File exceeds maxBytes\" >&2\n" +
                "  exit 4\n" +
                "fi\n" +
                "base64 < \"\$target\" | tr -d '\\r\\n'\n"

        internal const val WRITE_FILE_SCRIPT =
            "set -eu\n" +
                ROOT_CONFINEMENT_HELPERS +
                "target=\"\$1\"\n" +
                "payload_b64=\"\$2\"\n" +
                "_cr_init_root\n" +
                "if [ -L \"\$target\" ]; then\n" +
                "  echo \"Refusing to write through symbolic link\" >&2\n" +
                "  exit 5\n" +
                "fi\n" +
                "_cr_verify_parent_ancestors \"\$target\"\n" +
                "if [ -d \"\$target\" ]; then\n" +
                "  echo \"Cannot overwrite directory\" >&2\n" +
                "  exit 3\n" +
                "fi\n" +
                "parent=\$(dirname -- \"\$target\")\n" +
                "mkdir -p -- \"\$parent\"\n" +
                "parent_real=\$(cd -P -- \"\$parent\" && pwd -P)\n" +
                "if ! _cr_is_inside_root \"\$parent_real\"; then\n" +
                "  echo \"Resolved parent escapes workspace root\" >&2\n" +
                "  exit 5\n" +
                "fi\n" +
                "tmp=\"\${target}.cinchrt-tmp.\$\$\"\n" +
                "if [ -L \"\$tmp\" ]; then\n" +
                "  echo \"Refusing to write through symbolic link temp file\" >&2\n" +
                "  exit 5\n" +
                "fi\n" +
                "trap 'rm -f -- \"\$tmp\"' EXIT\n" +
                "printf '%s' \"\$payload_b64\" | base64 -d > \"\$tmp\"\n" +
                "mv -f -- \"\$tmp\" \"\$target\"\n" +
                "trap - EXIT\n"
    }
}
