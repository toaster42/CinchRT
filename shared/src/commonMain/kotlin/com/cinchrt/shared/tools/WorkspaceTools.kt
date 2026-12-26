package com.cinchrt.shared.tools

import com.cinchrt.shared.workspace.UnifiedDiffApplier
import com.cinchrt.shared.workspace.WorkspaceDefaults
import com.cinchrt.shared.workspace.WorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspacePathConfiner
import com.cinchrt.shared.workspace.WorkspaceSearchEngine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject

/**
 * Lists files and directories within the active workspace while skipping ignored build/VCS folders.
 */
class ListFilesTool(
    private val fileSystemProvider: () -> WorkspaceFileSystem?
) : AgentTool {
    constructor(fileSystem: WorkspaceFileSystem) : this({ fileSystem })

    override val name: String = TOOL_NAME
    override val description: String =
        "List files and directories inside the active workspace up to a bounded depth."

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult = runToolWithValidation(name) {
        val rawPath = ToolArguments.optionalString(arguments, "path", "") ?: ""
        val normalizedPath = WorkspacePathConfiner.normalizeRelativePath(rawPath, allowRoot = true)
            .getOrElse { err ->
                throw InvalidToolArgumentsException(err.message ?: "Invalid path")
            }
        val maxDepth = ToolArguments.optionalInt(
            arguments = arguments,
            key = "maxDepth",
            default = WorkspaceDefaults.DEFAULT_MAX_DEPTH,
            min = 0,
            max = MAX_DEPTH_CAP
        )
        val includeHidden = ToolArguments.optionalBoolean(
            arguments = arguments,
            key = "includeHidden",
            default = false
        )

        val fileSystem = fileSystemProvider()
            ?: return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "No active workspace is available",
                errorCode = ToolErrorCodes.WORKSPACE_REQUIRED
            )

        val entries = fileSystem.listFiles(
            relativePath = normalizedPath,
            maxDepth = maxDepth,
            includeHidden = includeHidden
        ).getOrElse { error ->
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = error.message ?: "Failed to list files",
                errorCode = mapListErrorCode(error),
                metadata = mapOf("path" to normalizedPath.ifEmpty { "." })
            )
        }

        val rendered = if (entries.isEmpty()) {
            "(empty)"
        } else {
            entries.joinToString("\n") { entry ->
                if (entry.isDirectory) {
                    "${entry.relativePath}/"
                } else {
                    "${entry.relativePath} (${entry.sizeBytes} bytes)"
                }
            }
        }

        ToolExecutionResult(
            toolName = name,
            success = true,
            output = rendered,
            metadata = mapOf(
                "path" to normalizedPath.ifEmpty { "." },
                "count" to entries.size.toString(),
                "maxDepth" to maxDepth.toString(),
                "includeHidden" to includeHidden.toString()
            )
        )
    }

    companion object {
        const val TOOL_NAME = "list_files"
        const val MAX_DEPTH_CAP = 16
    }
}

/**
 * Reads a bounded 1-based line range from a UTF-8 text file within the active workspace.
 */
