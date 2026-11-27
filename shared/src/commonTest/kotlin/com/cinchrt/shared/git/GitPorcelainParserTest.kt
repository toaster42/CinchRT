package com.cinchrt.shared.git

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GitPorcelainParserTest {
    @Test
    fun parsesTrackingAheadBehindStagedUnstagedUntrackedAndRenames() {
        val output = buildString {
            appendLine("## main...origin/main [ahead 2, behind 3]")
            appendLine("M  src/StagedOnly.kt")
            appendLine("A  src/Added.kt")
            appendLine(" M src/UnstagedOnly.kt")
            appendLine("MM src/BothModified.kt")
            appendLine("R  src/OldName.kt -> src/NewName.kt")
            appendLine("C  src/Template.kt -> src/Copy.kt")
            appendLine(" D src/DeletedInTree.kt")
            appendLine("?? untracked/scratch.txt")
            appendLine("!! ignored/build.log")
        }

        val snapshot = GitPorcelainParser.parse(output)

        assertEquals("main", snapshot.branch)
        assertEquals(2, snapshot.ahead)
        assertEquals(3, snapshot.behind)

        assertEquals(
            listOf(
                GitFileStatus("src/StagedOnly.kt", 'M', ' '),
                GitFileStatus("src/Added.kt", 'A', ' '),
                GitFileStatus("src/BothModified.kt", 'M', 'M'),
                GitFileStatus("src/OldName.kt -> src/NewName.kt", 'R', ' '),
                GitFileStatus("src/Template.kt -> src/Copy.kt", 'C', ' ')
            ),
            snapshot.staged
        )

        assertEquals(
            listOf(
                GitFileStatus("src/UnstagedOnly.kt", ' ', 'M'),
                GitFileStatus("src/BothModified.kt", 'M', 'M'),
                GitFileStatus("src/DeletedInTree.kt", ' ', 'D')
            ),
            snapshot.unstaged
        )

        assertEquals(listOf("untracked/scratch.txt"), snapshot.untracked)
    }

    @Test
    fun parsesUnbornBranchDetachedHeadPlainBranchAndSingleDirectionTracking() {
        val unborn = GitPorcelainParser.parse("## No commits yet on main\n?? README.md\n")
        assertEquals("main", unborn.branch)
        assertEquals(0, unborn.ahead)
        assertEquals(0, unborn.behind)
        assertEquals(listOf("README.md"), unborn.untracked)

        val detached = GitPorcelainParser.parse("## HEAD (no branch)\r\n M file.txt\r\n")
        assertEquals("HEAD (no branch)", detached.branch)
        assertEquals(1, detached.unstaged.size)
        assertEquals("file.txt", detached.unstaged.single().path)

        val plain = GitPorcelainParser.parse("## feature/phase2-git")
        assertEquals("feature/phase2-git", plain.branch)
        assertTrue(plain.staged.isEmpty())
        assertTrue(plain.unstaged.isEmpty())
        assertTrue(plain.untracked.isEmpty())

        val aheadOnly = GitPorcelainParser.parse("## dev...origin/dev [ahead 4]")
        assertEquals("dev", aheadOnly.branch)
        assertEquals(4, aheadOnly.ahead)
        assertEquals(0, aheadOnly.behind)

        val behindOnly = GitPorcelainParser.parse("## dev...origin/dev [behind 5]")
        assertEquals("dev", behindOnly.branch)
        assertEquals(0, behindOnly.ahead)
        assertEquals(5, behindOnly.behind)

        val goneUpstream = GitPorcelainParser.parse("## old-topic...origin/old-topic [gone]")
        assertEquals("old-topic", goneUpstream.branch)
        assertEquals(0, goneUpstream.ahead)
        assertEquals(0, goneUpstream.behind)
    }
}
