# Technical Spec: SPEC-006 — Backlog Polish, Security Hardening & Developer Setup

- **Linked PRD**: [SPEC-006-backlog-polish-security-docs.md](factory/specs/SPEC-006-backlog-polish-security-docs.md)
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Stack Profile**: Existing Kotlin Multiplatform (`:shared` JVM + Android) + Native Android Jetpack Compose Material 3 Adaptive (`:androidApp`), OkHttp 4.12.0, Android SAF (`DocumentFile` / `ActivityResultContracts.CreateDocument`), Gradle 9.3.1, JDK 17, Android `compileSdk = 36.1`, `minSdk = 26`, Robolectric `@Config(sdk = [34])`. **Zero new Maven dependencies.**

## 1. Architecture Overview

```mermaid
flowchart TB
    subgraph Wave1["Wave 1 — 5 Disjoint Parallel Tracks"]
        T1["T-01 (#3)<br/>BackendPolicy.Auto GPU->NPU->CPU<br/>DomainModels + Chat UI + Tests"]
        T2["T-02 (#6 Shared)<br/>MarkdownAst.Table +<br/>StreamingMarkdownParser"]
        T3["T-03 (#16 Shared)<br/>UrlSafetyValidator Full IANA<br/>IPv4/IPv6 Global-Unicast Policy"]
        T4["T-04 (#7 Exporter)<br/>SafModelExporter<br/>Streaming Chunked SAF Copy"]
        T5["T-05 (#15 & #17)<br/>gradle-wrapper.properties SHA-256<br/>release-debug-apk.yml + Docs"]
    end

    subgraph Wave2["Wave 2 — 3 Disjoint Android Tracks"]
        T6["T-06 (#6 UI)<br/>MarkdownMessageContent<br/>Scrollable Material 3 Table"]
        T7["T-07 (#7 UI)<br/>AppContainer + ModelsViewModel<br/>+ ModelsScreen Export Action"]
        T8["T-08 (#16 Fetcher)<br/>OkHttpWebPageFetcher DNS Pinning<br/>+ Adversarial MockWebServer Tests"]
    end

    T2 --> T6
    T4 --> T7
    T3 --> T8
```

## 2. Interfaces, Data Models & Contracts

### 2.1 GPU-First Auto Backend Order (`#3`)
- `com.cinchrt.shared.model.BackendPolicy.Auto`:
  ```kotlin
  data class Auto(
      val order: List<HardwareBackend> = listOf(
          HardwareBackend.GPU,
          HardwareBackend.NPU,
          HardwareBackend.CPU
      )
  ) : BackendPolicy
  ```
- `ChatBackendMode.Auto.label()` returns `"Auto (GPU -> NPU -> CPU)"` and `ChatScreen` filter chip displays `"Auto (GPU -> NPU -> CPU)"`.
- Update existing unit/UI tests that assert the default fallback order (`BackendResolverTest`, `FakeInferenceEngineTest`, `ChatSessionControllerTest`, `SmokeTest`, `LiteRtLmInferenceEngineTest`, `ChatAndBenchmarkUiTest`) to expect `GPU -> NPU -> CPU`.

### 2.2 GFM Pipe Tables (`#6` — `com.cinchrt.shared.markdown` & `com.cinchrt.app.ui.chat`)
- `MarkdownAst.kt`:
  ```kotlin
  enum class TableAlignment { LEFT, CENTER, RIGHT }

  data class Table(
      val headers: List<List<MarkdownInline>>,
      val alignments: List<TableAlignment>,
      val rows: List<List<List<MarkdownInline>>>
  ) : MarkdownBlock
  ```
- `StreamingMarkdownParser.kt`:
  - Recognizes a GFM pipe table when a line with `|` cells is immediately followed by a valid delimiter row (`| --- | :---: | ---: |` with optional outer pipes and `>= 1` hyphen per cell matching column count).
  - Supports escaped pipes (`\|`) inside cells, parses inline spans (`Bold`, `Italic`, `Strikethrough`, `InlineCode`, `Link`) inside header and body cells, pads/truncates ragged body rows to `headers.size`, and keeps prefix-stable rendering while rows stream in (never crashing or misparsing partial trailing lines).