class ReadFileTool(
    private val fileSystemProvider: () -> WorkspaceFileSystem?,
    private val maxReadBytes: Int = WorkspaceDefaults.DEFAULT_MAX_READ_BYTES
) : AgentTool {
    constructor(
        fileSystem: WorkspaceFileSystem,
        maxReadBytes: Int = WorkspaceDefaults.DEFAULT_MAX_READ_BYTES
    ) : this({ fileSystem }, maxReadBytes)

    override val name: String = TOOL_NAME
    override val description: String =
        "Read 1-based line-numbered content from a text file in the active workspace."

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult = runToolWithValidation(name) {
        val rawPath = ToolArguments.requiredNonBlankString(arguments, "path")
        val normalizedPath = WorkspacePathConfiner.normalizeRelativePath(rawPath, allowRoot = false)
            .getOrElse { err ->
                throw InvalidToolArgumentsException(err.message ?: "Invalid file path")
            }

        val startLine = ToolArguments.optionalInt(
            arguments = arguments,
            key = "startLine",
            default = 1,
            min = 1
        )
        val defaultEndLine = (startLine.toLong() + DEFAULT_LINE_SPAN - 1L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val endLine = ToolArguments.optionalInt(
            arguments = arguments,
            key = "endLine",
            default = defaultEndLine,
            min = 1
        )
        if (endLine < startLine) {
            throw InvalidToolArgumentsException(
                "Argument 'endLine' ($endLine) must be >= 'startLine' ($startLine)"
            )
        }

        val fileSystem = fileSystemProvider()
            ?: return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "No active workspace is available",
                errorCode = ToolErrorCodes.WORKSPACE_REQUIRED
            )

        val bytes = fileSystem.readFileBytes(
            relativePath = normalizedPath,
            maxBytes = maxReadBytes
        ).getOrElse { error ->
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = error.message ?: "Failed to read '$normalizedPath'",
                errorCode = mapReadErrorCode(error),
                metadata = mapOf("path" to normalizedPath)
            )
        }

        if (bytes.size > maxReadBytes) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "File '$normalizedPath' size (${bytes.size} bytes) exceeds limit ($maxReadBytes bytes)",
                errorCode = ToolErrorCodes.FILE_TOO_LARGE,
                metadata = mapOf("path" to normalizedPath)
            )
        }

        if (isProbablyBinary(bytes)) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "Cannot read binary file '$normalizedPath'",
                errorCode = ToolErrorCodes.BINARY_FILE,
                metadata = mapOf("path" to normalizedPath)
            )
        }

        val lines = splitTextLines(bytes.decodeToString())
        val cappedEndLine = minOf(endLine.toLong(), startLine.toLong() + MAX_LINE_SPAN - 1L).toInt()
        if (lines.isEmpty() || startLine > lines.size) {
            return ToolExecutionResult(
                toolName = name,
                success = true,
                output = "",
                metadata = mapOf(
                    "path" to normalizedPath,
                    "startLine" to startLine.toString(),
                    "endLine" to "0",
                    "totalLines" to lines.size.toString(),
                    "returnedLines" to "0",
                    "truncated" to (cappedEndLine < endLine).toString()
                )
            )
        }

        val actualEnd = minOf(cappedEndLine, lines.size)
        val formatted = buildString {
            for (lineIndex in (startLine - 1) until actualEnd) {
                if (lineIndex > startLine - 1) append('\n')
                append(lineIndex + 1)
                append(": ")
                append(lines[lineIndex])
            }
        }
        val returnedLines = actualEnd - startLine + 1
        val truncated = actualEnd < lines.size || cappedEndLine < endLine

        ToolExecutionResult(
            toolName = name,
            success = true,
            output = formatted,
            metadata = mapOf(
                "path" to normalizedPath,
                "startLine" to startLine.toString(),
                "endLine" to actualEnd.toString(),
                "totalLines" to lines.size.toString(),
                "returnedLines" to returnedLines.toString(),
                "truncated" to truncated.toString()
            )
        )
    }

    companion object {
        const val TOOL_NAME = "read_file"
        const val DEFAULT_LINE_SPAN = 200
        const val MAX_LINE_SPAN = 400
    }
}

/**
 * Performs bounded literal or regex text search across non-binary workspace files.
 */
