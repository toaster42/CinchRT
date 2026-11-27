# SPEC-001: Phase 1 — LiteRT-LM Runtime, Model Manager & Adaptive Benchmark/Chat Harness

- **Status**: `shipped`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Owner / Requester**: User
- **Created**: `2026-11-26`
- **Linked Technical Spec**: [SPEC-001-phase1-litert-runtime-model-manager-tech-spec.md](factory/specs/SPEC-001-phase1-litert-runtime-model-manager-tech-spec.md)

## 1. Problem Statement

CinchRT aims to deliver an on-device, local-first agentic mobile coding harness powered by LiteRT. Before implementing repository/Termux bridges and multi-step agent loops (Phases 2–3), CinchRT needs a rock-solid foundational runtime layer: an Android application backed by a reusable Kotlin Multiplatform (KMP) core that can acquire, verify, and load local `.litertlm` models, execute accelerated inference across NPU, GPU, and CPU delegates with safe fallback behavior, and objectively benchmark both raw performance and structured tool-calling readiness on real hardware (targeting Google Pixel Fold and standard Android phones).

## 2. Target Users & Context

- **Primary Users**: Mobile-first developers and AI engineers evaluating and running quantized on-device coding LLMs on Android phones and foldables.
- **Initial Reference Device**: Google Pixel Fold (folded phone posture + unfolded dual-pane tablet posture), while remaining device-agnostic across modern Android hardware (6 GB–16+ GB RAM).
- **Platform & Toolchain Constraints**:
  - **Architecture**: Kotlin Multiplatform (`:shared` pure-Kotlin core targeting JVM + Android) + Native Android UI (`:androidApp` using Jetpack Compose & Material 3 Adaptive).
  - **Inference Runtime**: Google AI Edge LiteRT-LM Android SDK (`com.google.ai.edge.litertlm:litertlm-android`), primary bundle format `.litertlm`.
  - **Android Targets**: `minSdk = 26`, `compileSdk = 36`, `targetSdk = 36`, JDK 17.
  - **Offline-First**: Once a model bundle is downloaded or imported, chat and benchmarking must run 100% offline without cloud connectivity.

## 3. Scope

### In Scope
1. **KMP Project Foundation (`:shared` + `:androidApp`)**:
   - Gradle Kotlin DSL build with version catalog (`gradle/libs.versions.toml`), JVM-testable `:shared` KMP module, and `:androidApp` Compose application (`com.cinchrt.app`).
   - Pluggable `InferenceEngine` abstraction in `:shared` with both a production Android `LiteRtLmInferenceEngine` and a deterministic `FakeInferenceEngine` for automated JVM and UI testing.
2. **LiteRT-LM Hardware Runtime & Backend Policy**:
   - Support for `NPU`, `GPU`, and `CPU` delegates via LiteRT-LM `EngineConfig`.
   - **Chat Mode (`Auto` default)**: Attempts `NPU -> GPU -> CPU` in order, recording the active backend and structured fallback reason(s) in live telemetry.
   - **Benchmark Mode (Strict pinning)**: Pins the explicitly selected backend (`NPU`, `GPU`, or `CPU`) and reports a structured failure diagnostic if initialization fails, without silently downgrading.
3. **Device-Agnostic Model Manager**:
   - Curated built-in JSON catalog focused on mobile-viable **2B–9B coding models** as primary options, plus **Gemma 4 26B A4B** flagged as `EXPERIMENTAL_HIGH_RAM`.
   - Device RAM compatibility badges (`Recommended`, `Tight Fit`, `Experimental / High-RAM`) computed from device total/available memory vs. model estimated memory footprint.
   - **Resumable Downloads**: Background download manager (WorkManager + HTTP `Range` resume, pause/resume/cancel, progress reporting) with mandatory **SHA-256 integrity verification** before marking a model ready.
   - **Optional Gated Model Auth**: Optional Hugging Face Personal Access Token (PAT) stored encrypted via Android Keystore (AES-GCM), sent only as `Authorization: Bearer <token>` to allowlisted Hugging Face hosts, never persisted in plaintext or emitted to logs.
   - **Local Bundle Import**: Android Storage Access Framework (SAF) file picker to import user-supplied `.litertlm` bundles with file extension/header sanity checks, SHA-256 hashing, and local app-storage registration.
   - Storage management: display disk usage, delete downloaded/imported models, and clean up failed/partial downloads.
