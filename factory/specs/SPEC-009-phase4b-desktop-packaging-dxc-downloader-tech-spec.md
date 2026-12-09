# Technical Spec: SPEC-009 — Phase 4B Desktop Packaging, On-Demand Windows DXC GPU Setup & Desktop UI Polish

- **Linked PRD**: [SPEC-009-phase4b-desktop-packaging-dxc-downloader.md](factory/specs/SPEC-009-phase4b-desktop-packaging-dxc-downloader.md)
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Stack Profile**: Kotlin Multiplatform (`2.3.10`), Gradle (`9.3.1`), JetBrains Compose Multiplatform (`1.10.3`), JDK 17 (`:shared`, `:jvm-services`, `:composeApp`, `:androidApp`), JDK 21 (`:desktopApp`, `jpackage`), OkHttp (`4.12.0`), `litertlm-jvm:0.19.1`.

## 1. Architecture Overview

```mermaid
flowchart LR
    subgraph UI[":composeApp (Shared UI)"]
        MS["ModelsScreen / ChatScreen\n(DesktopGpuSetupBanner)"]
        WS["WorkspaceScreen\n(Desktop label polish)"]
    end

    subgraph Contracts[":jvm-services"]
        CTRL["GpuAcceleratorSetupController\n+ GpuAcceleratorSetupState"]
    end

    subgraph Desktop[":desktopApp (JDK 21)"]
        DL["WindowsDxcDownloader\n(OkHttp HTTPS + SHA-256\n+ zip-slip guard)"]
        PRE["WindowsDxcPreloader\n(System.load dxil + dxcompiler)"]
        PKG["Gradle nativeDistributions\n+ trimLiteRtLmJarForCurrentOs\n+ packagePortableZip"]
    end

    subgraph CI[".github/workflows"]
        WF["release-desktop.yml\n(Win MSI+ZIP / macOS DMG / Linux DEB+ZIP)"]
    end

    MS --> CTRL
    CTRL -.->|Android: NotApplicable| UI
    CTRL --> DL
    DL -->|extracts to appConfigDir/native/windows-x64| PRE
    PKG --> WF
```

## 2. Interfaces, Data Models & Contracts

### 2.1 `:jvm-services` — `GpuAcceleratorSetupController`
```kotlin
sealed interface GpuAcceleratorSetupState {
    data object NotApplicable : GpuAcceleratorSetupState
    data class Missing(val estimatedDownloadMb: Int = 31) : GpuAcceleratorSetupState
    data class Downloading(val bytesDownloaded: Long, val totalBytes: Long?) : GpuAcceleratorSetupState
    data object Verifying : GpuAcceleratorSetupState
    data object Extracting : GpuAcceleratorSetupState
    data class Ready(val directoryPath: String) : GpuAcceleratorSetupState
    data class Error(val message: String) : GpuAcceleratorSetupState
}

interface GpuAcceleratorSetupController {
    val state: StateFlow<GpuAcceleratorSetupState>
    fun refreshStatus()
    fun startDownload()
    fun cancelDownload()
}

object NoOpGpuAcceleratorSetupController : GpuAcceleratorSetupController {
    override val state: StateFlow<GpuAcceleratorSetupState> =
        MutableStateFlow(GpuAcceleratorSetupState.NotApplicable)
    override fun refreshStatus() = Unit
    override fun startDownload() = Unit
    override fun cancelDownload() = Unit
}
```

### 2.2 `:desktopApp` — `WindowsDxcDownloader`
- **Pinned Release Config** (overridable via constructor for `MockWebServer` tests):
  - `url`: `"https://github.com/microsoft/DirectXShaderCompiler/releases/download/v1.10.2611/dxc_2026_11_26.zip"`
  - `expectedSha256`: `"c3a3a2ae487b80907671eb2b141749a875fe316f50de228d1bf20eb96374f113"`
  - `allowedHosts`: `setOf("github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")`
  - `maxDownloadBytes`: `64L * 1024L * 1024L`
  - `targetDir`: `File(appConfigDir, "native/windows-x64")`
