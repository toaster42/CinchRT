# Gate 2 Release Packet: RUN-20261203-001

- **Spec**: `factory/specs/SPEC-006-backlog-polish-security-docs.md`
- **Target Project**: `.` (Standalone repository: `CinchRT`)
- **Branch / Commit Range**: `factory/RUN-20261203-001` (`main..HEAD`)
- **Closes**: Closes #3, Closes #6, Closes #7, Closes #15, Closes #16, Closes #17
- **Prepared At**: `2026-12-03T16:26:00-08:00`
- **Overall Readiness**: `READY_FOR_GATE_2`

## 1. Summary of Changes

`RUN-20261203-001` implements **SPEC-006 (Backlog Polish, Security Hardening & Developer Setup)**, addressing six open backlog issues across on-device inference performance, Markdown rendering, SAF storage export, SSRF security, Gradle integrity, and documentation:
1. **Default Inference Backend (`#3`)**: Updated `BackendPolicy.Auto` default order in `DomainModels.kt` to **`GPU -> NPU -> CPU`** (falling back gracefully to NPU and CPU), and updated UI labels in `ChatViewModel` / `ChatScreen` to display `"Auto (GPU -> NPU -> CPU)"`.
2. **GFM Markdown Pipe Tables (`#6`)**: Extended `MarkdownAst.kt` with `TableAlignment` and `MarkdownBlock.Table`, implemented prefix-stable GFM pipe-table parsing in `StreamingMarkdownParser.kt`, and rendered styled, horizontally scrollable Material 3 tables in `MarkdownMessageContent.kt`.
3. **Streaming SAF Model Export (`#7`)**: Added `SafModelExporter` streaming installed `.litertlm` bundles from `filesDir/models/` to user-selected SAF URIs in bounded 64 KB chunks on `Dispatchers.IO` with progress reporting and path confinement. Exposed an Export action in `ModelsScreen` / `ModelsViewModel` with `rememberSaveable` state preservation.
4. **SSRF Hardening & Adversarial Web Fetch (`#16`)**: Enforced a strict IANA Global Unicast Only IPv4/IPv6 policy in `UrlSafetyValidator` (blocking transition/special-purpose ranges like `192.88.99.0/24`, Teredo, benchmarking, documentation, etc.). Hardened `OkHttpWebPageFetcher` to pin `HTTP_1_1`, disable connection pooling across DNS boundaries, validate raw redirect `Location` headers prior to `HttpUrl.resolve`, block mixed DNS answers, and verify socket IP bindings.
5. **Gradle Checksum & Debug APK Integrity (`#17`)**: Pinned `distributionSha256Sum=b266d5ff6b90eada6dc3b20cb090e3731302e553a27c5d3e4df1f0d76beaff06` in `gradle/wrapper/gradle-wrapper.properties` and clearly labeled CI debug APK artifacts in `.github/workflows/release-debug-apk.yml` as non-production debug builds.
6. **Developer Setup & Getting Started Guide (`#15`)**: Created `docs/DEVELOPER_SETUP.md` covering JDK 17, Android SDK 36.1, cross-platform build/test/lint commands, Termux setup, model import/export, and debug vs release APK guidance, linked prominently from `README.md`.

## 2. Acceptance Criteria Traceability