4. **Adaptive Chat & Structured Benchmark Harness (Phone + Foldable)**:
   - **Material 3 Adaptive Shell**: Single-pane navigation on compact screens (folded Pixel Fold / standard phone) and dual-pane adaptive layout (`ListDetailPaneScaffold` / navigation rail) on expanded screens (unfolded Pixel Fold / tablets).
   - **Streaming Chat Harness**: Model & backend selector, streaming token output, cancel/stop generation, configurable sampling parameters (temperature, top-K, max tokens), and per-turn live telemetry banner (active backend, fallback notice if any, TTFT, prefill tok/s, decode tok/s, peak memory).
   - **Performance Benchmark Runner**: Repeatable multi-prompt coding benchmark suite measuring TTFT (ms), prefill throughput (tok/s), decode throughput (tok/s), total latency (ms), peak memory (MB), and backend status across selectable backends (`CPU`, `GPU`, `NPU`).
   - **Dry-Run Coding & Tool-Call Conformance Probe**: Standardized prompt suite testing whether a model reliably emits valid, schema-conforming JSON tool calls (e.g., `read_file`, `apply_patch`, `run_command`) without executing anything on disk or shell—scoring parse validity, schema adherence, and argument accuracy for Phase 2/3 readiness.
   - **Persisted History & Export**: Persist benchmark and probe runs locally across app restarts, support side-by-side comparison of runs across models/backends, and export reports as versioned JSON via Android Share / SAF Save.

### Non-Goals (Explicitly Out of Scope)
- **Phase 2 Workspace & Execution**: Local project folder browsing, Git clone/commit/diff, Termux command execution bridge, and actual file read/write/patch tools.
- **Phase 3 Agentic UX & Extensibility**: Multi-step autonomous agent task loops, HITL approval gates, backing Mini-IDE code editor, MCP client, and user-defined custom tool execution.
- **Phase 4 Hybrid Cloud**: Remote/cloud LLM API fallbacks or external orchestrator hooks.
- **Full Hugging Face OAuth (PKCE)**: Browser-based OAuth login flow is deferred; Phase 1 uses optional HF PAT + ungated URLs + local SAF import.
- **iOS / Desktop UI Targets**: Only the `:shared` KMP core is structured for future multiplatform reuse; Phase 1 ships an Android UI only.

## 4. Functional Requirements & User Stories

1. As a mobile developer, I want to browse a curated catalog of 2B–9B on-device coding models (with 26B clearly flagged as experimental/high-RAM) and see RAM compatibility badges for my specific device so I can pick a model that actually fits in memory.
2. As a developer with gated Hugging Face models (such as Gemma), I want to optionally save my Hugging Face Personal Access Token securely on-device or import a `.litertlm` file I already downloaded via Android's file picker so I am never blocked on model acquisition.
3. As a developer on spotty mobile networks, I want large model downloads to run in the background, resume after interruption, and verify SHA-256 checksums before activation so corrupted files never crash the runtime.
4. As a user chatting locally on a Pixel Fold, I want the runtime to automatically select the fastest available delegate (`NPU -> GPU -> CPU`) and display which delegate is active (plus any fallback reason) alongside live TTFT and tokens/sec telemetry.
5. As a performance engineer benchmarking Pixel Fold hardware, I want to strictly pin `NPU`, `GPU`, or `CPU` in Benchmark mode, run both speed/memory benchmarks and dry-run JSON tool-call conformance probes, compare historical runs side-by-side, and export structured JSON reports.
6. As a Pixel Fold user, I want the UI to adapt cleanly between a single-pane folded phone layout and an unfolded dual-pane layout without losing active chat or benchmark state on fold/unfold configuration changes.

