# SPEC-008: Phase 4A — KMP Module Split & Runnable Desktop App MVP

- **Status**: `shipped`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Owner / Requester**: User
- **Created**: `2026-12-07`
- **Linked Technical Spec**: [SPEC-008-phase4a-desktop-kmp-module-split-tech-spec.md](factory/specs/SPEC-008-phase4a-desktop-kmp-module-split-tech-spec.md)

## 1. Problem Statement

CinchRT's core domain, agentic tool loop, streaming markdown parser, syntax highlighter, Git workflow service, MCP codecs, and benchmarking logic already live in pure Kotlin Multiplatform (`:shared`, 54 files with zero platform imports), and `shared/src/jvmMain` already provides `JvmLocalWorkspaceFileSystem`. However, all 20 Compose UI/ViewModel files and all 38 networking, storage, and runtime service files currently live inside the Android-only `:androidApp` module. As a result, developers cannot run CinchRT on Windows, macOS, or Linux desktops—even though Google's `com.google.ai.edge.litertlm:litertlm-jvm:0.19.1` SDK provides the exact same Kotlin API and `.litertlm` model support on Desktop JVM (verified via smoke test on Windows 11 with both `Backend.CPU` and `Backend.GPU` via preloaded DXC DLLs).

Phase 4A splits the codebase cleanly into reusable KMP/JVM modules (`:shared`, `:shared-jvm`, `:composeApp`) with a thin `:androidApp` shell (zero Android regressions) and ships a runnable `:desktopApp` MVP for Windows, macOS, and Linux.

## 2. Target Users & Context

- **Primary Users**: Developers running CinchRT locally on desktop workstations (Windows x64, macOS Apple Silicon, Linux x64/arm64) as well as existing Android phone/foldable users (`Pixel Fold`, etc.).
- **Platform & Toolchain Constraints**:
  - **Per-module Gradle JVM Toolchains**: Keep `:shared` and `:androidApp` compiling and running unit/Robolectric tests on **JDK 17** (preserving all existing Robolectric `@Config(sdk = [34])`, AGP 9.0.1, and `AGENTS.md` invariants without churn). Configure `:desktopApp` (and desktop execution tasks) with **JDK 21** (`jvmToolchain(21)`) to satisfy `litertlm-jvm:0.19.1`'s Java 21 (classfile v65) bytecode requirement.
  - **Offline-first & Local-first**: Same `.litertlm` model catalog (`BundledModelCatalog`), same local-first agentic workspace/editor/MCP/web-tools architecture, zero cloud lock-in.
  - **Windows GPU (`dxcompiler.dll` + `dxil.dll`)**: Dawn's D3D12 WebGPU backend in `litertlm_jni.dll` requires `dxil.dll` and `dxcompiler.dll` to be preloaded via `System.load(...)` before `Engine` initialization when present, with automatic fallback to `Backend.CPU` via `BackendResolver`.

## 3. Scope

