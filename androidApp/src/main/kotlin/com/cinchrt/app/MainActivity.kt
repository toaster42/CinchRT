package com.cinchrt.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import com.cinchrt.app.ui.benchmark.BenchmarkViewModel
import com.cinchrt.app.ui.chat.ChatViewModel
import com.cinchrt.app.ui.models.ModelsViewModel
import com.cinchrt.app.ui.navigation.CinchRtApp
import com.cinchrt.app.ui.platform.LocalPlatformUiActions
import com.cinchrt.app.ui.rememberAndroidPlatformUiActions
import com.cinchrt.app.ui.theme.CinchRtTheme
import com.cinchrt.app.ui.tools.ToolsManagementViewModel
import com.cinchrt.app.ui.workspace.WorkspaceViewModel

class MainActivity : ComponentActivity() {

    private val appContainer: AppContainer
        get() = AppContainerHolder.get(this)

    private val modelsViewModel: ModelsViewModel by viewModels { appContainer.viewModelFactory }
    private val chatViewModel: ChatViewModel by viewModels { appContainer.viewModelFactory }
    private val benchmarkViewModel: BenchmarkViewModel by viewModels { appContainer.viewModelFactory }
    private val workspaceViewModel: WorkspaceViewModel by viewModels { appContainer.viewModelFactory }
    private val toolsManagementViewModel: ToolsManagementViewModel by viewModels { appContainer.viewModelFactory }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            CompositionLocalProvider(
                LocalPlatformUiActions provides rememberAndroidPlatformUiActions(),
            ) {
                CinchRtTheme {
                    CinchRtApp(
                        modelsViewModel = modelsViewModel,
                        chatViewModel = chatViewModel,
                        benchmarkViewModel = benchmarkViewModel,
                        workspaceViewModel = workspaceViewModel,
                        toolsManagementViewModel = toolsManagementViewModel,
                    )
                }
            }
        }
    }
}
