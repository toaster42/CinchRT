# Gate 2 Release Packet: RUN-20261126-001

- **Spec**: `factory/specs/SPEC-001-phase1-litert-runtime-model-manager.md`
- **Linked Tech Spec**: `factory/specs/SPEC-001-phase1-litert-runtime-model-manager-tech-spec.md`
- **Target Project**: `.` (Standalone repository: `CinchRT`, containing `:shared` KMP core and `:androidApp`)
- **VCS / Branch Status**: Workspace is not yet initialized as a Git repository (no `.git/` directory). Git initialization, initial commit, branch creation, push, and PR creation await explicit Gate 2 human approval.
- **Prepared At**: `2026-11-27T00:22:30Z`
- **Overall Readiness**: `READY_FOR_GATE_2`

## 1. Summary of Changes

Phase 1 implementation of **CinchRT** (KMP shared core + Native Android Jetpack Compose app with LiteRT-LM runtime, Model Manager, and Adaptive Chat/Benchmark Harness):

- **Shared Kotlin Multiplatform Core (`:shared` — JVM + Android)**:
  - Domain models (`DomainModels.kt`), path sanitizer (`ModelPathSanitizer.kt`), and RAM compatibility classifier (`RamCompatibilityClassifier.kt`) across 6 GB–24 GB device profiles.
  - Bundled model catalog (`BundledModelCatalog.kt`, `CatalogLoader.kt`) prioritizing 2B–9B coding models alongside Gemma 4 26B A4B flagged `EXPERIMENTAL_HIGH_RAM`.
  - Pluggable `InferenceEngine` contracts (`EngineContracts.kt`), `BackendResolver.kt` (`Auto: NPU -> GPU -> CPU` with fallback telemetry vs. `Strict` benchmark pinning), `ActiveEngineManager.kt` (serialized close-before-open lifecycle with `NonCancellable` cleanup), and deterministic `FakeInferenceEngine.kt`.
  - Streaming `ChatSessionController.kt` with live TTFT, prefill/decode tok/s, peak memory telemetry, and mid-generation cancellation.
  - Repeatable `BenchmarkRunner.kt`, schema-versioned (`schemaVersion = 1`) `BenchmarkReportJson` serializer, and `ToolCallProbeSuite.kt` (`read_file`, `apply_patch`, `run_command` dry-run JSON conformance scoring).
- **Native Android App (`:androidApp` — `com.cinchrt.app`, `minSdk = 26`, `compileSdk/targetSdk = 36`)**:
  - LiteRT-LM runtime adapter (`LiteRtLmClient.kt`, `LiteRtLmBackendEngineFactory.kt`, `MemorySampler.kt`) integrating `com.google.ai.edge.litertlm:litertlm-android:0.19.1` off the main thread (`Dispatchers.IO`) with `NPU`/`GPU`/`CPU` backend mapping.
  - Model acquisition & security (`ResumableDownloadEngine.kt`, `ModelDownloadWorker.kt`, `ModelDownloadManager.kt`, `HfTokenStore.kt`, `HostAllowlist.kt`, `HfAuthInterceptor.kt`, `SafModelImporter.kt`): HTTP `Range` resumable downloads with SHA-256 verification, Android Keystore AES-GCM encrypted optional HF PAT restricted to allowlisted Hugging Face hosts with cross-domain redirect stripping, and SAF `.litertlm` local import.
  - Local JSON persistence (`InstalledModelsRepository.kt`, `BenchmarkHistoryStore.kt`) and `FileProvider` export (`cache/exports/`).
  - Material 3 Adaptive Compose UI (`MainActivity.kt`, `AppContainer.kt`, `AdaptiveAppNavigation`, `ModelsScreen`, `ChatScreen`, `BenchmarkScreen`, and ViewModels) supporting compact single-pane phone and expanded unfolded Pixel Fold dual-pane layouts.

## 2. Acceptance Criteria Traceability