## 5. Acceptance Criteria (Testable)

Every criterion maps to automated unit/integration/UI tests or deterministic verification checks during QA:

- **AC-1 (KMP & Android Build Health)**: `./gradlew :shared:jvmTest :androidApp:testDebugUnitTest :androidApp:assembleDebug` succeeds cleanly on JDK 17 + Android SDK 36 without errors, producing a valid debug APK (`com.cinchrt.app`).
- **AC-2 (Catalog & RAM Compatibility Classification)**: The `:shared` catalog loader parses the bundled catalog JSON containing at least three 2B–9B primary coding model entries plus Gemma 4 26B A4B tagged `EXPERIMENTAL_HIGH_RAM`; given simulated device RAM profiles (6 GB, 8 GB, 12 GB, 16 GB, 24 GB), `RamCompatibilityClassifier` deterministically assigns `RECOMMENDED`, `TIGHT_FIT`, or `EXPERIMENTAL_HIGH_RAM` badges, verified by unit tests.
- **AC-3 (Resumable Download & SHA-256 Integrity)**: The download pipeline supports HTTP `Range` resume from partial `.part` files, reports monotonic progress states (`QUEUED`, `DOWNLOADING`, `PAUSED`, `VERIFYING`, `READY`, `FAILED`), rejects bundles whose SHA-256 does not match the manifest (deleting or quarantining the corrupt file), and promotes valid files atomically to ready storage, verified by unit tests against a local mock HTTP server.
- **AC-4 (Encrypted HF Token & Allowlist Isolation)**: Saving, reading, and clearing an optional Hugging Face PAT uses Android Keystore-backed AES-GCM encryption; the HTTP client attaches the `Authorization: Bearer` header **only** to allowlisted Hugging Face hosts (`huggingface.co`, `*.huggingface.co`, `hf.co`) and redacts/omits tokens from all error messages and log entries, verified by unit tests.
- **AC-5 (Local SAF `.litertlm` Import)**: Importing a local file via SAF validates the `.litertlm` extension and non-empty readable stream, computes SHA-256, registers the model in local storage as a `LOCAL_IMPORT` entry, and surfaces clear validation errors for unsupported/empty files, verified by unit tests.
- **AC-6 (Auto Fallback vs. Strict Benchmark Pinning)**:
  - In `AUTO` mode (Chat), `BackendResolver` tries `NPU -> GPU -> CPU` in sequence; if NPU throws an unsupported/init error and GPU succeeds, inference runs on GPU and telemetry records `activeBackend = GPU` with `fallbackHistory = [NPU: <reason>]`.
  - In `STRICT` mode (Benchmark), pinning `NPU` when NPU initialization fails returns a structured `BenchmarkStatus.BACKEND_UNAVAILABLE` result with diagnostic details and **never** silently downgrades to GPU or CPU. Verified by unit tests.
