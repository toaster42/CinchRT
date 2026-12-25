# CinchRT Developer Setup Guide

This guide covers setting up a local development environment, running tests/lint/builds across macOS, Linux, and Windows, configuring the Termux execution bridge, managing on-device `.litertlm` models, and understanding how CI debug APKs differ from planned production signed releases.

---

## Optional API Chat

1. Open **Models → API settings** on Android or Desktop, or use **API settings** in an unconfigured Chat. No installed model is required.
2. For hosted use, enter `https://api.example.org/proxy/v1`, replace `example-model` with the server’s exact model ID and enter a bearer key if required. Include the version prefix. CinchRT appends `/chat/completions` once.
3. For a local server listening on port 8080, use `http://127.0.0.1:8080/v1` and the served model ID. On a phone, loopback reaches the phone. To reach a workstation, bind the server to its private interface, allow the phone through its firewall and use a literal address such as `http://192.168.1.20:8080/v1`. Android LAN streaming is provisional pending a physical device test.
4. **Save** stores one protected connection without contacting the provider. Choose **Chat → API**, check the full URL and model, then select **Use API**. The server receives the current message and previous successful messages and replies from this conversation. Charges may apply. Local chats, agent tools, benchmarks, thinking settings and workspace content stay local. Text you paste is sent.
5. **Stop** preserves partial output but excludes the exchange from future requests. **Clear Chat** clears this conversation. **Local** restores your local draft and transcript. Each launch starts in Local. To edit or forget, return to Models. Confirming either discards the API draft and transcript. A blank key retains a saved key only for the same URL. Select **Clear saved key** to remove it.

Prefer HTTPS with a trusted certificate. Plain HTTP requires explicit activation and permits only localhost, 127.0.0.1, [::1] or dotted IPv4 in 10/8, 172.16/12 and 192.168/16. Anyone on the network path can read or modify messages and see any key. Use HTTPS for DNS names on a LAN. Check local network permissions if access is denied. Redirects and proxies are disabled.

The endpoint must accept a streaming Chat Completions POST and send UTF-8 SSE text in choice zero with a final `[DONE]` or normal stop and clean close. Tool requests, attachments, discovery and the Responses API are unsupported. Check the key on 401/403, URL prefix and model on 404, and wait after 429 or server errors. No automatic retry occurs. Check connectivity after 15 seconds connecting or 90 seconds idle. Clear Chat or shorten your prompt above 1 MiB encoded. Ask for shorter answers if an event exceeds 256 KiB or a response exceeds 4 MiB.

## 1. Prerequisites & Toolchain Versions

CinchRT is a Kotlin Multiplatform (`:shared`) + Jetpack Compose Material 3 Adaptive (`:androidApp`) project with the following pinned toolchain (`gradle/libs.versions.toml`, `androidApp/build.gradle.kts`, `shared/build.gradle.kts`):

| Component | Version / Requirement | Notes |
| :--- | :--- | :--- |
| **JDK** | **JDK 17** (e.g., Eclipse Temurin 17) | Required by `:shared` (`jvmToolchain(17)`), AGP, and Robolectric. Set `JAVA_HOME` to JDK 17. |
| **Android SDK** | `compileSdk 36.1` (`release(36)` minor `1`), `targetSdk 36`, `minSdk 26` | Install Android SDK Platform 36 (minor 1) and Android SDK Build-Tools via Android Studio SDK Manager or `sdkmanager`. |
| **Gradle Wrapper** | **Gradle `9.3.1`** (`gradle-9.3.1-bin.zip`) | Checked into `gradle/wrapper/` and verified automatically via `distributionSha256Sum` (`b266d5ff6b90eada6dc3b20cb090e3731302e553a27c5d3e4df1f0d76beaff06`). No global Gradle install required. |
| **AGP / Kotlin** | AGP `9.0.1`, Kotlin `2.3.10` | Managed via `gradle/libs.versions.toml`. |
| **Runtime & Test** | LiteRT-LM `0.19.1`, Compose BOM `2026.02.00`, Robolectric `4.16` | Host-JVM UI tests pin `@Config(sdk = [34])` and use `FakeInferenceEngine`. |

---

## 2. Clone, Build & Verify

### macOS & Linux

```bash
git clone https://github.com/<org-or-user>/CinchRT.git
cd CinchRT
chmod +x ./gradlew

# Run shared JVM unit tests, Android Robolectric unit tests, lint, and debug APK build
./gradlew :shared:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug --no-daemon
```

### Windows (PowerShell)