| AC ID | Requirement | Verification Evidence (Test / Command) | Status |
| :--- | :--- | :--- | :--- |
| `AC-1` | KMP + Android build, lint, tests, and debug APK on JDK 17 + Android SDK 36.1 | `:shared:jvmTest` (42/42), `:androidApp:testDebugUnitTest` (66/66), `:androidApp:lintDebug` (exit 0), `:androidApp:assembleDebug` (exit 0, `androidApp-debug.apk` 71.6 MB) | `PASS` |
| `AC-2` | Curated 2B–9B + 26B experimental catalog & RAM compatibility classification | `CatalogLoaderTest` (5/5) + `RamCompatibilityClassifierTest` (2/2) | `PASS` |
| `AC-3` | Resumable HTTP Range downloads, state machine, and SHA-256 verification | `ResumableDownloadEngineTest` (12/12) via OkHttp MockWebServer | `PASS` |
| `AC-4` | Keystore AES-GCM HF PAT encryption, host allowlist, redirect stripping & redaction | `HfTokenStoreTest` (5/5) + `HostAllowlistInterceptorTest` (6/6) + `ModelsViewModelTest` (3/3) | `PASS` |
| `AC-5` | Local SAF `.litertlm` import validation, SHA-256 hashing & path safety | `SafModelImporterTest` (5/5) + `ModelPathSanitizerTest` (3/3) | `PASS` |
| `AC-6` | Auto (`NPU -> GPU -> CPU`) fallback telemetry vs. Strict benchmark pinning | `BackendResolverTest` (5/5) + `ActiveEngineManagerTest` (7/7) + `BenchmarkRunnerTest` (4/4) | `PASS` |
| `AC-7` | LiteRT-LM Android SDK compilation, delegate mapping & lifecycle cleanup | `:androidApp:assembleDebug` (`litertlm-android:0.19.1`) + `LiteRtLmInferenceEngineTest` (10/10) + `SdkLiteRtLmSessionAdapterTest` (3/3) | `PASS` |
| `AC-8` | Streaming chat chunks, cancellation, and live telemetry metrics | `ChatSessionControllerTest` (5/5) + `ChatAndBenchmarkUiTest` (5/5) | `PASS` |
| `AC-9` | Multi-prompt benchmark runner, persisted history & `schemaVersion = 1` JSON export | `BenchmarkRunnerTest` (4/4) + `BenchmarkHistoryStoreTest` (4/4) + `BenchmarkScreenSafRecreationTest` (3/3) | `PASS` |
| `AC-10` | Dry-run coding/tool-call JSON conformance probe (`read_file`, `apply_patch`, `run_command`) | `ToolCallProbeSuiteTest` (7/7) | `PASS` |
| `AC-11` | Adaptive Compose UI across compact phone (`412dp`) & expanded foldable (`840dp`) | `AdaptiveAppNavigationTest` (3/3) + `BenchmarkHighRamTest` (4/4) + `BenchmarkScreenSafRecreationTest` (3/3) + `ChatAndBenchmarkUiTest` (5/5) + `ModelsViewModelTest` (3/3) | `PASS` |

## 3. Automated Verification Receipts

- **Typecheck**: `gradle.bat :shared:jvmTestClasses :androidApp:compileDebugUnitTestKotlin --no-daemon --offline` — `PASS` (exit 0)
- **Build**: `gradle.bat :androidApp:assembleDebug --no-daemon --offline` — `PASS` (exit 0; APK: `androidApp/build/outputs/apk/debug/androidApp-debug.apk`, 71,621,923 bytes)
- **Lint**: `gradle.bat :androidApp:lintDebug --no-daemon --offline` — `PASS` (exit 0)
- **Test Suite**: `gradle.bat :shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun --no-daemon --offline` — `PASS` (`108/108` passed: 42 `:shared` JVM + 66 `:androidApp` debug unit/Robolectric tests)
- **Receipt File**: `factory/runs/RUN-20261126-001/verification-passed.json` (`verifiedAtUtc: 2026-11-26T22:57:35Z`, verified after last code edit `2026-11-26T22:51:41Z`)

## 4. Adversarial Review & Remediation Summary

