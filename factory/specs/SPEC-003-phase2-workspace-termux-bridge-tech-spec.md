# Technical Spec: SPEC-003 — Phase 2 Workspace Management, Git Workflows, Termux Bridge & Core Coding Tools

- **Linked PRD**: [SPEC-003-phase2-workspace-termux-bridge.md](factory/specs/SPEC-003-phase2-workspace-termux-bridge.md)
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Stack Profile**: Existing Kotlin Multiplatform (`:shared` JVM + Android) + Native Android Jetpack Compose Material 3 (`:androidApp`), Gradle 9.3.1, JDK 17, Android `compileSdk = 36.1`, `minSdk = 26`, Robolectric `@Config(sdk = [34])`. **Zero new Maven dependencies.**

## 1. Architecture Overview

```mermaid
flowchart TB
    subgraph AndroidApp[":androidApp (Native Android + Compose)"]
        NAV["CinchRtApp (4 Adaptive Tabs:<br/>Models | Chat | Benchmark | Workspace)"]
        WUI["WorkspaceScreen & WorkspaceViewModel<br/>(Health | Git | Files/Search | Patch | Termux)"]
        TB["TermuxCommandBridge + TermuxResultReceiver<br/>(Explicit RUN_COMMAND Intent + Nonce PendingIntent)"]
        SAF["SafWorkspaceFileSystem + TermuxBridgeFileSystem"]
        GITTOK["KeystoreGitTokenStore (AES-GCM)<br/>+ WorkspacesRepository (AtomicJsonStore)"]
    end

    subgraph SharedKMP[":shared (KMP commonMain: JVM + Android)"]
        WMOD["Workspace Models & WorkspacePathConfiner"]
        FS["WorkspaceFileSystem Interface<br/>(+ JvmLocalWorkspaceFileSystem)"]
        PATCH["UnifiedDiffApplier (dryRun + atomic apply)"]
        SEARCH["WorkspaceSearchEngine (literal/regex, binary-safe)"]
        GIT["GitWorkflowService & GitPorcelainParser<br/>(Non-shell arg vectors + injection guards)"]
        TOOLS["ToolRegistry & Core AgentTools<br/>(list_files, read_file, search_files, apply_patch,<br/>run_command, git_status, git_diff)"]
    end

    NAV --> WUI
    WUI --> TOOLS
    WUI --> GIT
    WUI --> TB
    WUI --> GITTOK
    TOOLS --> FS
    TOOLS --> PATCH
    TOOLS --> SEARCH
    TOOLS --> GIT
    TOOLS --> TB
    GIT --> TB
    FS --> SAF
    FS --> WMOD
```

