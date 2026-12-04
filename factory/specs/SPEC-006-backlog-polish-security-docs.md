# SPEC-006: Backlog Polish, Security Hardening & Developer Setup

- **Status**: `shipped`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Owner / Requester**: User
- **Created**: `2026-12-03`
- **Linked Technical Spec**: [SPEC-006-backlog-polish-security-docs-tech-spec.md](factory/specs/SPEC-006-backlog-polish-security-docs-tech-spec.md)
- **Tracked GitHub Issues**: Closes `#3`, `#6`, `#7`, `#15`, `#16`, `#17`

## 1. Problem Statement

Before commencing Phase 3B-2 (Mini-IDE Code Editor, now `SPEC-007`), six open backlog issues span on-device UX, security hardening, release integrity, and contributor onboarding:
1. **`#3` (Default to GPU)**: On reference hardware (Google Pixel Fold), GPU inference runs 3–5x faster than NPU, yet `BackendPolicy.Auto` still tries `NPU -> GPU -> CPU`.
2. **`#6` (GFM Markdown Tables)**: Pipe-delimited Markdown tables from local LLMs render as raw text in Chat because `StreamingMarkdownParser` and `MarkdownMessageContent` lack a `Table` block.
3. **`#7` (Export Installed `.litertlm` Models)**: Models live in app-private storage (`filesDir/models/`) and are wiped when reinstalling ephemeral-key CI debug APKs; users need streaming SAF export to save models out and re-import offline.
4. **`#16` (SSRF Hardening & Adversarial Tests)**: `UrlSafetyValidator` does not yet classify all IANA special-purpose IPv6/IPv4 ranges (e.g., `2001:db8::/32`, `2002::/16`, `64:ff9b::/96`, `100::/64`, `fec0::/10`, `192.88.99.0/24`), and `OkHttpWebPageFetcher` needs explicit adversarial tests verifying validated DNS addresses are used across redirects and connection reuse.
5. **`#17` (Gradle Wrapper & APK Release Integrity)**: `gradle/wrapper/gradle-wrapper.properties` omits `distributionSha256Sum`, and release workflow/docs should explicitly distinguish debug APKs from a planned signed production release.
6. **`#15` (Developer Setup & Getting Started)**: Contributors lack a practical cross-platform setup/build/Termux/model guide discoverable from `README.md`.

## 2. Target Users & Context

- **Primary Users**: Mobile developers using CinchRT on Android phones/foldables (e.g., Pixel Fold) and open-source contributors setting up, building, testing, and installing CinchRT locally.
- **Platform & Toolchain Constraints**:
  - **Zero New Maven Dependencies**: Built entirely on existing KMP `:shared`, Jetpack Compose Material 3, Android SAF (`ActivityResultContracts.CreateDocument`), OkHttp 4.12.0, JDK 17, Android `compileSdk = 36.1`, `minSdk = 26`, Robolectric `@Config(sdk = [34])`, and offline Gradle verification per `AGENTS.md`.

## 3. Scope

### In Scope
1. **Default Inference Backend Order (`#3`)**:
   - Update `BackendPolicy.Auto`'s default candidate order in `DomainModels.kt` from `NPU -> GPU -> CPU` to **`GPU -> NPU -> CPU`**, preserving automatic fallback to NPU and CPU when GPU is unavailable.
   - Update Chat UI labels (`ChatViewModel`, `ChatScreen`) to display `"Auto (GPU -> NPU -> CPU)"` and align unit/UI tests.
2. **GFM Markdown Pipe Tables (`#6`)**:
   - Extend `MarkdownAst.kt` with `TableAlignment` (`LEFT`, `CENTER`, `RIGHT`) and `MarkdownBlock.Table(headers, alignments, rows)`.
   - Extend `StreamingMarkdownParser.kt` with prefix-stable GFM pipe-table parsing (header row + delimiter row `:---`, `:---:`, `---:` + body rows, inline formatting inside cells, escaped `\|` handling, and graceful partial-row streaming).
   - Render `MarkdownBlock.Table` in `MarkdownMessageContent.kt` inside a styled Material 3 `Surface` with header styling, cell dividers, column alignment, and horizontal scrolling for compact phone screens.
3. **Streaming SAF `.litertlm` Model Export (`#7`)**:
   - Add `SafModelExporter` (`androidApp/.../models/SafModelExporter.kt`) streaming bytes in bounded chunks (64 KB) on `Dispatchers.IO` from `filesDir/models/` to `ContentResolver.openOutputStream(targetUri)` (never loading multi-GB bundles into RAM), reporting byte/fraction progress, and handling cancellation, missing source files, and write/storage errors cleanly without ever deleting or mutating the source model.
   - Add an **Export** action per installed model in `ModelsScreen` / `ModelsViewModel` launching `ActivityResultContracts.CreateDocument("application/octet-stream")` prefilled with `<sanitized-model-id>.litertlm`, persisting pending export model ID across Activity recreation via `rememberSaveable`, and surfacing progress and safe status/error messages.