- **AC-7 (LiteRT-LM Android Engine Integration)**: `LiteRtLmInferenceEngine` compiles against `com.google.ai.edge.litertlm:litertlm-android`, maps `BackendPreference` to `Backend.NPU` / `Backend.GPU` / `Backend.CPU` in `EngineConfig`, runs initialization/generation off the main thread (`Dispatchers.IO` / dedicated dispatcher), supports coroutine cancellation, and releases native resources on `close()`, verified by compilation + adapter unit tests.
- **AC-8 (Streaming Chat & Live Telemetry)**: Using `FakeInferenceEngine`, the Chat controller streams incremental token chunks, supports mid-generation cancellation, and computes accurate `ttftMs`, `prefillTokensPerSec`, `decodeTokensPerSec`, and `peakMemoryMb` metrics persisted in turn metadata, verified by `:shared` and ViewModel unit tests.
- **AC-9 (Performance Benchmark Runner & JSON Export)**: `BenchmarkRunner` executes a multi-prompt coding suite against any `InferenceEngine`, aggregates per-prompt and summary metrics (TTFT, prefill tok/s, decode tok/s, peak RAM, active backend), persists runs across repository reloads, and serializes a schema-versioned (`schemaVersion = 1`) JSON export that round-trips cleanly via `kotlinx.serialization`, verified by unit tests.
- **AC-10 (Dry-Run Tool-Call Conformance Probe)**: `ToolCallProbeSuite` evaluates model outputs against at least 3 coding tool schemas (`read_file`, `apply_patch`, `run_command`), deterministically scoring valid JSON parsing, tool name match, required parameter presence, and type validity (handling fenced JSON blocks, malformed JSON, wrong tool names, and missing required fields), verified by unit tests.
- **AC-11 (Adaptive Phone & Foldable UI)**: Compose UI renders Model Manager, Chat, and Benchmark destinations cleanly across compact (`widthDp = 412`, folded phone) and expanded (`widthDp = 840`, unfolded Pixel Fold dual-pane) window size classes, retaining active ViewModel state across configuration/posture changes, verified by Compose UI / Robolectric tests.

## 6. Security, Privacy & Operational Requirements

- **Secret Handling**: Optional Hugging Face PAT must be encrypted at rest via Android Keystore (`AES/GCM/NoPadding`), never written to unencrypted SharedPreferences/files, never exported in benchmark JSON reports, and never logged.
- **Network Scope & Host Allowlisting**: Outbound network calls occur solely during user-initiated model downloads (and optional catalog refresh if added later). Bearer tokens are restricted to allowlisted Hugging Face domains; redirects to third-party CDN hosts (e.g., S3/CloudFront pre-signed URLs) must strip the `Authorization` header.
- **Input Validation & Path Safety**: Imported SAF filenames and catalog model IDs must be sanitized against path traversal (`..`, `/`, `\`) before constructing local storage paths under `context.filesDir/models/`.
- **Thermal & Memory Safety**: Native LiteRT-LM `Engine` instances must be closed deterministically before loading a second model to prevent OOM kills on 8–12 GB devices; high-RAM models (>75% of device RAM) must display an explicit confirmation warning before loading.
- **Offline Operation**: Zero telemetry or analytics leave the device; all chat sessions, downloaded bundles, and benchmark histories remain strictly local.

## 7. Open Questions & Decisions

- [x] **Q1 — SPEC-001 Scope**: Resolved -> **Phase 1 Only** (App shell, LiteRT GPU/NPU runtime, Model Manager with download + local import, and Pixel Fold benchmark/chat harness).
- [x] **Q2 — Tech Stack**: Resolved -> **Kotlin Multiplatform (KMP)** (`:shared` pure-Kotlin core + Native Android Compose UI & LiteRT-LM driver).
- [x] **Q3 — Model Catalog Strategy**: Resolved -> **Device-agnostic 2B–9B primary coding catalog**, with Gemma 4 26B A4B included as `EXPERIMENTAL_HIGH_RAM`.
- [x] **Q4 — Model Downloads & Gated Auth**: Resolved -> Curated catalog + optional Keystore-backed HF PAT + resumable SHA-256 downloads + local SAF `.litertlm` import.
- [x] **Q5 — Benchmark & Chat Harness Scope**: Resolved -> Material 3 Adaptive phone/foldable UI + Streaming Chat + Performance Benchmark Runner (persisted + JSON export) + Dry-Run Tool-Call Conformance Probe.
- [x] **Q6 — Backend Fallback Policy**: Resolved -> `Auto (NPU -> GPU -> CPU)` with telemetry for Chat; strict backend pinning with structured failure diagnostics for Benchmarks.

*(All blocking questions resolved. Default Android Application ID `com.cinchrt.app` and `minSdk = 26` / `compileSdk = 36` can be adjusted on Gate 1 review if preferred.)*

## 8. Gate 1 Approval

- **Approved By**: `user`
- **Approved At**: `2026-11-26T20:00:37Z`
- **Run ID**: `RUN-20261126-001`