- `MarkdownMessageContent.kt`:
  - Wave 1 (`T-02`) adds a minimal compile-safe `is MarkdownBlock.Table -> Unit` branch per `AGENTS.md` Section 5; Wave 2 (`T-06`) renders `MarkdownBlock.Table` in a `Surface` with border, `horizontalScroll(rememberScrollState())`, bold tinted header row, `HorizontalDivider` between rows, column `TextAlign` matching `TableAlignment`, and stable test tag (`markdown_table`).

### 2.3 Streaming SAF Model Export (`#7` — `com.cinchrt.app.models` & `com.cinchrt.app.ui.models`)
- `SafModelExporter.kt`:
  ```kotlin
  interface SafOutputStreamSink {
      fun openOutputStream(uri: Uri): OutputStream?
  }

  class AndroidSafOutputStreamSink(context: Context) : SafOutputStreamSink

  data class ModelExportProgress(
      val modelId: String,
      val bytesWritten: Long,
      val totalBytes: Long
  ) {
      val fraction: Float get() = if (totalBytes > 0L) (bytesWritten.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
  }

  data class ModelExportResult(
      val modelId: String,
      val bytesWritten: Long,
      val sha256: String
  )
  ```
- `SafModelExporter.exportModel(record: InstalledModelRecord, targetUri: Uri, onProgress: (ModelExportProgress) -> Unit = {}): Result<ModelExportResult>`:
  - Verifies source file exists, is a regular file, and its canonical path stays within `modelsDir.canonicalFile`.
  - Streams in `64 * 1024`-byte chunks on `Dispatchers.IO`, checking `currentCoroutineContext().ensureActive()` between chunks, computing streaming SHA-256, flushing the output stream, and never modifying/deleting the source model on failure or cancellation.
- `ModelsViewModel` & `ModelsScreen`:
  - Adds `exportingModelId: String?`, `exportProgress: ModelExportProgress?` to `ModelsUiState`, and `exportInstalledModel(modelId: String, targetUri: Uri)`.
  - `ModelsScreen` adds an **Export** button (`models_export_button_<id>`) on each installed model card using `ActivityResultContracts.CreateDocument("application/octet-stream")` prefilled with `"${sanitizedId}.litertlm"`, persisting `pendingExportModelId` via `rememberSaveable`.

### 2.4 Strengthened SSRF Policy & DNS-Pinned Web Fetcher (`#16`)
- `UrlSafetyValidator.kt`:
  - Explicitly documents the **Global Unicast Only** policy in KDoc.
  - `isPublicIpv4(bytes)`: adds `192.88.99.0/24` (deprecated 6to4 relay anycast) alongside all existing RFC 6890 non-global ranges (`0.0.0.0/8`, `10.0.0.0/8`, `100.64.0.0/10`, `127.0.0.0/8`, `169.254.0.0/16`, `172.16.0.0/12`, `192.0.0.0/24`, `192.0.2.0/24`, `192.168.0.0/16`, `198.18.0.0/15`, `198.51.100.0/24`, `203.0.113.0/24`, `>= 224.0.0.0`).
  - `isPublicIpv6(bytes)`:
    - Enforces `2000::/3` global unicast (`(b0 and 0xE0) == 0x20`), rejecting all non-global prefixes (`::/128`, `::1/128`, `::ffff:0:0/96`, `::/96`, `64:ff9b::/96`, `64:ff9b:1::/48`, `100::/64`, `fc00::/7`, `fe80::/10`, `fec0::/10`, `ff00::/8`, and unallocated space).
    - Within `2000::/3`, blocks IANA non-globally-reachable special-purpose sub-ranges: `2001::/32` (Teredo), `2001:2::/48` (Benchmarking), `2001:3::/32` (AMT), `2001:4:112::/48` (AS112-v6), `2001:10::/28` (ORCHID), `2001:20::/28` (ORCHIDv2), `2001:db8::/32` (Documentation), `2002::/16` (6to4), `3fff::/20` (Documentation RFC 9637), and `5f00::/16` (SRv6 SIDs).
