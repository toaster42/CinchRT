package com.cinchrt.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.cinchrt.app.ui.navigation.CinchRtApp
import com.cinchrt.app.ui.platform.LocalPlatformUiActions
import com.cinchrt.app.ui.platform.PlatformUiActions
import com.cinchrt.app.ui.theme.CinchRtTheme
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities

fun main() {
    val container = DesktopAppContainer.createProduction()
    val viewModels = container.viewModelFactory.createAll()
    val platformUiActions = DesktopPlatformUiActions()

    val shutdownHook = Thread {
        runCatching { runBlocking { container.shutdown() } }
    }
    Runtime.getRuntime().addShutdownHook(shutdownHook)

    application {
        val windowState = rememberWindowState(width = 1280.dp, height = 840.dp)
        var windowVisible by remember { mutableStateOf(true) }
        val closeController = remember(container, shutdownHook) {
            DesktopWindowCloseController(
                onHideWindow = { windowVisible = false },
                onBeforeShutdown = {
                    runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
                },
                shutdownAction = { container.shutdown() },
                onExitApplication = { exitApplication() },
            )
        }
        Window(
            onCloseRequest = { closeController.requestClose() },
            state = windowState,
            visible = windowVisible,
            title = "CinchRT",
        ) {
            CinchRtDesktopRoot(
                viewModels = viewModels,
                platformUiActions = platformUiActions,
            )
        }
    }
}

/**
 * Coordinates Desktop window close without blocking the Swing Event Dispatch Thread.
 *
 * [DesktopAppContainer.appScope] schedules coroutines onto `Dispatchers.Main.immediate`
 * (`SwingDispatcher`). Blocking the EDT with `runBlocking` while [DesktopAppContainer.shutdown]
 * awaits `ActiveEngineManager` stream cancellation/join would deadlock the EDT. This controller
 * guards against re-entrant close clicks, hides the window immediately, runs [shutdownAction]
 * off-EDT so `Dispatchers.Main` continuations can drain, and dispatches [onExitApplication] back
 * to the Swing EDT once shutdown finishes.
 */
internal class DesktopWindowCloseController(
    private val onHideWindow: () -> Unit,
    private val onBeforeShutdown: () -> Unit = {},
    private val shutdownAction: suspend () -> Unit,
    private val onExitApplication: () -> Unit,
    private val backgroundDispatcher: (() -> Unit) -> Unit = { task ->
        Thread(task, "cinchrt-desktop-shutdown").apply {
            isDaemon = false
        }.start()
    },
    private val edtDispatcher: (() -> Unit) -> Unit = { task ->
        if (SwingUtilities.isEventDispatchThread()) {
            task()
        } else {
            SwingUtilities.invokeLater(task)
        }
    },
) {
    private val closing = AtomicBoolean(false)

    val isClosing: Boolean
        get() = closing.get()

    fun requestClose(): Boolean {
        if (!closing.compareAndSet(false, true)) {
            return false
        }
        runCatching { onHideWindow() }
        runCatching { onBeforeShutdown() }
        val dispatched = runCatching {
            backgroundDispatcher {
                try {
                    runCatching { runBlocking { shutdownAction() } }
                } finally {
                    edtDispatcher {
                        onExitApplication()
                    }
                }
            }
        }
        if (dispatched.isFailure) {
            edtDispatcher {
                onExitApplication()
            }
        }
        return true
    }
}

@Composable
internal fun CinchRtDesktopRoot(
    viewModels: DesktopViewModels,
    platformUiActions: PlatformUiActions,
) {
    CompositionLocalProvider(LocalPlatformUiActions provides platformUiActions) {
        CinchRtTheme {
            CinchRtApp(
                modelsViewModel = viewModels.modelsViewModel,
                chatViewModel = viewModels.chatViewModel,
                benchmarkViewModel = viewModels.benchmarkViewModel,
                workspaceViewModel = viewModels.workspaceViewModel,
                toolsManagementViewModel = viewModels.toolsManagementViewModel,
            )
        }
    }
}
