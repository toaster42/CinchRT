package com.cinchrt.shared.workspace

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WorkspaceSearchEngineTest {
    @Test
    fun searchesLiteralAndRegexMatchesWhileSkippingBinaryIgnoredAndOversizedFiles() = runTest {
        val fs = InMemoryWorkspaceFileSystem(
            mapOf(
                "src/Main.kt" to "fun main() {\n    println(\"Hello CinchRT\")\n}\n".encodeToByteArray(),
                "src/Helper.kt" to "val greeting = \"Hello World\"\nval count = 42\n".encodeToByteArray(),
                ".git/config" to "Hello from git config\n".encodeToByteArray(),
                "build/generated.kt" to "Hello from build dir\n".encodeToByteArray(),
                ".gradle/cache.txt" to "Hello from gradle cache\n".encodeToByteArray(),
                "node_modules/pkg/index.js" to "Hello from node_modules\n".encodeToByteArray(),
                "assets/blob.bin" to byteArrayOf(0x48, 0x65, 0x6C, 0x00, 0x6F),
                "large/huge.txt" to ByteArray(WorkspaceDefaults.DEFAULT_MAX_READ_BYTES + 10) { 'A'.code.toByte() }
            )
        )

        val literalMatches = WorkspaceSearchEngine.search(
            fileSystem = fs,
            query = "Hello"
        ).getOrThrow()

        assertEquals(
            listOf(
                SearchMatch("src/Helper.kt", 1, "val greeting = \"Hello World\""),
                SearchMatch("src/Main.kt", 2, "    println(\"Hello CinchRT\")")
            ),
            literalMatches
        )

        val regexMatches = WorkspaceSearchEngine.search(
            fileSystem = fs,
            query = """count\s*=\s*\d+""",
            relativeRoot = "src",
            isRegex = true
        ).getOrThrow()

        assertEquals(
            listOf(SearchMatch("src/Helper.kt", 2, "val count = 42")),
            regexMatches
        )
    }

    @Test
    fun enforcesMaxResultsClampAndRejectsInvalidQueryRegexOrRoot() = runTest {
        val lines = (1..250).joinToString("\n") { "match line $it" }
        val fs = InMemoryWorkspaceFileSystem(
            mapOf("many.txt" to lines.encodeToByteArray())
        )

        val cappedDefault = WorkspaceSearchEngine.search(
            fileSystem = fs,
            query = "match",
            maxResults = 999
        ).getOrThrow()
        assertEquals(200, cappedDefault.size)

        val limited = WorkspaceSearchEngine.search(
            fileSystem = fs,
            query = "match",
            maxResults = 3
        ).getOrThrow()
        assertEquals(3, limited.size)

        assertTrue(WorkspaceSearchEngine.search(fs, query = "   ").isFailure)
        assertTrue(WorkspaceSearchEngine.search(fs, query = "[unclosed", isRegex = true).isFailure)
        assertTrue(WorkspaceSearchEngine.search(fs, query = "match", relativeRoot = "../escape").isFailure)
    }

    private class InMemoryWorkspaceFileSystem(
        private val files: Map<String, ByteArray>
    ) : WorkspaceFileSystem {
        override suspend fun listFiles(
            relativePath: String,
            maxDepth: Int,
            includeHidden: Boolean
        ): Result<List<WorkspaceFileEntry>> = runCatching {
            val normalizedRoot = WorkspacePathConfiner.normalizeRelativePath(relativePath, allowRoot = true).getOrThrow()
            files.entries
                .filter { (path, _) ->
                    normalizedRoot.isEmpty() || path == normalizedRoot || path.startsWith("$normalizedRoot/")
                }
                .map { (path, bytes) ->
                    WorkspaceFileEntry(
                        relativePath = path,
                        isDirectory = false,
                        sizeBytes = bytes.size.toLong()
                    )
                }
        }

        override suspend fun readFileBytes(relativePath: String, maxBytes: Int): Result<ByteArray> = runCatching {
            val normalized = WorkspacePathConfiner.normalizeRelativePath(relativePath).getOrThrow()
            val data = files[normalized] ?: error("Not found: $normalized")
            require(data.size <= maxBytes) { "Exceeds maxBytes" }
            data
        }

        override suspend fun writeFileBytes(relativePath: String, bytes: ByteArray): Result<Unit> =
            Result.failure(UnsupportedOperationException("Read-only test stub"))

        override suspend fun exists(relativePath: String): Boolean = relativePath in files
    }
}
