package com.cinchrt.desktop.execution

import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxReadinessStatus
import com.cinchrt.shared.git.GitWorkflowService
import com.cinchrt.shared.tools.RunCommandTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

object ChildProcessHarness {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) return
        when (args[0]) {
            "echo-env" -> {
                println("OUT:${args.getOrNull(1).orEmpty()}")
                System.err.println("ERR:${args.getOrNull(2).orEmpty()}")
                println("HF_TOKEN=${System.getenv("HF_TOKEN").orEmpty()}")
                println("CUSTOM_ARG=${System.getenv("CINCHRT_ARG_FOO").orEmpty()}")
                println("HAS_PATH=${!System.getenv("PATH").isNullOrEmpty() || !System.getenv("Path").isNullOrEmpty()}")
            }
            "flood" -> {
                val count = args[1].toInt()
                val chunk = "0123456789ABCDEF".repeat(64)
                repeat(count) {
                    println(chunk)
                    System.err.println(chunk)
                }
            }
            "spawn-and-sleep" -> {
                val pidFile = File(args[1])
                val grandchildPidFile = File(args[2])
                val grandchild = ProcessBuilder(
                    javaExecutablePath(),
                    "-cp",
                    System.getProperty("java.class.path"),
                    ChildProcessHarness::class.java.name,
                    "sleep-only",
                    grandchildPidFile.absolutePath,
                ).start()
                pidFile.writeText("${ProcessHandle.current().pid()}\n")
                grandchildPidFile.writeText("${grandchild.pid()}\n")
                println("STARTED")
                System.out.flush()
                Thread.sleep(60_000L)
            }
            "sleep-only" -> {
                val pidFile = File(args[1])
                pidFile.writeText("${ProcessHandle.current().pid()}\n")
                Thread.sleep(60_000L)
            }
            "exit-code" -> {
                val code = args[1].toInt()
                println("exiting with $code")
                System.exit(code)
            }
        }
    }

    fun javaExecutablePath(): String {
        val ext = if (DesktopExecutionDefaults.isWindows()) ".exe" else ""
        return File(System.getProperty("java.home"), "bin/java$ext").absolutePath
    }
}

class ProcessBuilderCommandExecutorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun javaArgs(vararg harnessArgs: String): List<String> =
        listOf(
            "-cp",
            System.getProperty("java.class.path"),
            ChildProcessHarness::class.java.name,
        ) + harnessArgs

    @Test
    fun `checkEnvironment and defaults reflect host OS with forward-slash workspaces path`() = runBlocking {
        val executor = ProcessBuilderCommandExecutor()
        val status = executor.checkEnvironment()
        assertEquals(TermuxReadinessStatus.READY, status.status)
        assertTrue(status.termuxInstalled)

        val configDir = tempFolder.newFolder("cfg")
        val normalized = DesktopExecutionDefaults.defaultWorkspacesBaseDir(configDir)
        assertFalse(normalized.contains('\\'))
        assertTrue(normalized.endsWith("/workspaces"))

        assertEquals("cmd.exe", DesktopExecutionDefaults.defaultShellExecutable("Windows 11"))
        assertEquals("/bin/sh", DesktopExecutionDefaults.defaultShellExecutable("Linux"))
        assertEquals("git.exe", DesktopExecutionDefaults.defaultGitExecutable("Windows 11"))
        assertEquals("git", DesktopExecutionDefaults.defaultGitExecutable("Mac OS X"))
    }

    @Test
    fun `strips sensitive inherited env vars passes extraEnv and redacts secrets`() = runBlocking {
        val workspaceDir = tempFolder.newFolder("ws")
        val secret = "hf_super_secret_token_987654321"
        val executor = ProcessBuilderCommandExecutor(
            allowedRootProvider = { workspaceDir },
            secretRedactor = { text -> text.replace(secret, "[REDACTED]") },
            inheritedEnvProvider = {
                System.getenv() + mapOf(
                    "HF_TOKEN" to secret,
                    "GITHUB_TOKEN" to "ghp_should_be_stripped",
                )
            },
        )

        val result = executor.execute(
            request = CommandRequest(
                executablePath = ChildProcessHarness.javaExecutablePath(),
                arguments = javaArgs("echo-env", "hello-$secret", "err-$secret"),
                workingDir = workspaceDir.absolutePath,
            ),
            extraEnv = mapOf("CINCHRT_ARG_FOO" to "safe_value"),
        )

        assertTrue(result.succeeded)
        assertEquals(0, result.exitCode)
        assertFalse(result.stdout.contains(secret))
        assertFalse(result.stderr.contains(secret))
        assertTrue(result.stdout.contains("OUT:hello-[REDACTED]"))
        assertTrue(result.stderr.contains("ERR:err-[REDACTED]"))
        assertTrue(result.stdout.contains("HF_TOKEN=\n") || result.stdout.contains("HF_TOKEN=\r\n"))
        assertTrue(result.stdout.contains("CUSTOM_ARG=safe_value"))
        assertTrue(result.stdout.contains("HAS_PATH=true"))
    }

    @Test
    fun `enforces hard stdout and stderr byte caps without deadlocking`() = runBlocking {
        val workspaceDir = tempFolder.newFolder("ws")
        val maxBytes = 2048
        val executor = ProcessBuilderCommandExecutor(
            allowedRootProvider = { workspaceDir },
            maxOutputBytes = maxBytes,
        )

        val result = executor.execute(
            CommandRequest(
                executablePath = ChildProcessHarness.javaExecutablePath(),
                arguments = javaArgs("flood", "32"),
                workingDir = workspaceDir.absolutePath,
                timeoutMs = 15_000L,
            ),
        )

        assertTrue(result.succeeded)
        assertTrue(result.stdoutTruncated)
        assertTrue(result.stderrTruncated)
        assertTrue(result.stdout.toByteArray(Charsets.UTF_8).size <= maxBytes + 4)
        assertTrue(result.stderr.toByteArray(Charsets.UTF_8).size <= maxBytes + 4)
        assertTrue(result.stdoutOriginalLength > result.stdout.length)
        assertTrue(result.stderrOriginalLength > result.stderr.length)
    }

    @Test
    fun `enforces timeout and forcibly destroys child and grandchild process tree`() = runBlocking {
        val workspaceDir = tempFolder.newFolder("ws")
        val parentPidFile = File(workspaceDir, "parent.pid")
        val grandchildPidFile = File(workspaceDir, "grandchild.pid")
        val executor = ProcessBuilderCommandExecutor(allowedRootProvider = { workspaceDir })

        val result = executor.execute(
            CommandRequest(
                executablePath = ChildProcessHarness.javaExecutablePath(),
                arguments = javaArgs(
                    "spawn-and-sleep",
                    parentPidFile.absolutePath,
                    grandchildPidFile.absolutePath,
                ),
                workingDir = workspaceDir.absolutePath,
                timeoutMs = 600L,
            ),
        )

        assertTrue(result.timedOut)
        assertFalse(result.succeeded)
        assertNotEquals(0, result.exitCode)

        if (parentPidFile.exists()) {
            val pid = parentPidFile.readText().trim().toLong()
            waitUntilDead(pid)
            assertFalse("Parent process $pid should be dead after timeout", isPidAlive(pid))
        }
        if (grandchildPidFile.exists()) {
            val gPid = grandchildPidFile.readText().trim().toLong()
            waitUntilDead(gPid)
            assertFalse("Grandchild process $gPid should be dead after timeout", isPidAlive(gPid))
        }
    }

    @Test
    fun `cooperative coroutine cancellation destroys child and grandchild process tree`() = runBlocking {
        val workspaceDir = tempFolder.newFolder("ws")
        val parentPidFile = File(workspaceDir, "cancel-parent.pid")
        val grandchildPidFile = File(workspaceDir, "cancel-grandchild.pid")
        val executor = ProcessBuilderCommandExecutor(allowedRootProvider = { workspaceDir })

        var observedCancelled = false
        val job = launch(Dispatchers.IO) {
            try {
                executor.execute(
                    CommandRequest(
                        executablePath = ChildProcessHarness.javaExecutablePath(),
                        arguments = javaArgs(
                            "spawn-and-sleep",
                            parentPidFile.absolutePath,
                            grandchildPidFile.absolutePath,
                        ),
                        workingDir = workspaceDir.absolutePath,
                        timeoutMs = 60_000L,
                    ),
                )
            } catch (e: CancellationException) {
                observedCancelled = true
                throw e
            }
        }

        val deadline = System.currentTimeMillis() + 10_000L
        while ((!parentPidFile.exists() || !grandchildPidFile.exists()) && System.currentTimeMillis() < deadline) {
            delay(50L)
        }
        assertTrue("Child PID files were not created in time", parentPidFile.exists() && grandchildPidFile.exists())

        val parentPid = parentPidFile.readText().trim().toLong()
        val grandchildPid = grandchildPidFile.readText().trim().toLong()
        assertTrue(isPidAlive(parentPid))
        assertTrue(isPidAlive(grandchildPid))

        job.cancel()
        job.join()

        assertTrue(observedCancelled)
        waitUntilDead(parentPid)
        waitUntilDead(grandchildPid)
        assertFalse("Parent process $parentPid should be dead on cancel", isPidAlive(parentPid))
        assertFalse("Grandchild process $grandchildPid should be dead on cancel", isPidAlive(grandchildPid))
    }

    @Test
    fun `rejects blank executables NUL bytes missing workingDir and root escape`() = runBlocking {
        val rootDir = tempFolder.newFolder("root")
        val outsideDir = tempFolder.newFolder("outside")
        val fileNotDir = File(rootDir, "not-a-dir.txt").apply { writeText("hi") }
        val executor = ProcessBuilderCommandExecutor(allowedRootProvider = { rootDir })

        val blankExec = executor.execute(CommandRequest("", emptyList(), rootDir.absolutePath))
        assertFalse(blankExec.succeeded)
        assertEquals(ProcessBuilderCommandExecutor.ERROR_INVALID_REQUEST, blankExec.internalErrorCode)

        val nulExec = executor.execute(CommandRequest("java\u0000", emptyList(), rootDir.absolutePath))
        assertFalse(nulExec.succeeded)
        assertEquals(ProcessBuilderCommandExecutor.ERROR_INVALID_REQUEST, nulExec.internalErrorCode)

        val nulArg = executor.execute(CommandRequest("java", listOf("a\u0000b"), rootDir.absolutePath))
        assertFalse(nulArg.succeeded)
        assertEquals(ProcessBuilderCommandExecutor.ERROR_INVALID_REQUEST, nulArg.internalErrorCode)

        val missingWorkDir = executor.execute(
            CommandRequest("java", emptyList(), File(rootDir, "does-not-exist").absolutePath),
        )
        assertFalse(missingWorkDir.succeeded)
        assertEquals(ProcessBuilderCommandExecutor.ERROR_INVALID_WORKING_DIR, missingWorkDir.internalErrorCode)

        val fileWorkDir = executor.execute(
            CommandRequest("java", emptyList(), fileNotDir.absolutePath),
        )
        assertFalse(fileWorkDir.succeeded)
        assertEquals(ProcessBuilderCommandExecutor.ERROR_INVALID_WORKING_DIR, fileWorkDir.internalErrorCode)

        val escapedWorkDir = executor.execute(
            CommandRequest("java", emptyList(), outsideDir.absolutePath),
        )
        assertFalse(escapedWorkDir.succeeded)
        assertEquals(ProcessBuilderCommandExecutor.ERROR_CONFINEMENT_VIOLATION, escapedWorkDir.internalErrorCode)
    }

    @Test
    fun `supports cross-platform mkdir and shell translation for RunCommandTool`() = runBlocking {
        val rootDir = tempFolder.newFolder("root")
        val outsideDir = tempFolder.newFolder("outside")
        val executor = ProcessBuilderCommandExecutor(allowedRootProvider = { rootDir })

        val targetSubdir = File(rootDir, "nested/workspaces")
        val mkdirResult = executor.execute(
            CommandRequest(
                executablePath = GitWorkflowService.DEFAULT_MKDIR_EXECUTABLE,
                arguments = listOf("-p", targetSubdir.absolutePath.replace('\\', '/')),
                workingDir = rootDir.absolutePath.replace('\\', '/'),
            ),
        )
        assertTrue(mkdirResult.succeeded)
        assertTrue(targetSubdir.isDirectory)

        val escapedMkdir = executor.execute(
            CommandRequest(
                executablePath = GitWorkflowService.DEFAULT_MKDIR_EXECUTABLE,
                arguments = listOf("-p", File(outsideDir, "evil").absolutePath),
                workingDir = rootDir.absolutePath,
            ),
        )
        assertFalse(escapedMkdir.succeeded)
        assertEquals(ProcessBuilderCommandExecutor.ERROR_CONFINEMENT_VIOLATION, escapedMkdir.internalErrorCode)

        assertEquals(
            listOf("/c", "echo hello"),
            ProcessBuilderCommandExecutor.translateShellArguments("cmd.exe", listOf("-c", "echo hello")),
        )
        assertEquals(
            listOf("-NoProfile", "-Command", "Write-Output hi"),
            ProcessBuilderCommandExecutor.translateShellArguments("powershell.exe", listOf("-c", "Write-Output hi")),
        )

        val runCommandTool = RunCommandTool(
            executor = executor,
            termuxDirProvider = { rootDir.absolutePath },
            shellExecutablePath = DesktopExecutionDefaults.defaultShellExecutable(),
        )
        val toolResult = runCommandTool.execute(
            buildJsonObject {
                put("command", JsonPrimitive("echo cinchrt-desktop-ok"))
            },
        )
        assertTrue("RunCommandTool failed: ${toolResult.output}", toolResult.success)
        assertTrue(toolResult.output.contains("cinchrt-desktop-ok"))
    }

    @Test
    fun `integrates with GitWorkflowService for init status commit diff and branches`() = runBlocking {
        val workspaceDir = tempFolder.newFolder("git-ws")
        val executor = ProcessBuilderCommandExecutor(allowedRootProvider = { workspaceDir })
        val gitExecutable = DesktopExecutionDefaults.defaultGitExecutable()

        val versionCheck = executor.execute(
            CommandRequest(gitExecutable, listOf("--version"), workspaceDir.absolutePath),
        )
        if (!versionCheck.succeeded) {
            return@runBlocking
        }

        val initResult = executor.execute(
            CommandRequest(gitExecutable, listOf("init", "-b", "main"), workspaceDir.absolutePath),
        )
        assertTrue("git init failed: ${initResult.stderr}", initResult.succeeded)
        executor.execute(
            CommandRequest(gitExecutable, listOf("config", "user.name", "CinchRT Test"), workspaceDir.absolutePath),
        )
        executor.execute(
            CommandRequest(gitExecutable, listOf("config", "user.email", "test@cinchrt.local"), workspaceDir.absolutePath),
        )

        val sampleFile = File(workspaceDir, "hello.txt")
        sampleFile.writeText("v1\n")

        val gitService = GitWorkflowService(
            executor = executor,
            gitExecutablePath = gitExecutable,
            workspacesBaseDir = workspaceDir.absolutePath.replace('\\', '/'),
        )

        val initialStatus = gitService.status(workspaceDir.absolutePath).getOrThrow()
        assertEquals(listOf("hello.txt"), initialStatus.untracked)

        gitService.stageAndCommit(workspaceDir.absolutePath, "Initial commit").getOrThrow()

        sampleFile.writeText("v2\n")
        val diffText = gitService.diff(workspaceDir.absolutePath).getOrThrow()
        assertTrue(diffText.contains("-v1"))
        assertTrue(diffText.contains("+v2"))

        gitService.switchBranch(workspaceDir.absolutePath, "feature/desktop", create = true).getOrThrow()
        val branches = gitService.listBranches(workspaceDir.absolutePath).getOrThrow()
        assertTrue(branches.contains("main"))
        assertTrue(branches.contains("feature/desktop"))
    }

    private fun isPidAlive(pid: Long): Boolean =
        ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    private fun waitUntilDead(pid: Long) {
        val handle = ProcessHandle.of(pid).orElse(null) ?: return
        runCatching { handle.onExit().get(5, TimeUnit.SECONDS) }
    }
}
