# Technical Spec: SPEC-001 — Phase 1 LiteRT-LM Runtime, Model Manager & Adaptive Benchmark/Chat Harness

- **Linked PRD**: [SPEC-001-phase1-litert-runtime-model-manager.md](factory/specs/SPEC-001-phase1-litert-runtime-model-manager.md)
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Stack Profile**: Greenfield Kotlin Multiplatform (`:shared` JVM + Android) + Native Android Jetpack Compose (`:androidApp`), Gradle Kotlin DSL, JDK 17, Android SDK 36 (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`), LiteRT-LM Android SDK (`com.google.ai.edge.litertlm:litertlm-android`).

## 1. Architecture Overview

```mermaid
flowchart TB
    subgraph AndroidApp[":androidApp (Native Android + Compose)"]
        UI["Material 3 Adaptive UI<br/>(Models | Chat | Benchmark)<br/>Compact Phone &lt;-&gt; Unfolded Pixel Fold"]
        VM["ViewModels & AppContainer<br/>(Manual DI, Lifecycle-Aware State)"]
        RT["LiteRtLmInferenceEngine<br/>(NPU / GPU / CPU + MemorySampler)"]
        DM["Model Storage & Acquisition<br/>(WorkManager Resumable DL + SHA-256<br/>Keystore HF Token + SAF Importer)"]
        STORE["Local JSON Repositories<br/>(Installed Models & Benchmark History)"]
    end

    subgraph SharedKMP[":shared (KMP commonMain: JVM + Android)"]
        CORE["Domain Models & Catalog<br/>(ModelEntry, RamClassifier, Telemetry)"]
        ENG["InferenceEngine & BackendResolver<br/>(Auto NPU->GPU->CPU | Strict Pinning)"]
        CHAT["ChatSessionController<br/>(Streaming + Live Metrics)"]
        BENCH["BenchmarkRunner & ToolCallProbeSuite<br/>(Perf Metrics + JSON Tool Validator + Export)"]
    end

    UI --> VM
    VM --> CHAT
    VM --> BENCH
    VM --> DM
    VM --> STORE
    CHAT --> ENG
    BENCH --> ENG
    ENG --> RT
    DM --> CORE
    STORE --> CORE
```

### Key Architectural Choices
- **Manual Constructor DI (`AppContainer`) in Phase 1**: Avoids Hilt/KSP Kotlin metadata version friction with recent `litertlm-android` releases while keeping KMP boundaries pure and trivial to unit test.
- **Pure-Kotlin `:shared` Core**: All catalog parsing, RAM classification, backend fallback policy, chat streaming state, benchmark aggregation, JSON export, and tool-call conformance validation live in `:shared/src/commonMain` and run at native JVM speed via `./gradlew :shared:jvmTest`.
- **Single Active Engine Lifecycle**: An `ActiveEngineManager` guarantees that `engine.close()` completes before initializing a new model or backend, preventing native memory spikes on 8–12 GB devices.
- **No Silent Redirect Auth Leak**: Custom OkHttp redirect handling strips `Authorization` headers whenever a Hugging Face URL redirects to an external CDN host (e.g., Xet/CloudFront/S3 pre-signed URLs).

## 2. Interfaces, Data Models & Contracts

### 2.1 Domain & Backend Contracts (`com.cinchrt.shared.model` & `com.cinchrt.shared.engine`)

```kotlin
package com.cinchrt.shared.model

enum class HardwareBackend { NPU, GPU, CPU }

sealed interface BackendPolicy {
    /** Chat default: try NPU -> GPU -> CPU, recording fallback diagnostics. */
    data class Auto(
        val order: List<HardwareBackend> = listOf(
            HardwareBackend.NPU,
            HardwareBackend.GPU,
            HardwareBackend.CPU
        )
    ) : BackendPolicy

    /** Benchmark default: fail cleanly if the pinned backend cannot initialize. */
    data class Strict(val backend: HardwareBackend) : BackendPolicy
}

enum class RamCompatibility { RECOMMENDED, TIGHT_FIT, EXPERIMENTAL_HIGH_RAM }

enum class ModelSource { CATALOG_DOWNLOAD, LOCAL_IMPORT }

enum class ModelTier { PRIMARY_MOBILE, EXPERIMENTAL_HIGH_RAM }

@Serializable
data class ModelCatalogEntry(
    val id: String,
    val displayName: String,
    val parameterCountLabel: String, // e.g., "2B", "4B", "9B", "26B-A4B"
    val quantization: String,        // e.g., "INT4"
    val fileSizeBytes: Long,
    val estimatedRamMb: Int,
    val sha256: String,
    val downloadUrl: String,
    val requiresHfToken: Boolean,
    val tier: ModelTier,
    val supportedBackends: List<HardwareBackend>,
    val description: String
)

@Serializable
data class FallbackAttempt(
    val backend: HardwareBackend,
    val errorCode: String,
    val message: String
)

@Serializable
data class GenerationTelemetry(
    val activeBackend: HardwareBackend,
    val fallbackHistory: List<FallbackAttempt> = emptyList(),
    val ttftMs: Long,
    val prefillTokens: Int,
    val prefillTokensPerSec: Double,
    val decodeTokens: Int,
    val decodeTokensPerSec: Double,
    val totalLatencyMs: Long,
    val peakMemoryMb: Long
)
```

### 2.2 Inference Engine Abstraction (`com.cinchrt.shared.engine`)

```kotlin
package com.cinchrt.shared.engine

data class EngineLoadRequest(
    val modelId: String,
    val modelPath: String,
    val cacheDir: String,
    val backendPolicy: BackendPolicy,
    val maxTokens: Int = 2048,
    val cpuThreads: Int = 4
)

data class GenerationConfig(
    val maxOutputTokens: Int = 512,
    val temperature: Float = 0.2f,
    val topK: Int = 40
)

sealed interface TokenStreamEvent {
    data class Token(val text: String, val elapsedMs: Long) : TokenStreamEvent
    data class Completed(val fullText: String, val telemetry: GenerationTelemetry) : TokenStreamEvent
    data class Failed(val errorCode: String, val message: String) : TokenStreamEvent
}

interface BackendEngineFactory {
    suspend fun open(request: EngineLoadRequest, backend: HardwareBackend): LoadedBackendEngine
}

interface LoadedBackendEngine {
    val backend: HardwareBackend
    fun generateStream(prompt: String, config: GenerationConfig): Flow<TokenStreamEvent>
    suspend fun close()
}

interface InferenceEngine {
    val activeBackend: HardwareBackend?
    val fallbackHistory: List<FallbackAttempt>
    suspend fun load(request: EngineLoadRequest): Result<HardwareBackend>
    fun generateStream(prompt: String, config: GenerationConfig): Flow<TokenStreamEvent>
    suspend fun unload()
}
```

### 2.3 Benchmark & Tool-Call Probe Contracts (`com.cinchrt.shared.benchmark`)

```kotlin
package com.cinchrt.shared.benchmark

enum class BenchmarkStatus { PASSED, BACKEND_UNAVAILABLE, OUT_OF_MEMORY, FAILED }

@Serializable
data class ToolCallProbeCase(
    val id: String,
    val prompt: String,
    val expectedToolName: String,
    val requiredArgs: Map<String, String>, // argName -> expected JSON primitive type ("string"|"int"|"boolean")
    val expectedValues: Map<String, String> = emptyMap()
)

@Serializable
data class ToolCallProbeResult(
    val caseId: String,
    val rawOutput: String,
    val jsonValid: Boolean,
    val toolNameMatched: Boolean,
    val requiredArgsValid: Boolean,
    val passed: Boolean,
    val failureReason: String? = null
)

@Serializable
data class BenchmarkReport(
    val schemaVersion: Int = 1,
    val runId: String,
    val timestampUtc: String,
    val deviceModel: String,
    val deviceTotalRamMb: Long,
    val modelId: String,
    val requestedBackend: HardwareBackend,
    val status: BenchmarkStatus,
    val failureDiagnostic: String? = null,
    val promptMetrics: List<PromptBenchmarkMetric> = emptyList(),
    val summary: BenchmarkSummary? = null,
    val toolCallProbes: List<ToolCallProbeResult> = emptyList()
)
```

### 2.4 Android Acquisition & Security Contracts (`com.cinchrt.app.models`)

- **`HfTokenStore`**: `saveToken(token: String)`, `getToken(): String?`, `clearToken()`, `hasToken(): Boolean` — backed by `AndroidKeyStore` (`AES/GCM/NoPadding`, random 12-byte IV stored alongside ciphertext in app-private file/SharedPreferences).
- **`HostAllowlist`**: Attaches `Authorization: Bearer` exclusively when `url.host` is `huggingface.co`, `hf.co`, or ends with `.huggingface.co` over `https`. Strips `Authorization` on cross-host redirects.
- **`ModelDownloadManager`**: WorkManager `CoroutineWorker` using OkHttp `Range: bytes=<offset>-` into `filesDir/models/tmp/<sanitizedId>.part`, streaming SHA-256 verification on completion, atomic rename into `filesDir/models/<sanitizedId>.litertlm`.
- **`SafModelImporter`**: Reads `DocumentFile` / `ContentResolver.openInputStream(uri)`, verifies `.litertlm` suffix and non-zero length, streams to `filesDir/models/imported_<timestamp>_<sanitizedName>.litertlm` while computing SHA-256, and registers an `InstalledModelRecord(source = LOCAL_IMPORT)`.

### 2.5 Project `AGENTS.md` Compressed Index (Notes for Builders)

```text
LiteRT-LM|com.google.ai.edge.litertlm:litertlm-android|EngineConfig(modelPath, backend=Backend.CPU()/GPU()/NPU(nativeLibraryDir), cacheDir); Engine(config).initialize() MUST run on Dispatchers.IO; close() before switching models.
AndroidSDK|compileSdk=36 targetSdk=36 minSdk=26 JDK=17|Use AndroidX Material3 Adaptive (material3-adaptive / material3-adaptive-layout / material3-adaptive-navigation-suite); avoid Hilt/KSP to prevent Kotlin metadata mismatch.
HFAuth|HostAllowlist|Send Authorization Bearer ONLY to https://(huggingface.co|*.huggingface.co|hf.co); strip header on cross-domain redirects; never log token or include in JSON exports.
```

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

Every task within the same wave owns strictly disjoint file paths (`owned_paths`) so parallel builders cannot conflict:

| Wave | Task ID | Title | Owned Paths | Depends On |
| :--- | :--- | :--- | :--- | :--- |
| 1 | `T-01` | Gradle KMP + Android project scaffold & version catalog | `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradle/**`, `gradlew`, `gradlew.bat`, `shared/build.gradle.kts`, `androidApp/build.gradle.kts`, `androidApp/src/main/AndroidManifest.xml`, `androidApp/src/main/res/**` | — |
| 2 | `T-02` | Shared domain models, curated catalog & RAM classifier | `shared/src/commonMain/kotlin/com/cinchrt/shared/model/**`, `shared/src/commonMain/kotlin/com/cinchrt/shared/catalog/**`, `shared/src/commonTest/kotlin/com/cinchrt/shared/catalog/**`, `shared/src/commonTest/kotlin/com/cinchrt/shared/model/**` | `T-01` |
| 2 | `T-03` | Shared inference engine, BackendResolver & FakeInferenceEngine | `shared/src/commonMain/kotlin/com/cinchrt/shared/engine/**`, `shared/src/commonTest/kotlin/com/cinchrt/shared/engine/**` | `T-01` |
| 3 | `T-04` | Shared ChatSessionController, BenchmarkRunner & ToolCallProbeSuite | `shared/src/commonMain/kotlin/com/cinchrt/shared/chat/**`, `shared/src/commonMain/kotlin/com/cinchrt/shared/benchmark/**`, `shared/src/commonTest/kotlin/com/cinchrt/shared/chat/**`, `shared/src/commonTest/kotlin/com/cinchrt/shared/benchmark/**` | `T-02`, `T-03` |
| 3 | `T-05` | Android LiteRT-LM runtime adapter & memory sampler | `androidApp/src/main/kotlin/com/cinchrt/app/runtime/**`, `androidApp/src/test/kotlin/com/cinchrt/app/runtime/**` | `T-02`, `T-03` |
| 3 | `T-06` | Android Model Manager backend (resumable DL, SHA-256, Keystore HF token, SAF import, JSON store) | `androidApp/src/main/kotlin/com/cinchrt/app/models/**`, `androidApp/src/main/kotlin/com/cinchrt/app/storage/**`, `androidApp/src/test/kotlin/com/cinchrt/app/models/**`, `androidApp/src/test/kotlin/com/cinchrt/app/storage/**` | `T-02` |
| 4 | `T-07` | Android AppContainer, ViewModels & Material 3 Adaptive Compose UI (Models, Chat, Benchmark) | `androidApp/src/main/kotlin/com/cinchrt/app/MainActivity.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/AppContainer.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/**`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/**` | `T-04`, `T-05`, `T-06` |

## 4. Verification & Test Strategy

- **Shared KMP Unit Tests (JVM)**: `./gradlew :shared:jvmTest`
- **Android Unit & Robolectric UI Tests**: `./gradlew :androidApp:testDebugUnitTest`
- **Android Lint & Debug APK Build**: `./gradlew :androidApp:lintDebug :androidApp:assembleDebug`
- **Combined Full Verification Gate**: `./gradlew :shared:jvmTest :androidApp:testDebugUnitTest :androidApp:assembleDebug`

### AC Traceability Matrix

| AC | Verification Method | Target Test Suite / Check |
| :--- | :--- | :--- |
| **AC-1** | Full Gradle build & test | `./gradlew :shared:jvmTest :androidApp:testDebugUnitTest :androidApp:assembleDebug` |
| **AC-2** | Unit tests | `shared/.../catalog/CatalogLoaderTest.kt`, `shared/.../model/RamCompatibilityClassifierTest.kt` |
| **AC-3** | MockWebServer unit tests | `androidApp/.../models/ResumableDownloadEngineTest.kt` (Range resume + SHA-256 pass/fail) |
| **AC-4** | Security unit tests | `androidApp/.../models/HfTokenStoreTest.kt`, `HostAllowlistInterceptorTest.kt` |
| **AC-5** | Importer unit tests | `androidApp/.../models/SafModelImporterTest.kt` |
| **AC-6** | Engine policy unit tests | `shared/.../engine/BackendResolverTest.kt` (Auto fallback chain + Strict pinning failure) |
| **AC-7** | Compile + adapter unit tests | `androidApp/.../runtime/LiteRtLmInferenceEngineTest.kt` + `assembleDebug` |
| **AC-8** | Chat controller unit tests | `shared/.../chat/ChatSessionControllerTest.kt` |
| **AC-9** | Benchmark & serialization tests | `shared/.../benchmark/BenchmarkRunnerTest.kt`, `androidApp/.../storage/BenchmarkHistoryStoreTest.kt` |
| **AC-10** | Probe validation unit tests | `shared/.../benchmark/ToolCallProbeSuiteTest.kt` |
| **AC-11** | Adaptive Compose Robolectric tests | `androidApp/.../ui/AdaptiveAppNavigationTest.kt` (412dp compact vs. 840dp expanded) |

## 5. Risks & Rollback Plan

### Technical Risks & Mitigations
1. **`litertlm-android` Artifact Version / API Drift**: Maven Central / Google Maven versions of `litertlm-android` evolve quickly and may adjust `EngineConfig` or `Backend.NPU` signatures.
   - *Mitigation*: Pin an exact resolved version from `maven.google.com` during `T-01` (`assembleDebug` verifies symbol resolution immediately) and isolate all SDK calls inside `androidApp/.../runtime/LiteRtLmInferenceEngine.kt` behind `:shared`'s `BackendEngineFactory` interface.
2. **No Physical Pixel Fold Attached in CI/Local Windows Host**: `adb devices` shows no device attached right now, so native NPU/GPU execution cannot be executed live during automated local verification.
   - *Mitigation*: Strictly separate native SDK binding compilation (`assembleDebug` + unit tests with fake factory) from `:shared` policy/benchmark logic and Robolectric adaptive Compose tests; include a concise on-device verification checklist in the release packet for the user's Pixel Fold.
3. **Large Model Downloads & OOM on 8–12 GB Devices**: Downloading multi-GB bundles or switching models without unloading can cause OOM or disk exhaustion.
   - *Mitigation*: Enforce streaming I/O (never buffer model files in memory), check free disk space prior to download/import, enforce sequential `unload()` before `load()`, and show high-RAM confirmation dialogs for `TIGHT_FIT` / `EXPERIMENTAL_HIGH_RAM` models.
4. **No Git Repository Initialized Yet**: Workspace currently contains only `README.md` and `LICENSE.md` without `.git`.
   - *Mitigation*: Initialize Git cleanly (or verify user preference before committing) so every build wave and Gate 2 release diff is auditable and cleanly revertible.

### Rollback Plan
- Because this is a greenfield Phase 1 implementation, rollback consists of reverting or discarding the feature branch / working tree changes back to the initial `README.md` + `LICENSE.md` baseline without affecting any existing production code or user data.
