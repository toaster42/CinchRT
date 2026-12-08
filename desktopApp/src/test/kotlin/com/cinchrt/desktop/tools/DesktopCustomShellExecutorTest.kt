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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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
}
