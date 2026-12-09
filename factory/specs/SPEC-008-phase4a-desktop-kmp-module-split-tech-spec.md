# Technical Spec: SPEC-008 — Phase 4A KMP Module Split & Runnable Desktop App MVP

- **Linked PRD**: [SPEC-008-phase4a-desktop-kmp-module-split.md](factory/specs/SPEC-008-phase4a-desktop-kmp-module-split.md)
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Stack Profile**: Kotlin Multiplatform (`2.3.10`), Gradle (`9.3.1`), AGP (`9.0.1`), JetBrains Compose Multiplatform (aligned with Compose BOM `2026.02.00` / Material 3 Adaptive), OkHttp (`4.12.0`), `litertlm-android:0.19.1` (Android), `litertlm-jvm:0.19.1` (Desktop JVM 21). Detected via `detect_stack.ps1`.

## 1. Architecture Overview

```mermaid
flowchart TB
    subgraph Core["Shared Multiplatform & JVM Layers (JDK 17 bytecode)"]
        SHARED[":shared\nPure KMP core\n(agent, chat, editor, markdown,\ngit, mcp codecs, tools, engine contracts,\nJvmLocalWorkspaceFileSystem)"]
        SJVM[":shared-jvm\nPure JVM services & contracts\n(OkHttp web/MCP/webhook/download,\nAtomicJsonStore, JSON repos,\nLiteRtLmBackendEngineFactory,\ntoken/memory/picker interfaces)"]
        CAPP[":composeApp\nCompose Multiplatform UI\n(CinchRtApp, 4 screens + Tools modal,\nCodeEditorPane, 5 ViewModels,\nPlatformUiActions)"]
    end

    subgraph Targets["Thin Platform Entry Points"]
        ANDROID[":androidApp (JDK 17, AGP 9.0.1)\nMainActivity, Android AppContainer,\nlitertlm-android:0.19.1, TermuxBridge,\nSAF, Keystore, WorkManager"]
        DESKTOP[":desktopApp (JDK 21, Compose Desktop)\nmain() Window, DesktopAppContainer,\nlitertlm-jvm:0.19.1 + WindowsDxcPreloader,\nProcessBuilderExecutor, EncryptedSecretStore,\nCoroutineModelDownloadManager"]
    end

    SJVM --> SHARED
    CAPP --> SJVM
    CAPP --> SHARED
    ANDROID --> CAPP
    ANDROID --> SJVM
    ANDROID --> SHARED
    DESKTOP --> CAPP
    DESKTOP --> SJVM
    DESKTOP --> SHARED
```

### Key Architectural Decisions
1. **Why a dedicated `:shared-jvm` module (instead of dumping JVM code into `:shared:jvmMain`)**:
   - Keeps `:shared` dependency-free (no OkHttp, no Gson/LiteRT DTO coupling, clean future `wasmJs`/`ios` path).
   - Both `:androidApp` and `:desktopApp` (and `:composeApp`) are JVM-backed and can depend on `:shared-jvm` directly at JDK 17 bytecode level.
2. **Compose Multiplatform in `:composeApp`**:
   - Uses `org.jetbrains.compose` + `org.jetbrains.kotlin.plugin.compose` with `androidLibrary` (`com.android.kotlin.multiplatform.library`) and `jvm("desktop")` targets.
   - Replaces `androidx.lifecycle.viewmodel.compose` with JetBrains' multiplatform `org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose` and `lifecycle-runtime-compose`, and `androidx.compose.material3.adaptive` with JetBrains' multiplatform `org.jetbrains.compose.material3.adaptive:adaptive*` artifacts (keeping identical Material 3 / NavigationSuiteScaffold / ListDetailPaneScaffold semantics).
3. **Zero Android Imports in `:composeApp`**:
   - Android-specific UI interactions currently in `androidApp/.../ui/` (`Uri`, `DocumentFile`, `ActivityResultContracts`, `ClipboardManager`, `Intent`, `Context`) are abstracted behind a single `PlatformUiActions` interface provided via `CompositionLocalProvider(LocalPlatformUiActions provides ...)` or `AppDependencies`.
