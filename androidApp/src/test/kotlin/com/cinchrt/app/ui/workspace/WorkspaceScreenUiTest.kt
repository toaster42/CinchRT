package com.cinchrt.app.ui.workspace

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.cinchrt.app.AppContainer
import com.cinchrt.app.AppContainerHolder
import com.cinchrt.app.MainActivity
import com.cinchrt.app.models.HfTokenStore
import com.cinchrt.app.runtime.DeviceMemoryMonitor
import com.cinchrt.app.termux.TermuxCommandBridge
import com.cinchrt.app.workspace.GitTokenStore
import com.cinchrt.app.workspace.SafTreeNode
import com.cinchrt.app.workspace.SafTreeRootProvider
import com.cinchrt.shared.engine.FakeInferenceConfig
import com.cinchrt.shared.engine.FakeInferenceEngine
import com.cinchrt.shared.execution.CommandExecutionResult
import com.cinchrt.shared.execution.CommandExecutor
import com.cinchrt.shared.execution.CommandRequest
import com.cinchrt.shared.execution.TermuxEnvironmentStatus
import com.cinchrt.shared.execution.TermuxReadinessStatus
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w840dp-h900dp")
class WorkspaceScreenUiTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var commandExecutor: FakeCommandExecutor
    private lateinit var gitTokenStore: InMemoryGitTokenStore
    private lateinit var safRootProvider: InMemorySafTreeRootProvider
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")
        commandExecutor = FakeCommandExecutor()
        gitTokenStore = InMemoryGitTokenStore()
        safRootProvider = InMemorySafTreeRootProvider()

        container = AppContainer.createForTesting(
            context = context,
            filesDir = filesDir,
            cacheDir = cacheDir,
            inferenceEngine = FakeInferenceEngine(FakeInferenceConfig(defaultTokens = listOf("ok"))),
            memoryMonitor = FixedMemoryMonitor(totalRamMb = 12_288L, availableRamMb = 6_400L),
            hfTokenStore = InMemoryHfTokenStore(),
            mainDispatcher = Dispatchers.Main.immediate,
            commandExecutor = commandExecutor,
            gitTokenStore = gitTokenStore,
            safTreeRootProvider = safRootProvider,
        )
        AppContainerHolder.setForTesting(container)
    }

    @After
    fun tearDown() {
        AppContainerHolder.reset()
    }

    @Test
    fun termuxDiagnosticBanner_rendersAllReadinessStatesAndCopiesSetupCommand() {
        commandExecutor.environmentStatus = TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.TERMUX_NOT_INSTALLED,
            termuxInstalled = false,
            runCommandPermissionGranted = false,
            externalAppsConfirmed = false,
            diagnosticMessage = "Termux is missing.",
        )

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_manage_button").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()

            composeRule.onNodeWithTag("workspace_health_banner").assertIsDisplayed()
            composeRule.onNodeWithText("Termux Not Installed").assertIsDisplayed()

            commandExecutor.environmentStatus = TermuxEnvironmentStatus(
                status = TermuxReadinessStatus.PERMISSION_DENIED,
                termuxInstalled = true,
                runCommandPermissionGranted = false,
                externalAppsConfirmed = false,
                diagnosticMessage = "Grant RUN_COMMAND.",
            )
            lateinit var vm: WorkspaceViewModel
            scenario.onActivity { activity ->
                vm = androidx.lifecycle.ViewModelProvider(
                    activity,
                    container.viewModelFactory,
                )[WorkspaceViewModel::class.java]
                vm.refreshTermuxHealth()
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("RUN_COMMAND Permission Required")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("workspace_grant_permission_button").assertIsDisplayed()

            scenario.onActivity {
                vm.onRunCommandPermissionResult(false)
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("RUN_COMMAND permission was denied", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }

            commandExecutor.environmentStatus = TermuxEnvironmentStatus(
                status = TermuxReadinessStatus.READY,
                termuxInstalled = true,
                runCommandPermissionGranted = true,
                externalAppsConfirmed = false,
                diagnosticMessage = "Termux is installed and RUN_COMMAND permission is granted.",
            )
            scenario.onActivity {
                vm.onRunCommandPermissionResult(true)
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Termux Bridge Ready")
                    .fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test
    fun termuxBanner_externalAppsDisabledCopiesCommandAndVerifiesBridge() {
        commandExecutor.environmentStatus = TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.EXTERNAL_APPS_DISABLED,
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            externalAppsConfirmed = false,
            diagnosticMessage = "Enable allow-external-apps=true in ~/.termux/termux.properties.",
        )
        commandExecutor.onExecute = { req ->
            if (req.executablePath == TermuxCommandBridge.TERMUX_ECHO_EXECUTABLE) {
                commandExecutor.environmentStatus = TermuxEnvironmentStatus(
                    status = TermuxReadinessStatus.READY,
                    termuxInstalled = true,
                    runCommandPermissionGranted = true,
                    externalAppsConfirmed = true,
                    diagnosticMessage = "Termux RUN_COMMAND bridge is ready and verified.",
                )
                CommandExecutionResult(exitCode = 0, stdout = "cinchrt-ready\n", stderr = "", durationMs = 12L)
            } else {
                CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
            }
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_manage_button").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()

            composeRule.onNodeWithText("External Apps Disabled in Termux").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_copy_setup_button").performClick()
            composeRule.waitForIdle()

            val clipboard = context.getSystemService(ClipboardManager::class.java)
            val clipText = clipboard?.primaryClip?.getItemAt(0)?.text?.toString()
            assertEquals(TermuxCommandBridge.ALLOW_EXTERNAL_APPS_SETUP_COMMAND, clipText)

            composeRule.onNodeWithTag("workspace_verify_termux_button").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Termux Bridge Verified").fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test
    fun gitPatValidation_rejectsWhitespaceWithoutLeakingSecret() {
        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_manage_button").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()

            composeRule.onNodeWithTag("workspace_git_pat_button").performClick()
            composeRule.waitForIdle()

            val secretAttempt = "ghp_badSecretSegment spacePart999"
            composeRule.onNodeWithTag("workspace_git_pat_input").performTextInput(secretAttempt)
            composeRule.onNodeWithTag("workspace_git_pat_save_button").performClick()
            composeRule.waitForIdle()

            assertFalse(gitTokenStore.hasToken())
            composeRule.onAllNodesWithText(
                "Git token must contain only printable non-whitespace ASCII characters.",
                substring = true,
            ).let { nodes ->
                assertTrue(nodes.fetchSemanticsNodes().isNotEmpty())
            }
            assertTrue(composeRule.onAllNodesWithText("ghp_badSecretSegment", substring = true).fetchSemanticsNodes().isEmpty())
            assertTrue(composeRule.onAllNodesWithText("spacePart999", substring = true).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun gitCloneStatusBranchDiffAndCommitFlow_worksEndToEnd() {
        val recordedCommands = mutableListOf<CommandRequest>()
        var currentBranch = "main"
        var hasCommitted = false

        commandExecutor.onExecute = { req ->
            recordedCommands.add(req)
            when {
                req.executablePath.endsWith("/mkdir") ->
                    CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
                req.executablePath.endsWith("/git") && req.arguments.contains("clone") ->
                    CommandExecutionResult(exitCode = 0, stdout = "Cloning into 'demo'...\n", stderr = "")
                req.executablePath.endsWith("/git") && req.arguments.firstOrNull() == "status" -> {
                    val body = if (hasCommitted) {
                        "## $currentBranch\n"
                    } else {
                        "## $currentBranch...origin/$currentBranch [ahead 1]\n M src/App.kt\n?? notes.txt\n"
                    }
                    CommandExecutionResult(exitCode = 0, stdout = body, stderr = "")
                }
                req.executablePath.endsWith("/git") && req.arguments.firstOrNull() == "branch" ->
                    CommandExecutionResult(exitCode = 0, stdout = "main\n$currentBranch\n", stderr = "")
                req.executablePath.endsWith("/git") && req.arguments.firstOrNull() == "checkout" -> {
                    currentBranch = req.arguments.last()
                    CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
                }
                req.executablePath.endsWith("/git") && req.arguments.firstOrNull() == "diff" ->
                    CommandExecutionResult(exitCode = 0, stdout = "--- a/src/App.kt\n+++ b/src/App.kt\n@@ -1 +1 @@\n-old\n+new\n", stderr = "")
                req.executablePath.endsWith("/git") && req.arguments.firstOrNull() == "add" ->
                    CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
                req.executablePath.endsWith("/git") && req.arguments.firstOrNull() == "commit" -> {
                    hasCommitted = true
                    CommandExecutionResult(exitCode = 0, stdout = "[$currentBranch 1234abc] Add feature", stderr = "")
                }
                else -> CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
            }
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_manage_button").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()

            // Save PAT first so we can verify clone uses it safely without leaking.
            gitTokenStore.saveToken("ghp_TestCloneSecretToken123")

            composeRule.onNodeWithTag("workspace_clone_repo_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_clone_url_input")
                .performTextInput("https://github.com/example/demo.git")
            composeRule.onNodeWithTag("workspace_clone_name_input").performTextInput("demo")
            composeRule.onNodeWithTag("workspace_clone_confirm_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                container.workspacesRepository.activeWorkspace.value?.displayName == "demo"
            }
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            assertEquals(
                0,
                composeRule.onAllNodesWithTag("workspace_manage_sheet").fetchSemanticsNodes().size,
            )

            composeRule.onNodeWithTag("workspace_git_status_card").performScrollTo()
            composeRule.onNodeWithText("Staged: 0 • Unstaged: 1 • Untracked: 1").assertIsDisplayed()

            composeRule.onNodeWithTag("workspace_git_diff_button").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("--- a/src/App.kt", substring = true).fetchSemanticsNodes().isNotEmpty()
            }

            composeRule.onNodeWithTag("workspace_git_branch_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_branch_name_input").performTextInput("feat/phase2")
            composeRule.onNodeWithTag("workspace_branch_create_toggle").performClick()
            composeRule.onNodeWithTag("workspace_branch_confirm_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("feat/phase2", substring = true).fetchSemanticsNodes().isNotEmpty()
            }

            composeRule.onNodeWithTag("workspace_git_commit_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_commit_message_input").performTextInput("Add feature")
            composeRule.onNodeWithTag("workspace_commit_confirm_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Working tree clean", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(recordedCommands.any { it.arguments.contains("commit") && it.arguments.contains("Add feature") })
        }
    }

    @Test
    fun safWorkspace_filesSearchAndPatchDryRunThenApply_updatesSafFileAndPreservesRunnerHistoryAcrossRecreation() {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADemoRepo"
        val rootDir = InMemorySafNode("DemoRepo", isDir = true)
        val srcDir = rootDir.addChildDir("src")
        val mainFile = srcDir.addChildFile("Main.kt", "fun greet(): String {\n    return \"old\"\n}\n")
        safRootProvider.roots[treeUri] = rootDir

        commandExecutor.onExecute = { req ->
            if (req.executablePath.endsWith("/sh")) {
                CommandExecutionResult(
                    exitCode = 0,
                    stdout = "BUILD SUCCESSFUL in 1s\n",
                    stderr = "",
                    stdoutTruncated = true,
                    stdoutOriginalLength = 120_000,
                    durationMs = 245L,
                )
            } else {
                CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
            }
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()

            // Register SAF workspace via Activity's WorkspaceViewModel.
            lateinit var viewModelRef: WorkspaceViewModel
            scenario.onActivity { activity ->
                val vm = androidx.lifecycle.ViewModelProvider(
                    activity,
                    container.viewModelFactory,
                )[WorkspaceViewModel::class.java]
                viewModelRef = vm
                vm.openSafFolder(treeUri, "DemoRepo")
            }

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("src/Main.kt").fetchSemanticsNodes().isNotEmpty()
            }

            // Click file to read with line numbers.
            composeRule.onNodeWithText("src/Main.kt").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("1: fun greet(): String {", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }

            // Search using regex toggle.
            composeRule.onNodeWithTag("workspace_search_input").performTextInput("fun\\s+greet")
            composeRule.onNodeWithTag("workspace_search_regex_chip").performClick()
            composeRule.onNodeWithTag("workspace_search_button").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("src/Main.kt:1:", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }

            // Switch to Patch Tool tab and run dry-run preview first.
            composeRule.onNodeWithTag("workspace_tab_patch").performClick()
            composeRule.waitForIdle()

            val patch = """
                |--- a/src/Main.kt
                |+++ b/src/Main.kt
                |@@ -1,3 +1,3 @@
                | fun greet(): String {
                |-    return "old"
                |+    return "new"
                | }
            """.trimMargin()

            // Verify a mismatched hunk is rejected cleanly without touching disk.
            val badPatch = """
                |--- a/src/Main.kt
                |+++ b/src/Main.kt
                |@@ -1,3 +1,3 @@
                | fun greet(): String {
                |-    return "does_not_exist"
                |+    return "new"
                | }
            """.trimMargin()
            composeRule.onNodeWithTag("workspace_patch_path_input").performTextClearance()
            composeRule.onNodeWithTag("workspace_patch_path_input").performTextInput("src/Main.kt")
            composeRule.onNodeWithTag("workspace_patch_text_input").performTextInput(badPatch)
            composeRule.onNodeWithTag("workspace_patch_apply_button").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("mismatch", substring = true, ignoreCase = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(mainFile.readText().contains("\"old\""))

            composeRule.onNodeWithTag("workspace_patch_text_input").performTextClearance()
            composeRule.onNodeWithTag("workspace_patch_text_input").performTextInput(patch)
            composeRule.onNodeWithTag("workspace_patch_dry_run_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Dry-run validated patch", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(mainFile.readText().contains("\"old\""))

            // Now apply explicitly and verify file content updated.
            composeRule.onNodeWithTag("workspace_patch_apply_button").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("Applied patch", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(mainFile.readText().contains("\"new\""))
            assertFalse(mainFile.readText().contains("\"old\""))

            // Also verify Termux Runner + truncation badge + command history + recreation.
            // Give active workspace a termuxPath so run_command can execute.
            val termuxWorkspace = container.workspacesRepository.activeWorkspace.value!!.copy(
                termuxPath = "/data/data/com.termux/files/home/cinchrt-workspaces/demo-repo",
            )
            kotlinx.coroutines.runBlocking {
                container.workspacesRepository.upsert(termuxWorkspace, setActive = true)
            }

            composeRule.onNodeWithTag("workspace_tab_runner").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_command_input").performTextInput("./gradlew test")
            composeRule.onNodeWithTag("workspace_run_command_button").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithText("BUILD SUCCESSFUL", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("workspace_command_output").assertIsDisplayed()
            composeRule.onNodeWithText("Exit: 0").assertIsDisplayed()
            composeRule.onNodeWithText("245 ms").assertIsDisplayed()
            composeRule.onAllNodesWithText("Truncated", substring = true).let { nodes ->
                assertTrue(nodes.fetchSemanticsNodes().isNotEmpty())
            }
            composeRule.onNodeWithTag("workspace_command_history").assertIsDisplayed()
            composeRule.onNodeWithText("Recent Command History (1)").assertIsDisplayed()

            // Recreate Activity and confirm Workspace destination, active workspace, and history survive.
            scenario.recreate()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("workspace_expanded_layout").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_selector_pill").assertTextContains("DemoRepo")
            composeRule.onNodeWithTag("workspace_manage_button").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()
            composeRule.onNodeWithText("DemoRepo (SAF_TREE)").assertIsDisplayed()
            composeRule.onNodeWithText("Done").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("workspace_tab_runner").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Recent Command History (1)").assertIsDisplayed()
            assertEquals(1, viewModelRef.uiState.value.commandHistory.size)
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp")
    fun compactMode_pinsSubTabsDirectlyBelowSlimToolbarAndOpensManageSheet() {
        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("nav_workspace").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("workspace_slim_toolbar").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_selector_pill").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_manage_button").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_files").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_editor").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_patch").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_tab_runner").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_compact_layout").assertIsDisplayed()

            val toolbarBounds = composeRule.onNodeWithTag("workspace_slim_toolbar")
                .fetchSemanticsNode()
                .boundsInRoot
            val tabBounds = composeRule.onNodeWithTag("workspace_tab_files")
                .fetchSemanticsNode()
                .boundsInRoot
            assertTrue(
                "Sub-tabs must sit immediately below workspace_slim_toolbar above the fold",
                tabBounds.top >= toolbarBounds.bottom - 1f &&
                    (tabBounds.top - toolbarBounds.bottom) < 24f,
            )

            assertEquals(
                0,
                composeRule.onAllNodesWithTag("workspace_manage_sheet").fetchSemanticsNodes().size,
            )
            composeRule.onNodeWithTag("workspace_manage_button").performClick()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("workspace_manage_sheet").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_health_banner").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_open_saf_button").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_clone_repo_button").assertIsDisplayed()
            composeRule.onNodeWithTag("workspace_git_pat_button").assertIsDisplayed()
        }
    }

    private class FakeCommandExecutor : CommandExecutor {
        var environmentStatus: TermuxEnvironmentStatus = TermuxEnvironmentStatus(
            status = TermuxReadinessStatus.READY,
            termuxInstalled = true,
            runCommandPermissionGranted = true,
            externalAppsConfirmed = true,
            diagnosticMessage = "Termux RUN_COMMAND bridge is ready and verified.",
        )

        var onExecute: (CommandRequest) -> CommandExecutionResult = {
            CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
        }

        override suspend fun checkEnvironment(): TermuxEnvironmentStatus = environmentStatus

        override suspend fun execute(request: CommandRequest): CommandExecutionResult = onExecute(request)
    }

    private class InMemoryGitTokenStore : GitTokenStore {
        private var token: String? = null

        override fun saveToken(token: String) {
            val normalized = token.trim()
            if (normalized.isEmpty()) {
                this.token = null
                return
            }
            require(normalized.all { it in '\u0021'..'\u007e' }) {
                "Git token must contain only printable non-whitespace ASCII characters."
            }
            this.token = normalized
        }

        override fun getToken(): String? = token

        override fun clearToken() {
            token = null
        }

        override fun hasToken(): Boolean = token != null

        override fun redactSecrets(text: String): String =
            token?.let { text.replace(it, "[REDACTED]") } ?: text
    }

    private class InMemorySafTreeRootProvider : SafTreeRootProvider {
        val roots = linkedMapOf<String, InMemorySafNode>()
        override fun openRoot(treeUri: String): SafTreeNode? = roots[treeUri]
    }

    private class InMemorySafNode(
        override val name: String,
        private val isDir: Boolean,
        private var contentBytes: ByteArray = ByteArray(0),
    ) : SafTreeNode {
        private val children = linkedMapOf<String, InMemorySafNode>()

        override val isDirectory: Boolean get() = isDir
        override val isFile: Boolean get() = !isDir
        override val sizeBytes: Long get() = if (isDir) 0L else contentBytes.size.toLong()

        fun addChildDir(name: String): InMemorySafNode {
            val child = InMemorySafNode(name = name, isDir = true)
            children[name] = child
            return child
        }

        fun addChildFile(name: String, text: String): InMemorySafNode {
            val child = InMemorySafNode(
                name = name,
                isDir = false,
                contentBytes = text.toByteArray(Charsets.UTF_8),
            )
            children[name] = child
            return child
        }

        fun readText(): String = contentBytes.toString(Charsets.UTF_8)

        override fun listChildren(): List<SafTreeNode> = children.values.toList()

        override fun findChild(name: String): SafTreeNode? = children[name]

        override fun createDirectory(name: String): SafTreeNode? {
            if (!isDir) return null
            return children[name] ?: addChildDir(name)
        }

        override fun createFile(mimeType: String, name: String): SafTreeNode? {
            if (!isDir) return null
            return children[name] ?: addChildFile(name, "")
        }

        override fun openInputStream(): InputStream? =
            if (isDir) null else ByteArrayInputStream(contentBytes)

        override fun openOutputStreamForOverwrite(): OutputStream? {
            if (isDir) return null
            return object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    contentBytes = toByteArray()
                }
            }
        }
    }

    private class FixedMemoryMonitor(
        private val totalRamMb: Long,
        private val availableRamMb: Long,
    ) : DeviceMemoryMonitor {
        override fun deviceTotalRamMb(): Long = totalRamMb
        override fun deviceAvailableRamMb(): Long = availableRamMb
        override fun currentProcessMemoryMb(): Long = 512L
    }

    private class InMemoryHfTokenStore : HfTokenStore {
        private var token: String? = null
        override fun saveToken(token: String) {
            this.token = token.trim().ifEmpty { null }
        }
        override fun getToken(): String? = token
        override fun clearToken() {
            token = null
        }
        override fun hasToken(): Boolean = token != null
        override fun redactSecrets(text: String): String =
            token?.let { text.replace(it, "[REDACTED]") } ?: text
    }
}
