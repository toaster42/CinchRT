---
name: cinchrt-desktop-kmp
description: >-
  Use when modifying CinchRT KMP module wiring (:composeApp, :jvm-services,
  :desktopApp), AGP 9 hierarchy templates, Compose Desktop jpackage/jlink
  packaging, WiX AppImage builds, litertlm-jvm trimming, ProcessBuilder JDK tool
  probes, or Swing EDT / CoroutineStart.LAZY concurrency. Don't use for pure
  Android Robolectric/OkHttp UI work (:androidApp only) or non-CinchRT repos.
---

# CinchRT Desktop KMP & Packaging Playbook

Verified build, packaging, and concurrency runbooks derived from `RUN-20261208-001` (`SPEC-008`) and `RUN-20261209-001` (`SPEC-009`).

## 1. AGP 9 KMP Hierarchy & Cross-Module `ViewModel` API

1. **AGP 9 `jvmAndAndroidMain` hierarchy (`composeApp/build.gradle.kts`)**:
   - Under `com.android.kotlin.multiplatform.library` + `jvm("desktop")`, `withAndroidTarget()` only matches legacy `KotlinAndroidTarget` and silently disconnects `androidMain` (`:composeApp:compileAndroidMain` prints `NO-SOURCE` and produces an empty `classes.jar`).
   - Wire `jvmAndAndroidMain` with:
     ```kotlin
     applyDefaultHierarchyTemplate {
         common {
             group("jvmAndAndroid") {
                 withCompilations { it.target.platformType == org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.androidJvm }
                 withJvm()
             }
         }
     }
     ```
   - Validation: confirm `:composeApp:compileAndroidMain` does not emit `NO-SOURCE` and `classes.jar` is non-empty.
2. **Public `ViewModel` supertype visibility**:
   - Whenever `:composeApp` exposes `ViewModel` subclasses to `:desktopApp`, declare `api(libs.androidx.lifecycle.viewmodel)` (not only `implementation(...)`).
   - Run an online Gradle sync (`BypassSandbox: true`) immediately after switching `implementation(...)` -> `api(...)` so downstream modules cache transitive artifacts before `--offline` runs.

## 2. Compose Desktop `1.10.3` `jpackage`, `jlink` & Cross-OS Verification

1. **CRITICAL — `jdk.management` vs `java.management` (`NoClassDefFoundError`)**:
   - `com.sun.management.OperatingSystemMXBean` lives in `jdk.management`, NOT `java.management`. Unit tests pass on full JDK 21 while packaged executables crash on startup unless `"jdk.management"` is listed in `compose.desktop.application.nativeDistributions.modules(...)`.
   - Gate packaging (`packagePortableZip` / installers) on `verifyPackagedRuntimeModules`: run `jdeps --multi-release 21 --print-module-deps` across packaged `app/*.jar` files AND execute a `java --limit-modules <runtime/release MODULES>` startup probe instantiating `DesktopAppContainer.createProduction` + `viewModelFactory.createAll()`.
2. **Trailing `afterEvaluate` for JDK 21, `AppImage` WiX bypass & `litertlm-jvm` trimming**:
   - Compose Desktop `1.10.3` registers an `afterEvaluate` hook that resets `javaHome`/`jdkHome` to the daemon's JDK 17 and attaches `unzipWix -> downloadWix` to `TargetFormat.AppImage` (`AbstractJPackageTask.jvmToolEnvironment()` reads `wixToolsetDir` on Windows).
   - Resolve JDK 21 via `javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }`, set `packageVersion` to `>= 1.0.0`, and configure a **trailing `afterEvaluate`** block to:
     - Set `AbstractJvmToolOperationTask.javaHome` and `AbstractCheckNativeDistributionRuntime.jdkHome` to `jdk21HomeProvider`.
     - On Windows for `createDistributable`, detach `unzipWix` from `dependsOn` and point `wixToolsetDir` at a created empty directory so `packagePortableZip` runs offline without WiX.
     - Rewire `AbstractJPackageTask.files` from `files.from.toList()` into a fresh `objects.fileCollection()` excluding `litertlm-jvm-*.jar` plus the `trimLiteRtLmJarForCurrentOs` JAR (never call `files.setFrom(files.filter { ... })`, which forms a self-referential cycle).
3. **Cross-OS `jpackage` layouts & `ProcessBuilder` env scrubbing**:
   - Probe all three OpenJDK `ApplicationLayout` layouts in Gradle app-image verification tasks:
     - Windows: `<App>/app` + `<App>/runtime/release`
     - Linux: `<App>/lib/app` + `<App>/lib/runtime/release`
     - macOS: `<App>.app/Contents/app` + `<App>.app/Contents/runtime/Contents/Home/release`
   - When spawning `jdeps`, `javac`, or `java` from `ProcessBuilder`, remove `JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS`, and `JDK_JAVA_OPTIONS` from `environment()`, keep stdout/stderr separate (drain stderr on a daemon thread), and parse stdout only so `Picked up JAVA_TOOL_OPTIONS:` banners do not corrupt module lists.

## 3. Desktop Concurrency & Cancellation Guards

1. **Swing EDT `Window(onCloseRequest)` shutdown**:
   - `DesktopAppContainer.appScope` binds coroutines to `Dispatchers.Main.immediate` (`SwingDispatcher`), so `runBlocking { container.shutdown() }` on the Swing EDT deadlocks `ActiveEngineManager.unload()` on `job.join()`.
   - Guard `onCloseRequest` with an `AtomicBoolean`, hide the window immediately, execute bounded `withTimeoutOrNull` `shutdown()` on a background thread, and invoke `exitApplication()` back on the EDT via `SwingUtilities.invokeLater`.
2. **`CoroutineStart.LAZY` & Cancel/Restart Race (`DesktopGpuAcceleratorSetupController`)**:
   - Call `createdJob.start()` **before** releasing `synchronized(lock)` (`NEW` jobs have `isActive == false`).
   - Check in-flight status via `!job.isCompleted && !job.isCancelled` (not `job.isActive`).
   - Serialize prior cancelled jobs with `cancelAndJoin()` before launching new downloads, clean up state in `invokeOnCompletion` for pre-dispatch cancellations, gate `NonCancellable` and trailing `cancelDownload()` refreshes on captured generation IDs, and use UUID-scoped temp archive filenames (`WindowsDxcDownloader`).

## Validation Checklist

- Offline 5-module test & lint suite passes with `-Dskiko.data.path` and `--max-workers=1`:
  `:shared:jvmTest --rerun :jvm-services:test --rerun :composeApp:desktopTest --rerun :desktopApp:test --rerun :androidApp:testDebugUnitTest --rerun :androidApp:lintDebug :androidApp:assembleDebug`
- Packaging gate passes with `BypassSandbox: true`:
  `.\gradlew.bat :desktopApp:createDistributable :desktopApp:verifyPackagedRuntimeModules :desktopApp:packagePortableZip "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline`
