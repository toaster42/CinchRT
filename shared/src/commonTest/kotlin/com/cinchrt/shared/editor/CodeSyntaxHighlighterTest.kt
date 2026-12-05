package com.cinchrt.shared.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class CodeSyntaxHighlighterTest {

    @Test
    fun fromFilePathClassifiesAllSupportedLanguagesAndSpecialFilenames() {
        val cases = mapOf(
            "src/Main.kt" to CodeLanguage.KOTLIN,
            "scripts/setup.kts" to CodeLanguage.KOTLIN,
            "src/App.java" to CodeLanguage.JAVA,
            "tools/run.py" to CodeLanguage.PYTHON,
            "tools/gui.pyw" to CodeLanguage.PYTHON,
            "web/index.js" to CodeLanguage.JAVASCRIPT,
            "web/mod.mjs" to CodeLanguage.JAVASCRIPT,
            "web/legacy.cjs" to CodeLanguage.JAVASCRIPT,
            "web/Button.jsx" to CodeLanguage.JAVASCRIPT,
            "web/app.ts" to CodeLanguage.TYPESCRIPT,
            "web/mod.mts" to CodeLanguage.TYPESCRIPT,
            "web/cjs.cts" to CodeLanguage.TYPESCRIPT,
            "web/Screen.tsx" to CodeLanguage.TYPESCRIPT,
            "config/data.json" to CodeLanguage.JSON,
            "config/tsconfig.jsonc" to CodeLanguage.JSON,
            "maps/bounds.geojson" to CodeLanguage.JSON,
            "ci/workflow.yml" to CodeLanguage.YAML,
            "ci/config.yaml" to CodeLanguage.YAML,
            "res/layout.xml" to CodeLanguage.XML,
            "schema/model.xsd" to CodeLanguage.XML,
            "assets/logo.svg" to CodeLanguage.XML,
            "ios/Info.plist" to CodeLanguage.XML,
            "docs/index.html" to CodeLanguage.XML,
            "docs/page.htm" to CodeLanguage.XML,
            "docs/doc.xhtml" to CodeLanguage.XML,
            "README.md" to CodeLanguage.MARKDOWN,
            "docs/guide.markdown" to CodeLanguage.MARKDOWN,
            "docs/post.mdx" to CodeLanguage.MARKDOWN,
            "scripts/build.sh" to CodeLanguage.SHELL,
            "scripts/init.bash" to CodeLanguage.SHELL,
            "scripts/env.zsh" to CodeLanguage.SHELL,
            "scripts/run.ksh" to CodeLanguage.SHELL,
            "scripts/prompt.fish" to CodeLanguage.SHELL,
            "native/main.c" to CodeLanguage.C_CPP,
            "native/main.h" to CodeLanguage.C_CPP,
            "native/engine.cpp" to CodeLanguage.C_CPP,
            "native/engine.cc" to CodeLanguage.C_CPP,
            "native/engine.cxx" to CodeLanguage.C_CPP,
            "native/engine.hpp" to CodeLanguage.C_CPP,
            "native/engine.hh" to CodeLanguage.C_CPP,
            "native/engine.hxx" to CodeLanguage.C_CPP,
            "crates/lib.rs" to CodeLanguage.RUST,
            "cmd/server.go" to CodeLanguage.GO,
            "build.gradle" to CodeLanguage.GRADLE,
            "build.gradle.kts" to CodeLanguage.GRADLE,
            "settings.gradle" to CodeLanguage.GRADLE,
            "settings.gradle.kts" to CodeLanguage.GRADLE,
            "subproject/custom.gradle.kts" to CodeLanguage.GRADLE,
            "subproject/legacy.gradle" to CodeLanguage.GRADLE,
            "gradlew" to CodeLanguage.SHELL,
            "Makefile" to CodeLanguage.SHELL,
            "Dockerfile" to CodeLanguage.SHELL,
            "Procfile" to CodeLanguage.SHELL,
            ".bashrc" to CodeLanguage.SHELL,
            ".zshrc" to CodeLanguage.SHELL,
            ".profile" to CodeLanguage.SHELL,
            "notes.txt" to CodeLanguage.PLAIN_TEXT,
            "README" to CodeLanguage.PLAIN_TEXT,
            "archive.bin" to CodeLanguage.PLAIN_TEXT,
            "" to CodeLanguage.PLAIN_TEXT
        )

        for ((path, expected) in cases) {
            assertEquals(expected, CodeLanguage.fromFilePath(path), "Failed for path '$path'")
        }
    }

    @Test
    fun fromFilePathHandlesWindowsSeparatorsAndUppercaseFilenames() {
        assertEquals(
            CodeLanguage.KOTLIN,
            CodeLanguage.fromFilePath("""C:\Users\dev\Repo\shared\Main.KT""")
        )
        assertEquals(
            CodeLanguage.GRADLE,
            CodeLanguage.fromFilePath("""app\BUILD.GRADLE.KTS""")
        )
        assertEquals(
            CodeLanguage.SHELL,
            CodeLanguage.fromFilePath("""docker\DOCKERFILE""")
        )
        assertEquals(
            CodeLanguage.JSON,
            CodeLanguage.fromFilePath("""  config\Package.JSON  """)
        )
        assertEquals(
            CodeLanguage.PLAIN_TEXT,
            CodeLanguage.fromFilePath("""folder\only\""")
        )
    }

    @Test
    fun sizeGuardAllowsUpTo128KbAndRejectsAboveForAsciiAndMultiByteUtf8() {
        assertEquals(131_072, CodeSyntaxHighlighter.MAX_HIGHLIGHT_BYTES)
        assertTrue(CodeSyntaxHighlighter.isHighlightingEnabledForSize(0))
        assertTrue(CodeSyntaxHighlighter.isHighlightingEnabledForSize(131_072))
        assertFalse(CodeSyntaxHighlighter.isHighlightingEnabledForSize(131_073))

        assertEquals(emptyList(), CodeSyntaxHighlighter.tokenize("", CodeLanguage.KOTLIN))
        assertEquals(emptyList(), CodeSyntaxHighlighter.tokenize("val x = 1", CodeLanguage.PLAIN_TEXT))

        // Exactly 128 KB ASCII -> tokenized.
        val exactAscii = "val a = 1\n".repeat(131_072 / 10) + "a".repeat(131_072 % 10)
        assertEquals(131_072, exactAscii.encodeToByteArray().size)
        val exactSpans = CodeSyntaxHighlighter.tokenize(exactAscii, CodeLanguage.KOTLIN)
        assertTrue(exactSpans.isNotEmpty())
        assertValidSpans(exactAscii, exactSpans)

        // 128 KB + 1 ASCII -> emptyList().
        val overAscii = exactAscii + " "
        assertEquals(131_073, overAscii.encodeToByteArray().size)
        assertEquals(emptyList(), CodeSyntaxHighlighter.tokenize(overAscii, CodeLanguage.KOTLIN))

        // Multi-byte UTF-8 where text.length < 131_072 but UTF-8 bytes == 131_072 -> tokenized.
        val twoByteComment = "// " + "é".repeat((131_072 - 3) / 2) + "a"
        assertEquals(131_072, twoByteComment.encodeToByteArray().size)
        assertTrue(twoByteComment.length < CodeSyntaxHighlighter.MAX_HIGHLIGHT_BYTES)
        val utf8OkSpans = CodeSyntaxHighlighter.tokenize(twoByteComment, CodeLanguage.KOTLIN)
        assertEquals(listOf(SyntaxSpan(0, twoByteComment.length, SyntaxTokenType.COMMENT)), utf8OkSpans)

        // Multi-byte UTF-8 (4-byte emoji surrogate pair) pushing total to 131_074 bytes -> emptyList().
        val overUtf8 = "// " + "é".repeat((131_072 - 4) / 2) + "😀"
        assertTrue(overUtf8.length < CodeSyntaxHighlighter.MAX_HIGHLIGHT_BYTES)
        assertTrue(overUtf8.encodeToByteArray().size > CodeSyntaxHighlighter.MAX_HIGHLIGHT_BYTES)
        assertEquals(emptyList(), CodeSyntaxHighlighter.tokenize(overUtf8, CodeLanguage.KOTLIN))
    }

    @Test
    fun tokenizesKotlinKeywordsTypesAnnotationsStringsNumbersAndComments() {
        val code = """
            @Composable
            fun greet(name: String): Int {
                val count = 1_000 + 0xFF + 0b1010
                val pi = 3.14f + 1e-5
                val range = 1..10
                val escaped = "hello \"world\" \\"
                val raw = ""${'"'}line1\nline2""${'"'}
                val ch = '\''
                // single line comment
                /* block /* nested */ comment */
                val MAX_SIZE = 42
                return count
            }
        """.trimIndent()

        val spans = CodeSyntaxHighlighter.tokenize(code, CodeLanguage.KOTLIN)
        assertValidSpans(code, spans)

        assertHasToken(code, spans, "@Composable", SyntaxTokenType.TYPE_OR_ANNOTATION)
        assertHasToken(code, spans, "fun", SyntaxTokenType.KEYWORD)
        assertHasToken(code, spans, "val", SyntaxTokenType.KEYWORD)
        assertHasToken(code, spans, "return", SyntaxTokenType.KEYWORD)
        assertHasToken(code, spans, "String", SyntaxTokenType.TYPE_OR_ANNOTATION)
        assertHasToken(code, spans, "Int", SyntaxTokenType.TYPE_OR_ANNOTATION)
        assertHasToken(code, spans, "1_000", SyntaxTokenType.NUMBER)
        assertHasToken(code, spans, "0xFF", SyntaxTokenType.NUMBER)
        assertHasToken(code, spans, "0b1010", SyntaxTokenType.NUMBER)
        assertHasToken(code, spans, "3.14f", SyntaxTokenType.NUMBER)
        assertHasToken(code, spans, "1e-5", SyntaxTokenType.NUMBER)
        assertHasToken(code, spans, "1", SyntaxTokenType.NUMBER)
        assertHasToken(code, spans, "10", SyntaxTokenType.NUMBER)
        assertHasToken(code, spans, "\"hello \\\"world\\\" \\\\\"", SyntaxTokenType.STRING)
        assertHasToken(code, spans, "\"\"\"line1\\nline2\"\"\"", SyntaxTokenType.STRING)
        assertHasToken(code, spans, "'\\''", SyntaxTokenType.STRING)
        assertHasToken(code, spans, "// single line comment", SyntaxTokenType.COMMENT)
        assertHasToken(code, spans, "/* block /* nested */ comment */", SyntaxTokenType.COMMENT)
        assertHasToken(code, spans, "{", SyntaxTokenType.PUNCTUATION)

        // ALL_CAPS identifiers must not be classified as PascalCase TYPE_OR_ANNOTATION.
        assertFalse(spans.any { code.substring(it.start, it.end) == "MAX_SIZE" })
    }

    @Test
    fun tokenizesPythonSyntaxIncludingTripleQuotesAndDecorators() {
        val code = """
            @dataclass
            class ItemModel:
                # compute result
                def run(self, flag: bool = True):
                    doc = '''multi
                    line'''
                    s = 'it\'s ok'
                    if flag and None is not False:
                        return 0o755
        """.trimIndent()

        val spans = CodeSyntaxHighlighter.tokenize(code, CodeLanguage.PYTHON)
        assertValidSpans(code, spans)

        assertHasToken(code, spans, "@dataclass", SyntaxTokenType.TYPE_OR_ANNOTATION)
        assertHasToken(code, spans, "class", SyntaxTokenType.KEYWORD)
        assertHasToken(code, spans, "ItemModel", SyntaxTokenType.TYPE_OR_ANNOTATION)
        assertHasToken(code, spans, "# compute result", SyntaxTokenType.COMMENT)
        assertHasToken(code, spans, "def", SyntaxTokenType.KEYWORD)
        assertHasToken(code, spans, "True", SyntaxTokenType.KEYWORD)
        assertHasToken(code, spans, "None", SyntaxTokenType.KEYWORD)
        assertHasToken(code, spans, "False", SyntaxTokenType.KEYWORD)
        assertHasToken(code, spans, "'it\\'s ok'", SyntaxTokenType.STRING)
        assertHasToken(code, spans, "0o755", SyntaxTokenType.NUMBER)
        assertTrue(spans.any { it.type == SyntaxTokenType.STRING && code.substring(it.start, it.end).startsWith("'''") })
    }

    @Test
    fun tokenizesJsonPropertyKeysValuesKeywordsAndNumbers() {
        val json = """
            {
              "name": "CinchRT",
              "version"  : 3,
              "ratio": 1.25e-2,
              "enabled": true,
              "empty": null,
              "tags": ["kotlin", "compose"]
            }
        """.trimIndent()

        val spans = CodeSyntaxHighlighter.tokenize(json, CodeLanguage.JSON)
        assertValidSpans(json, spans)

        assertHasToken(json, spans, "\"name\"", SyntaxTokenType.PROPERTY_KEY)
        assertHasToken(json, spans, "\"version\"", SyntaxTokenType.PROPERTY_KEY)
        assertHasToken(json, spans, "\"ratio\"", SyntaxTokenType.PROPERTY_KEY)
        assertHasToken(json, spans, "\"enabled\"", SyntaxTokenType.PROPERTY_KEY)
        assertHasToken(json, spans, "\"empty\"", SyntaxTokenType.PROPERTY_KEY)
        assertHasToken(json, spans, "\"tags\"", SyntaxTokenType.PROPERTY_KEY)
        assertHasToken(json, spans, "\"CinchRT\"", SyntaxTokenType.STRING)
        assertHasToken(json, spans, "\"kotlin\"", SyntaxTokenType.STRING)
        assertHasToken(json, spans, "3", SyntaxTokenType.NUMBER)
        assertHasToken(json, spans, "1.25e-2", SyntaxTokenType.NUMBER)
        assertHasToken(json, spans, "true", SyntaxTokenType.KEYWORD)
        assertHasToken(json, spans, "null", SyntaxTokenType.KEYWORD)
        assertHasToken(json, spans, "{", SyntaxTokenType.PUNCTUATION)
        assertHasToken(json, spans, ":", SyntaxTokenType.PUNCTUATION)
    }

    @Test
    fun tokenizesXmlTagsAttributesStringsAndComments() {
        val xml = """
            <?xml version="1.0" encoding='UTF-8'?>
            <!-- App config -->
            <manifest package="com.cinchrt">
                <uses-permission android:name="android.permission.INTERNET" />
            </manifest>
        """.trimIndent()

        val spans = CodeSyntaxHighlighter.tokenize(xml, CodeLanguage.XML)
        assertValidSpans(xml, spans)

        assertHasToken(xml, spans, "<?", SyntaxTokenType.PUNCTUATION)
        assertHasToken(xml, spans, "xml", SyntaxTokenType.KEYWORD)
        assertHasToken(xml, spans, "version", SyntaxTokenType.PROPERTY_KEY)
        assertHasToken(xml, spans, "\"1.0\"", SyntaxTokenType.STRING)
        assertHasToken(xml, spans, "'UTF-8'", SyntaxTokenType.STRING)
        assertHasToken(xml, spans, "?>", SyntaxTokenType.PUNCTUATION)
        assertHasToken(xml, spans, "<!-- App config -->", SyntaxTokenType.COMMENT)
        assertHasToken(xml, spans, "manifest", SyntaxTokenType.KEYWORD)
        assertHasToken(xml, spans, "package", SyntaxTokenType.PROPERTY_KEY)
        assertHasToken(xml, spans, "uses-permission", SyntaxTokenType.KEYWORD)
        assertHasToken(xml, spans, "android:name", SyntaxTokenType.PROPERTY_KEY)
        assertHasToken(xml, spans, "/>", SyntaxTokenType.PUNCTUATION)
        assertHasToken(xml, spans, "</", SyntaxTokenType.PUNCTUATION)
    }

    @Test
    fun tokenizesShellJavaScriptTypeScriptYamlMarkdownAndOtherLanguages() {
        val shell = """
            #!/bin/bash
            # Run build
            export MODE="release"
            if [ -f 'gradlew' ]; then
              echo ${'$'}MODE
            fi
        """.trimIndent()
        val shellSpans = CodeSyntaxHighlighter.tokenize(shell, CodeLanguage.SHELL)
        assertValidSpans(shell, shellSpans)
        assertHasToken(shell, shellSpans, "#!/bin/bash", SyntaxTokenType.COMMENT)
        assertHasToken(shell, shellSpans, "# Run build", SyntaxTokenType.COMMENT)
        assertHasToken(shell, shellSpans, "export", SyntaxTokenType.KEYWORD)
        assertHasToken(shell, shellSpans, "if", SyntaxTokenType.KEYWORD)
        assertHasToken(shell, shellSpans, "then", SyntaxTokenType.KEYWORD)
        assertHasToken(shell, shellSpans, "fi", SyntaxTokenType.KEYWORD)
        assertHasToken(shell, shellSpans, "\"release\"", SyntaxTokenType.STRING)
        assertHasToken(shell, shellSpans, "'gradlew'", SyntaxTokenType.STRING)

        val ts = """
            @Component()
            export interface EditorConfig {
              readonly maxBytes: number;
            }
            const label = `size=${'$'}{128}`; // inline
        """.trimIndent()
        val tsSpans = CodeSyntaxHighlighter.tokenize(ts, CodeLanguage.TYPESCRIPT)
        assertValidSpans(ts, tsSpans)
        assertHasToken(ts, tsSpans, "@Component", SyntaxTokenType.TYPE_OR_ANNOTATION)
        assertHasToken(ts, tsSpans, "export", SyntaxTokenType.KEYWORD)
        assertHasToken(ts, tsSpans, "interface", SyntaxTokenType.KEYWORD)
        assertHasToken(ts, tsSpans, "readonly", SyntaxTokenType.KEYWORD)
        assertHasToken(ts, tsSpans, "number", SyntaxTokenType.KEYWORD)
        assertHasToken(ts, tsSpans, "EditorConfig", SyntaxTokenType.TYPE_OR_ANNOTATION)
        assertHasToken(ts, tsSpans, "`size=${'$'}{128}`", SyntaxTokenType.STRING)
        assertHasToken(ts, tsSpans, "// inline", SyntaxTokenType.COMMENT)

        val js = """const msg = 'hi'; const tmpl = `a\``;"""
        val jsSpans = CodeSyntaxHighlighter.tokenize(js, CodeLanguage.JAVASCRIPT)
        assertValidSpans(js, jsSpans)
        assertHasToken(js, jsSpans, "const", SyntaxTokenType.KEYWORD)
        assertHasToken(js, jsSpans, "'hi'", SyntaxTokenType.STRING)
        assertHasToken(js, jsSpans, "`a\\``", SyntaxTokenType.STRING)

        val yaml = """
            # YAML config
            server:
              port: 8080
              enabled: true
              items:
                - name: worker
        """.trimIndent()
        val yamlSpans = CodeSyntaxHighlighter.tokenize(yaml, CodeLanguage.YAML)
        assertValidSpans(yaml, yamlSpans)
        assertHasToken(yaml, yamlSpans, "# YAML config", SyntaxTokenType.COMMENT)
        assertHasToken(yaml, yamlSpans, "server", SyntaxTokenType.PROPERTY_KEY)
        assertHasToken(yaml, yamlSpans, "port", SyntaxTokenType.PROPERTY_KEY)
        assertHasToken(yaml, yamlSpans, "8080", SyntaxTokenType.NUMBER)
        assertHasToken(yaml, yamlSpans, "enabled", SyntaxTokenType.PROPERTY_KEY)
        assertHasToken(yaml, yamlSpans, "true", SyntaxTokenType.KEYWORD)
        assertHasToken(yaml, yamlSpans, "name", SyntaxTokenType.PROPERTY_KEY)

        val markdown = """
            # Title
            Use `CodeSyntaxHighlighter` in [CinchRT](https://example.com).
            <!-- hidden -->
        """.trimIndent()
        val mdSpans = CodeSyntaxHighlighter.tokenize(markdown, CodeLanguage.MARKDOWN)
        assertValidSpans(markdown, mdSpans)
        assertHasToken(markdown, mdSpans, "# Title", SyntaxTokenType.KEYWORD)
        assertHasToken(markdown, mdSpans, "`CodeSyntaxHighlighter`", SyntaxTokenType.STRING)
        assertHasToken(markdown, mdSpans, "<!-- hidden -->", SyntaxTokenType.COMMENT)
        assertHasToken(markdown, mdSpans, "[", SyntaxTokenType.PUNCTUATION)

        val java = """@Override public class Demo { char c = 'a'; }"""
        assertValidSpans(java, CodeSyntaxHighlighter.tokenize(java, CodeLanguage.JAVA))

        val cpp = """
            #include <stdio.h>
            int main() { return 0; }
        """.trimIndent()
        val cppSpans = CodeSyntaxHighlighter.tokenize(cpp, CodeLanguage.C_CPP)
        assertValidSpans(cpp, cppSpans)
        assertHasToken(cpp, cppSpans, "include", SyntaxTokenType.KEYWORD)
        assertHasToken(cpp, cppSpans, "int", SyntaxTokenType.KEYWORD)
        assertHasToken(cpp, cppSpans, "return", SyntaxTokenType.KEYWORD)

        val go = """
            package main
            func main() { s := `raw
            line` }
        """.trimIndent()
        val goSpans = CodeSyntaxHighlighter.tokenize(go, CodeLanguage.GO)
        assertValidSpans(go, goSpans)
        assertHasToken(go, goSpans, "package", SyntaxTokenType.KEYWORD)
        assertHasToken(go, goSpans, "func", SyntaxTokenType.KEYWORD)
        assertHasToken(go, goSpans, "`raw\nline`", SyntaxTokenType.STRING)

        val gradle = """plugins { id("com.android.application") }"""
        assertValidSpans(gradle, CodeSyntaxHighlighter.tokenize(gradle, CodeLanguage.GRADLE))
    }

    @Test
    fun rustLifetimesDoNotSwallowFileAndMalformedInputsStaySortedAndNonOverlapping() {
        val rust = """
            fn borrow<'a, 'b>(x: &'a str, y: &'b str) -> &'static str {
                let c = 'x';
                let q = '\'';
                return x;
            }
        """.trimIndent()

        val rustSpans = CodeSyntaxHighlighter.tokenize(rust, CodeLanguage.RUST)
        assertValidSpans(rust, rustSpans)
        assertHasToken(rust, rustSpans, "fn", SyntaxTokenType.KEYWORD)
        assertHasToken(rust, rustSpans, "'a", SyntaxTokenType.TYPE_OR_ANNOTATION)
        assertHasToken(rust, rustSpans, "'b", SyntaxTokenType.TYPE_OR_ANNOTATION)
        assertHasToken(rust, rustSpans, "'static", SyntaxTokenType.TYPE_OR_ANNOTATION)
        assertHasToken(rust, rustSpans, "'x'", SyntaxTokenType.STRING)
        assertHasToken(rust, rustSpans, "'\\''", SyntaxTokenType.STRING)
        assertHasToken(rust, rustSpans, "return", SyntaxTokenType.KEYWORD)

        val malformedSamples = listOf(
            CodeLanguage.KOTLIN to "/* unclosed block comment\nval x = \"unclosed",
            CodeLanguage.KOTLIN to "\"\"\"unclosed raw string",
            CodeLanguage.PYTHON to "'''unclosed single triple",
            CodeLanguage.XML to "<tag attr=\"unclosed><!-- unclosed comment",
            CodeLanguage.MARKDOWN to "# Heading\n`unclosed inline\n<!-- unclosed",
            CodeLanguage.RUST to "fn f<'a>() { let x = '\\",
            CodeLanguage.JSON to "{\"a\": \"b\\",
            CodeLanguage.YAML to "key: \"unclosed"
        )
        for ((lang, sample) in malformedSamples) {
            val spans = CodeSyntaxHighlighter.tokenize(sample, lang)
            assertValidSpans(sample, spans)
            assertTrue(spans.isNotEmpty(), "Expected spans for malformed $lang sample")
        }
    }

    @Test
    fun linearTimePerformanceOnLargeAndAdversarialInputs() {
        val largeKotlin = buildString {
            repeat(3000) { idx ->
                append("val item").append(idx).append(": String = \"value_").append(idx).append("\"\n")
            }
        }
        assertTrue(largeKotlin.encodeToByteArray().size <= CodeSyntaxHighlighter.MAX_HIGHLIGHT_BYTES)

        val elapsed = measureTime {
            val spans = CodeSyntaxHighlighter.tokenize(largeKotlin, CodeLanguage.KOTLIN)
            assertValidSpans(largeKotlin, spans)
            assertTrue(spans.size >= 15_000)
        }
        assertTrue(elapsed < 2.seconds, "Tokenizing ~115 KB Kotlin took too long: $elapsed")

        val adversarialQuotes = "'".repeat(50_000)
        val adversarialElapsed = measureTime {
            val spans = CodeSyntaxHighlighter.tokenize(adversarialQuotes, CodeLanguage.RUST)
            assertValidSpans(adversarialQuotes, spans)
        }
        assertTrue(adversarialElapsed < 2.seconds, "Adversarial quotes took too long: $adversarialElapsed")
    }

    private fun assertValidSpans(text: String, spans: List<SyntaxSpan>) {
        var prevEnd = 0
        for ((index, span) in spans.withIndex()) {
            assertTrue(
                span.start >= 0 && span.start < span.end && span.end <= text.length,
                "Invalid span bounds at $index: $span for length=${text.length}"
            )
            assertTrue(
                span.start >= prevEnd,
                "Overlapping or unsorted span at $index: prevEnd=$prevEnd, span=$span"
            )
            prevEnd = span.end
        }
    }

    private fun assertHasToken(
        text: String,
        spans: List<SyntaxSpan>,
        expectedSlice: String,
        expectedType: SyntaxTokenType
    ) {
        assertTrue(
            spans.any { it.type == expectedType && text.substring(it.start, it.end) == expectedSlice },
            "Expected token '$expectedSlice' of type $expectedType in spans"
        )
    }
}