4. **Java-21 `litertlm-jvm:0.19.1` Isolation**:
   - `:shared`, `:shared-jvm`, `:composeApp`, and `:androidApp` stay on `jvmToolchain(17)` (zero Robolectric or Android CI disruption).
   - Only `:desktopApp` uses `jvmToolchain(21)` and depends on `com.google.ai.edge.litertlm:litertlm-jvm:0.19.1`.
   - `LiteRtLmBackendEngineFactory`, `LiteRtLmClient`, `LiteRtLmEngineSpec`, `LiteRtLmSessionAdapter`, and `LiteRtLmStreamChunk` move to `:shared-jvm` (pure Kotlin/JVM, zero SDK imports). Each platform provides its thin `SdkLiteRtLmClient` binding (`:androidApp` binds `litertlm-android:0.19.1`; `:desktopApp` binds `litertlm-jvm:0.19.1`).

## 2. Interfaces, Data Models & Contracts

### 2.1 `:shared-jvm` Contracts (extracted from `:androidApp`)
- **Secret Stores**: `HfTokenStore`, `GitTokenStore`, `WebSearchTokenStore`, `ToolSecretStore` (interfaces + shared `SecretTokenValidator` enforcing non-blank, ASCII-only, no control chars, no internal whitespace).
- **Memory & Download**:
  - `DeviceMemoryMonitor` (`currentSnapshot(): DeviceMemorySnapshot`, `currentProcessMemoryMb(): Int`)
  - `ModelDownloadController` (`downloads: StateFlow<Map<String, DownloadProgressState>>`, `enqueueDownload(entry)`, `pauseDownload(modelId)`, `resumeDownload(modelId)`, `cancelDownload(modelId)`, `retryDownload(modelId)`)
  - `ModelFileTransfer` (`importModel(sourcePathOrUri, displayNameHint): Result<InstalledModelRecord>`, `exportModel(model, destinationPathOrUri): Result<Unit>`)
- **Workspace Resolution**:
  - `WorkspaceFileSystemResolver` interface (`resolve(workspace: WorkspaceRecord): Result<WorkspaceFileSystem>`) with Android impl (`AndroidWorkspaceFileSystemResolver`: SAF + Termux) and Desktop impl (`DesktopWorkspaceFileSystemResolver`: `JvmLocalWorkspaceFileSystem`).
- **LiteRT-LM Runtime Contracts**:
  - `LiteRtLmClient`, `LiteRtLmSessionAdapter`, `LiteRtLmEngineSpec`, `LiteRtLmBackendSpec`, `LiteRtLmStreamChunk`, `LiteRtLmBenchmarkSnapshot`, `LiteRtLmSdkException`, `LiteRtLmBackendEngineFactory`, `LiteRtLmInferenceEngine` (takes `LiteRtLmClient` + `DeviceMemoryMonitor` instead of `Context`).

### 2.2 `:composeApp` Platform UI Bridge
```kotlin
interface PlatformUiActions {
    fun copyToClipboard(label: String, text: String)
    fun openExternalUrl(url: String): Boolean
    fun pickModelImportFile(onSelected: (sourceRef: String, displayName: String?) -> Unit)
    fun pickModelExportDestination(suggestedFileName: String, onSelected: (destRef: String) -> Unit)
    fun pickWorkspaceDirectory(onSelected: (pathOrUri: String, displayName: String?) -> Unit)
    val supportsTermuxSetup: Boolean
}
```
- **Android**: Bridges `ActivityResultLauncher` (`OpenDocument`, `CreateDocument`, `OpenDocumentTree`), Android `ClipboardManager`, `Intent.ACTION_VIEW`, and `supportsTermuxSetup = true`.
- **Desktop**: Bridges AWT/Swing native file/directory pickers (`FileDialog` / `JFileChooser`), `Toolkit.getDefaultToolkit().systemClipboard`, `Desktop.getDesktop().browse(...)`, and `supportsTermuxSetup = false`.

