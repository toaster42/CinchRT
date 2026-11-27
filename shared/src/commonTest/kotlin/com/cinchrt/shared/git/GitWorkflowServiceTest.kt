package com.cinchrt.shared.git

import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GitWorkflowServiceTest {
    private class FakeCommandExecutor(
        private val responder: (CommandRequest) -> CommandExecutionResult = {
            CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
        }
    ) : CommandExecutor {
        val requests = mutableListOf<CommandRequest>()

        override suspend fun checkEnvironment(): TermuxEnvironmentStatus {
            return TermuxEnvironmentStatus(
                status = TermuxReadinessStatus.READY,
                termuxInstalled = true,
                runCommandPermissionGranted = true,
                externalAppsConfirmed = true,
                diagnosticMessage = "Ready"
            )
        }

        override suspend fun execute(request: CommandRequest): CommandExecutionResult {
            requests.add(request)
            return responder(request)
        }
    }

    @Test
    fun cloneRepositoryInvokesDirectMkdirAndGitWithoutShellInterpolation() = runTest {
        val executor = FakeCommandExecutor()
        val service = GitWorkflowService(executor)

        val result = service.cloneRepository(
            repoUrl = "https://github.com/cinchrt/sample-repo.git",
            targetSlug = "sample-repo"
        )

        assertTrue(result.isSuccess)
        assertEquals("/data/data/com.termux/files/home/cinchrt-workspaces/sample-repo", result.getOrThrow())
        assertEquals(2, executor.requests.size)

        val mkdirReq = executor.requests[0]
        assertEquals("/data/data/com.termux/files/usr/bin/mkdir", mkdirReq.executablePath)
        assertEquals(
            listOf("-p", "/data/data/com.termux/files/home/cinchrt-workspaces"),
            mkdirReq.arguments
        )

        val cloneReq = executor.requests[1]
        assertEquals("/data/data/com.termux/files/usr/bin/git", cloneReq.executablePath)
        assertEquals(
            listOf(
                "clone",
                "--",
                "https://github.com/cinchrt/sample-repo.git",
                "/data/data/com.termux/files/home/cinchrt-workspaces/sample-repo"
            ),
            cloneReq.arguments
        )
        assertFalse(cloneReq.arguments.contains("sh"))
        assertFalse(cloneReq.arguments.contains("-c"))
    }

    @Test
    fun cloneRepositoryAcceptsSshAndScpUrlsWithoutPat() = runTest {
        val executor = FakeCommandExecutor()
        val service = GitWorkflowService(executor)

        val sshResult = service.cloneRepository("ssh://git@github.com:22/org/repo.git", "repo-ssh")
        val sshComplexUserResult = service.cloneRepository(
            "ssh://git_user.1-a@github.com:22/org/repo.git",
            "repo-ssh-user"
        )
        val scpResult = service.cloneRepository("git@github.com:org/repo.git", "repo-scp")

        assertTrue(sshResult.isSuccess)
        assertTrue(sshComplexUserResult.isSuccess)
        assertTrue(scpResult.isSuccess)
        assertEquals(6, executor.requests.size)
    }

    @Test
    fun cloneRepositoryWithPatUsesExtraHeaderAndNeverEmbedsPatInUrl() = runTest {
        val pat = "ghp_superSecretToken123456"
        val expectedEncoded = Base64.Default.encode("x-access-token:$pat".encodeToByteArray())
        val executor = FakeCommandExecutor()
        val service = GitWorkflowService(executor)

        val result = service.cloneRepository(
            repoUrl = "https://github.com/cinchrt/private-repo.git",
            targetSlug = "private-repo",
            httpsPat = pat
        )

        assertTrue(result.isSuccess)
        val cloneReq = executor.requests[1]
        assertEquals(
            listOf(
                "-c",
                "http.extraHeader=AUTHORIZATION: basic $expectedEncoded",
                "clone",
                "--",
                "https://github.com/cinchrt/private-repo.git",
                "/data/data/com.termux/files/home/cinchrt-workspaces/private-repo"
            ),
            cloneReq.arguments
        )
        assertFalse(cloneReq.arguments.last { it.startsWith("https://") }.contains(pat))
    }

    @Test
    fun cloneRepositoryRedactsRawAndBase64PatFromFailures() = runTest {
        val pat = "ghp_secretPat987654321"
        val encoded = Base64.Default.encode("x-access-token:$pat".encodeToByteArray())
        val extraSecret = "extra_secret_value"

        val executor = FakeCommandExecutor { req ->
            if (req.executablePath.endsWith("mkdir")) {
                CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
            } else {
                CommandExecutionResult(
                    exitCode = 128,
                    stdout = "",
                    stderr = "fatal: auth failed for $pat header AUTHORIZATION: basic $encoded and $extraSecret",
                    internalErrorCode = 2,
                    internalErrorMessage = "bridge error leaking $pat and $encoded"
                )
            }
        }
        val service = GitWorkflowService(
            executor = executor,
            secretRedactor = { it.replace(extraSecret, "[REDACT_EXTRA]") }
        )

        val failure = service.cloneRepository(
            repoUrl = "https://github.com/cinchrt/private.git",
            targetSlug = "private",
            httpsPat = pat
        )

        assertTrue(failure.isFailure)
        val msg = failure.exceptionOrNull()?.message.orEmpty()
        assertFalse(msg.contains(pat), "Raw PAT leaked in error message: $msg")
        assertFalse(msg.contains(encoded), "Base64 PAT leaked in error message: $msg")
        assertFalse(msg.contains(extraSecret), "Custom redactor secret leaked: $msg")
        assertTrue(msg.contains("[REDACTED]"))
    }

    @Test
    fun cloneRepositoryRejectsUnsafeUrlsSlugsAndInvalidPatWithoutExecuting() = runTest {
        val executor = FakeCommandExecutor()
        val service = GitWorkflowService(executor)

        val badUrls = listOf(
            "",
            "   ",
            "-u./evil",
            "ext::sh -c id",
            "EXT::something",
            "file:///etc/passwd",
            "http://github.com/org/repo.git",
            "https://user:pass@github.com/org/repo.git",
            "https://token@github.com/org/repo.git",
            "https://github.com/org/repo.git --upload-pack=evil",
            "ssh://user:pass@github.com/org/repo.git",
            "ssh://-oProxyCommand=id@github.com/org/repo.git",
            "ssh://-foo@github.com/org/repo.git",
            "ssh://user=val@github.com/org/repo.git",
            "ssh://user;id@github.com/org/repo.git",
            "ssh://@github.com/org/repo.git",
            "ssh://user@evil@github.com/org/repo.git",
            "git@github.com:org/../evil"
        )
        badUrls.forEach { badUrl ->
            val res = service.cloneRepository(badUrl, "valid-slug")
            assertTrue(res.isFailure, "Expected URL rejection for: $badUrl")
        }

        val badSlugs = listOf("", " ", ".", "..", "-flag", "a/b", "a\\b", "bad slug", "a".repeat(65))
        badSlugs.forEach { badSlug ->
            val res = service.cloneRepository("https://github.com/org/repo.git", badSlug)
            assertTrue(res.isFailure, "Expected slug rejection for: $badSlug")
        }

        val patOnSsh = service.cloneRepository(
            repoUrl = "git@github.com:org/repo.git",
            targetSlug = "repo",
            httpsPat = "ghp_validChars123"
        )
        assertTrue(patOnSsh.isFailure)

        val badPats = listOf("ghp_with space", "ghp_with\nnewline", "ghp_nonAscii_é")
        badPats.forEach { badPat ->
            val res = service.cloneRepository(
                repoUrl = "https://github.com/org/repo.git",
                targetSlug = "repo",
                httpsPat = badPat
            )
            assertTrue(res.isFailure)
            val errMsg = res.exceptionOrNull()?.message.orEmpty()
            assertFalse(errMsg.contains(badPat), "Invalid PAT echoed in error: $errMsg")
        }

        assertTrue(executor.requests.isEmpty(), "No command should execute on validation failure")
    }

    @Test
    fun statusDiffBranchesSwitchAndCommitUseDirectArgVectorsAndRejectInjections() = runTest {
        val workspaceDir = "/data/data/com.termux/files/home/cinchrt-workspaces/demo"
        val executor = FakeCommandExecutor { req ->
            when (req.arguments.firstOrNull()) {
                "status" -> CommandExecutionResult(
                    exitCode = 0,
                    stdout = "## main...origin/main [ahead 1]\n M app/Main.kt\n",
                    stderr = ""
                )
                "diff" -> CommandExecutionResult(exitCode = 0, stdout = "diff --git a/x b/x", stderr = "")
                "branch" -> CommandExecutionResult(exitCode = 0, stdout = "main\n  feature/tools\n\n", stderr = "")
                "checkout" -> CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
                "add" -> CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
                "commit" -> CommandExecutionResult(exitCode = 0, stdout = "[main abc1234] feat: commit", stderr = "")
                else -> CommandExecutionResult(exitCode = 1, stdout = "", stderr = "unexpected")
            }
        }
        val service = GitWorkflowService(executor)

        val statusSnap = service.status(workspaceDir).getOrThrow()
        assertEquals("main", statusSnap.branch)
        assertEquals(1, statusSnap.ahead)
        assertEquals(listOf(GitFileStatus("app/Main.kt", ' ', 'M')), statusSnap.unstaged)

        assertEquals(
            "diff --git a/x b/x",
            service.diff(workspaceDir, staged = true, relativePath = "app/Main.kt").getOrThrow()
        )
        assertEquals(
            listOf("diff", "--cached", "--", "app/Main.kt"),
            executor.requests.last().arguments
        )

        assertEquals(listOf("main", "feature/tools"), service.listBranches(workspaceDir).getOrThrow())
        assertEquals(listOf("branch", "--format=%(refname:short)"), executor.requests.last().arguments)

        assertTrue(service.switchBranch(workspaceDir, "feature/new-branch", create = true).isSuccess)
        assertEquals(listOf("checkout", "-b", "feature/new-branch"), executor.requests.last().arguments)

        assertTrue(service.switchBranch(workspaceDir, "main", create = false).isSuccess)
        assertEquals(listOf("checkout", "main"), executor.requests.last().arguments)

        val commitOut = service.stageAndCommit(
            workspaceDir = workspaceDir,
            message = "- leading dash commit message",
            relativePaths = listOf("app/Main.kt")
        ).getOrThrow()
        assertEquals("[main abc1234] feat: commit", commitOut)
        assertEquals(listOf("add", "--", "app/Main.kt"), executor.requests[executor.requests.size - 2].arguments)
        assertEquals(listOf("commit", "-m", "- leading dash commit message"), executor.requests.last().arguments)

        assertTrue(service.stageAndCommit(workspaceDir, "stage all").isSuccess)
        assertEquals(listOf("add", "-A"), executor.requests[executor.requests.size - 2].arguments)

        val countBeforeInvalid = executor.requests.size
        val badBranches = listOf("", "-b", "--orphan=main", "a..b", "main@{1}", "feat/", "feat.lock", "bad branch")
        badBranches.forEach { badBranch ->
            assertTrue(service.switchBranch(workspaceDir, badBranch).isFailure, "Branch should be rejected: $badBranch")
        }

        val badPaths = listOf("", "-cached", "../secret", "a\\..\\b", "/etc/passwd", "C:\\Windows", "bad\u0000path")
        badPaths.forEach { badPath ->
            assertTrue(service.diff(workspaceDir, relativePath = badPath).isFailure, "Diff path should be rejected: $badPath")
            assertTrue(
                service.stageAndCommit(workspaceDir, "msg", listOf("ok.kt", badPath)).isFailure,
                "Commit path should be rejected: $badPath"
            )
        }

        assertTrue(service.stageAndCommit(workspaceDir, "   ").isFailure)
        assertTrue(service.stageAndCommit(workspaceDir, "bad\u0000msg").isFailure)
        assertTrue(service.status("-bad-dir").isFailure)
        assertTrue(service.status("/tmp/../etc").isFailure)

        assertEquals(countBeforeInvalid, executor.requests.size)
    }

    @Test
    fun cancellationExceptionIsRethrownRatherThanSwallowed() = runTest {
        val executor = object : CommandExecutor {
            override suspend fun checkEnvironment(): TermuxEnvironmentStatus {
                error("unused")
            }

            override suspend fun execute(request: CommandRequest): CommandExecutionResult {
                throw CancellationException("cancelled")
            }
        }
        val service = GitWorkflowService(executor)

        assertFailsWith<CancellationException> {
            service.status("/data/data/com.termux/files/home/cinchrt-workspaces/demo")
        }
    }
}