### In Scope
1. **Four-Module KMP Architecture (`settings.gradle.kts`)**:
   - `:shared` — unchanged pure KMP core (`commonMain`, `jvmMain`, `androidMain`).
   - `:shared-jvm` — new pure-JVM library module (JDK 17 bytecode, shared by `:composeApp`, `:androidApp`, and `:desktopApp`) housing the 16+ already-pure-JVM OkHttp clients, `AtomicJsonStore`, JSON repositories (`InstalledModelsRepository`, `BenchmarkHistoryStore`, `WorkspacesRepository`, `CommandHistoryStore`, `McpServersRepository`, `CustomToolsRepository`, `DynamicToolRegistryManager`), `ResumableDownloadEngine`, `HfAuthInterceptor`, `HostAllowlist`, `ModelFileUtils`, platform-agnostic service interfaces (`HfTokenStore`, `GitTokenStore`, `WebSearchTokenStore`, `ToolSecretStore`, `DeviceMemoryMonitor`, `ModelDownloadController`, `ModelFileTransfer`, `WorkspacePicker`), and the decoupled `LiteRtLmBackendEngineFactory` + `LiteRtLmClient` contracts.
   - `:composeApp` — new Compose Multiplatform module (`androidLibrary` + `jvm("desktop")`) housing all 20 UI screens, components, adaptive navigation (`CinchRtApp`), theme, and ViewModels (`ModelsViewModel`, `ChatViewModel`, `BenchmarkViewModel`, `WorkspaceViewModel`, `ToolsManagementViewModel`) wired through clean platform-action hooks (file/folder pickers, clipboard, external link opening).
   - `:androidApp` — thin Android application shell retaining `MainActivity`, Android `AppContainer`, `SdkLiteRtLmClient` (`litertlm-android:0.19.1`), `TermuxCommandBridge` / `TermuxStdioMcpTransport` / `TermuxCustomShellExecutor`, `SafWorkspaceFileSystem` / `SafModelImporter` / `SafModelExporter`, `Keystore*TokenStore`, `WorkManager` `ModelDownloadWorker`, `AndroidDeviceMemoryMonitor`, and `AndroidConnectivityProvider`—with all existing unit and Robolectric Compose UI tests green.
   - `:desktopApp` — new runnable JVM Desktop application module (JDK 21 toolchain) using JetBrains Compose Desktop (`Window`, desktop menu/window sizing) and Desktop platform services.
2. **Desktop Runtime & Inference (`:desktopApp`)**:
   - `DesktopLiteRtLmClient` backed by `com.google.ai.edge.litertlm:litertlm-jvm:0.19.1` reusing `LiteRtLmBackendEngineFactory` and `BackendResolver`.
   - Windows DXC preloader (`WindowsDxcPreloader`) that checks an app-managed native directory (`<appData>/native/windows-x64/` or configurable `CINCHRT_DXC_DIR` env/property) and preloads `dxil.dll` + `dxcompiler.dll` via `System.load(...)` before `Engine` init; if unavailable or if GPU init fails, falls back automatically to `Backend.CPU` with a clear status message in the UI.
   - `DesktopDeviceMemoryMonitor` (JVM `OperatingSystemMXBean` total/available physical RAM + process memory) and `DesktopConnectivityProvider`.
3. **Desktop Native Workspace, Shell, Git & MCP Execution (`:desktopApp`)**:
   - `ProcessBuilderCommandExecutor` implementing `CommandExecutor` directly on host OS (`cmd.exe`/`powershell` or POSIX `/bin/sh`, confined working directory, timeout enforcement, cooperative cancellation, output byte caps, and secret redaction)—replacing Android's Termux bridge for terminal commands, `GitWorkflowService`, `DesktopCustomShellExecutor`, and `ProcessBuilderStdioMcpTransport` (`stdio` MCP servers).
   - Native local directory workspaces backed directly by `JvmLocalWorkspaceFileSystem` (already in `:shared:jvmMain`) with desktop folder picker support.
