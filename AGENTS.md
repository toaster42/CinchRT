# CinchRT Project Rules

Project-specific build, toolchain, and runtime invariants derived from `RUN-20261126-001`.

## 1. Windows Sandbox Build & Test Execution

- **Initial dependency resolution**: The default command sandbox blocks `dl.google.com` and `repo1.maven.org` (`not allowed by policy`), and `.\gradlew.bat` writes lockfiles under `$env:USERPROFILE\.gradle`. Run initial dependency sync with `BypassSandbox: true` (`.\gradlew.bat :shared:jvmTest :androidApp:testDebugUnitTest --no-daemon`).
- **Offline inside-sandbox verification**: Once cached, invoke the unpacked `gradle.bat` directly with `--no-daemon --offline`, read-only host cache, temp writable homes, and `JAVA_TOOL_OPTIONS` so forked `TestWorker` JVMs receive Robolectric's offline path:
  ```powershell
  $gradleBat = (Resolve-Path "$env:USERPROFILE\.gradle\wrapper\dists\gradle-*-bin\*\gradle-*\bin\gradle.bat" | Select-Object -First 1).Path
  $env:GRADLE_USER_HOME = Join-Path $env:TEMP "cinchrt-gradle-home"
  $env:ANDROID_USER_HOME = Join-Path $env:TEMP "cinchrt-android-home"
  $env:GRADLE_RO_DEP_CACHE = "$env:USERPROFILE\.gradle\caches"
  $env:JAVA_TOOL_OPTIONS = "-Drobolectric.offline=true -Drobolectric.dependency.dir=$env:USERPROFILE\.m2\repository\org\robolectric\android-all-instrumented\14-robolectric-10818077-i7"
  & $gradleBat :shared:jvmTest --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug --no-daemon --offline
  ```

## 2. JDK 17 Toolchain, Java-21 AAR Isolation & Robolectric

- **Never run bare `java`**: `PATH` resolves JRE 15 before `JAVA_HOME` (JDK 17). Always use `.\gradlew.bat` / `gradle.bat` or `"$env:JAVA_HOME\bin\java.exe"`.
- **Keep `litertlm-android:0.19.1` isolated**: Published `litertlm-android` releases (`0.9.0`–`0.19.1`) ship Java 21 (v65) bytecode while `0.8.0` lacks required APIs — never downgrade `gradle/libs.versions.toml` to fix JDK 17 test errors. Isolate all `com.google.ai.edge.litertlm.*` classes inside `SdkLiteRtLmClient` (`LiteRtLmClient.kt`) behind pure-Kotlin DTOs/handles, annotate `Conversation.getBenchmarkInfo()` callers with `@OptIn(ExperimentalApi::class)`, and verify AAR compatibility via host-JVM unit tests before changing dependencies.
- **Pin Robolectric to API 34**: Annotate every Robolectric test class with `@Config(sdk = [34])` (`targetSdk = 36` rejects JDK 17), and inject `FakeInferenceEngine` via `AppContainer.createForTesting` when testing on JDK 17.

## 3. Concurrency & Validation Contracts

- **`NonCancellable` coroutine guard**: Immediately after any `withContext(NonCancellable)` cleanup block (e.g., `ActiveEngineManager.swapEngine`), call `currentCoroutineContext().ensureActive()` before starting new work or publishing shared state, and close newly created resources inside `withContext(NonCancellable)` on cancellation.
- **Validation & secret redaction boundary**: Reject control characters, non-ASCII, and internal whitespace in `KeystoreHfTokenStore.saveToken` without echoing secrets. Whenever storage/domain `require()` validation is tightened to throw `IllegalArgumentException`, audit and update all UI/ViewModel callers (e.g., `ModelsViewModel.saveHfToken`) to catch and surface safe UI errors, and catch `IllegalArgumentException` alongside `IOException` for HTTP header secret redaction.
