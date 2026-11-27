package com.cinchrt.shared.workspace

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WorkspacePathConfinerTest {
    @Test
    fun normalizeRelativePathRejectsTraversalAbsoluteDriveNulAndControlChars() {
        val rejectedPaths = listOf(
            "..",
            "../x",
            "a/../b",
            "a\\..\\b",
            "a\\../b",
            "..\\secret",
            "/etc/passwd",
            "\\etc",
            "\\\\server\\share\\file",
            "C:\\Users\\test",
            "d:/workspace/file.kt",
            "c:relative.txt",
            "src\u0000/Main.kt",
            "src\nMain.kt",
            "src\rMain.kt",
            "src\u007FMain.kt",
            "\t",
            "",
            "   ",
            ".",
            "./"
        )

        rejectedPaths.forEach { raw ->
            val result = WorkspacePathConfiner.normalizeRelativePath(raw, allowRoot = false)
            assertTrue(result.isFailure, "Expected failure for path '$raw', got $result")
        }
    }

    @Test
    fun normalizeRelativePathNormalizesSeparatorsAndAllowsRootWhenRequested() {
        assertEquals("", WorkspacePathConfiner.normalizeRelativePath("", allowRoot = true).getOrThrow())
        assertEquals("", WorkspacePathConfiner.normalizeRelativePath(".", allowRoot = true).getOrThrow())
        assertEquals("", WorkspacePathConfiner.normalizeRelativePath("./.", allowRoot = true).getOrThrow())

        assertEquals(
            "src/Main.kt",
            WorkspacePathConfiner.normalizeRelativePath("./src//Main.kt").getOrThrow()
        )
        assertEquals(
            "src/pkg/Helper.kt",
            WorkspacePathConfiner.normalizeRelativePath("src\\pkg\\Helper.kt").getOrThrow()
        )
        assertEquals(
            "docs/..hidden",
            WorkspacePathConfiner.normalizeRelativePath("docs/..hidden").getOrThrow()
        )
    }

    @Test
    fun sanitizeWorkspaceSlugNormalizesValidNamesAndRejectsUnsafeInputs() {
        assertEquals(
            "cinchrt-mobile",
            WorkspacePathConfiner.sanitizeWorkspaceSlug("cinchrt-mobile").getOrThrow()
        )
        assertEquals(
            "My-Repo-v2.1",
            WorkspacePathConfiner.sanitizeWorkspaceSlug("  My Repo (v2.1)!  ").getOrThrow()
        )
        assertEquals(
            "repo_name",
            WorkspacePathConfiner.sanitizeWorkspaceSlug("---repo_name___").getOrThrow()
        )

        val longName = "a".repeat(80)
        val longSlug = WorkspacePathConfiner.sanitizeWorkspaceSlug(longName).getOrThrow()
        assertEquals(64, longSlug.length)
        assertTrue(!longSlug.startsWith('-'))

        val invalidSlugs = listOf(
            "",
            "   ",
            ".",
            "..",
            "...",
            "../evil",
            "a/b",
            "a\\b",
            "my..repo",
            "bad\u0000slug",
            "bad\nslug",
            "---",
            "___",
            "!!!"
        )

        invalidSlugs.forEach { raw ->
            val result = WorkspacePathConfiner.sanitizeWorkspaceSlug(raw)
            assertTrue(result.isFailure, "Expected slug failure for '$raw', got $result")
        }
    }
}
