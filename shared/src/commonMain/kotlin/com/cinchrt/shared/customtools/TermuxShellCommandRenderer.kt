package com.cinchrt.shared.customtools

import com.cinchrt.shared.workspace.WorkspacePathConfiner
import kotlinx.serialization.json.JsonPrimitive

/**
 * Validates and renders [CustomToolBackend.TermuxShell] definitions into POSIX-safe
 * single-quoted `exec` command lines with `CINCHRT_ARG_<UPPER_SNAKE>` environment bindings.
 */
object TermuxShellCommandRenderer {
    const val MIN_TIMEOUT_SEC: Int = 1
    const val MAX_TIMEOUT_SEC: Int = 300
    const val ENV_VAR_PREFIX: String = "CINCHRT_ARG_"

    private val placeholderRegex = Regex("\\{\\{([^{}]*)\\}\\}")
    private val forbiddenExecutableChars = setOf(
        ';', '&', '|', '$', '`', '>', '<', '(', ')', '\'', '"', '\\',
        '*', '?', '{', '}', '[', ']', '~', '!', '#'
    )

    /**
     * Quotes [value] as a single literal POSIX shell token so metacharacters such as
     * `;`, `$()`, backticks, quotes, and spaces cannot be interpreted by `/bin/sh`.
     */
    fun posixSingleQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    /**
     * Validates a [CustomToolBackend.TermuxShell] configuration against [parameters]
     * without requiring runtime argument values.
     */
    fun validateBackend(
        parameters: List<CustomToolParameter>,
        backend: CustomToolBackend.TermuxShell
    ): Result<Unit> = runCatching {
        validateExecutable(backend.executable)
        WorkspacePathConfiner.normalizeRelativePath(backend.workingDir, allowRoot = true).getOrThrow()
        require(backend.timeoutSec in MIN_TIMEOUT_SEC..MAX_TIMEOUT_SEC) {
            "timeoutSec must be in $MIN_TIMEOUT_SEC..$MAX_TIMEOUT_SEC (got ${backend.timeoutSec})"
        }

        val declaredParams = parameters.map { it.name }.toSet()
        for ((index, argTemplate) in backend.argsTemplate.withIndex()) {
            require('\u0000' !in argTemplate) {
                "argsTemplate[$index] must not contain NUL bytes"
            }
            validatePlaceholdersInTemplate(argTemplate, declaredParams, "argsTemplate[$index]")
        }
    }

    /**
     * Renders [backend] with [validatedArgs] into a [RenderedShellCommand].
     */
    fun render(
        parameters: List<CustomToolParameter>,
        backend: CustomToolBackend.TermuxShell,
        validatedArgs: Map<String, JsonPrimitive>
    ): Result<RenderedShellCommand> = runCatching {
        validateBackend(parameters, backend).getOrThrow()

        val normalizedWorkingDir = WorkspacePathConfiner
            .normalizeRelativePath(backend.workingDir, allowRoot = true)
            .getOrThrow()
            .ifEmpty { "." }

        val envVars = LinkedHashMap<String, String>(validatedArgs.size)
        for ((paramName, primitive) in validatedArgs) {
            val envValue = primitive.content
            require('\u0000' !in envValue) {
                "Argument '$paramName' must not contain NUL bytes"
            }
            val envKey = ENV_VAR_PREFIX + toUpperSnakeCase(paramName)
            require(envKey !in envVars) {
                "Environment variable collision for '$envKey'"
            }
            envVars[envKey] = envValue
        }

        val renderedArgs = ArrayList<String>(backend.argsTemplate.size)
        for ((index, argTemplate) in backend.argsTemplate.withIndex()) {
            val resolved = substitutePlaceholders(
                template = argTemplate,
                validatedArgs = validatedArgs,
                contextLabel = "argsTemplate[$index]"
            )
            require('\u0000' !in resolved) {
                "Rendered argsTemplate[$index] must not contain NUL bytes"
            }
            renderedArgs.add(posixSingleQuote(resolved))
        }

        val quotedExecutable = posixSingleQuote(backend.executable)
        val commandParts = ArrayList<String>(3 + envVars.size + renderedArgs.size)
        commandParts.add("exec")
        if (envVars.isNotEmpty()) {
            commandParts.add("env")
            for ((key, value) in envVars) {
                commandParts.add("$key=${posixSingleQuote(value)}")
            }
        }
        commandParts.add(quotedExecutable)
        commandParts.addAll(renderedArgs)

        RenderedShellCommand(
            shellCommand = commandParts.joinToString(" "),
            workingDir = normalizedWorkingDir,
            timeoutMs = backend.timeoutSec.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC) * 1000L,
            envVars = envVars
        )
    }

    internal fun validateExecutable(executable: String) {
        require(executable.isNotBlank()) {
            "Executable must not be blank"
        }
        for (ch in executable) {
            require(ch != '\u0000' && ch.code >= 0x20 && ch.code != 0x7F) {
                "Executable must not contain NUL or control characters"
            }
            require(!ch.isWhitespace()) {
                "Executable must not contain whitespace"
            }
            require(ch !in forbiddenExecutableChars) {
                "Executable contains disallowed shell metacharacter '$ch'"
            }
        }
    }

    internal fun toUpperSnakeCase(name: String): String {
        val sb = StringBuilder(name.length + 4)
        for (i in name.indices) {
            val ch = name[i]
            if (ch == '_') {
                if (sb.isNotEmpty() && sb[sb.length - 1] != '_') {
                    sb.append('_')
                }
            } else if (ch in 'A'..'Z') {
                val prev = if (i > 0) name[i - 1] else '\u0000'
                val next = if (i + 1 < name.length) name[i + 1] else '\u0000'
                if (i > 0 && prev != '_' &&
                    (prev in 'a'..'z' || prev in '0'..'9' || (prev in 'A'..'Z' && next in 'a'..'z'))
                ) {
                    if (sb.isNotEmpty() && sb[sb.length - 1] != '_') {
                        sb.append('_')
                    }
                }
                sb.append(ch)
            } else {
                sb.append(ch.uppercaseChar())
            }
        }
        return sb.toString().trim('_').ifEmpty { "ARG" }
    }

    private fun validatePlaceholdersInTemplate(
        template: String,
        declaredParams: Set<String>,
        contextLabel: String
    ) {
        var cursor = 0
        for (match in placeholderRegex.findAll(template)) {
            val between = template.substring(cursor, match.range.first)
            require("{{" !in between && "}}" !in between) {
                "Malformed template placeholder braces in $contextLabel"
            }
            val paramName = match.groupValues[1]
            require(paramName in declaredParams) {
                "Unknown template placeholder '{{$paramName}}' in $contextLabel"
            }
            cursor = match.range.last + 1
        }
        val tail = template.substring(cursor)
        require("{{" !in tail && "}}" !in tail) {
            "Malformed template placeholder braces in $contextLabel"
        }
    }

    private fun substitutePlaceholders(
        template: String,
        validatedArgs: Map<String, JsonPrimitive>,
        contextLabel: String
    ): String {
        return placeholderRegex.replace(template) { match ->
            val paramName = match.groupValues[1]
            val primitive = validatedArgs[paramName]
                ?: throw IllegalArgumentException(
                    "Unresolved template placeholder '{{$paramName}}' in $contextLabel"
                )
            primitive.content
        }
    }
}
