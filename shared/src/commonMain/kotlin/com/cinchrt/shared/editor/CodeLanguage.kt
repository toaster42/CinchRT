package com.cinchrt.shared.editor

/**
 * Supported source languages for the Mini-IDE syntax highlighter.
 */
enum class CodeLanguage(val displayName: String) {
    KOTLIN("Kotlin"),
    JAVA("Java"),
    PYTHON("Python"),
    JAVASCRIPT("JavaScript"),
    TYPESCRIPT("TypeScript"),
    JSON("JSON"),
    YAML("YAML"),
    XML("XML"),
    MARKDOWN("Markdown"),
    SHELL("Shell"),
    C_CPP("C/C++"),
    RUST("Rust"),
    GO("Go"),
    GRADLE("Gradle"),
    PLAIN_TEXT("Plain Text");

    companion object {
        private val SHELL_SPECIAL_FILENAMES = setOf(
            "gradlew",
            "makefile",
            "dockerfile",
            "procfile",
            ".bashrc",
            ".zshrc",
            ".profile"
        )

        private val GRADLE_SPECIAL_FILENAMES = setOf(
            "build.gradle",
            "build.gradle.kts",
            "settings.gradle",
            "settings.gradle.kts"
        )

        private val EXTENSION_MAP = mapOf(
            ".kt" to KOTLIN,
            ".kts" to KOTLIN,
            ".java" to JAVA,
            ".py" to PYTHON,
            ".pyw" to PYTHON,
            ".js" to JAVASCRIPT,
            ".mjs" to JAVASCRIPT,
            ".cjs" to JAVASCRIPT,
            ".jsx" to JAVASCRIPT,
            ".ts" to TYPESCRIPT,
            ".mts" to TYPESCRIPT,
            ".cts" to TYPESCRIPT,
            ".tsx" to TYPESCRIPT,
            ".json" to JSON,
            ".jsonc" to JSON,
            ".geojson" to JSON,
            ".yml" to YAML,
            ".yaml" to YAML,
            ".xml" to XML,
            ".xsd" to XML,
            ".svg" to XML,
            ".plist" to XML,
            ".html" to XML,
            ".htm" to XML,
            ".xhtml" to XML,
            ".md" to MARKDOWN,
            ".markdown" to MARKDOWN,
            ".mdx" to MARKDOWN,
            ".sh" to SHELL,
            ".bash" to SHELL,
            ".zsh" to SHELL,
            ".ksh" to SHELL,
            ".fish" to SHELL,
            ".c" to C_CPP,
            ".h" to C_CPP,
            ".cpp" to C_CPP,
            ".cc" to C_CPP,
            ".cxx" to C_CPP,
            ".hpp" to C_CPP,
            ".hh" to C_CPP,
            ".hxx" to C_CPP,
            ".rs" to RUST,
            ".go" to GO
        )

        /**
         * Classifies a file path into a [CodeLanguage] using special filenames and extensions.
         */
        fun fromFilePath(path: String): CodeLanguage {
            val normalized = path.trim().replace('\\', '/')
            val fileName = normalized.substringAfterLast('/').lowercase()
            if (fileName.isEmpty()) return PLAIN_TEXT

            if (fileName in GRADLE_SPECIAL_FILENAMES ||
                fileName.endsWith(".gradle.kts") ||
                fileName.endsWith(".gradle")
            ) {
                return GRADLE
            }

            if (fileName in SHELL_SPECIAL_FILENAMES) {
                return SHELL
            }

            val dotIndex = fileName.lastIndexOf('.')
            if (dotIndex < 0) return PLAIN_TEXT

            val extension = fileName.substring(dotIndex)
            return EXTENSION_MAP[extension] ?: PLAIN_TEXT
        }
    }
}