| AC ID | Requirement | Verification Evidence (Test / Command) | Status |
| :--- | :--- | :--- | :--- |
| `AC-1` | Zero New Dependencies & Full Offline Verification | `git diff` confirmed zero new dependencies; typecheck, `:androidApp:lintDebug`, `:androidApp:assembleDebug`, and `:shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun` all passed offline with 406/406 tests passing. | `PASS` |
| `AC-2` | GPU-First Auto Backend Default (`#3`) | `BackendPolicy.Auto` defaults to `GPU -> NPU -> CPU`; Chat UI labels updated. Verified by `SmokeTest`, `BackendResolverTest`, `ChatSessionControllerTest`, and `ChatAndBenchmarkUiTest`. | `PASS` |
| `AC-3` | GFM Pipe Tables (`#6`) | `StreamingMarkdownParser` parses GFM pipe tables into `MarkdownBlock.Table`; `MarkdownMessageContent` renders scrollable tables. Verified by `StreamingMarkdownParserTest` and `MarkdownMessageContentTest`. | `PASS` |
| `AC-4` | Streaming SAF Model Export (`#7`) | `SafModelExporter` streams `.litertlm` bundles in 64 KB chunks on `Dispatchers.IO` with path confinement and progress; `ModelsScreen`/`ModelsViewModel` expose Export action. Verified by `SafModelExporterTest`, `ModelsExportUiTest`, and `ModelsScreenExportCallbackTest`. | `PASS` |
| `AC-5` | Hardened SSRF Policy & Adversarial Web-Fetch Tests (`#16`) | `UrlSafetyValidator` enforces IANA Global Unicast policy; `OkHttpWebPageFetcher` blocks mixed DNS, connection reuse, and invalid redirects while verifying socket IP bindings. Verified by `UrlSafetyValidatorTest` and `OkHttpWebPageFetcherTest`. | `PASS` |
| `AC-6` | Gradle Wrapper Checksum & Debug APK Integrity (`#17`) | `gradle-wrapper.properties` pinned with official Gradle 9.3.1 SHA-256; workflow/docs explicitly identify debug APKs and outline signed release process. Verified by static inspection and build. | `PASS` |
| `AC-7` | Developer Setup & Getting Started Documentation (`#15`) | `docs/DEVELOPER_SETUP.md` created with comprehensive setup, build, Termux, model, and APK guidance, linked prominently from `README.md`. Verified by static inspection. | `PASS` |

## 3. Automated Verification Receipts

- **Typecheck**: `:shared:jvmTestClasses :androidApp:compileDebugUnitTestKotlin` — `PASS` (Exit code 0)
- **Lint**: `:androidApp:lintDebug` — `PASS` (Exit code 0)
- **Build**: `:androidApp:assembleDebug` — `PASS` (Exit code 0)
- **Test Suite**: `:shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun` — `PASS` (406 passed, 0 failed, 0 errors, 0 skipped across 77 test suites)
- **Receipt File**: `factory/runs/RUN-20261203-001/verification-passed.json`

## 4. Adversarial Review & Remediation Summary

- **Reviewer Verdict**: `APPROVED` (Rounds: `2`, Blocking Defects Remaining: `0`)
- **QA Verdict**: `APPROVED` (Rounds: `2`, Blocking Defects Remaining: `0`)
- **Remediation Details**: Round 1 and Round 2 remediations resolved all defects (`SEC-001`, `TEST-001`, `SEC-002`, `REL-001`, `MAINT-001`, and `SEC-003` raw redirect Location authority validation prior to `HttpUrl.resolve`). All final offline verifications passed cleanly.

## 5. Kaizen Lessons Captured

- **Raw Lessons File**: `factory/lessons/raw/RUN-20261203-001.jsonl` (`1` high-signal lesson captured: `L-RUN20261203-001-VERIFIED-REDIRECT-PREVALIDATION`)
- **Triggered Retro Proposal**: `factory/proposals/retro-RUN-20261203-001.md`

## 6. Rollback Plan

If an issue surfaces post-merge:
1. Revert the target commit range via `git revert --no-commit HEAD~N..HEAD` or checkout prior stable commit.
2. Re-run offline Gradle verification (`.\gradlew.bat :shared:jvmTest :androidApp:testDebugUnitTest --no-daemon --offline`).
3. Re-publish debug APK or deploy stable release.

## 7. Gate 2 Approval Checklist

- [x] Diff & changelog reviewed
- [x] Acceptance criteria & verification receipts verified (`406/406` tests passing, zero new dependencies)
- [x] Approved to push branch / open PR (`gh pr create`) / tag release
