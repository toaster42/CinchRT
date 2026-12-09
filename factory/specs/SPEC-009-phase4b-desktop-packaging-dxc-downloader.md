# SPEC-009: Phase 4B — Desktop Packaging, On-Demand Windows DXC GPU Setup & Desktop UI Polish

- **Status**: `shipped`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Owner / Requester**: User
- **Created**: `2026-12-08`
- **Linked Technical Spec**: [SPEC-009-phase4b-desktop-packaging-dxc-downloader-tech-spec.md](factory/specs/SPEC-009-phase4b-desktop-packaging-dxc-downloader-tech-spec.md)

## 1. Problem Statement

`SPEC-008` delivered a clean 5-module KMP split (`:shared`, `:jvm-services`, `:composeApp`, `:androidApp`, `:desktopApp`) and a verified runnable Desktop app on JDK 21 with `litertlm-jvm:0.19.1`. However, three gaps remain before Desktop builds can be distributed cleanly to end users:

1. **No Desktop Distributions or CI Pipeline**: `:desktopApp` currently only supports `./gradlew :desktopApp:run`; there is no `jpackage` / `nativeDistributions` configuration (`.msi`, `.dmg`, `.deb`, or portable app-image `.zip`), no per-OS trimming of `litertlm-jvm`'s 4-platform fat JAR (`~385 MB` uncompressed), and no GitHub Actions desktop release workflow.
2. **Manual Windows GPU (`dxcompiler.dll` + `dxil.dll`) Setup**: Windows GPU acceleration via LiteRT-LM's Dawn D3D12 backend requires `dxil.dll` and `dxcompiler.dll`, where `dxil.dll` is a closed-source Microsoft redistributable (`LICENSE-MS.txt`). Rather than redistributing proprietary Microsoft binaries inside CinchRT's repository or installers, Windows users need a safe, opt-in, one-click in-app downloader that fetches the pinned official Microsoft DirectX Shader Compiler archive, verifies its SHA-256, extracts only the required DLLs and license notices into `<appConfigDir>/native/windows-x64/`, and preloads them immediately.
3. **Minor Android-Origin UI Labels on Desktop**: During live Desktop E2E visual verification, the Models screen displayed `Local SAF Import` and the Workspace screen displayed `TERMUX_POSIX` backing labels on Desktop.

## 2. Target Users & Context

- **Primary Users**: Developers installing and running CinchRT Desktop on **Windows x64**, **macOS Apple Silicon (`aarch64`)**, and **Linux (`x86_64` / `aarch64`)**, plus existing Android users (zero Android regressions).
- **Platform & Legal Constraints**:
  - **No bundled Microsoft `dxil.dll` in repo or installers**: Users explicitly opt in to download official Microsoft DXC binaries directly from GitHub (`microsoft/DirectXShaderCompiler`), verified against a pinned SHA-256 checksum, with clear attribution to `LICENSE-MS.txt` and `LICENSE-LLVM.txt`.
  - **Local & CI Packaging Verification**: Local Windows machines without WiX Toolset must still be able to build and verify a complete self-contained portable app-image (`.zip`) via JDK 21 `jpackage` (`createDistributable`), while native installers (`Msi`, `Dmg`, `Deb`) build on runners with native tooling (including GitHub Actions `windows-latest`, `macos-latest`, `ubuntu-latest`).
  - **Per-Module Toolchains Preserved**: `:shared`, `:jvm-services`, `:composeApp`, and `:androidApp` remain on JDK 17; `:desktopApp` stays on JDK 21.

## 3. Scope

### In Scope
1. **On-Demand Windows DXC Downloader (`:jvm-services` interface + `:desktopApp` implementation + `:composeApp` UI)**:
   - Shared `DesktopGpuSupportController` (or `GpuAcceleratorSetupController`) interface in `:jvm-services` exposing a `StateFlow<GpuAcceleratorSetupState>` (`NotApplicable`, `Missing`, `Downloading(bytesDownloaded, totalBytes)`, `Verifying`, `Extracting`, `Ready(directory)`, `Error(message)`), `startDownload()`, `cancelDownload()`, and `refreshStatus()`.
   - `WindowsDxcDownloader` in `:desktopApp` fetching the pinned official Microsoft DirectX Shader Compiler release (`v1.10.2611` — `https://github.com/microsoft/DirectXShaderCompiler/releases/download/v1.10.2611/dxc_2026_11_26.zip`, `32,522,444` bytes, SHA-256 `c3a3a2ae487b80907671eb2b141749a875fe316f50de228d1bf20eb96374f113`) via OkHttp with progress streaming, cooperative cancellation, strict HTTPS/host allowlist enforcement (`github.com` + `objects.githubusercontent.com` / `release-assets.githubusercontent.com`), SHA-256 digest verification, zip-slip-safe extraction of **only** `bin/x64/dxil.dll`, `bin/x64/dxcompiler.dll`, `LICENSE-MS.txt`, and `LICENSE-LLVM.txt`, atomic staging into `<appConfigDir>/native/windows-x64/`, and immediate `WindowsDxcPreloader.preloadIfNeeded()` activation.
   - Non-blocking Desktop GPU setup card/banner in `:composeApp` (shown only when `GpuAcceleratorSetupState` is not `NotApplicable`, e.g. on Windows x64) on the `Chat` and `Models` screens: displays status (`Windows GPU Ready` / `Enable Windows GPU (Download DXC ~31 MB)`), progress bar + Cancel during download, retry on error, and a brief notice that binaries are downloaded from Microsoft (`LICENSE-MS.txt` / `LICENSE-LLVM.txt`).
   - Android binds a no-op `NotApplicable` controller so Android UI is completely unchanged.