4. **SSRF Hardening & Adversarial Web-Fetch Coverage (`#16`)**:
   - Define and enforce an explicit **public global-unicast address policy** in `UrlSafetyValidator` against IANA IPv4 and IPv6 Special-Purpose Address Registries (blocking IPv4 `192.88.99.0/24` in addition to existing non-global ranges; enforcing IPv6 `2000::/3` global unicast minus `2001::/32` Teredo, `2001:2::/48` benchmarking, `2001:3::/32` AMT, `2001:4:112::/48` AS112-v6, `2001:10::/28` ORCHID, `2001:20::/28` ORCHIDv2, `2001:db8::/32` documentation, `2002::/16` 6to4, `3fff::/20` documentation, `5f00::/16` SRv6, `64:ff9b::/96` & `64:ff9b:1::/48` NAT64, `100::/64` discard-only, `fec0::/10` deprecated site-local, ULA, link-local, loopback, unspecified, multicast, and IPv4-mapped/compatible non-public addresses).
   - Harden `OkHttpWebPageFetcher` so validated DNS addresses are strictly bound to the actual socket connection on every hop with no stale connection-pool reuse across DNS rebinding, and reject mixed DNS answers containing any non-public IP.
   - Add offline adversarial unit and MockWebServer tests covering special-purpose/transition IPv6, mixed DNS answers, DNS rebinding across sequential fetches and redirects, disallowed redirect targets, and connected-IP verification via OkHttp `EventListener`.
5. **Gradle Wrapper Checksum & APK Release Integrity (`#17`)**:
   - Add the official Gradle `9.3.1-bin.zip` SHA-256 checksum (`distributionSha256Sum=b266d5ff6b90eada6dc3b20cb090e3731302e553a27c5d3e4df1f0d76beaff06`) to `gradle/wrapper/gradle-wrapper.properties`.
   - Clearly label the published CI artifact in `.github/workflows/release-debug-apk.yml` (and release documentation) as an ephemeral-key **debug APK** intended for testing and development—not a production-signed release—and document the planned signed release & keystore management process.
6. **Developer Setup & Getting Started Guide (`#15`)**:
   - Create `docs/DEVELOPER_SETUP.md` covering JDK 17 & Android SDK setup, cross-platform (macOS/Linux/Windows) commands for `:shared:jvmTest`, `:androidApp:testDebugUnitTest`, `:androidApp:lintDebug`, and `:androidApp:assembleDebug`, Termux `RUN_COMMAND_SERVICE` setup, obtaining/importing/exporting `.litertlm` models, debug vs signed release APK caveats, and Windows troubleshooting pointers.
   - Link `docs/DEVELOPER_SETUP.md` prominently from `README.md` and update `README.md` roadmap status to reflect shipped Phase 3A & Phase 3B-1.

### Non-Goals (Explicitly Out of Scope)
- **Phase 3B-2 (Mini-IDE Code Editor)**: Deferred to **`SPEC-007`**.
- **Production Release Keystore Provisioning in GitHub Secrets**: Documented as a planned process per `#17`; actual signing-key generation and upload remain a manual maintainer action.
- **Phase 4 Hybrid Cloud Fallbacks**: Tracked separately.

## 4. Functional Requirements & User Stories

1. As a Pixel Fold user, I want CinchRT's `Auto` backend mode to select GPU first (falling back to NPU, then CPU) so local inference is 3–5x faster out of the box (`#3`).
2. As a Chat user, I want GFM pipe tables from local models to render cleanly with headers, alignment, dividers, and horizontal scroll while streaming (`#6`).
3. As a tester installing new CI debug builds, I want to export installed `.litertlm` models via Android SAF and re-import them offline without re-downloading gigabytes (`#7`).
4. As a security-conscious user, I want `fetch_url` to enforce a strict IANA global-unicast policy and guarantee that validated DNS IPs are the ones actually connected across redirects and connection reuse (`#16`).
5. As a developer or contributor, I want Gradle wrapper distribution integrity verified by SHA-256, debug APKs clearly distinguished from production releases, and a clear Getting Started guide linked from `README.md` (`#15`, `#17`).

## 5. Acceptance Criteria (Testable)

Every criterion maps to automated `:shared:jvmTest`, `:androidApp:testDebugUnitTest` (Robolectric `@Config(sdk = [34])`), or deterministic file/build verification offline per `AGENTS.md`:

