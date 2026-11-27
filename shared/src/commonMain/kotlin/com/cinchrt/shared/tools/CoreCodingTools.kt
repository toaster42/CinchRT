package com.cinchrt.shared.tools

import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.git.GitWorkflowService
import com.cinchrt.shared.workspace.WorkspaceFileSystem

/**
 * Factory for registering all 7 Phase 2 core coding tools inside a shared [ToolRegistry].
 */
object CoreCodingTools {
    fun createRegistry(
        fileSystemProvider: () -> WorkspaceFileSystem?,
        commandExecutor: CommandExecutor,
        gitWorkflowService: GitWorkflowService = GitWorkflowService(commandExecutor),
        termuxDirProvider: () -> String?,
        shellExecutablePath: String = RunCommandTool.DEFAULT_SHELL_EXECUTABLE,
        secretRedactor: (String) -> String = { it }
    ): ToolRegistry {
        return ToolRegistry(
            listOf(
                ListFilesTool(fileSystemProvider),
                ReadFileTool(fileSystemProvider),
                SearchFilesTool(fileSystemProvider),
                ApplyPatchTool(fileSystemProvider),
                RunCommandTool(
                    executor = commandExecutor,
                    termuxDirProvider = termuxDirProvider,
                    shellExecutablePath = shellExecutablePath,
                    secretRedactor = secretRedactor
                ),
                GitStatusTool(gitWorkflowService, termuxDirProvider),
                GitDiffTool(gitWorkflowService, termuxDirProvider)
            )
        )
    }

    fun createRegistry(
        fileSystem: WorkspaceFileSystem,
        commandExecutor: CommandExecutor,
        gitWorkflowService: GitWorkflowService = GitWorkflowService(commandExecutor),
        termuxWorkspaceDir: String? = null,
        shellExecutablePath: String = RunCommandTool.DEFAULT_SHELL_EXECUTABLE,
        secretRedactor: (String) -> String = { it }
    ): ToolRegistry = createRegistry(
        fileSystemProvider = { fileSystem },
        commandExecutor = commandExecutor,
        gitWorkflowService = gitWorkflowService,
        termuxDirProvider = { termuxWorkspaceDir },
        shellExecutablePath = shellExecutablePath,
        secretRedactor = secretRedactor
    )
}
