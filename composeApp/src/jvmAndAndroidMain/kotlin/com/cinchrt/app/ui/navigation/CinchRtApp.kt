package com.cinchrt.app.ui.navigation

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.ModelTraining
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.window.core.layout.WindowSizeClass
import com.cinchrt.app.ui.benchmark.BenchmarkScreen
import com.cinchrt.app.ui.benchmark.BenchmarkViewModel
import com.cinchrt.app.ui.chat.ChatScreen
import com.cinchrt.app.ui.chat.ChatViewModel
import com.cinchrt.app.ui.models.ModelsScreen
import com.cinchrt.app.ui.models.ModelsViewModel
import com.cinchrt.app.ui.tools.ToolsManagementModal
import com.cinchrt.app.ui.tools.ToolsManagementViewModel
import com.cinchrt.app.ui.workspace.WorkspaceScreen
import com.cinchrt.app.ui.workspace.WorkspaceViewModel

enum class CinchRtDestination(
    val label: String,
    val icon: ImageVector,
    val testTag: String,
) {
    MODELS("Models", Icons.Outlined.ModelTraining, "nav_models"),
    CHAT("Chat", Icons.AutoMirrored.Outlined.Chat, "nav_chat"),
    BENCHMARK("Benchmark", Icons.Outlined.Speed, "nav_benchmark"),
    WORKSPACE("Workspace", Icons.Outlined.FolderOpen, "nav_workspace"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CinchRtApp(
    modelsViewModel: ModelsViewModel,
    chatViewModel: ChatViewModel,
    benchmarkViewModel: BenchmarkViewModel,
    workspaceViewModel: WorkspaceViewModel,
    modifier: Modifier = Modifier,
    initialDestination: CinchRtDestination = CinchRtDestination.MODELS,
    toolsManagementViewModel: ToolsManagementViewModel? = null,
) {
    var currentDestination by rememberSaveable { mutableStateOf(initialDestination) }
    var showToolsModal by rememberSaveable { mutableStateOf(false) }
    val windowSizeClass = currentWindowAdaptiveInfo().windowSizeClass
    val isExpanded = windowSizeClass.isWidthAtLeastBreakpoint(
        WindowSizeClass.WIDTH_DP_EXPANDED_LOWER_BOUND,
    )

    NavigationSuiteScaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag(if (isExpanded) "shell_expanded" else "shell_compact"),
        navigationSuiteItems = {
            CinchRtDestination.entries.forEach { destination ->
                item(
                    selected = currentDestination == destination,
                    onClick = { currentDestination = destination },
                    icon = {
                        Icon(
                            imageVector = destination.icon,
                            contentDescription = destination.label,
                        )
                    },
                    label = { Text(destination.label) },
                    modifier = Modifier.testTag(destination.testTag),
                )
            }
        },
    ) {
        Scaffold(
            topBar = {
                if (currentDestination != CinchRtDestination.CHAT) {
                    CenterAlignedTopAppBar(
                        title = {
                            Text(
                                text = "CinchRT • ${currentDestination.label}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                        },
                    )
                }
            },
        ) { innerPadding ->
            val contentModifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)

            when (currentDestination) {
                CinchRtDestination.MODELS -> ModelsScreen(
                    viewModel = modelsViewModel,
                    isExpanded = isExpanded,
                    onOpenModelInChat = { model ->
                        chatViewModel.openFromModelsTab(model)
                        currentDestination = CinchRtDestination.CHAT
                    },
                    modifier = contentModifier,
                )

                CinchRtDestination.CHAT -> ChatScreen(
                    viewModel = chatViewModel,
                    isExpanded = isExpanded,
                    onOpenToolsModal = { showToolsModal = true },
                    onOpenFileInEditor = { path, line ->
                        workspaceViewModel.openFileInEditor(
                            relativePath = path,
                            targetLine = line,
                            switchToEditorTab = true,
                        )
                        currentDestination = CinchRtDestination.WORKSPACE
                    },
                    modifier = contentModifier,
                )

                CinchRtDestination.BENCHMARK -> BenchmarkScreen(
                    viewModel = benchmarkViewModel,
                    isExpanded = isExpanded,
                    modifier = contentModifier,
                )

                CinchRtDestination.WORKSPACE -> WorkspaceScreen(
                    viewModel = workspaceViewModel,
                    isExpanded = isExpanded,
                    onOpenToolsModal = { showToolsModal = true },
                    onAskChatFromEditor = { prompt ->
                        chatViewModel.prefillComposerFromEditor(prompt)
                        currentDestination = CinchRtDestination.CHAT
                    },
                    modifier = contentModifier,
                )
            }
        }
    }

    if (showToolsModal && toolsManagementViewModel != null) {
        ToolsManagementModal(
            viewModel = toolsManagementViewModel,
            onDismiss = { showToolsModal = false },
            isExpanded = isExpanded,
        )
    }
}