- **AC-1 (Zero New Dependencies & Full Offline Verification)**: Zero new Maven/Gradle dependencies added to `gradle/libs.versions.toml` or `*.gradle.kts`; full offline verification (`:shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline`) exits `0` with all existing tests (368+ baseline) plus all new `SPEC-006` tests passing.
- **AC-2 (GPU-First Auto Backend Default — `#3`)**: `BackendPolicy.Auto()` defaults to `listOf(GPU, NPU, CPU)`; `BackendResolver` tries GPU first and falls back to NPU then CPU on failure; `ChatViewModel` / `ChatScreen` display `"Auto (GPU -> NPU -> CPU)"`. Verified by `:shared:jvmTest` and `:androidApp:testDebugUnitTest`.
- **AC-3 (GFM Pipe Tables — `#6`)**: `StreamingMarkdownParser` parses GFM pipe tables (alignments `LEFT`/`CENTER`/`RIGHT`, inline formatting in cells, escaped `\|`, prefix-stable partial rows) into `MarkdownBlock.Table`; `MarkdownMessageContent` renders styled, horizontally scrollable tables in Compose. Verified by `StreamingMarkdownParserTest` and Robolectric `MarkdownMessageContentTest`.
- **AC-4 (Streaming SAF Model Export — `#7`)**: `SafModelExporter` streams installed `.litertlm` files in bounded chunks on `Dispatchers.IO`, preserves exact bytes/SHA-256, reports progress, and handles cancellation/missing-source/write-error cleanly without altering the source file; `ModelsScreen` / `ModelsViewModel` expose an Export action with `rememberSaveable` pending model ID and status/error feedback. Verified by `SafModelExporterTest` and Robolectric `ModelsExportUiTest`.
- **AC-5 (Hardened SSRF Policy & Adversarial Web-Fetch Tests — `#16`)**: `UrlSafetyValidator` enforces the documented IANA global-unicast IPv4/IPv6 policy (blocking `192.88.99.0/24`, `2001:db8::/32`, `2001::/32`, `2001:2::/48`, `2001:10::/28`, `2001:20::/28`, `2002::/16`, `3fff::/20`, `5f00::/16`, `64:ff9b::/96`, `64:ff9b:1::/48`, `100::/64`, `fec0::/10`, and all non-`2000::/3` IPv6); `OkHttpWebPageFetcher` blocks mixed DNS answers, DNS rebinding across sequential calls/redirects, and disallowed redirect targets while verifying connected socket IPs match validated DNS answers without external network access. Verified by `UrlSafetyValidatorTest` and `OkHttpWebPageFetcherTest`.
- **AC-6 (Gradle Wrapper Checksum & Debug APK Integrity — `#17`)**: `gradle/wrapper/gradle-wrapper.properties` specifies `distributionSha256Sum=b266d5ff6b90eada6dc3b20cb090e3731302e553a27c5d3e4df1f0d76beaff06`; `.github/workflows/release-debug-apk.yml` and release documentation explicitly identify the published APK as a non-production debug build and outline the planned signed release process.
- **AC-7 (Developer Setup & Getting Started Documentation — `#15`)**: `docs/DEVELOPER_SETUP.md` exists with JDK 17, Android SDK, test/lint/build commands, Termux setup, model acquisition/import/export, and debug-vs-release APK guidance, and is linked prominently from `README.md` alongside updated Phase 3 progress.

## 6. Security, Privacy & Operational Requirements

- **SSRF Zero-TOCTOU & Non-Global IP Policy**: `OkHttpWebPageFetcher` must not reuse pooled connections across DNS rebinding boundaries and must reject any DNS response containing a mix of public and non-public IP addresses.
- **Safe Model Export**: `SafModelExporter` must never buffer entire `.litertlm` files in memory, must validate that the source file resides within `modelsDir` (canonical path confinement), and must never delete/modify the source model on failure or cancellation.
- **Supply-Chain Integrity**: `distributionSha256Sum` in `gradle-wrapper.properties` must match the official Gradle 9.3.1-bin.zip SHA-256 published by `gradle.org`.

## 7. Open Questions & Decisions

- [x] **Q1 — Batching**: Resolved -> Single `SPEC-006` factory run covering all 6 disjoint issues (`#3`, `#6`, `#7`, `#15`, `#16`, `#17`); Mini-IDE becomes `SPEC-007`.
- [x] **Q2 — `#3` Default GPU Behavior**: Resolved -> Change `BackendPolicy.Auto` default order to `GPU -> NPU -> CPU` (keeps automatic fallback).
- [x] **Q3 — `#15`/`#17` Docs Location**: Resolved -> Dedicated `docs/DEVELOPER_SETUP.md` linked prominently from `README.md`.

*(All blocking questions resolved.)*

## 8. Gate 1 Approval

- **Approved By**: `user`
- **Approved At**: `2026-12-03T23:25:29Z`
- **Run ID**: `RUN-20261203-001`