- `OkHttpWebPageFetcher.kt`:
  - Uses a non-reusing `ConnectionPool(0, 1, TimeUnit.MILLISECONDS)` (and `Connection: close`) so a subsequent fetch or redirect hop to a hostname that rebounds DNS can NEVER reuse a previously pooled socket without re-validating DNS.
  - Resolves and validates ALL returned `InetAddress` entries via `SsrfSafeDns` (rejecting mixed DNS answers where *any* address is non-public) and pins those validated addresses into the hop's OkHttp call so OkHttp connects exclusively to the validated IP(s).
  - `OkHttpWebPageFetcherTest` attaches an OkHttp `EventListener` (`connectStart`) to prove the actual connected `InetSocketAddress.address` equals the validated DNS address across redirects and sequential calls, and covers mixed DNS answers, DNS rebinding, special-purpose IPv6, and disallowed redirect targets offline.

### 2.5 Gradle Wrapper Integrity & Developer Setup (`#15`, `#17`)
- `gradle/wrapper/gradle-wrapper.properties`: append `distributionSha256Sum=b266d5ff6b90eada6dc3b20cb090e3731302e553a27c5d3e4df1f0d76beaff06`.
- `.github/workflows/release-debug-apk.yml`: annotate workflow summary/artifact description clarifying the debug APK is signed with an ephemeral debug keystore for testing only (not production-signed).
- `docs/DEVELOPER_SETUP.md` + `README.md`: complete contributor setup, JDK 17 + Android SDK, macOS/Linux/Windows Gradle commands, Termux integration, `.litertlm` model download/import/export, debug vs planned production-signed release process.

## 3. File Ownership Partitioning (Disjoint Parallel Waves)

Every task within the same wave owns strictly disjoint concrete paths:

| Wave | Task ID | Title | Owned Paths | Depends On |
| :--- | :--- | :--- | :--- | :--- |
| 1 | `T-01` | `#3`: Default `BackendPolicy.Auto` to `GPU -> NPU -> CPU` + Chat UI & test alignment | `shared/src/commonMain/kotlin/com/cinchrt/shared/model/DomainModels.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ChatViewModel.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/ChatScreen.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/SmokeTest.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/engine/BackendResolverTest.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/engine/FakeInferenceEngineTest.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/chat/ChatSessionControllerTest.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/runtime/LiteRtLmInferenceEngineTest.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/ChatAndBenchmarkUiTest.kt` | — |
| 1 | `T-02` | `#6` (Shared): `MarkdownBlock.Table` AST, prefix-stable GFM pipe table parser, compile-safe `MarkdownMessageContent` stub branch + tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/markdown/MarkdownAst.kt`, `shared/src/commonMain/kotlin/com/cinchrt/shared/markdown/StreamingMarkdownParser.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/markdown/StreamingMarkdownParserTest.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/MarkdownMessageContent.kt` | — |
| 1 | `T-03` | `#16` (Shared): Full IANA IPv4/IPv6 global-unicast policy in `UrlSafetyValidator` + tests | `shared/src/commonMain/kotlin/com/cinchrt/shared/web/UrlSafetyValidator.kt`, `shared/src/commonTest/kotlin/com/cinchrt/shared/web/UrlSafetyValidatorTest.kt` | — |
| 1 | `T-04` | `#7` (Android): Streaming `SafModelExporter` + unit tests | `androidApp/src/main/kotlin/com/cinchrt/app/models/SafModelExporter.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/models/SafModelExporterTest.kt` | — |
| 1 | `T-05` | `#15` & `#17`: Gradle wrapper SHA-256, debug APK workflow notes, `docs/DEVELOPER_SETUP.md` & `README.md` | `gradle/wrapper/gradle-wrapper.properties`, `.github/workflows/release-debug-apk.yml`, `docs/DEVELOPER_SETUP.md`, `README.md` | — |
| 2 | `T-06` | `#6` (Android UI): Material 3 horizontally scrollable table renderer in `MarkdownMessageContent` + Robolectric tests | `androidApp/src/main/kotlin/com/cinchrt/app/ui/chat/MarkdownMessageContent.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/chat/MarkdownMessageContentTest.kt` | `T-02` |
| 2 | `T-07` | `#7` (Android UI & Wiring): Wire `SafModelExporter` into `AppContainer`, `ModelsViewModel`, `ModelsScreen` + Robolectric tests | `androidApp/src/main/kotlin/com/cinchrt/app/AppContainer.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/models/ModelsViewModel.kt`, `androidApp/src/main/kotlin/com/cinchrt/app/ui/models/ModelsScreen.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/ui/models/ModelsExportUiTest.kt` | `T-04` |
| 2 | `T-08` | `#16` (Android Fetcher): DNS pinning / connection-reuse isolation in `OkHttpWebPageFetcher` + adversarial MockWebServer tests | `androidApp/src/main/kotlin/com/cinchrt/app/web/OkHttpWebPageFetcher.kt`, `androidApp/src/test/kotlin/com/cinchrt/app/web/OkHttpWebPageFetcherTest.kt` | `T-03` |