class SearchFilesTool(
    private val fileSystemProvider: () -> WorkspaceFileSystem?
) : AgentTool {
    constructor(fileSystem: WorkspaceFileSystem) : this({ fileSystem })

    override val name: String = TOOL_NAME
    override val description: String =
        "Search text or regular expression matches across files in the active workspace."

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult = runToolWithValidation(name) {
        val query = ToolArguments.requiredNonBlankString(arguments, "query")
        val rawPath = ToolArguments.optionalString(arguments, "path", "") ?: ""
        val normalizedPath = WorkspacePathConfiner.normalizeRelativePath(rawPath, allowRoot = true)
            .getOrElse { err ->
                throw InvalidToolArgumentsException(err.message ?: "Invalid search root path")
            }
        val isRegex = ToolArguments.optionalBoolean(
            arguments = arguments,
            key = "isRegex",
            default = false
        )
        val maxResults = ToolArguments.optionalInt(
            arguments = arguments,
            key = "maxResults",
            default = DEFAULT_MAX_RESULTS,
            min = 1
        )

        val fileSystem = fileSystemProvider()
            ?: return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "No active workspace is available",
                errorCode = ToolErrorCodes.WORKSPACE_REQUIRED
            )

        val matches = WorkspaceSearchEngine.search(
            fileSystem = fileSystem,
            query = query,
            relativeRoot = normalizedPath,
            isRegex = isRegex,
            maxResults = maxResults
        ).getOrElse { error ->
            val code = if (error is IllegalArgumentException) {
                ToolErrorCodes.INVALID_ARGUMENTS
            } else {
                ToolErrorCodes.SEARCH_FAILED
            }
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = error.message ?: "Search failed",
                errorCode = code,
                metadata = mapOf("path" to normalizedPath.ifEmpty { "." })
            )
        }

        val rendered = if (matches.isEmpty()) {
            "No matches found"
        } else {
            matches.joinToString("\n") { match ->
                "${match.relativePath}:${match.lineNumber}: ${match.lineText}"
            }
        }

        ToolExecutionResult(
            toolName = name,
            success = true,
            output = rendered,
            metadata = mapOf(
                "query" to query,
                "path" to normalizedPath.ifEmpty { "." },
                "isRegex" to isRegex.toString(),
                "matchCount" to matches.size.toString()
            )
        )
    }

    companion object {
        const val TOOL_NAME = "search_files"
        const val DEFAULT_MAX_RESULTS = 100
    }
}

/**
 * Validates and optionally applies a unified diff patch to a single file inside the active workspace.
 */
