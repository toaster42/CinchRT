# SPEC-012 verification

This run uses the approved five-module Gradle profile and serialized Windows environment in AGENTS.md. The temporary Gradle and Android homes, read-only dependency cache, JDK 17 Gradle launcher, Robolectric API 34 and Skiko path were used. The LAN fixture runs with CINCHRT_TEST_LAN_IPV4 set to the host's Wi-Fi IPv4 address. No provider account, installed model or paid inference was used.

## Commands

All invocations include `"-Pkotlin.compiler.execution.strategy=in-process" --max-workers=1 --no-daemon`.

1. Online sync and `:androidApp:testDebugUnitTest --tests '*NetworkSecurityConfigTest'` exited 1 during Android compilation. Corrected CIO EndpointConfig property access.
2. Online completion of test dependency resolution and focused checks with `:shared:jvmTestClasses :jvm-services:testClasses :composeApp:desktopTestClasses :desktopApp:testClasses :androidApp:compileDebugUnitTestKotlin :shared:jvmTest --tests '*ApiSessionTest' :jvm-services:test --tests '*HttpChatClientTest' :desktopApp:test --tests '*ConnectionIntegrationTest' :androidApp:testDebugUnitTest --tests '*ConnectionIntegrationTest' --tests '*NetworkSecurityConfigTest' --tests '*ApiWithoutLocalModel' --continue` exited 1. Fixed the Desktop test's JUnit import and explicitly constructed direct JVM sockets after the system proxy selector fixture observed socket-level proxy selection. Android XML, compact and expanded Compose, Android storage and LAN host fixtures passed. Shared session test passed.
3. Offline regression with `:shared:jvmTestClasses :jvm-services:testClasses :composeApp:desktopTestClasses :desktopApp:testClasses :androidApp:compileDebugUnitTestKotlin :shared:jvmTest --rerun :jvm-services:test --rerun :composeApp:desktopTest --rerun :desktopApp:test --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug --continue --offline`. Results below.

## Acceptance evidence

| Criteria | Evidence | Limits |
| --- | --- | --- |
| AC-1, AC-6, AC-9 | ApiSessionTest checks local launch, no-model rejection, wrong revision, drafts, isolation, cancellation, failed pairs, clear, replacement, agent preference and absent telemetry. Existing shared, Compose Desktop and Desktop suites also run. | No automatic routing. |
| AC-2 | Both ConnectionIntegrationTest suites cover protected storage, restart, changes, corruption and forget. HttpChatClientTest covers root and key validation. | Android uses a test AES provider under Robolectric. |
| AC-3 | HttpChatClientTest covers subnet edges, malformed roots, TLS rejection, proxy isolation and redirect request count. NetworkSecurityConfigTest retains loopback-only XML coverage. | No live HTTPS provider used. |
| AC-4 | ChatAndBenchmarkUiTest runs compactApiWithoutLocalModel and expandedApiWithoutLocalModel at 412 and 840 dp. Both configure, cancel, activate, see the model and send once. | Physical rendering is left to the user. |
| AC-5 | Captured POST, prefix, headers and exact JSON in HttpChatClientTest. ApiSessionTest verifies successful exchange ordering across multiple sends. | Local fixtures. |
| AC-7, AC-8 | Stop during headers and body, partial output, duplicate rejection, split UTF-8, EOF, errors, timeout, redirect and byte limits in HttpChatClientTest and ApiSessionTest. | No live provider used. |
| AC-10 | Reviewed README and developer guide against controls and fixture paths. | Hosted URL is a placeholder. |
| AC-11 | Both privateInterfaceFixture tests stream through a real host private IPv4 interface, using Desktop OkHttp and Android CIO under Robolectric. | No physical phone-to-workstation claim. User will install the debug APK and requested no further Android testing. |

## Review

Android cleartext XML is unchanged. The only new transport dependency is Android CIO proposed for validated literal private IPv4 destinations. The physical LAN check and independent visual review were not performed. This is a sequential implementation with no delegated review. No release approval or pass receipt issued.

The offline run compiled all five sets of test classes. XML reports show 192 shared, 112 JVM services, 15 Compose Desktop and 83 Desktop tests passed with zero skipped. Android ran 282 host tests, including 279 passes. The three failures were AgenticChatFlowUiTest.expandedLayoutAgentLoopReadsFileShowsInlineDiffApprovesPatchAndCopiesAnswerOnly and the compact and expanded MiniIdeFlowUiTest bidirectionalChatEditorHandoff cases. The UI now puts the selector in the existing horizontal controls after a local conversation starts and allows local editor prefill while awaiting approval. No Android test rerun after these edits per user direction. Android lint completed, including two UseKtx advisories on explicit checked preference commits.

The combined regression command exited 1 due to the three Android UI assertions above. After edits, the final offline command `:androidApp:assembleDebug :composeApp:desktopTest :desktopApp:test --offline` exited 0. The build regenerated androidApp/build/outputs/apk/debug/androidApp-debug.apk (74,563,640 bytes) on 2026-12-24 at 14:46:15 local time. Android SDK 36.1.0 apksigner verify --verbose returned 0 with one v2 signer. SHA-256 is AC194612890A61C79F0DA551D84C515BCAD61BE1BF5B44F50C26237B77ECD588. git diff --check exited 0.