2. **Desktop Native Packaging & Per-OS `litertlm-jvm` Fat-JAR Trimming (`:desktopApp`)**:
   - Configure `compose.desktop.application.nativeDistributions` in `desktopApp/build.gradle.kts` with `packageName = "CinchRT"`, `packageVersion`, explicit `jlink` `modules(...)` (`java.instrument`, `java.management`, `java.naming`, `java.net.http`, `java.sql`, `jdk.crypto.ec`, `jdk.unsupported`), and `targetFormats(TargetFormat.Msi, TargetFormat.Dmg, TargetFormat.Deb)` with clean Windows/macOS/Linux metadata.
   - Add a deterministic Gradle packaging task (`trimLiteRtLmJarForCurrentOs` / distribution classpath wiring) that strips the 3 non-target OS/arch directories under `com/google/ai/edge/litertlm/jni/` from `litertlm-jvm` for packaged distributions (retaining only the current target OS/arch binary, saving `~330 MB` uncompressed per distribution) without breaking `:desktopApp:test` or `:desktopApp:run`.
   - Add a `packagePortableZip` Gradle task wrapping `:desktopApp:createDistributable` to produce a self-contained `cinchrt-<version>-<os>-<arch>-portable.zip` + `.sha256` file (verifiable locally on Windows with JDK 21 `jpackage` even without WiX Toolset).
3. **GitHub Actions Desktop Release Workflow (`.github/workflows/release-desktop.yml`)**:
   - Matrix workflow across `windows-latest` (Windows x64: `.msi` + portable `.zip`), `macos-latest` (macOS arm64: `.dmg`), and `ubuntu-latest` (Linux x64: `.deb` + portable `.tar.gz`/`.zip`) on JDK 21.
   - Runs `:shared:jvmTest`, `:jvm-services:test`, `:composeApp:desktopTest`, and `:desktopApp:test` before packaging, computes `.sha256` checksums, uploads workflow artifacts, and attaches release assets when triggered by a GitHub Release or `workflow_dispatch` with `release_tag`.
4. **Desktop UI Copy Polish (`:composeApp`)**:
   - Use `PlatformUiActions` (e.g., `supportsTermuxSetup` / platform display labels) so Desktop shows **`Local File Import`** instead of `Local SAF Import` on installed imported models and **`Local Folder`** instead of `TERMUX_POSIX` in Workspace labels/badges, while Android keeps its existing `Local SAF Import` / `TERMUX_POSIX` / `ANDROID_SAF` labels unchanged.

### Non-Goals (Explicitly Out of Scope)
- **Code Signing & Notarization Certificates** (Windows Authenticode EV cert, Apple Developer ID notarization): Deferred until signing secrets are provisioned; CI produces unsigned installers clearly labeled as unsigned/testing releases (matching `release-debug-apk.yml`).
- **Auto-Updater Mechanism**: Out of scope for Phase 4B.
- **Bundling `dxil.dll` or `dxcompiler.dll` inside Git or Installers**: Explicitly excluded to keep CinchRT free of proprietary Microsoft binary redistribution.
- **Web (WasmJS) Target**: Explicitly out of scope.

## 4. Functional Requirements & User Stories

1. As a **Windows desktop user**, I want a one-click **"Enable Windows GPU (Download DXC ~31 MB)"** option when DXC DLLs aren't present so I can unlock D3D12 GPU acceleration without manually hunting for Microsoft DLLs.
2. As a **security-conscious desktop user**, I want the DXC download to enforce HTTPS on official Microsoft/GitHub hosts, verify the pinned SHA-256 checksum, guard against zip-slip extraction, and let me cancel cleanly so no untrusted or partial files are ever loaded.
3. As a **desktop user**, I want to install or unpack CinchRT on Windows, macOS, or Linux as a self-contained app bundle without installing JDK 21 manually—and without paying ~330 MB of bloat for other operating systems' native libraries.
4. As a **desktop user**, I want the Models and Workspace screens to use desktop-appropriate labels (`Local File Import`, `Local Folder`) instead of Android-specific `SAF` / `TERMUX_POSIX` terminology.
5. As a **maintainer**, I want a GitHub Actions workflow that tests and packages Windows, macOS, and Linux desktop builds with SHA-256 checksums on release.

## 5. Acceptance Criteria (Testable)

Every criterion maps to automated unit/UI tests or deterministic Gradle/packaging verification checks during QA:

- **AC-1 (Pinned DXC Downloader Security & Integrity)**: `WindowsDxcDownloader` downloads the pinned DXC archive over HTTPS (enforcing host allowlist), verifies the exact SHA-256 digest (rejecting hash mismatch without writing to the target dir), enforces zip-slip path confinement, extracts **only** `dxil.dll`, `dxcompiler.dll`, `LICENSE-MS.txt`, and `LICENSE-LLVM.txt` atomically into `<appConfigDir>/native/windows-x64/`, supports cooperative cancellation without leaving partial `.tmp` files, and invokes `WindowsDxcPreloader.preloadIfNeeded()` upon completion—verified against `MockWebServer` in `:desktopApp:test`.
- **AC-2 (On-Demand DXC UI Flow & Android Non-Regression)**: `:composeApp` renders the Windows GPU DXC setup banner/button when `GpuAcceleratorSetupState` is `Missing` / `Downloading` / `Error` / `Ready`, triggers `startDownload()` / `cancelDownload()`, and hides the banner completely when state is `NotApplicable` (Android & non-Windows Desktop)—verified by Desktop Compose UI tests and Android Robolectric UI tests.
- **AC-3 (Desktop UI Copy Polish)**: On Desktop (`!platformUiActions.supportsTermuxSetup`), imported models display `Local File Import` (not `Local SAF Import`) and local workspaces display `Local Folder` (not `TERMUX_POSIX`); on Android (`supportsTermuxSetup == true`), existing Android labels and all 49 Android test suites remain green.
- **AC-4 (Per-OS `litertlm-jvm` Native-Lib Trimming)**: The `:desktopApp` packaging task strips the 3 non-target OS directories under `com/google/ai/edge/litertlm/jni/` from the packaged `litertlm-jvm` JAR while retaining the current OS/arch binary (`windows-x86_64/litertlm_jni.dll` on Windows), verified deterministically by inspecting the packaged JAR inside the generated distributable.
- **AC-5 (Local Self-Contained Portable Distribution Build)**: `./gradlew :desktopApp:packagePortableZip` (wrapping `:desktopApp:createDistributable` with explicit `jlink` modules) succeeds on Windows JDK 21 without WiX, producing a self-contained portable `.zip` + `.sha256` containing `CinchRT.exe`, bundled JRE runtime, and trimmed `litertlm-jvm` JAR.
- **AC-6 (GitHub Actions Desktop Release Workflow)**: `.github/workflows/release-desktop.yml` is valid YAML defining matrix builds for `windows-latest` (`packageMsi` + `packagePortableZip`), `macos-latest` (`packageDmg`), and `ubuntu-latest` (`packageDeb` + `packagePortableZip`) on JDK 21 with test gates and `.sha256` release asset attachment.
- **AC-7 (Zero Regression Across All 5 Modules)**: Full 5-module suite (`:shared:jvmTest`, `:jvm-services:test`, `:composeApp:desktopTest`, `:desktopApp:test`, `:androidApp:testDebugUnitTest`, `:androidApp:lintDebug`, `:androidApp:assembleDebug`) passes with 0 failures.

## 6. Security, Privacy & Operational Requirements

- **Supply-Chain Integrity for DXC**: `WindowsDxcDownloader` must hardcode the pinned release URL and expected SHA-256 (`c3a3a2ae487b80907671eb2b141749a875fe316f50de228d1bf20eb96374f113`), restrict redirects to HTTPS on `github.com` / `objects.githubusercontent.com` / `release-assets.githubusercontent.com` (never forwarding auth headers), enforce a hard max download size (`<= 64 MiB`) and max extracted entry size, reject `..` / absolute paths (zip-slip), and atomically swap files only after full SHA-256 verification.
- **License Transparency**: Extracted `LICENSE-MS.txt` and `LICENSE-LLVM.txt` are stored alongside `dxil.dll` and `dxcompiler.dll` in `<appConfigDir>/native/windows-x64/`, and the UI notes that the DXC components are fetched directly from Microsoft under Microsoft's DirectX license terms.
- **No Proprietary Binaries in Git**: `.gitignore` and git diff checks must confirm no `.dll`, `.so`, `.dylib`, or `dxc*.zip` binaries are committed to the repository.

## 7. Open Questions & Decisions

- [x] **Distribution Formats**: Resolved — Support both portable app-image (`.zip` via `createDistributable`, locally verifiable on Windows without WiX) and native OS installers (`Msi`, `Dmg`, `Deb`) in Gradle + GitHub Actions CI.
- [x] **Per-OS `litertlm-jvm` Trimming**: Resolved — Strip the 3 non-target OS native libraries from `litertlm-jvm` during desktop packaging (`~330 MB` savings per bundle).
- [x] **UI Scope**: Resolved — Include both the on-demand Windows DXC Downloader UI (`Chat` & `Models` screens) and the two Desktop copy tweaks (`Local File Import`, `Local Folder`).

## 8. Gate 1 Approval

- **Approved By**: `user`
- **Approved At**: `2026-12-09T01:27:28Z`
- **Run ID**: `RUN-20261209-001`