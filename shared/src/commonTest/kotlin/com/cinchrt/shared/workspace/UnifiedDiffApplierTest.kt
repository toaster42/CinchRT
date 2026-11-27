package com.cinchrt.shared.workspace

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UnifiedDiffApplierTest {
    @Test
    fun appliesSingleHunkPatchAndSupportsDryRunPreview() {
        val original = "line1\nline2\nline3\n"
        val patch = """
            diff --git a/src/Sample.kt b/src/Sample.kt
            index 1111111..2222222 100644
            --- a/src/Sample.kt
            +++ b/src/Sample.kt
            @@ -1,3 +1,4 @@
             line1
            -line2
            +line2_updated
            +line2_extra
             line3
        """.trimIndent()

        val dryRunResult = UnifiedDiffApplier.apply(
            originalText = original,
            unifiedPatch = patch,
            path = "src/Sample.kt",
            dryRun = true
        ).getOrThrow()

        assertTrue(dryRunResult.dryRun)
        assertFalse(dryRunResult.applied)
        assertEquals("src/Sample.kt", dryRunResult.path)
        assertEquals(1, dryRunResult.hunksApplied)
        assertEquals(2, dryRunResult.linesAdded)
        assertEquals(1, dryRunResult.linesRemoved)
        assertEquals("line1\nline2_updated\nline2_extra\nline3\n", dryRunResult.previewContent)
        assertEquals(listOf(PatchHunkPreview(1, 3, 1, 4, 2, 1)), dryRunResult.hunks)

        val applyResult = UnifiedDiffApplier.apply(
            originalText = original,
            unifiedPatch = patch,
            path = "src/Sample.kt",
            dryRun = false
        ).getOrThrow()

        assertFalse(applyResult.dryRun)
        assertTrue(applyResult.applied)
        assertEquals(dryRunResult.previewContent, applyResult.previewContent)
    }

    @Test
    fun appliesMultiHunkAndOmittedSingleLineCount() {
        val original = "alpha\nbeta\ngamma\ndelta\nepsilon\nzeta\n"
        val patch = """
            @@ -1 +1 @@
            -alpha
            +ALPHA
            @@ -5,2 +5,2 @@
             epsilon
            -zeta
            +ZETA
        """.trimIndent()

        val result = UnifiedDiffApplier.apply(
            originalText = original,
            unifiedPatch = patch,
            path = "notes.txt",
            dryRun = false
        ).getOrThrow()

        assertEquals(2, result.hunksApplied)
        assertEquals(2, result.linesAdded)
        assertEquals(2, result.linesRemoved)
        assertEquals("ALPHA\nbeta\ngamma\ndelta\nepsilon\nZETA\n", result.previewContent)
    }

    @Test
    fun createsContentFromEmptyFileAndHandlesNoNewlineMarker() {
        val emptyCreationPatch = """
            --- /dev/null
            +++ b/new.txt
            @@ -0,0 +1,2 @@
            +first
            +second
        """.trimIndent()

        val created = UnifiedDiffApplier.apply(
            originalText = "",
            unifiedPatch = emptyCreationPatch,
            path = "new.txt",
            dryRun = false
        ).getOrThrow()

        assertEquals("first\nsecond\n", created.previewContent)
        assertEquals(2, created.linesAdded)
        assertEquals(0, created.linesRemoved)

        val noNewlinePatch = """
            @@ -1,2 +1,2 @@
             first
            -second
            +second_no_nl
            \ No newline at end of file
        """.trimIndent()

        val updatedNoNewline = UnifiedDiffApplier.apply(
            originalText = "first\nsecond\n",
            unifiedPatch = noNewlinePatch,
            path = "new.txt",
            dryRun = false
        ).getOrThrow()

        assertEquals("first\nsecond_no_nl", updatedNoNewline.previewContent)
    }

    @Test
    fun rejectsContextMismatchCountMismatchEmptyHunksAndMultiFilePatches() {
        val contextMismatch = UnifiedDiffApplier.apply(
            originalText = "a\nb\nc\n",
            unifiedPatch = "@@ -1,2 +1,2 @@\n a\n-WRONG\n+B\n",
            path = "a.txt",
            dryRun = false
        )
        assertTrue(contextMismatch.isFailure)

        val countMismatch = UnifiedDiffApplier.apply(
            originalText = "a\nb\nc\n",
            unifiedPatch = "@@ -1,3 +1,3 @@\n a\n-b\n+B\n",
            path = "a.txt",
            dryRun = false
        )
        assertTrue(countMismatch.isFailure)

        val extraLinesInHunk = UnifiedDiffApplier.apply(
            originalText = "a\nb\nc\n",
            unifiedPatch = "@@ -1,1 +1,1 @@\n-a\n+A\n b\n",
            path = "a.txt",
            dryRun = false
        )
        assertTrue(extraLinesInHunk.isFailure)

        val zeroHunks = UnifiedDiffApplier.apply(
            originalText = "a\n",
            unifiedPatch = "--- a/a.txt\n+++ b/a.txt\n",
            path = "a.txt",
            dryRun = false
        )
        assertTrue(zeroHunks.isFailure)

        val multiFile = UnifiedDiffApplier.apply(
            originalText = "a\nb\n",
            unifiedPatch = """
                --- a/a.txt
                +++ b/a.txt
                @@ -1,1 +1,1 @@
                -a
                +A
                --- a/b.txt
                +++ b/b.txt
                @@ -1,1 +1,1 @@
                -b
                +B
            """.trimIndent(),
            path = "a.txt",
            dryRun = false
        )
        assertTrue(multiFile.isFailure)

        val overlappingHunks = UnifiedDiffApplier.apply(
            originalText = "a\nb\nc\n",
            unifiedPatch = "@@ -1,2 +1,2 @@\n a\n-b\n+B\n@@ -2,2 +2,2 @@\n b\n-c\n+C\n",
            path = "a.txt",
            dryRun = false
        )
        assertTrue(overlappingHunks.isFailure)
    }
}