### 2.3 `:desktopApp` Runtime Contracts
- **`WindowsDxcPreloader`**:
  - On Windows `x86_64`, checks `CINCHRT_DXC_DIR` (env or `-Dcinchrt.dxc.dir=...`), then `<appConfigDir>/native/windows-x64/`, then `<workingDir>/native/windows-x64/`.
  - If `dxil.dll` and `dxcompiler.dll` exist, calls `System.load(dxil)` then `System.load(dxcompiler)` idempotently before `Engine` construction and returns `DxcPreloadResult.Loaded(dir)`.
  - Otherwise returns `DxcPreloadResult.NotFound` (non-fatal; `BackendResolver` automatically falls back from `GPU` to `CPU` if Dawn fails to create a D3D12 device).
- **`DesktopEncryptedSecretStore`**:
  - Stores encrypted JSON key-value blobs in `<appConfigDir>/secrets/<namespace>.enc` using `AES/GCM/NoPadding` (256-bit key, random 12-byte IV per write, atomic temp-file + move via `AtomicJsonStore` pattern).
  - Master key persisted in `<appConfigDir>/secrets/.master.key` with owner-only permissions (`PosixFilePermissions` `rw-------` on Unix; restricted user-only ACL on Windows).
- **`ProcessBuilderCommandExecutor`**:
  - Implements `CommandExecutor` directly via `ProcessBuilder` with `directory(confinedDir)`.
  - Supports cancellation via `invokeOnCancellation { process.descendants().forEach { it.destroyForcibly() }; process.destroyForcibly() }`, timeout enforcement, merged/separate stdout+stderr bounded buffers, and `secretRedactor`.

### 2.4 Project `AGENTS.md` Compressed Index (Post-Merge Update)
- `litertlm-jvm:0.19.1|classfile v65 (JDK 21)|Isolate in :desktopApp with jvmToolchain(21); keep :shared/:androidApp on JDK 17`
- `litertlm-jvm Windows GPU|Dawn D3D12 EnsureDXCLibraries|Preload dxil.dll + dxcompiler.dll via System.load() before Engine(); PATH alone fails with Win32 Error 87`
- `Gemma 4 CPU KV cache|EngineConfig(maxNumTokens)|maxNumTokens=512 fails DYNAMIC_UPDATE_SLICE on CPU; use >=4096 (default 16384)`

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

Every task in a wave owns disjoint paths so builders can execute safely in parallel:

| Wave | Task ID | Title | Owned Paths | Depends On |
| :--- | :--- | :--- | :--- | :--- |
| 1 | `T-01` | Gradle module wiring & version catalog (`:shared-jvm`, `:composeApp`, `:desktopApp`, Compose Multiplatform plugin, `litertlm-jvm`) | `settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml`, `shared-jvm/build.gradle.kts`, `composeApp/build.gradle.kts`, `desktopApp/build.gradle.kts` | — |
| 2 | `T-02` | Extract pure-JVM services, repos, OkHttp clients & runtime contracts into `:shared-jvm` + unit tests | `shared-jvm/src/**` | `T-01` |
| 2 | `T-03` | Implement Desktop platform services (`DesktopLiteRtLmClient`, `WindowsDxcPreloader`, `ProcessBuilderCommandExecutor`, `ProcessBuilderStdioMcpTransport`, `DesktopEncryptedSecretStore`, `DesktopModelDownloadManager`, `DesktopModelFileTransfer`, `DesktopDeviceMemoryMonitor`) + unit tests | `desktopApp/src/main/kotlin/com/cinchrt/desktop/runtime/**`, `desktopApp/src/main/kotlin/com/cinchrt/desktop/execution/**`, `desktopApp/src/main/kotlin/com/cinchrt/desktop/storage/**`, `desktopApp/src/main/kotlin/com/cinchrt/desktop/models/**`, `desktopApp/src/main/kotlin/com/cinchrt/desktop/web/**`, `desktopApp/src/test/kotlin/com/cinchrt/desktop/**` | `T-01` (interfaces stabilized in `T-02` if needed — serialize after `T-02` or split `T-02a` contracts in Wave 1 if run in parallel) |
| 3 | `T-04` | Migrate 20 UI screens, components & 5 ViewModels into `:composeApp` with `PlatformUiActions` bridge | `composeApp/src/**` | `T-02` |
| 4 | `T-05` | Rewire `:androidApp` as thin Android shell over `:shared-jvm` + `:composeApp` and update Android imports/tests | `androidApp/**` | `T-02`, `T-04` |
| 4 | `T-06` | Wire `DesktopAppContainer`, `DesktopPlatformUiActions`, Compose Desktop `Main.kt` `Window`, and Desktop Compose UI tests | `desktopApp/src/main/kotlin/com/cinchrt/desktop/Main.kt`, `desktopApp/src/main/kotlin/com/cinchrt/desktop/DesktopAppContainer.kt`, `desktopApp/src/main/kotlin/com/cinchrt/desktop/DesktopPlatformUiActions.kt`, `desktopApp/src/test/kotlin/com/cinchrt/desktop/ui/**` | `T-03`, `T-04` |