class ApplyPatchTool(
    private val fileSystemProvider: () -> WorkspaceFileSystem?,
    private val maxReadBytes: Int = WorkspaceDefaults.DEFAULT_MAX_READ_BYTES
) : AgentTool {
    constructor(
        fileSystem: WorkspaceFileSystem,
        maxReadBytes: Int = WorkspaceDefaults.DEFAULT_MAX_READ_BYTES
    ) : this({ fileSystem }, maxReadBytes)

    override val name: String = TOOL_NAME
    override val description: String =
        "Validate or apply a unified diff patch to a file in the active workspace."

    /** One invocation only. Preview bytes never enter tool arguments, results, or chat history. */
    internal fun boundToTurn(requirePreview: Boolean, checkWorkspace: () -> Unit): AgentTool {
        val fs = fileSystemProvider()
        var previewBytes: ByteArray? = null
        return object : AgentTool by this {
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult =
                executePatch(arguments, { fs }) { bytes, dryRun ->
                    checkWorkspace()
                    when {
                        dryRun -> { previewBytes = bytes.copyOf(); true }
                        requirePreview -> bytes.contentEquals(previewBytes)
                        else -> true
                    }
                }
        }
    }

    override suspend fun execute(arguments: JsonObject) = executePatch(arguments, fileSystemProvider)

    private suspend fun executePatch(
        arguments: JsonObject,
        workspace: () -> WorkspaceFileSystem?,
        validate: (ByteArray, Boolean) -> Boolean = { _, _ -> true }
    ): ToolExecutionResult = runToolWithValidation(name) {
        val rawPath = ToolArguments.requiredNonBlankString(arguments, "path")
        val normalizedPath = WorkspacePathConfiner.normalizeRelativePath(rawPath, allowRoot = false)
            .getOrElse { err ->
                throw InvalidToolArgumentsException(err.message ?: "Invalid patch target path")
            }
        val patch = ToolArguments.requiredNonBlankString(arguments, "patch")
        val dryRun = ToolArguments.optionalBoolean(
            arguments = arguments,
            key = "dryRun",
            default = false
        )

        val fileSystem = workspace()
            ?: return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "No active workspace is available",
                errorCode = ToolErrorCodes.WORKSPACE_REQUIRED
            )

        val originalBytes = fileSystem.readFileBytes(
            relativePath = normalizedPath,
            maxBytes = maxReadBytes
        ).getOrElse { error ->
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = error.message ?: "Failed to read '$normalizedPath'",
                errorCode = mapReadErrorCode(error),
                metadata = mapOf("path" to normalizedPath)
            )
        }

        if (isProbablyBinary(originalBytes)) {
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = "Cannot patch binary file '$normalizedPath'",
                errorCode = ToolErrorCodes.BINARY_FILE,
                metadata = mapOf("path" to normalizedPath)
            )
        }

        val originalText = originalBytes.decodeToString()
        val applyResult = UnifiedDiffApplier.apply(
            originalText = originalText,
            unifiedPatch = patch,
            path = normalizedPath,
            dryRun = dryRun
        )
        val patchOutcome = applyResult.getOrElse { error ->
            return ToolExecutionResult(
                toolName = name,
                success = false,
                output = error.message ?: "Patch conflict on '$normalizedPath'",
                errorCode = ToolErrorCodes.PATCH_CONFLICT,
                metadata = mapOf(
                    "path" to normalizedPath,
                    "dryRun" to dryRun.toString()
                )
            )
        }

        currentCoroutineContext().ensureActive()
        if (!validate(originalBytes, dryRun)) {
            return ToolExecutionResult(name, false, "Patch target changed. Request a new preview.", ToolErrorCodes.PATCH_CONFLICT)
        }
        if (!dryRun) {
            val updatedBytes = (patchOutcome.previewContent ?: "").encodeToByteArray()
            fileSystem.writeFileBytes(normalizedPath, updatedBytes).getOrElse { error ->
                return ToolExecutionResult(
                    toolName = name,
                    success = false,
                    output = error.message ?: "Failed to write patched file '$normalizedPath'",
                    errorCode = ToolErrorCodes.WRITE_FAILED,
                    metadata = mapOf("path" to normalizedPath)
                )
            }
        }

        val actionWord = if (dryRun) "Dry-run validated" else "Applied"
        val summary = "$actionWord patch on '${patchOutcome.path}': " +
            "${patchOutcome.hunksApplied} hunk(s), +${patchOutcome.linesAdded}/-${patchOutcome.linesRemoved} line(s)"

        ToolExecutionResult(
            toolName = name,
            success = true,
            output = summary,
            metadata = mapOf(
                "path" to patchOutcome.path,
                "dryRun" to patchOutcome.dryRun.toString(),
                "applied" to patchOutcome.applied.toString(),
                "hunksApplied" to patchOutcome.hunksApplied.toString(),
                "linesAdded" to patchOutcome.linesAdded.toString(),
                "linesRemoved" to patchOutcome.linesRemoved.toString()
            )
        )
    }

    companion object {
        const val TOOL_NAME = "apply_patch"
    }
}

private const val BINARY_SAMPLE_BYTES = 8 * 1024

private fun isProbablyBinary(bytes: ByteArray): Boolean {
    val limit = minOf(bytes.size, BINARY_SAMPLE_BYTES)
    for (i in 0 until limit) {
        if (bytes[i] == 0.toByte()) {
            return true
        }
    }
    return false
}

private fun splitTextLines(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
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

private fun mapReadErrorCode(error: Throwable): String {
    val message = error.message.orEmpty().lowercase()
    return when {
        "exceeds maxbytes" in message || "too large" in message -> ToolErrorCodes.FILE_TOO_LARGE
        "not found" in message || "does not exist" in message -> ToolErrorCodes.FILE_NOT_FOUND
        else -> ToolErrorCodes.READ_FAILED
    }
}

private fun mapListErrorCode(error: Throwable): String {
    val message = error.message.orEmpty().lowercase()
    return if ("not found" in message || "does not exist" in message) {
        ToolErrorCodes.FILE_NOT_FOUND
    } else {
        ToolErrorCodes.LIST_FAILED
    }
}