4. **Desktop Model Downloads, Import/Export & Encrypted Secret Storage (`:desktopApp`)**:
   - `DesktopModelDownloadManager` running resumable coroutine downloads directly via shared `ResumableDownloadEngine` (progress, pause/resume, cancel, SHA-256 verification) without `WorkManager`.
   - `DesktopModelFileTransfer` for local file import/export of `.litertlm` models via desktop file dialog.
   - `DesktopEncryptedSecretStore` (AES-256-GCM authenticated encryption stored under the user's app-config directory with owner-only file permissions where supported) implementing `HfTokenStore`, `GitTokenStore`, `WebSearchTokenStore`, and `ToolSecretStore` behind the shared interfaces, with full secret redaction and control-character/whitespace input validation.

### Non-Goals (Explicitly Out of Scope)
- **Native OS Installers & CI Distribution (`jpackage` `.msi`/`.dmg`/`.deb`, per-OS native-lib stripping, GitHub Actions desktop release workflow)**: Deferred to a follow-up Phase 4B packaging spec (`SPEC-009`).
- **Web (WasmJS / JS) Target**: Explicitly out of scope for Phase 4A.
- **Native OS Keychain FFI (`java-keyring`, Windows Credential Manager, macOS Keychain, Linux Secret Service)**: Deferred; `DesktopEncryptedSecretStore` sits behind the same token-store interfaces so OS keychain can be swapped in cleanly later.
- **Secondary HTTP LLM Backends (Ollama / LM Studio / `llama-server`)**: Deferred to a future spec; `InferenceEngine` remains pluggable.
- **Upgrading `:androidApp` or `:shared` to JDK 21**: Explicitly out of scope to avoid Robolectric/CI churn.

## 4. Functional Requirements & User Stories

1. As a **desktop developer**, I want to run `./gradlew :desktopApp:run` on Windows, macOS, or Linux and interact with CinchRT's full 4-tab adaptive UI (`Models`, `Chat`, `Benchmark`, `Workspace` + Mini-IDE + `Tools` modal) so I can use CinchRT natively on my workstation.
2. As a **desktop developer**, I want to download, import, and run the bundled `.litertlm` models locally via `litertlm-jvm:0.19.1` (with automatic Windows DXC GPU preload when available and seamless fallback to CPU) so I get offline inference with thinking traces, tool calling, and benchmarks.
3. As a **desktop developer**, I want to open any local project folder as a workspace, edit files in the Mini-IDE, run shell/Git commands, and connect `stdio` or HTTP MCP servers via native OS processes so I don't need Android or Termux.
4. As a **desktop developer**, I want my Hugging Face, Git, Web Search, and custom-tool tokens encrypted at rest in my user config directory and redacted from logs/outputs so credentials are never stored in plaintext or leaked to the model.
5. As an **Android user/maintainer**, I want `:androidApp` to build, lint, and pass all existing unit and Robolectric Compose UI tests with zero functional regressions after the module split.

## 5. Acceptance Criteria (Testable)

Every criterion maps to automated tests or deterministic Gradle verification checks during QA:

- **AC-1 (Clean Module Split & Gradle Graph)**: `settings.gradle.kts` includes `:shared`, `:shared-jvm`, `:composeApp`, `:androidApp`, and `:desktopApp` with strict acyclic dependencies (`:shared` ← `:shared-jvm` ← `:composeApp` ← `:androidApp` / `:desktopApp`), `:shared` and `:androidApp` remain on JDK 17, and `:desktopApp` targets JDK 21.
- **AC-2 (Zero Android Regression)**: Existing `:shared:jvmTest`, `:androidApp:testDebugUnitTest`, `:androidApp:lintDebug`, and `:androidApp:assembleDebug` compile and pass with zero regressions after moving pure-JVM services to `:shared-jvm` and UI/ViewModels to `:composeApp`.
- **AC-3 (Shared JVM Service Verification)**: `:shared-jvm:test` passes unit tests covering `AtomicJsonStore`, repositories, `ResumableDownloadEngine`, `OkHttpMcpHttpTransport`, `OkHttpWebPageFetcher`, `OkHttpWebSearchProvider`, `DynamicToolRegistryManager`, and `LiteRtLmBackendEngineFactory` (using fake `LiteRtLmClient`).
- **AC-4 (Compose Multiplatform UI on Desktop)**: `:composeApp` renders `CinchRtApp` across all 4 destinations (`Models`, `Chat`, `Benchmark`, `Workspace`) plus `ToolsManagementModal` on JVM Desktop without Android framework dependencies, verified by automated desktop Compose UI tests (`:desktopApp:test` or `:composeApp:desktopTest`).
- **AC-5 (Desktop Inference & Windows DXC Preload / Fallback)**: `DesktopLiteRtLmClient` integrates `litertlm-jvm:0.19.1` into `LiteRtLmBackendEngineFactory`, `WindowsDxcPreloader` preloads `dxil.dll` and `dxcompiler.dll` when present (and skips cleanly when absent or non-Windows), and `BackendResolver` automatically falls back from `GPU` to `CPU` with recorded `FallbackAttempt` history—verified by unit tests on `:desktopApp:test`.
- **AC-6 (Desktop Native Command, Git & Stdio MCP Execution)**: `ProcessBuilderCommandExecutor` executes commands in a confined local workspace directory, enforces timeout and output-size limits, supports coroutine cancellation (destroying child processes), redacts secrets, and powers `GitWorkflowService`, `DesktopCustomShellExecutor`, and `ProcessBuilderStdioMcpTransport`—verified by JVM unit tests in `:desktopApp:test`.
- **AC-7 (Desktop Local Workspaces & Coroutine Model Downloads)**: `DesktopWorkspaceFileSystemResolver` resolves local directories via `JvmLocalWorkspaceFileSystem`, `DesktopModelDownloadManager` downloads/resumes/cancels/verifies models using `ResumableDownloadEngine` (tested against `MockWebServer`), and `DesktopModelFileTransfer` imports/exports `.litertlm` files safely—verified by `:desktopApp:test`.
- **AC-8 (Desktop Encrypted Secret Storage)**: `DesktopEncryptedSecretStore` encrypts tokens at rest using AES-256-GCM (verifying ciphertext on disk does not contain plaintext tokens), enforces the same control-character/non-ASCII/whitespace validation as Android Keystore stores, supports save/read/clear/redact, and handles missing/corrupt store files safely—verified by `:desktopApp:test`.
- **AC-9 (Runnable Desktop Entry Point)**: `:desktopApp:compileKotlin` and `:desktopApp:test` succeed on JDK 21, and `:desktopApp` wires a complete `DesktopAppContainer` launching `CinchRtApp` inside a Compose Desktop `Window` with clean shutdown (`appScope` cancellation and engine unload).

## 6. Security, Privacy & Operational Requirements

- **Secret Protection**: `DesktopEncryptedSecretStore` must never log or echo secret values in exceptions, must store keys/ciphertext with owner-only filesystem permissions (POSIX `0600` / Windows ACL restriction best-effort), and must plug into the shared `combinedRedactor` used across command history, Git output, custom tools, and MCP stdio.
- **Workspace & Process Confinement**: `ProcessBuilderCommandExecutor` must reject invalid/non-existent working directories, never leak environment secrets unless explicitly configured, enforce hard stdout/stderr byte caps, and forcefully terminate child process trees on timeout or coroutine cancellation.
- **SSRF & Network Safety**: Moving `OkHttpWebPageFetcher`, `OkHttpWebSearchProvider`, `OkHttpMcpHttpTransport`, and `HostAllowlist` into `:shared-jvm` must preserve all existing SSRF IP-pinning, HTTP/1.1 pinning, redirect pre-validation, and secret-redaction invariants in `AGENTS.md`.
- **Native Crash & Resource Hygiene**: Desktop `Window` close must deterministically unload any active `InferenceEngine` and cancel in-flight downloads/processes to avoid native off-heap leaks or orphaned child processes.

## 7. Open Questions & Decisions

- [x] **SPEC-008 Phasing**: Resolved — Phase 4A covers both the full KMP module split (`:shared-jvm`, `:composeApp`, thin `:androidApp`) and a runnable `:desktopApp` MVP (`litertlm-jvm:0.19.1`, `ProcessBuilder` shell/Git/MCP, local workspaces, coroutine downloads). `jpackage` installers and CI release workflows are deferred to Phase 4B.
- [x] **JDK Toolchain Strategy**: Resolved — Per-module Gradle toolchains: keep `:shared` and `:androidApp` on JDK 17 (zero Robolectric/CI churn) and set `:desktopApp` to JDK 21 for `litertlm-jvm:0.19.1`.
- [x] **Desktop Secret Storage**: Resolved — AES-256-GCM encrypted local store (`DesktopEncryptedSecretStore`) in the user config directory behind the shared token-store interfaces; native OS keychain deferred.
- [x] **Windows GPU (`dxcompiler.dll` + `dxil.dll`)**: Resolved — Auto-detect and preload `dxil.dll` + `dxcompiler.dll` from an app-managed native directory (or `CINCHRT_DXC_DIR`) before `Engine` init, with automatic `BackendResolver` fallback to `Backend.CPU` and clear UI status when absent or unavailable.

## 8. Gate 1 Approval

- **Approved By**: `user`
- **Approved At**: `2026-12-08T04:17:11Z`
- **Run ID**: `RUN-20261208-001`