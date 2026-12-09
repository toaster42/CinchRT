package com.cinchrt.desktop.tools

import com.cinchrt.desktop.execution.ChildProcessHarness
import com.cinchrt.desktop.execution.DesktopExecutionDefaults
import com.cinchrt.desktop.execution.ProcessBuilderCommandExecutor
import com.cinchrt.shared.customtools.CustomToolBackend
import com.cinchrt.shared.customtools.CustomToolDefinition
import com.cinchrt.shared.customtools.CustomToolErrorCodes
import com.cinchrt.shared.customtools.CustomToolExecutionException
import com.cinchrt.shared.customtools.CustomToolParamType
import com.cinchrt.shared.customtools.CustomToolParameter
import com.cinchrt.shared.customtools.TermuxShellCommandRenderer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class DesktopCustomShellExecutorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `executes rendered shell command with quoted args extraEnv confined subdir and secret redaction`() =
        runBlocking {
            val workspaceDir = tempFolder.newFolder("ws")
            val subDir = File(workspaceDir, "scripts").apply { mkdirs() }
            val secret = "sk_custom_secret_12345"

            val commandExecutor = ProcessBuilderCommandExecutor(
                allowedRootProvider = { workspaceDir },
                secretRedactor = { it.replace(secret, "[REDACTED]") },
            )
            val shellExecutor = DesktopCustomShellExecutor(
                commandExecutor = commandExecutor,
                workspaceDirProvider = { workspaceDir.absolutePath },
                secretRedactor = { it.replace(secret, "[REDACTED]") },
            )

            val javaExe = ChildProcessHarness.javaExecutablePath()
            val classpath = System.getProperty("java.class.path")
            val argFile = tempFolder.newFile("cp.arg").apply {
                writeText("-cp\n\"${classpath.replace("\\", "\\\\")}\"\n")
            }
            val (executable, argsTemplate) = if (DesktopExecutionDefaults.isWindows()) {
                "cmd.exe" to listOf(
                    "/c",
                    "\"\"$javaExe\" \"@${argFile.absolutePath}\" ${ChildProcessHarness::class.java.name} echo-env \"it's {{foo}}\" \"err-$secret\"\"",
                )
            } else {
                javaExe to listOf(
                    "@${argFile.absolutePath}",
                    ChildProcessHarness::class.java.name,
                    "echo-env",
                    "it's {{foo}}",
                    "err-$secret",
                )
            }

            val backend = CustomToolBackend.TermuxShell(
                executable = executable,
                argsTemplate = argsTemplate,
                workingDir = "scripts",
                timeoutSec = 15,
            )
            val tool = CustomToolDefinition(
                id = "echo-tool",
                name = "Echo Env",
                parameters = listOf(
                    CustomToolParameter(name = "foo", type = CustomToolParamType.STRING),
                ),
                backend = backend,
            )

            val rendered = TermuxShellCommandRenderer.render(
                parameters = tool.parameters,
                backend = backend,
                validatedArgs = mapOf("foo" to JsonPrimitive("ok $secret")),
            ).getOrThrow()

            val result = shellExecutor.execute(tool, backend, rendered).getOrThrow()

            assertTrue(
                "Expected success in ${subDir.absolutePath}, got exit=${result.exitCode} stderr=${result.stderr} err=${result.internalErrorMessage}",
                result.succeeded,
            )
            assertFalse(result.stdout.contains(secret))
            assertFalse(result.stderr.contains(secret))
            assertTrue("stdout was: ${result.stdout}", result.stdout.contains("OUT:it's ok [REDACTED]"))
            assertTrue("stdout was: ${result.stdout}", result.stdout.contains("CUSTOM_ARG=ok [REDACTED]"))
            assertTrue("stderr was: ${result.stderr}", result.stderr.contains("ERR:err-[REDACTED]"))
        }

    @Test
    fun `fails with TERMUX_WORKSPACE_REQUIRED when workspace is missing and INVALID_ARGUMENTS on traversal`() =
        runBlocking {
            val workspaceDir = tempFolder.newFolder("ws")
            val commandExecutor = ProcessBuilderCommandExecutor(allowedRootProvider = { workspaceDir })

            val missingWsExecutor = DesktopCustomShellExecutor(
                commandExecutor = commandExecutor,
                workspaceDirProvider = { null },
            )
            val backend = CustomToolBackend.TermuxShell(executable = "java")
            val tool = CustomToolDefinition(id = "t1", name = "T1", backend = backend)
            val rendered = TermuxShellCommandRenderer.render(emptyList(), backend, emptyMap()).getOrThrow()

            val missingResult = missingWsExecutor.execute(tool, backend, rendered)
            assertTrue(missingResult.isFailure)
            val missingEx = missingResult.exceptionOrNull() as CustomToolExecutionException
            assertEquals(CustomToolErrorCodes.TERMUX_WORKSPACE_REQUIRED, missingEx.errorCode)

            val activeWsExecutor = DesktopCustomShellExecutor(
                commandExecutor = commandExecutor,
                workspaceDirProvider = { workspaceDir.absolutePath },
            )
            val badRendered = rendered.copy(workingDir = "../escape")
            val traversalResult = activeWsExecutor.execute(tool, backend, badRendered)
            assertTrue(traversalResult.isFailure)
            val traversalEx = traversalResult.exceptionOrNull() as CustomToolExecutionException
            assertEquals(CustomToolErrorCodes.INVALID_ARGUMENTS, traversalEx.errorCode)
        }

    @Test
    fun `tokenizePosixShell handles single quotes embedded apostrophes double quotes and env tokens`() {
        val rendered = TermuxShellCommandRenderer.render(
            parameters = listOf(CustomToolParameter(name = "userQuery")),
            backend = CustomToolBackend.TermuxShell(
                executable = "/usr/bin/python3",
                argsTemplate = listOf("-c", "print('{{userQuery}}')"),
            ),
            validatedArgs = mapOf("userQuery" to JsonPrimitive("a 'b' c")),
        ).getOrThrow()

        val (exe, args) = DesktopCustomShellExecutor.parseExecutableAndArgs(
            shellCommand = rendered.shellCommand,
            envKeys = rendered.envVars.keys,
        ).getOrThrow()

        assertEquals("/usr/bin/python3", exe)
        assertEquals(listOf("-c", "print('a 'b' c')"), args)
    }

    @Test
    fun `enforces existing directory workingDir when commandExecutor has null allowedRootProvider`() =
        runBlocking {
            val workspaceDir = tempFolder.newFolder("ws")
            val validSubdir = File(workspaceDir, "valid-sub").apply { mkdirs() }
            File(workspaceDir, "regular-file.txt").apply { writeText("not a directory") }

            val commandExecutor = ProcessBuilderCommandExecutor()
            val shellExecutor = DesktopCustomShellExecutor(
                commandExecutor = commandExecutor,
                workspaceDirProvider = { workspaceDir.absolutePath },
            )

            val javaExe = ChildProcessHarness.javaExecutablePath()
            val classpath = System.getProperty("java.class.path")
            val argFile = tempFolder.newFile("cp-confined.arg").apply {
                writeText("-cp\n\"${classpath.replace("\\", "\\\\")}\"\n")
            }
            val (executable, argsTemplate) = if (DesktopExecutionDefaults.isWindows()) {
                "cmd.exe" to listOf(
                    "/c",
                    "\"\"$javaExe\" \"@${argFile.absolutePath}\" ${ChildProcessHarness::class.java.name} echo-env \"ok\" \"err\"\"",
                )
            } else {
                javaExe to listOf(
                    "@${argFile.absolutePath}",
                    ChildProcessHarness::class.java.name,
                    "echo-env",
                    "ok",
                    "err",
                )
            }

            val validBackend = CustomToolBackend.TermuxShell(
                executable = executable,
                argsTemplate = argsTemplate,
                workingDir = "valid-sub",
                timeoutSec = 15,
            )
            val validTool = CustomToolDefinition(id = "valid-dir", name = "Valid Dir", backend = validBackend)
            val validRendered = TermuxShellCommandRenderer.render(emptyList(), validBackend, emptyMap()).getOrThrow()
            val validResult = shellExecutor.execute(validTool, validBackend, validRendered).getOrThrow()
            assertTrue(
                "Expected success in ${validSubdir.absolutePath}, got exit=${validResult.exitCode} err=${validResult.internalErrorMessage}",
                validResult.succeeded,
            )

            val missingResult = shellExecutor.execute(
                validTool,
                validBackend,
                validRendered.copy(workingDir = "missing-sub"),
            )
            assertTrue(missingResult.isFailure)
            val missingEx = missingResult.exceptionOrNull() as CustomToolExecutionException
            assertEquals(CustomToolErrorCodes.INVALID_ARGUMENTS, missingEx.errorCode)

            val fileResult = shellExecutor.execute(
                validTool,
                validBackend,
                validRendered.copy(workingDir = "regular-file.txt"),
            )
            assertTrue(fileResult.isFailure)
            val fileEx = fileResult.exceptionOrNull() as CustomToolExecutionException
            assertEquals(CustomToolErrorCodes.INVALID_ARGUMENTS, fileEx.errorCode)
        }

    @Test
    fun `rejects symlinked subdirectory escaping workspace even when commandExecutor has null allowedRootProvider`() =
        runBlocking {
            val workspaceDir = tempFolder.newFolder("ws")
            val outsideDir = tempFolder.newFolder("outside").apply {
                File(this, "nested").mkdirs()
            }
            val escapeLink = File(workspaceDir, "escape-link").toPath()
            val linkCreated = createDirectoryLink(escapeLink, outsideDir.toPath())
            Assume.assumeTrue("Directory symlink or junction creation not supported in this environment", linkCreated)

            try {
                // Mirror DesktopAppContainer wiring where shared ProcessBuilderCommandExecutor
                // is constructed with default allowedRootProvider = { null }.
                val commandExecutor = ProcessBuilderCommandExecutor()
                val shellExecutor = DesktopCustomShellExecutor(
                    commandExecutor = commandExecutor,
                    workspaceDirProvider = { workspaceDir.absolutePath },
                )
                val backend = CustomToolBackend.TermuxShell(
                    executable = ChildProcessHarness.javaExecutablePath(),
                    argsTemplate = listOf("-version"),
                    workingDir = "escape-link",
                )
                val tool = CustomToolDefinition(id = "escape-tool", name = "Escape Tool", backend = backend)
                val rendered = TermuxShellCommandRenderer.render(emptyList(), backend, emptyMap()).getOrThrow()

                val directEscapeResult = shellExecutor.execute(tool, backend, rendered)
                assertTrue("Direct symlink escape must be rejected", directEscapeResult.isFailure)
                val directEx = directEscapeResult.exceptionOrNull() as CustomToolExecutionException
                assertEquals(CustomToolErrorCodes.INVALID_ARGUMENTS, directEx.errorCode)
                assertTrue(
                    "Expected confinement error message, got: ${directEx.message}",
                    directEx.message.contains("escapes", ignoreCase = true),
                )

                val nestedEscapeResult = shellExecutor.execute(
                    tool,
                    backend,
                    rendered.copy(workingDir = "escape-link/nested"),
                )
                assertTrue("Nested symlink escape must be rejected", nestedEscapeResult.isFailure)
                val nestedEx = nestedEscapeResult.exceptionOrNull() as CustomToolExecutionException
                assertEquals(CustomToolErrorCodes.INVALID_ARGUMENTS, nestedEx.errorCode)
                assertTrue(
                    "Expected confinement error message, got: ${nestedEx.message}",
                    nestedEx.message.contains("escapes", ignoreCase = true),
                )
            } finally {
                Files.deleteIfExists(escapeLink)
            }
        }

    private fun createDirectoryLink(link: Path, target: Path): Boolean {
        val symlinkCreated = runCatching {
            Files.createSymbolicLink(link, target)
            true
        }.getOrDefault(false)
        if (symlinkCreated) return true

        if (!DesktopExecutionDefaults.isWindows()) return false
        return runCatching {
            val process = ProcessBuilder(
                "cmd.exe",
                "/c",
                "mklink",
                "/J",
                link.toAbsolutePath().toString(),
                target.toAbsolutePath().toString(),
            ).redirectErrorStream(true).start()
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                false
            } else {
                process.exitValue() == 0 && Files.exists(link)
            }
        }.getOrDefault(false)
    }
}
