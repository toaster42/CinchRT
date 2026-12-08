package com.cinchrt.app.workspace

import android.content.Context
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.workspace.WorkspaceBacking
import com.cinchrt.shared.workspace.WorkspaceFileSystem
import com.cinchrt.shared.workspace.WorkspaceRecord
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Android [WorkspaceFileSystemResolver] selecting [SafWorkspaceFileSystem] for [WorkspaceBacking.SAF_TREE]
 * or [WorkspaceBacking.TERMUX_POSIX] workspaces with a linked `safTreeUri`, and falling back to
 * [TermuxBridgeWorkspaceFileSystem] for [WorkspaceBacking.TERMUX_POSIX] workspaces without a `safTreeUri`.
 */
class AndroidWorkspaceFileSystemResolver(
    private val safRootProvider: SafTreeRootProvider,
    private val commandExecutor: CommandExecutor,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : WorkspaceFileSystemResolver {
    constructor(
        context: Context,
        commandExecutor: CommandExecutor,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        safRootProvider = AndroidSafTreeRootProvider(context),
        commandExecutor = commandExecutor,
        ioDispatcher = ioDispatcher,
    )

    override fun resolve(workspace: WorkspaceRecord): Result<WorkspaceFileSystem> = runCatching {
        val linkedSafUri = workspace.safTreeUri?.takeIf { it.isNotBlank() }
        when (workspace.backing) {
            WorkspaceBacking.SAF_TREE -> {
                require(linkedSafUri != null) {
                    "SAF workspace '${workspace.displayName}' is missing safTreeUri"
                }
                SafWorkspaceFileSystem(
                    treeUri = linkedSafUri,
                    rootProvider = safRootProvider,
                    ioDispatcher = ioDispatcher,
                )
            }

            WorkspaceBacking.TERMUX_POSIX -> {
                if (linkedSafUri != null) {
                    SafWorkspaceFileSystem(
                        treeUri = linkedSafUri,
                        rootProvider = safRootProvider,
                        ioDispatcher = ioDispatcher,
                    )
                } else {
                    val termuxPath = workspace.termuxPath?.takeIf { it.isNotBlank() }
                        ?: throw IllegalArgumentException(
                            "Termux workspace '${workspace.displayName}' is missing termuxPath",
                        )
                    TermuxBridgeWorkspaceFileSystem(
                        workspaceDir = termuxPath,
                        executor = commandExecutor,
                    )
                }
            }
        }
    }
}
