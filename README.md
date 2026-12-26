# CinchRT

**An on-device, agentic mobile coding harness powered by LiteRT.**

![Status](https://img.shields.io/badge/status-active%20development-blue)
![Platform](https://img.shields.io/badge/platform-Android-green)
![Runtime](https://img.shields.io/badge/runtime-LiteRT-orange)
![License](https://img.shields.io/badge/license-PolyForm%20Noncommercial%201.0.0-lightgrey)

---

## Overview

**CinchRT** brings full agentic software development to mobile devices. Built around a local-first architecture using **LiteRT** (inspired by the on-device runtime patterns of Google Edge Gallery), CinchRT lets developers inspect repositories, plan changes, apply diffs, and run tests directly from their phone or foldable—without requiring a constant cloud connection.

Chat starts in Local on Android and Desktop. You can explicitly select an OpenAI-compatible text server without installing a model. There is no automatic fallback.

> **Project Status:** Active Development — Phases 1, 1.5, 2, 3A (Agentic Loop, HITL Gates, Thinking/Tool Timelines & Web Tools), and 3B-1 (MCP Client & Custom Tools) implemented; next up: Phase 3B-2 (Mini-IDE / `SPEC-007`).

---

## Optional API Chat

Open **Models → API settings**. Enter a base URL such as `https://api.example.org/v1`, your server’s model ID and an optional bearer key. Save, then choose **API → Use API** in Chat. Saving makes no inference request. The selected server receives your messages and prior successful replies in this API conversation and may charge for them. Local drafts, workspace data and agent tools stay separate.

For a server on this device use `http://127.0.0.1:8080/v1`. A phone needs the workstation’s private IPv4 address, for example `http://192.168.1.20:8080/v1`. Android LAN support awaits physical device verification. Prefer HTTPS. With HTTP, anyone on the network path can read or change messages and see the key.

Only streaming Chat Completions text is supported. Requests are limited to 1 MiB, events to 256 KiB and responses to 4 MiB. See [API setup and troubleshooting](docs/DEVELOPER_SETUP.md#optional-api-chat).

## Getting Started / Developer Setup

New contributors and testers should start with the **[Developer Setup Guide](docs/DEVELOPER_SETUP.md)**, which covers:

* **Prerequisites & Verification:** JDK 17 (`JAVA_HOME`), Android SDK (`compileSdk 36.1`, `targetSdk 36`, `minSdk 26`), and the SHA-256-verified Gradle `9.3.1` wrapper (`./gradlew :shared:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug --no-daemon`), plus Windows troubleshooting pointers.
* **Termux & `.litertlm` Models:** Setting up Termux `RUN_COMMAND_SERVICE` (`allow-external-apps=true`), downloading or importing `.litertlm` models (with optional Android Keystore-encrypted Hugging Face PATs), and exporting models via SAF.
* **Debug APKs vs Planned Production Signing:** CI builds (`cinchrt-*-debug.apk` from [`.github/workflows/release-debug-apk.yml`](.github/workflows/release-debug-apk.yml)) and local `:androidApp:assembleDebug` builds are signed with the repository's **static debug keystore** ([`androidApp/debug.keystore`](androidApp/debug.keystore), SHA-256 `C5:7C:89:15:8B:B2:22:E4:AD:F1:0B:19:B8:C0:4A:0F:35:B2:D7:52:23:E7:BC:31:D5:D5:BF:19:23:4E:FD:92`) for testing and development only—not production-signed releases. Sharing this static debug key allows in-place upgrades across CI and local debug builds; however, upgrading from an older ephemeral-key debug APK (or switching to/from a production release) still requires uninstalling first, which replaces app-private `filesDir/models/`, so always **Export** installed models via SAF in the **Models** tab beforehand. Production releases are planned to use a maintainer-managed release keystore stored in GitHub Encrypted Secrets (`:androidApp:assembleRelease`).

---

## Key Features

### On-Device Inference & Model Management
* **LiteRT Acceleration:** Hardware-accelerated local inference leveraging mobile **GPU and NPU** delegates (`Auto` defaults to `GPU -> NPU -> CPU` with automatic fallback).
* **In-App Model Manager:** Browse, download, and manage quantized coding models directly inside the app, with Android SAF `.litertlm` import/export and Keystore-protected Hugging Face PATs.
* **Optional API Chat (Phase 4):** Explicit selection of one streaming Chat Completions server.

### Agentic Coding & Safety
* **Tool Calling, MCP & Custom Tools:** Built-in coding tools, connectivity-aware **web search & URL retrieval** (`web_search`, `fetch_url`) with hardened IANA SSRF/DNS-pinning protections, **Model Context Protocol (MCP)** client support (Termux stdio + Streamable HTTP/SSE), and user-defined custom tools.
* **Transparent Reasoning & Tool Traces:** Collapsible **thinking trace** accordions (via LiteRT-LM's `thought` channel + budget control) and inline **tool call timeline** cards inside chat.
* **Human-in-the-Loop (HITL):** Configurable approval gates before the agent writes files, applies patches, fetches URLs, or executes shell commands.

#### Experimental small-context agent

Android and desktop use **Legacy** by default. The **Bounded** strategy is an internal option for scripted local agent tests. There is no settings switch. Ordinary chat and API chat do not use the harness.

Bounded keeps up to 128 records and 1 MiB of sanitized UTF-8 tool output in memory for one turn. The timeline distinguishes a shortened preview from missing output. The agent can use `read_trace` or `search_trace` to recover captured text under the current approval policy. It cannot recover bytes the tool never supplied. The store closes when the turn ends or the workspace changes. Chat history and tool allocations have separate memory costs.

Script defaults allow six rounds, seven generations, eight external actions, four retrievals, 28,672 cumulative tokens and 120 seconds of active work. Approval wait is excluded. If required input cannot fit, shorten the request or disable unused tools. Native LiteRT window and generation controls remain unverified, so selecting Bounded there stops before inference. To roll back a developer trial, select Legacy for **new turns**. See the [implementation status and test profiles](docs/SMALL_CONTEXT_IMPLEMENTATION_PLAN.md#implementation-status).

### Workspace & Execution
* **Flexible Project Access:** Open local device directories or clone repositories directly via built-in Git integration.
* **Termux Integration:** Execute shell commands, build scripts, linters, and test suites on-device by bridging into Termux.

### Mobile-First, Adaptive UX
* **Chat-First with Streaming Markdown & Inline Diffs:** Prefix-stable streaming Markdown (including GFM pipe tables) and reviewable inline diff previews for rapid accept/reject cycles.
* **Backed by a Mini-IDE (Upcoming — Phase 3B-2 / `SPEC-007`):** Drop seamlessly from chat into a lightweight file tree and code editor whenever you want manual control.
* **Adaptive Layouts:** Designed first for standard phones, with responsive layouts built to take advantage of foldables, tablets, and larger screens.

---

## High-Level Architecture

```text
+-------------------------------------------------------------------+
|                        CinchRT Mobile UI                          |
|     [ Chat & Inline Diffs ]  <--->  [ Mini-IDE & File Tree ]      |
|             (Phone-First / Foldable-Adaptive Layout)              |
+-------------------------------------------------------------------+
                                  |
                                  v
+-------------------------------------------------------------------+
|                      Agentic Coding Harness                       |
|   [ Task Loop ]  [ HITL Approval Gates ]  [ MCP & Custom Tools ]  |
+-------------------------------------------------------------------+
           |                                             |
           v                                             v
+----------------------------+            +-------------------------+
|      Inference Layer       |            |   Workspace & Runtime   |
|  - LiteRT (GPU + NPU)      |            |  - Local Folders & Git  |
|  - Model Manager / Bundles |            |  - Termux Exec Bridge   |
|  - Cloud Fallback (Opt.)   |            +-------------------------+
+----------------------------+
```

---

## Initial Reference Target

While CinchRT is intended to support a range of Android devices and LiteRT-compatible models over time, initial development and benchmarking will target:

* **Device:** Google Pixel Fold
* **Acceleration:** GPU + NPU via LiteRT
* **Primary Model:** Gemma 4-26B

---

## Platform & Tech Stack

* **Target OS:** Android (`minSdk 26`, `compileSdk 36.1`, `targetSdk 36`)
* **Implementation Stack:** Kotlin Multiplatform (`:shared` pure-Kotlin core) + Native Android Jetpack Compose & Material 3 Adaptive (`:androidApp`) + LiteRT-LM Android SDK (`com.google.ai.edge.litertlm:litertlm-android` `0.19.1`)
* **Build Toolchain:** JDK 17 + Gradle `9.3.1` wrapper (SHA-256 verified) + AGP `9.0.1` + Kotlin `2.3.10`
* **Execution Environment:** Termux (`RUN_COMMAND_SERVICE` bridge for local shell, Git, build tools, and test runners) + Android SAF (`DocumentsProvider`)

---

## Roadmap

### Phase 0: Concept & Architecture
- [x] Finalize Android/KMP tech stack and LiteRT-LM integration strategy
- [x] Define core tool schemas and adaptive phone/foldable layout architecture

### Phase 1: Runtime & Model Management (`SPEC-001`)
- [x] Integrate LiteRT-LM runtime with NPU / GPU / CPU delegation (`Auto` fallback + `Strict` benchmark pinning)
- [x] Build in-app model manager (curated 2B–9B + experimental 26B catalog, resumable SHA-256 downloads, Keystore HF PAT, and local SAF `.litertlm` importer)
- [x] Build adaptive Chat & Benchmark harness with tool-call JSON conformance probes
- [ ] Complete on-device Pixel Fold hardware benchmark pass (including experimental Gemma 4-26B)

### Phase 1.5: Streaming Chat UX (`SPEC-002` & `SPEC-006`)
- [x] Add zero-dependency prefix-stable streaming Markdown & monospace code block renderer
- [x] Add ~50 ms token batching, pre-TTFT typing indicator, off-screen `"Streaming below"` pill, and per-message Copy button
- [x] Backlog polish: GFM Markdown tables (`#6`), streaming SAF `.litertlm` model export (`#7`), and GPU-first `Auto` backend default (`#3`)

### Phase 2: Workspace & Termux Bridge (`SPEC-003`)
- [x] Implement Termux POSIX + SAF local folder workspaces and local Git workflows (clone, status, diff, branch, commit)
- [x] Build Termux `RUN_COMMAND_SERVICE` execution and test output capture bridge with Android 14+ nonce security
- [x] Add core `list_files`, `read_file`, `search_files`, `apply_patch` (`dryRun` + atomic apply), `run_command`, `git_status`, and `git_diff` tools behind `:shared` `ToolRegistry`

### Phase 3: Agentic UX, Reasoning Traces, MCP & Mini-IDE
- [x] Wire autonomous multi-step agent loop into Chat with inline diff previews and HITL approval gates (Phase 3A)
- [x] Add collapsible thinking trace accordions (LiteRT-LM `thought` channel + budget control) and inline tool call timeline cards (`#11`, Phase 3A)
- [x] Add connectivity-aware web search and URL retrieval tools (`web_search`, `fetch_url`) with hardened IANA SSRF & DNS-pinning protections (`#10`, `#16`, Phase 3A)
- [x] Add MCP client support (Termux stdio + Streamable HTTP/SSE) and user-defined custom tool definitions (Phase 3B-1)
- [ ] Implement backing mini-IDE (file explorer + code viewer/editor) (Phase 3B-2 / `SPEC-007`)

### Phase 4: Hybrid Cloud & Adaptive Polish
- [ ] Manual API Chat implemented, pending Android LAN hardware verification (SPEC-012)
- [ ] Add optional remote/cloud model fallbacks and orchestrator hooks
- [ ] Refine dual-pane / unfolded layouts for foldables and tablets

---

## License

This project is licensed under the **PolyForm Noncommercial License 1.0.0**.

See [LICENSE.md](LICENSE.md) or [polyformproject.org/licenses/noncommercial/1.0.0](https://polyformproject.org/licenses/noncommercial/1.0.0) for full terms.