## 4. Verification & Test Strategy

Run the verified offline Gradle command from `AGENTS.md` Section 1:

```powershell
$gradleBat = (Resolve-Path "$env:USERPROFILE\.gradle\wrapper\dists\gradle-*-bin\*\gradle-*\bin\gradle.bat" | Select-Object -First 1).Path
$env:GRADLE_USER_HOME = Join-Path $env:TEMP "cinchrt-gradle-home"
$env:ANDROID_USER_HOME = Join-Path $env:TEMP "cinchrt-android-home"
$env:GRADLE_RO_DEP_CACHE = "$env:USERPROFILE\.gradle\caches"
$env:JAVA_TOOL_OPTIONS = "-Drobolectric.offline=true -Drobolectric.dependency.dir=$env:USERPROFILE\.m2\repository\org\robolectric\android-all-instrumented\14-robolectric-10818077-i7"
& $gradleBat :shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline
```

### AC Traceability Matrix

| AC | Issue | Verification Method | Target Test Suite / Check |
| :--- | :--- | :--- | :--- |
| **AC-1** | All | Dependency diff + full offline Gradle suite | `git diff -- gradle/libs.versions.toml "*.gradle.kts"` (empty) + full offline Gradle command exit `0` |
| **AC-2** | `#3` | Default GPU order unit & UI tests | `BackendResolverTest`, `LiteRtLmInferenceEngineTest`, `ChatAndBenchmarkUiTest` |
| **AC-3** | `#6` | GFM table parser & Compose renderer tests | `StreamingMarkdownParserTest`, `MarkdownMessageContentTest` |
| **AC-4** | `#7` | Streaming SAF exporter & Model Manager UI tests | `SafModelExporterTest`, `ModelsExportUiTest` |
| **AC-5** | `#16` | IANA IPv4/IPv6 & adversarial DNS/redirect tests | `UrlSafetyValidatorTest`, `OkHttpWebPageFetcherTest` (`EventListener` connected-IP assertions) |
| **AC-6** | `#17` | Wrapper checksum & workflow inspection | `gradle/wrapper/gradle-wrapper.properties` contains official `distributionSha256Sum`; `.github/workflows/release-debug-apk.yml` & docs clarify debug APK status |
| **AC-7** | `#15` | Documentation completeness check | `docs/DEVELOPER_SETUP.md` + `README.md` link & roadmap update |

## 5. Risks & Rollback Plan

- **Risk 1 — Exhaustive `when(block)` on `MarkdownBlock` in Wave 1**: Adding `MarkdownBlock.Table` in Wave 1 `T-02` would break `:androidApp` compilation if `MarkdownMessageContent.kt` is not updated until Wave 2 `T-06`. *Mitigation*: Include a minimal compile-safe `is MarkdownBlock.Table -> Unit` branch in `MarkdownMessageContent.kt` inside `T-02` (per `AGENTS.md` Section 5) before `T-06` implements full Material 3 table rendering and tests in Wave 2.
- **Risk 2 — Existing `UrlSafetyValidatorTest` IPv6 Expectations**: Tightening `isPublicIpv6` to `2000::/3` minus special-purpose ranges must use real global unicast non-doc ranges (`2606:4700:4700::1111`, `2001:4860:4860::8888`) for positive tests and `2001:db8::1` (documentation) for negative tests. *Mitigation*: Audit `UrlSafetyValidatorTest` and `OkHttpWebPageFetcherTest` in `T-03` / `T-08`.
- **Rollback Plan**: Each issue touches an isolated module/file group; reverting the PR restores prior defaults, parser, exporter, validator, and docs cleanly with zero persistent schema migrations.