```powershell
git clone https://github.com/<org-or-user>/CinchRT.git
cd CinchRT

# Ensure JDK 17 is active in this shell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17.0.x-hotspot"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"

# Run shared JVM unit tests, Android Robolectric unit tests, lint, and debug APK build
.\gradlew.bat :shared:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug --no-daemon
```

The debug APK is written to:

```text
androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

To install onto a connected device with USB debugging enabled:

```bash
adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

> **Note:** Both CI and local `:androidApp:assembleDebug` builds now share the static debug keystore at `androidApp/debug.keystore`, so `adb install -r` works across static-key debug builds. If an older ephemeral-key debug APK (or a differently signed build) is already installed on the device, Android will reject `adb install -r` with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`—see [Section 6](#6-debug-apks-vs-planned-production-release-signing) to export your models before uninstalling.

---

## 3. Windows & Host-JVM Troubleshooting

- **`JAVA_HOME` vs older `java` on `PATH`**: On Windows, an older JRE/JDK earlier in `PATH` can shadow `JAVA_HOME` if you invoke bare `java`. Always run `.\gradlew.bat` (or `"$env:JAVA_HOME\bin\java.exe"`) and prepend `$env:JAVA_HOME\bin` (JDK 17) to `PATH`.
- **KMP / AGP Kotlin compiler daemon `.tab` file locks on Windows**: Across `--no-daemon` builds, `KotlinCompileDaemon` can occasionally hold `FilePageCache` `.tab` file locks. Pass the in-process compiler flag (quoted in PowerShell so `.` is not split):
  ```powershell
  .\gradlew.bat :shared:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon
  ```
  If clean builds are needed, run `.\gradlew.bat :shared:clean --no-daemon` as a separate command *before* `:androidApp:lintDebug`, and delete stale `shared/build/kotlin`, `shared/build/classes`, or `androidApp/build/kotlin` directories if `.tab` lock errors persist.
- **Robolectric `@Config(sdk = [34])` & `litertlm-android:0.19.1` on JDK 17**:
  - `litertlm-android:0.19.1` ships Java 21 bytecode, which is intentionally isolated behind pure-Kotlin contracts inside `SdkLiteRtLmClient`. Host-JVM unit/UI tests run against `FakeInferenceEngine` via `AppContainer.createForTesting`. Do **not** downgrade `litertlm` in `gradle/libs.versions.toml`.
  - Robolectric tests are pinned to `@Config(sdk = [34])` because `targetSdk = 36` rejects JDK 17.
  - For offline test runs (after an initial online Gradle + Robolectric dependency sync), pass Robolectric's local `.m2` instrumented JAR path via `JAVA_TOOL_OPTIONS` so forked `TestWorker` JVMs stay offline:
    ```powershell
    $env:JAVA_TOOL_OPTIONS = "-Drobolectric.offline=true -Drobolectric.dependency.dir=$env:USERPROFILE\.m2\repository\org\robolectric\android-all-instrumented\14-robolectric-10818077-i7"
    .\gradlew.bat :shared:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug "-Pkotlin.compiler.execution.strategy=in-process" --no-daemon --offline
    ```

---

## 4. Termux Bridge Setup (On-Device Shell, Git & Test Runners)

CinchRT executes on-device shell commands, Git operations, linters, and build/test runners through Termux's `RUN_COMMAND_SERVICE` (with Android 14+ `PendingIntent` nonce verification).

1. **Install Termux**: Install Termux from F-Droid or official Termux GitHub Releases (do not mix Play Store and F-Droid Termux packages/plugins, as their signatures differ).
2. **Grant `com.termux.permission.RUN_COMMAND`**:
   - Open CinchRT -> **Workspace** tab, and tap the permission prompt on the Termux Bridge card, **or**
   - Open Android **Settings -> Apps -> CinchRT -> Permissions -> Additional permissions** and allow **Run commands in Termux environment** (`com.termux.permission.RUN_COMMAND`).
3. **Allow external app invocations in Termux**: Open Termux and run:
   ```bash
   mkdir -p ~/.termux && echo "allow-external-apps=true" >> ~/.termux/termux.properties && termux-reload-settings
   ```
4. **Verify readiness in CinchRT**: Return to CinchRT's **Workspace** tab and tap **Refresh** on the Termux Bridge diagnostic card. CinchRT runs a non-destructive `echo cinchrt-ready` probe and reports **`Termux Bridge Verified`** (or **`Termux Bridge Ready`**) when configured properly.

---

## 5. On-Device `.litertlm` Models (Download, HF Token, SAF Import & Export)

CinchRT stores installed `.litertlm` model bundles in app-private storage (`filesDir/models/`).

### Downloading from the Curated Catalog
- Open the **Models** tab to browse the bundled catalog (2B–9B mobile models such as Gemma 4 E2B, Qwen 2.5 Coder 3B, Gemma 4 E4B, Qwen 3.5 9B, plus experimental Gemma 4 26B A4B).
- Downloads use WorkManager + OkHttp resumable HTTP `Range` transfers and verify SHA-256 checksums against catalog metadata.
- In **Chat** and **Benchmark**, `Auto` backend selection defaults to **`GPU -> NPU -> CPU`** (automatically falling back if a hardware delegate is unavailable), or you can pin `GPU`, `NPU`, or `CPU` explicitly.

### Optional Hugging Face PAT (for Gated Models)
- Gated models (such as `gemma-4-26b-a4b-it-int4`) require a Hugging Face Personal Access Token (PAT).
- Tap **HF Token** in the **Models** tab to save your token. It is encrypted at rest using **Android Keystore** (`AES256-GCM`) and transmitted only over HTTPS to allowlisted Hugging Face domains (`huggingface.co`, `hf.co`, `*.huggingface.co`).

### Importing Local `.litertlm` Files (SAF)
- Tap **Import .litertlm** in the **Models** tab to pick a `.litertlm` file from device storage via Android's Storage Access Framework (SAF) and copy it into `filesDir/models/`.

### Exporting Installed Models (SAF) — Essential Before Debug APK Upgrades
- Tap **Export** on any installed model card in the **Models** tab to stream-copy the `.litertlm` file out to shared/external storage (via `CreateDocument`, prefilled as `<model-id>.litertlm`) using bounded 64 KB chunks without buffering gigabytes in RAM.
- **Always export installed models before uninstalling or switching between CI debug builds and local debug builds**, then re-import them offline using **Import .litertlm** afterward so you do not have to re-download multi-GB models.

---

## 6. Debug APKs vs Planned Production Release Signing

### Current CI Artifacts (Ephemeral Debug Key — Testing Only)
The GitHub Actions workflow [`.github/workflows/release-debug-apk.yml`](../.github/workflows/release-debug-apk.yml) runs `:shared:jvmTest :androidApp:testDebugUnitTest :androidApp:assembleDebug --no-daemon` and publishes:
- `cinchrt-<tag-or-sha>-debug.apk`
- `cinchrt-<tag-or-sha>-debug.apk.sha256`

When triggered for a semver-like release tag (`vMAJOR.MINOR.PATCH`), the workflow sets the APK's Android `versionName` to the tag without its leading `v` and derives `versionCode = MAJOR * 1000000 + MINOR * 1000 + PATCH` (for example `v0.8.1` becomes `versionName = 0.8.1`, `versionCode = 8001`). It passes these via `-Pcinchrt.androidVersionName=...` and `-Pcinchrt.androidVersionCode=...`; local builds default to `0.1.0` / `1`.

Before installing a downloaded artifact, verify its SHA-256 checksum:

```bash
# macOS / Linux
sha256sum -c cinchrt-<tag-or-sha>-debug.apk.sha256
```

```powershell
# Windows (PowerShell)
Get-FileHash .\cinchrt-<tag-or-sha>-debug.apk -Algorithm SHA256
Get-Content .\cinchrt-<tag-or-sha>-debug.apk.sha256
```

**Important caveats for CI debug APKs:**
1. **Not production-signed:** Each CI run signs `:androidApp:assembleDebug` with the repository's **static debug keystore** (`androidApp/debug.keystore`, SHA-256 `C5:7C:89:15:8B:B2:22:E4:AD:F1:0B:19:B8:C0:4A:0F:35:B2:D7:52:23:E7:BC:31:D5:D5:BF:19:23:4E:FD:92`). These APKs are intended strictly for testing and development.
2. **Upgrading across keystores:** Static-key debug APKs share a signing identity across CI and local `:androidApp:assembleDebug` builds, allowing in-place upgrades. However, if you are upgrading from an older ephemeral-key debug APK (or switching to/from a production release), uninstalling the existing app is required and deletes app-private `filesDir/models/`. Use **SAF Export** in the **Models** tab first.

### Planned Production Signed-Release Process
Once production releases are enabled, signing will follow a maintainer-managed release pipeline (keys are never committed to the repository):
1. A project maintainer generates and securely backs up a dedicated release/upload keystore offline.
2. Keystore material and credentials (`KEYSTORE_BASE64`, store password, key alias, key password) are configured as **GitHub Encrypted Secrets** in repository settings.
3. The release workflow decodes the keystore ephemerally in CI memory/temp space, wires Android `signingConfigs.release`, and builds `:androidApp:assembleRelease` / `:androidApp:bundleRelease` so users receive a consistent signing identity that preserves `filesDir/models/` across upgrades.
