# CinchRT Project Rules

Project-specific build, toolchain, and runtime invariants derived from `RUN-20261126-001`–`003`.

## 1. Windows Sandbox Build & Test Execution

- **Initial dependency resolution**: The default command sandbox blocks `dl.google.com` and `repo1.maven.org` (`not allowed by policy`), and `.\gradlew.bat` writes lockfiles under `$env:USERPROFILE\.gradle`. Run initial dependency sync with `BypassSandbox: true` (`.\gradlew.bat :shared:jvmTest :androidApp:testDebugUnitTest --no-daemon`).
- **Offline inside-sandbox verification**: Once cached, invoke the unpacked `gradle.bat` directly with `--no-daemon --offline`, read-only host cache, temp writable homes, and `JAVA_TOOL_OPTIONS` so forked `TestWorker` JVMs receive Robolectric's offline path:
  ```powershell
  $gradleBat = (Resolve-Path "$env:USERPROFILE\.gradle\wrapper\dists\gradle-*-bin\*\gradle-*\bin\gradle.bat" | Select-Object -First 1).Path
  $env:GRADLE_USER_HOME = Join-Path $env:TEMP "cinchrt-gradle-home"
  $env:ANDROID_USER_HOME = Join-Path $env:TEMP "cinchrt-android-home"
  $env:GRADLE_RO_DEP_CACHE = "$env:USERPROFILE\.gradle\caches"
  $env:JAVA_TOOL_OPTIONS = "-Drobolectric.offline=true -Drobolectric.dependency.dir=$env:USERPROFILE\.m2\repository\org\robolectric\android-all-instrumented\14-robolectric-10818077-i7"
  & $gradleBat :shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline
  ```
- **Windows KMP/AGP cache & clean isolation**: Pass `"-Pkotlin.compiler.execution.strategy=in-process"` (quoted in PowerShell so `.` is not split) to prevent lingering `KotlinCompileDaemon` `FilePageCache` `.tab` locks across `--no-daemon` runs, run `:shared:clean` in a separate prior invocation rather than alongside `:androidApp:lintDebug`, and delete stale `shared/build/kotlin`, `shared/build/classes`, and `androidApp/build/kotlin` directories if `.tab` lock errors persist.

## 2. JDK 17 Toolchain, Java-21 AAR Isolation & Robolectric

- **Never run bare `java`**: `PATH` resolves JRE 15 before `JAVA_HOME` (JDK 17). Always use `.\gradlew.bat` / `gradle.bat` or `"$env:JAVA_HOME\bin\java.exe"`.
- **Keep `litertlm-android:0.19.1` isolated**: Published `litertlm-android` releases (`0.9.0`–`0.19.1`) ship Java 21 (v65) bytecode while `0.8.0` lacks required APIs — never downgrade `gradle/libs.versions.toml` to fix JDK 17 test errors. Isolate all `com.google.ai.edge.litertlm.*` classes inside `SdkLiteRtLmClient` (`LiteRtLmClient.kt`) behind pure-Kotlin DTOs/handles, annotate `Conversation.getBenchmarkInfo()` callers with `@OptIn(ExperimentalApi::class)`, and verify AAR compatibility via host-JVM unit tests before changing dependencies.
- **Pin Robolectric to API 34**: Annotate every Robolectric test class with `@Config(sdk = [34])` (`targetSdk = 36` rejects JDK 17), and inject `FakeInferenceEngine` via `AppContainer.createForTesting` when testing on JDK 17.
- **Robolectric horizontal overflow sizing**: Under `@Config(sdk = [34])` (default `mdpi`, `1dp = 1px`), Robolectric 4.16 `ShadowPaint` measures text at `1.0f px/char`. In Compose tests asserting `HorizontalScrollAxisRange` / `horizontalScroll` overflow (e.g., `MarkdownMessageContentTest`), invoke `maxValue()` as a function and size test strings above `containerWidthPx + paddingPx + scrollDelta` at `1px/char` (e.g., `>= 450-500` chars for a `240.dp` box with `120f` scroll), or narrow the container.
- **Robolectric Compose animation & `mainClock` idling**: Read `rememberInfiniteTransition` animated values exclusively inside `Modifier.graphicsLayer {}` (never during composition) and set `composeRule.mainClock.autoAdvance = false` when testing infinite animations. While `autoAdvance = false`, never call `performScrollTo()` (it calls `waitForIdle()` and hangs); keep targets in viewport and pump `mainClock.advanceTimeBy()` alongside `shadowOf(Looper.getMainLooper()).idle()`/`idleFor(...)`.
- **SSRF-protected `MockWebServer` URLs on Windows**: `MockWebServer.url("/path")` resolves to `https://127.0.0.1:<port>/path` on Windows, which `UrlSafetyValidator` intentionally rejects. In Robolectric/JVM tests exercising SSRF-hardened fetchers with a `localhost` test-port allowlist (e.g., `OkHttpWebPageFetcherTest`), construct `https://localhost:${server.port}/...` explicitly while reserving `127.0.0.1` URLs for SSRF-rejection assertions.

## 3. Concurrency & Validation Contracts

- **`NonCancellable` coroutine guard**: Immediately after any `withContext(NonCancellable)` cleanup block (e.g., `ActiveEngineManager.swapEngine`), call `currentCoroutineContext().ensureActive()` before starting new work or publishing shared state, and close newly created resources inside `withContext(NonCancellable)` on cancellation.
- **Validation & secret redaction boundary**: Reject control characters, non-ASCII, and internal whitespace in `KeystoreHfTokenStore.saveToken` without echoing secrets. Whenever storage/domain `require()` validation is tightened to throw `IllegalArgumentException`, audit and update all UI/ViewModel callers (e.g., `ModelsViewModel.saveHfToken`) to catch and surface safe UI errors, and catch `IllegalArgumentException` alongside `IOException` for HTTP header secret redaction.

## 4. Filesystem, Termux, Git & Agent Security Confinement

- **Java NIO `Files.walkFileTree` finite `maxDepth`**: `Files.walkFileTree` dispatches directories at `depth == maxDepth` (and `start` at `maxDepth = 0`) to `visitFile` rather than `preVisitDirectory`, and under `NOFOLLOW_LINKS` delivers symlinks-to-directories to `visitFile` with `attrs.isDirectory == false`. Short-circuit `maxDepth == 0` after start validation, guard `file == realStart`, and apply directory/ignored-dir/hidden/symlink filters plus `attrs.isDirectory` metadata in `visitFile` as well as `preVisitDirectory`.
- **Termux shell symlink & canonical confinement**: Lexical `WorkspacePathConfiner` checks alone do not block symlinks in POSIX shell commands. Pair them with `[ ! -L "$target" ]`, ancestor canonicalization before `mkdir -p`, `cd -P`/`pwd -P` canonical root prefix verification, and `find ... -type l -prune` in shell-backed Termux file drivers.
- **SSH/Git URL sub-component option-injection guard**: When validating `ssh://` repository URLs, enforce `!startsWith("-")` and strict character allowlists (`^[A-Za-z0-9._-]+$`) on `userInfo` in addition to `hostPort`, paths, and full-URL prefixes.
- **Override model-supplied `dryRun` flags at HITL boundaries**: Never pass model-supplied `dryRun` arguments straight through HITL-gated tools (`AgentLoopController` / `apply_patch`). Force `dryRun = true` when generating pre-approval `InlineDiffPreview`s so a model-supplied `false` cannot mutate disk before approval, and force `dryRun = false` on post-approval (and `SESSION_TRUST`) execution so a model-supplied `true` cannot invert an approved write; add adversarial tests covering both overrides.