*(Note: Because `T-03` implements interfaces defined in `T-02`, the orchestrator will schedule `T-02` before `T-03` & `T-04` so `T-03` and `T-04` run cleanly in parallel in Wave 2, followed by `T-05` and `T-06` in parallel in Wave 3.)*

## 4. Verification & Test Strategy

- **Shared & Android verification (JDK 17, offline-capable once synced)**:
  ```powershell
  .\gradlew.bat :shared:jvmTest :shared-jvm:test :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon
  ```
- **Compose Multiplatform & Desktop verification (JDK 21 toolchain for `:desktopApp`)**:
  ```powershell
  .\gradlew.bat :composeApp:testDebugUnitTest :desktopApp:test :desktopApp:compileKotlin "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon
  ```
- **AC Traceability**:
  - `AC-1` → Gradle project structure & toolchain verification (`settings.gradle.kts`, `:shared:jvmTest`, `:desktopApp:compileKotlin`)
  - `AC-2` → `:androidApp:testDebugUnitTest`, `:androidApp:lintDebug`, `:androidApp:assembleDebug`
  - `AC-3` → `:shared-jvm:test`
  - `AC-4` → `:desktopApp:test` Desktop Compose UI test suite rendering `CinchRtApp` across all 4 tabs + `ToolsManagementModal`
  - `AC-5` → `DesktopLiteRtLmClientTest`, `WindowsDxcPreloaderTest`, `LiteRtLmBackendEngineFactoryTest`
  - `AC-6` → `ProcessBuilderCommandExecutorTest`, `ProcessBuilderStdioMcpTransportTest`
  - `AC-7` → `DesktopModelDownloadManagerTest`, `DesktopModelFileTransferTest`, `DesktopWorkspaceFileSystemResolverTest`
  - `AC-8` → `DesktopEncryptedSecretStoreTest`
  - `AC-9` → `DesktopAppContainerTest` + `:desktopApp:compileKotlin`

## 5. Risks & Rollback Plan

- **Risk 1 — Compose Multiplatform Adaptive & Lifecycle version alignment with AGP 9.0.1 / Kotlin 2.3.10**:
  - *Mitigation*: Verify exact JetBrains Compose Multiplatform + `material3-adaptive` + `lifecycle-viewmodel-compose` Maven coordinates in Wave 1 (`T-01`) before moving UI files; keep `:androidApp` Robolectric tests running at every step.
- **Risk 2 — `litertlm-jvm:0.19.1` transitive `kotlin-reflect:2.4.0` / `kotlinx-coroutines-core-jvm:1.11.0`**:
  - *Mitigation*: Isolate `litertlm-jvm` strictly inside `:desktopApp` (already verified compiling cleanly with Kotlin `2.3.10` in the `litertlm-smoke` test).
- **Risk 3 — Windows process-tree cleanup & shell quoting differences vs POSIX**:
  - *Mitigation*: Explicitly test timeout, cancellation, and secret redaction in `ProcessBuilderCommandExecutorTest` on Windows (`cmd.exe` / PowerShell) as well as POSIX paths.
- **Rollback Plan**: Execute all work on a dedicated feature branch (`feat/spec-008-desktop-kmp`); if Compose Multiplatform migration hits an upstream blocker in Wave 1/2, `:androidApp` on `main` remains untouched and revertible cleanly via `git checkout main`.