- **Extraction Allowlist**: Strictly matches zip entry suffixes:
  - `bin/x64/dxil.dll` → `dxil.dll`
  - `bin/x64/dxcompiler.dll` → `dxcompiler.dll`
  - `LICENSE-MS.txt` → `LICENSE-MS.txt`
  - `LICENSE-LLVM.txt` → `LICENSE-LLVM.txt`
  - Rejects any entry containing `..`, leading `/` or `\`, or drive prefixes; enforces per-entry byte cap (`<= 48 MiB`).
- **Atomic Commit & Activation**:
  - Downloads to `<targetDir>/.dxc-download.zip.tmp`, computes streaming SHA-256, rejects & deletes on mismatch.
  - Extracts into `<targetDir>/.staging-<uuid>/`, moves the 4 files into `<targetDir>/` (`StandardCopyOption.REPLACE_EXISTING`), deletes temp/staging dirs in `finally`.
  - Calls `dxcPreloader.preloadIfNeeded()` and transitions state to `Ready(targetDir.absolutePath)` (or `Error(...)` if preload fails).

### 2.3 `:desktopApp` — Packaging & Per-OS `litertlm-jvm` Trimming (`desktopApp/build.gradle.kts`)
- **Native-Lib Trimming**:
  - Detect current target JNI folder (`windows-x86_64`, `darwin-aarch64`, `linux-x86_64`, `linux-aarch64`) from `os.name` + `os.arch`.
  - Provide a Gradle task (`prepareTrimmedLiteRtLmJar` or `Jar` transform applied to the `createDistributable` / `package*` classpath configuration, or post-`createDistributable` task replacing `app/litertlm-jvm-*.jar` inside the app-image before `packagePortableZip` / installer packaging) that copies all entries except `com/google/ai/edge/litertlm/jni/<other-os>/**`.
  - *Important*: Verify how Compose Desktop's `AbstractJPackageTask` (`createDistributable`, `packageMsi`, `packageDmg`, `packageDeb`) resolves its `appResources` / `files` input (`fromFiles`) so the trimmed JAR is used directly as input to `jpackage` (benefiting BOTH `createDistributable`/`packagePortableZip` AND `packageMsi`/`packageDmg`/`packageDeb`!).
- **Explicit `jlink` Modules**:
  ```kotlin
  modules(
      "java.instrument",
      "java.management",
      "java.naming",
      "java.net.http",
      "java.sql",
      "jdk.crypto.ec",
      "jdk.unsupported",
  )
  ```
- **Portable Archive Task (`packagePortableZip`)**:
  - Depends on `createDistributable`.
  - Zips `build/compose/binaries/main/app/CinchRT` into `build/distributions/cinchrt-<version>-<os>-<arch>-portable.zip` and writes `cinchrt-<version>-<os>-<arch>-portable.zip.sha256`.

### 2.4 `:composeApp` — UI Polish & DXC Banner
- Add `val gpuAcceleratorSetupController: GpuAcceleratorSetupController = NoOpGpuAcceleratorSetupController` to `ModelsViewModel` and `ChatViewModel` (defaulting to `NoOpGpuAcceleratorSetupController` so existing Android/test constructors remain source-compatible!).
- Create reusable `GpuAcceleratorSetupBanner` composable (`testTag("gpu_dxc_setup_banner")`, `testTag("gpu_dxc_download_button")`, `testTag("gpu_dxc_cancel_button")`) rendered in `ModelsScreen` and `ChatScreen` when state is not `NotApplicable`.
- Update `ModelsScreen` (`Local File Import` when `!platformUiActions.supportsTermuxSetup`, else `Local SAF Import`) and `WorkspaceScreen` (`Local Folder` when `!platformUiActions.supportsTermuxSetup`, else backing name `TERMUX_POSIX` / `ANDROID_SAF`).

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

| Wave | Task ID | Title | Owned Paths | Depends On |
| :--- | :--- | :--- | :--- | :--- |
| 1 | `T-01` | Add `GpuAcceleratorSetupController` & `GpuAcceleratorSetupState` contracts in `:jvm-services` + unit tests | `jvm-services/src/main/kotlin/com/cinchrt/app/runtime/GpuAcceleratorSetupController.kt`, `jvm-services/src/test/kotlin/com/cinchrt/app/runtime/GpuAcceleratorSetupControllerTest.kt` | — |
| 2 | `T-02` | Implement `WindowsDxcDownloader` + `DesktopGpuAcceleratorSetupController` + `DesktopAppContainer` wiring + `MockWebServer` unit tests | `desktopApp/src/main/kotlin/com/cinchrt/desktop/runtime/WindowsDxcDownloader.kt`, `desktopApp/src/main/kotlin/com/cinchrt/desktop/DesktopAppContainer.kt`, `desktopApp/src/test/kotlin/com/cinchrt/desktop/runtime/WindowsDxcDownloaderTest.kt`, `desktopApp/src/test/kotlin/com/cinchrt/desktop/DesktopAppContainerTest.kt` | `T-01` |
| 2 | `T-03` | Add `GpuAcceleratorSetupBanner` UI + wire into `ModelsViewModel`/`ModelsScreen` & `ChatViewModel`/`ChatScreen` + Desktop copy polish in `ModelsScreen`/`WorkspaceScreen` + UI tests | `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/components/GpuAcceleratorSetupBanner.kt`, `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/models/**`, `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/chat/**`, `composeApp/src/jvmAndAndroidMain/kotlin/com/cinchrt/app/ui/workspace/**`, `composeApp/src/desktopTest/kotlin/com/cinchrt/app/ui/**` | `T-01` |
| 2 | `T-04` | Configure `desktopApp` `nativeDistributions`, `trimLiteRtLmJarForCurrentOs`, `packagePortableZip` (+ `.sha256`), and `.github/workflows/release-desktop.yml` | `desktopApp/build.gradle.kts`, `.github/workflows/release-desktop.yml` | — |
| 3 | `T-05` | End-to-end packaging verification test (`packagePortableZip` + trimmed JAR inspection) and Desktop UI test covering DXC banner & polished labels | `desktopApp/src/test/kotlin/com/cinchrt/desktop/ui/DesktopAppUiTest.kt` | `T-02`, `T-03`, `T-04` |

## 4. Verification & Test Strategy

- **Full 5-module test, lint & Android APK check (offline-capable)**:
  ```powershell
  gradle.bat :shared:jvmTest --rerun :jvm-services:test --rerun :composeApp:desktopTest --rerun :desktopApp:test --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline
  ```
- **Local Windows Portable Packaging Verification (`AC-4`, `AC-5`)**:
  ```powershell
  gradle.bat :desktopApp:packagePortableZip "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline
  ```
  Verify:
  1. `desktopApp/build/distributions/cinchrt-*-windows-x64-portable.zip` and `.sha256` exist and hash matches.
  2. Inside the zip, `CinchRT/CinchRT.exe` and `CinchRT/runtime/` exist.
  3. Inside `CinchRT/app/litertlm-jvm-*.jar`, `com/google/ai/edge/litertlm/jni/windows-x86_64/litertlm_jni.dll` is present and `darwin-aarch64`, `linux-x86_64`, `linux-aarch64` are absent.
- **AC Traceability**:
  - `AC-1` → `WindowsDxcDownloaderTest` (happy path, SHA-256 mismatch, host allowlist rejection, zip-slip rejection, cancellation cleanup, preload invocation)
  - `AC-2` → `ComposeAppDesktopUiTest` + `DesktopAppUiTest` + Android Robolectric UI tests
  - `AC-3` → `DesktopAppUiTest` (`Local File Import`, `Local Folder`) + `:androidApp:testDebugUnitTest` (Android labels preserved)
  - `AC-4` & `AC-5` → `:desktopApp:packagePortableZip` + deterministic ZIP/JAR content inspection
  - `AC-6` → `.github/workflows/release-desktop.yml` YAML validation & matrix/checksum review
  - `AC-7` → Full 5-module suite passing with 0 failures

## 5. Risks & Rollback Plan

- **Risk 1 — Compose Desktop `jpackage` input-classpath wiring for trimmed `litertlm-jvm` JAR**:
  - *Mitigation*: Inspect `AbstractJPackageTask.files` / `prepareAppResources` in Compose Multiplatform `1.10.3` during `T-04` and verify the exact JAR inside `build/compose/binaries/main/app/CinchRT/app/`.
- **Risk 2 — Missing JDK modules in `jpackage` custom runtime image**:
  - *Mitigation*: Explicitly list `java.management`, `jdk.crypto.ec`, `java.net.http`, `java.sql`, `java.instrument`, `java.naming`, `jdk.unsupported` (matching `DesktopDeviceMemoryMonitor`, OkHttp TLS, and `DesktopEncryptedSecretVault`).
- **Rollback Plan**: All work lands on a dedicated feature branch (`feat/spec-009-desktop-packaging`) gated by Gate 2; `main` remains untouched until approved.