- **Reviewer Verdict**: `APPROVED` (Remediation Rounds Used: `2/3`, Blocking Defects Remaining: `0`)
- **QA Verdict**: `APPROVED` (Blocking Defects Remaining: `0`)
- **Reviewer Advisory Notes (Low Severity — Non-Blocking)**:
  1. `androidApp/src/main/kotlin/com/cinchrt/app/ui/models/ModelsViewModel.kt:256` — `deleteInstalledModel()` deletes the local `.litertlm` file and repository record without unloading an active `ChatSessionController` if that same model is currently loaded (POSIX open fd prevents native crash, though Chat UI will continue displaying it as loaded until switched/unloaded).
  2. `androidApp/src/main/kotlin/com/cinchrt/app/ui/models/ModelsViewModel.kt:436` — `shouldRedactSegment()` targets segments `>= 8` chars or `>= 4` chars with non-alphanumerics to avoid masking normal English words; standard HF PATs (`hf_...`, 37+ chars) are always covered.
  3. `shared/src/commonMain/kotlin/com/cinchrt/shared/catalog/BundledModelCatalog.kt:27` — Catalog entry id `qwen-2.5-coder-3b-int4` has displayName `Qwen 2.5 Coder 3B (INT8)` and quantization `INT8` (cosmetic ID/label mismatch only).

## 5. Physical Pixel Fold On-Device Verification Checklist

No physical device was attached during automated host verification (`adb devices` empty); validate these 4 hardware-only items when sideloading `androidApp/build/outputs/apk/debug/androidApp-debug.apk` onto your Pixel Fold:

- [ ] **LiteRT-LM NPU/GPU/CPU Live Init**: Verify live `Engine(config).initialize()`, `Backend.NPU(nativeLibraryDir)`, `conversation.getBenchmarkInfo()`, and `ActivityManager`/`Debug.getPss()` memory metrics on real Pixel Tensor hardware.
- [ ] **Hardware-Backed AndroidKeyStore (TEE/StrongBox)**: Verify saving, masking, using, and clearing a Hugging Face PAT on-device without unexpected Keystore provider errors.
- [ ] **Live Hugging Face Gated Download & Redirect**: Test a real download from `huggingface.co` (resumable Range + cross-domain CDN redirect `Authorization` header stripping + SHA-256 verification).
- [ ] **Physical Fold/Unfold Transitions**: Fold and unfold the Pixel Fold mid-chat and mid-benchmark to verify compact single-pane ↔ expanded dual-pane switching and SAF JSON export state retention.

## 6. Kaizen Lessons & Promotion Proposal

- **Raw Lessons Captured (`34` unique entries)**:
  - `factory/lessons/raw/RUN-20261126-001.jsonl`
  - `factory/lessons/raw/20261127-001349-cd7b7f-workflow-workflow.json`
- **Triggered Retro Proposal (Retro Gate — Pending Human Approval)**:
  - `factory/proposals/retro-RUN-20261126-001.md` (`6` qualifying patterns `P-01`..`P-06` covering `20` lessons; `14` one-offs marked for archival; rules budget `PASS` at `~10.0%` of 20k token cap; skill validation `PASS` with `0` warnings).

## 7. Rollback Plan

Because this workspace is a greenfield Phase 1 build not yet committed to Git:
1. Before Gate 2 commit: discard generated Gradle/Kotlin/Android files (`shared/`, `androidApp/`, `gradle/`, `*.gradle.kts`, `gradlew*`, `gradle.properties`, `.gitignore`) to return to the original `README.md` + `LICENSE.md` baseline.
2. Post-commit/merge: `git revert` the SPEC-001 commit/PR, clean local build caches (`gradle.bat clean`), and uninstall any sideloaded APK (`adb uninstall com.cinchrt.app`).

## 8. Gate 2 Approval Checklist

- [x] Build, lint, and full test suite verified (`108/108` passed; debug APK built)
- [x] All `AC-1`..`AC-11` mapped to executed automated test evidence
- [x] Final adversarial security/code review approved (`0` blocking defects)
- [ ] **Pending Human Gate 2 Approval**: Explicitly confirm whether you want to initialize Git, commit this release on a feature branch, and/or push to a remote repository (and separately whether to approve the Kaizen Retro Proposal `factory/proposals/retro-RUN-20261126-001.md`).