### Key Architectural Choices
- **Shared Tool Contracts Match Phase 1 `ToolCallProbeSuite`**: `read_file` (`path`, `startLine`, `endLine`), `apply_patch` (`path`, `patch`, `dryRun`), and `run_command` (`command`, `workingDir`) accept the exact JSON argument names and primitive types probed in Phase 1 so Phase 3 can connect LLM tool calls directly to `ToolRegistry`.
- **Two-Layer Workspace Storage**:
  - `WorkspaceRecord(backing = TERMUX_POSIX, termuxPath = "/data/data/com.termux/files/home/cinchrt-workspaces/<slug>", safTreeUri = <optional>)` runs Git & Termux shell commands natively in POSIX space and uses `SafWorkspaceFileSystem` when linked to a SAF tree URI (e.g., via Termux's `DocumentsProvider`) or falls back to `TermuxBridgeWorkspaceFileSystem` for file read/list/search/patch.
  - `WorkspaceRecord(backing = SAF_TREE, safTreeUri = "content://...")` reads/searches/patches any user-picked local Android folder via `SafWorkspaceFileSystem` (without requiring Termux for pure file tools).
- **Zero Shell Interpolation for Git**: `GitWorkflowService` builds explicit `CommandRequest(executable = "/data/data/com.termux/files/usr/bin/git", arguments = listOf(...), workingDir = ...)` with `--` terminators, validating clone URLs (`https://`, `ssh://`, `git@...` only; rejecting `ext::`, `file://`, and leading `-` flags) and branch names (`^[A-Za-z0-9._/-]+$`, no `..`, no leading `-`).
- **Android 14+ Safe `TermuxResultReceiver`**: Declared `android:exported="false"` in `AndroidManifest.xml`; `TermuxCommandBridge` creates an explicit `PendingIntent.getBroadcast(..., PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_MUTABLE)` stamped with a random `executionId` + 128-bit `nonce` stored in an in-memory `ConcurrentHashMap<String, PendingExecution>` and removed on delivery, timeout, or cancellation.

## 2. Interfaces, Data Models & Contracts

### 2.1 Workspace & Path Confinement (`com.cinchrt.shared.workspace`)

```kotlin
package com.cinchrt.shared.workspace

enum class WorkspaceBacking { TERMUX_POSIX, SAF_TREE }

@Serializable
data class WorkspaceRecord(
    val id: String,
    val displayName: String,
    val backing: WorkspaceBacking,
    val termuxPath: String? = null,
    val safTreeUri: String? = null,
    val remoteUrl: String? = null,
    val createdAtUtc: String,
    val lastOpenedAtUtc: String
)

data class WorkspaceFileEntry(
    val relativePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long
)

object WorkspacePathConfiner {
    /**
     * Normalizes a workspace-relative path using '/' separators and rejects any traversal ('..'),
     * absolute paths ('/', 'C:\'), NUL bytes, or control characters.
     */
    fun normalizeRelativePath(rawPath: String, allowRoot: Boolean = false): Result<String>

    /** Validates a workspace slug safe for ~/cinchrt-workspaces/<slug>. */
    fun sanitizeWorkspaceSlug(rawName: String): Result<String>
}

interface WorkspaceFileSystem {
    suspend fun listFiles(relativePath: String = "", maxDepth: Int = 4, includeHidden: Boolean = false): Result<List<WorkspaceFileEntry>>
    suspend fun readFileBytes(relativePath: String, maxBytes: Int = 512 * 1024): Result<ByteArray>
    suspend fun writeFileBytes(relativePath: String, bytes: ByteArray): Result<Unit>
    suspend fun exists(relativePath: String): Boolean
}
```

### 2.2 Unified Diff Patcher & Search (`com.cinchrt.shared.workspace`)

```kotlin
@Serializable
data class PatchHunkPreview(
    val oldStart: Int,
    val oldCount: Int,
    val newStart: Int,
    val newCount: Int,
    val additions: Int,
    val deletions: Int
)

@Serializable
data class PatchApplyResult(
    val path: String,
    val dryRun: Boolean,
    val applied: Boolean,
    val hunksApplied: Int,
    val linesAdded: Int,
    val linesRemoved: Int,
    val hunks: List<PatchHunkPreview>,
    val previewContent: String? = null
)

object UnifiedDiffApplier {
    fun apply(originalText: String, unifiedPatch: String, path: String, dryRun: Boolean): Result<PatchApplyResult>
}

@Serializable
data class SearchMatch(
    val relativePath: String,
    val lineNumber: Int,
    val lineText: String
)

object WorkspaceSearchEngine {
    suspend fun search(
        fileSystem: WorkspaceFileSystem,
        query: String,
        relativeRoot: String = "",
        isRegex: Boolean = false,
        maxResults: Int = 100
    ): Result<List<SearchMatch>>
}
```

### 2.3 Command Execution & Git Contracts (`com.cinchrt.shared.execution` & `com.cinchrt.shared.git`)

```kotlin
package com.cinchrt.shared.execution

enum class TermuxReadinessStatus {
    READY,
    TERMUX_NOT_INSTALLED,
    PERMISSION_DENIED,
    EXTERNAL_APPS_DISABLED
}

data class TermuxEnvironmentStatus(
    val status: TermuxReadinessStatus,
    val termuxInstalled: Boolean,
    val runCommandPermissionGranted: Boolean,
    val externalAppsConfirmed: Boolean,
    val diagnosticMessage: String
)

data class CommandRequest(
    val executablePath: String,
    val arguments: List<String> = emptyList(),
    val workingDir: String,
    val background: Boolean = true,
    val timeoutMs: Long = 60_000L,
    val label: String? = null
)

@Serializable
data class CommandExecutionResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val stdoutTruncated: Boolean = false,
    val stderrTruncated: Boolean = false,
    val stdoutOriginalLength: Int = stdout.length,
    val stderrOriginalLength: Int = stderr.length,
    val durationMs: Long = 0L,
    val timedOut: Boolean = false,
    val internalErrorCode: Int = -1, // Activity.RESULT_OK == -1
    val internalErrorMessage: String? = null
) {
    val succeeded: Boolean get() = !timedOut && internalErrorCode == -1 && exitCode == 0
}

interface CommandExecutor {
    suspend fun checkEnvironment(): TermuxEnvironmentStatus
    suspend fun execute(request: CommandRequest): CommandExecutionResult
}
```

```kotlin
package com.cinchrt.shared.git

@Serializable
data class GitFileStatus(val path: String, val indexStatus: Char, val workTreeStatus: Char)

@Serializable
data class GitStatusSnapshot(
    val branch: String,
    val ahead: Int = 0,
    val behind: Int = 0,
    val staged: List<GitFileStatus> = emptyList(),
    val unstaged: List<GitFileStatus> = emptyList(),
    val untracked: List<String> = emptyList()
)

class GitWorkflowService(
    private val executor: CommandExecutor,
    private val gitExecutablePath: String = "/data/data/com.termux/files/usr/bin/git",
    private val workspacesBaseDir: String = "/data/data/com.termux/files/home/cinchrt-workspaces",
    private val secretRedactor: (String) -> String = { it }
) {
    suspend fun cloneRepository(repoUrl: String, targetSlug: String, httpsPat: String? = null): Result<String>
    suspend fun status(workspaceDir: String): Result<GitStatusSnapshot>
    suspend fun diff(workspaceDir: String, staged: Boolean = false, relativePath: String? = null): Result<String>
    suspend fun listBranches(workspaceDir: String): Result<List<String>>
    suspend fun switchBranch(workspaceDir: String, branchName: String, create: Boolean = false): Result<Unit>
    suspend fun stageAndCommit(workspaceDir: String, message: String, relativePaths: List<String> = emptyList()): Result<String>
}
```

### 2.4 Core Agent Tool Registry (`com.cinchrt.shared.tools`)

```kotlin
package com.cinchrt.shared.tools

@Serializable
data class ToolExecutionResult(
    val toolName: String,
    val success: Boolean,
    val output: String,
    val errorCode: String? = null,
    val metadata: Map<String, String> = emptyMap()
)

interface AgentTool {
    val name: String
    val description: String
    suspend fun execute(arguments: JsonObject): ToolExecutionResult
}

class ToolRegistry(tools: List<AgentTool>) {
    fun listToolNames(): List<String>
    suspend fun invoke(toolName: String, arguments: JsonObject): ToolExecutionResult
}
```

- Built-in tools: `list_files`, `read_file`, `search_files`, `apply_patch`, `run_command`, `git_status`, `git_diff`.

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

Every task within the same wave owns strictly disjoint file paths (`owned_paths`):

| Wave | Task ID | Title | Owned Paths | Depends On |
| :--- | :--- | :--- | :--- | :--- |
| 1 | `T-01` | Shared workspace models, `WorkspacePathConfiner`, `WorkspaceFileSystem`, `UnifiedDiffApplier`, `WorkspaceSearchEngine` & JVM tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/workspace/**`, `shared/src/jvmMain/kotlin/com/cinchrt/shared/workspace/**`, `shared/src/commonTest/kotlin/com/cinchrt/shared/workspace/**`, `shared/src/jvmTest/kotlin/com/cinchrt/shared/workspace/**` | — |
| 1 | `T-02` | Shared execution contracts, `GitPorcelainParser`, `GitWorkflowService` (non-shell arg vectors + secret redaction) & JVM tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/execution/**`, `shared/src/commonMain/kotlin/com/cinchrt/shared/git/**`, `shared/src/commonTest/kotlin/com/cinchrt/shared/git/**` | — |
| 2 | `T-03` | Shared `ToolRegistry` & core tools (`list_files`, `read_file`, `search_files`, `apply_patch`, `run_command`, `git_status`, `git_diff`) + tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/tools/**`, `shared/src/commonTest/kotlin/com/cinchrt/shared/tools/**` | `T-01`, `T-02` |
| 2 | `T-04` | Android Termux bridge (`AndroidManifest.xml`, `TermuxCommandBridge`, `TermuxResultReceiver`) & Robolectric tests | `androidApp/src/main/AndroidManifest.xml`, `androidApp/src/main/kotlin/com/cinchrt/app/termux/**`, `androidApp/src/test/kotlin/com/cinchrt/app/termux/**` | `T-02` |
| 2 | `T-05` | Android Workspace storage (`WorkspacesRepository`, `KeystoreGitTokenStore`, `SafWorkspaceFileSystem`, `TermuxBridgeWorkspaceFileSystem`) & unit tests | `androidApp/src/main/kotlin/com/cinchrt/app/workspace/**`, `androidApp/src/test/kotlin/com/cinchrt/app/workspace/**` | `T-01`, `T-02` |
| 3 | `T-06` | Android `WorkspaceViewModel`, adaptive `WorkspaceScreen`, `AppContainer` + `MainActivity` + `CinchRtApp` 4th tab wiring & Robolectric Compose UI tests | `androidApp/src/main/kotlin/com/cinchrt/app/AppContainer.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/MainActivity.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/navigation/CinchRtApp.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/workspace/**`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/workspace/**`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/AdaptiveAppNavigationTest.kt` | `T-03`, `T-04`, `T-05` |

## 4. Verification & Test Strategy

Use the verified offline Gradle invocation from `AGENTS.md`:

```powershell
$gradleBat = (Resolve-Path "$env:USERPROFILE\.gradle\wrapper\dists\gradle-*-bin\*\gradle-*\bin\gradle.bat" | Select-Object -First 1).Path
$env:GRADLE_USER_HOME = Join-Path $env:TEMP "cinchrt-gradle-home"
$env:ANDROID_USER_HOME = Join-Path $env:TEMP "cinchrt-android-home"
$env:GRADLE_RO_DEP_CACHE = "$env:USERPROFILE\.gradle\caches"
$env:JAVA_TOOL_OPTIONS = "-Drobolectric.offline=true -Drobolectric.dependency.dir=$env:USERPROFILE\.m2\repository\org\robolectric\android-all-instrumented\14-robolectric-10818077-i7"
& $gradleBat :shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug --no-daemon --offline
```

### AC Traceability Matrix

| AC | Verification Method | Target Test Suite / Check |
| :--- | :--- | :--- |
| **AC-1** | Dependency diff + offline full Gradle suite | `git diff -- gradle/libs.versions.toml shared/build.gradle.kts androidApp/build.gradle.kts` (empty) + full offline Gradle command exit `0` |
| **AC-2** | Path confiner & repository unit tests | `WorkspacePathConfinerTest`, `WorkspacesRepositoryTest` |
| **AC-3** | File read & search unit tests | `WorkspaceFileToolsTest`, `WorkspaceSearchEngineTest`, `SafWorkspaceFileSystemTest` |
| **AC-4** | Unified diff dry-run & apply tests | `UnifiedDiffApplierTest` (single/multi-hunk, dryRun no-write, mismatch rejection) |
| **AC-5** | Termux Intent/Receiver/Timeout Robolectric tests | `TermuxCommandBridgeTest` (explicit Intent, `FLAG_MUTABLE | FLAG_ONE_SHOT`, nonce validation, truncation & `errCode=2` diagnostics, timeout) |
| **AC-6** | Git workflow, porcelain parser & PAT security tests | `GitPorcelainParserTest`, `GitWorkflowServiceTest`, `KeystoreGitTokenStoreTest` |
| **AC-7** | ToolRegistry dispatch & schema tests | `ToolRegistryTest` (all 7 tools + `ToolCallProbeSuite` payload compatibility) |
| **AC-8** | Adaptive 4-tab & Workspace Compose UI tests | `AdaptiveAppNavigationTest` (4 tabs, 412dp vs 840dp), `WorkspaceScreenUiTest` (`@Config(sdk = [34])`) |

## 5. Risks & Rollback Plan

### Technical Risks & Mitigations
1. **No Live Termux Installed on Host JVM/CI**: Automated tests cannot invoke a real `com.termux` process on Windows/Linux CI.
   - *Mitigation*: Test Intent construction, PendingIntent flags, nonce verification, broadcast result parsing, truncation flags, and timeout handling via Robolectric (`TermuxCommandBridgeTest`), inject a `FakeCommandExecutor` for ViewModel/UI/Git integration tests, and include a concise Pixel Fold + Termux on-device checklist in the Gate 2 Release Packet.
2. **Termux `allow-external-apps=true` Friction on Physical Device**: First-time Termux users often forget to enable `allow-external-apps=true` in `~/.termux/termux.properties`.
   - *Mitigation*: Surface a clear 1-tap copyable setup command (`mkdir -p ~/.termux && echo "allow-external-apps=true" >> ~/.termux/termux.properties`) directly in the Workspace Termux Health Banner whenever `EXTERNAL_APPS_DISABLED` is detected.
3. **Git HTTPS PAT Exposure in Termux Process Arguments**: Passing `http.extraHeader=AUTHORIZATION: basic ...` via `git -c` could appear in `stderr` if Git echoes config or fails.
   - *Mitigation*: Redact both the raw PAT and its Base64-encoded `x-access-token:<PAT>` form from `stdout`, `stderr`, and exception messages before returning any `CommandExecutionResult` or UI error, and never embed credentials in the clone URL or `.git/config`.

### Rollback Plan
- All changes land on a dedicated `factory/RUN-YYYYMMDD-NNN` branch with zero dependency or existing model-storage schema changes; reverting the PR cleanly restores Phase 1.5.
