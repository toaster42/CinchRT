# CinchRT

**An on-device, agentic mobile coding harness powered by LiteRT.**

![Status](https://img.shields.io/badge/status-active%20development-blue)
![Platform](https://img.shields.io/badge/platform-Android-green)
![Runtime](https://img.shields.io/badge/runtime-LiteRT-orange)
![License](https://img.shields.io/badge/license-CC%20BY--NC--SA%204.0-lightgrey)

---

## Overview

**CinchRT** brings full agentic software development to mobile devices. Built around a local-first architecture using **LiteRT** (inspired by the on-device runtime patterns of Google Edge Gallery), CinchRT lets developers inspect repositories, plan changes, apply diffs, and run tests directly from their phone or foldable—without requiring a constant cloud connection.

When heavier reasoning or remote orchestration is needed, CinchRT is designed to seamlessly bridge to optional cloud fallbacks and remote orchestrators, keeping your mobile device as the primary control center.

> **Project Status:** Active Development — Phases 1, 1.5, and 2 implemented; preparing Phase 3 (Agentic UX, Thinking/Tool Timelines & Mini-IDE).

---

## Key Planned Features

### On-Device Inference & Model Management
* **LiteRT Acceleration:** Hardware-accelerated local inference leveraging mobile **GPU and NPU** delegates.
* **In-App Model Manager:** Browse, download, and manage quantized coding models directly inside the app, with full support for importing locally downloaded model bundles.
* **Hybrid Fallbacks:** Local-first execution with planned support for routing complex tasks to remote/cloud models or external orchestrators.

### Agentic Coding & Safety
* **Tool Calling & MCP:** Planned support for the **Model Context Protocol (MCP)** alongside built-in coding tools, connectivity-aware **web search & URL retrieval** (`web_search`, `fetch_url`), and user-defined custom tools.
* **Transparent Reasoning & Tool Traces:** Planned collapsible **thinking trace** accordions (via LiteRT-LM's `thought` channel) and inline **tool call timeline** cards inside chat.
* **Human-in-the-Loop (HITL):** Configurable approval gates before the agent writes files, applies patches, fetches URLs, or executes shell commands.

### Workspace & Execution
* **Flexible Project Access:** Open local device directories or clone repositories directly via built-in Git integration.
* **Termux Integration:** Execute shell commands, build scripts, linters, and test suites on-device by bridging into Termux.

### Mobile-First, Adaptive UX
* **Chat-First with Inline Diffs:** Conversational agent workflow featuring reviewable, inline diff previews for rapid accept/reject cycles.
* **Backed by a Mini-IDE:** Drop seamlessly from chat into a lightweight file tree and code editor whenever you want manual control.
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

* **Target OS:** Android (`minSdk 26`, `compileSdk/targetSdk 36`)
* **Implementation Stack:** Kotlin Multiplatform (`:shared` pure-Kotlin core) + Native Android Jetpack Compose & Material 3 Adaptive (`:androidApp`) + LiteRT-LM Android SDK (`com.google.ai.edge.litertlm:litertlm-android`)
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

### Phase 1.5: Streaming Chat UX (`SPEC-002`)
- [x] Add zero-dependency prefix-stable streaming Markdown & monospace code block renderer
- [x] Add ~50 ms token batching, pre-TTFT typing indicator, off-screen `"Streaming below"` pill, and per-message Copy button
- [ ] Backlog polish: GFM Markdown tables (#6) and SAF `.litertlm` model export (#7)

### Phase 2: Workspace & Termux Bridge (`SPEC-003`)
- [x] Implement Termux POSIX + SAF local folder workspaces and local Git workflows (clone, status, diff, branch, commit)
- [x] Build Termux `RUN_COMMAND_SERVICE` execution and test output capture bridge with Android 14+ nonce security
- [x] Add core `list_files`, `read_file`, `search_files`, `apply_patch` (`dryRun` + atomic apply), `run_command`, `git_status`, and `git_diff` tools behind `:shared` `ToolRegistry`

### Phase 3: Agentic UX, Reasoning Traces & Mini-IDE (Next)
- [ ] Wire autonomous multi-step agent loop into Chat with inline diff previews and HITL approval gates
- [ ] Add collapsible thinking trace accordions (LiteRT-LM `thought` channel + budget control) and inline tool call timeline cards (#11)
- [ ] Add connectivity-aware web search and URL retrieval tools (`web_search`, `fetch_url`) (#10)
- [ ] Implement backing mini-IDE (file explorer + code viewer/editor)
- [ ] Add MCP client support and custom tool definitions

### Phase 4: Hybrid Cloud & Adaptive Polish
- [ ] Add optional remote/cloud model fallbacks and orchestrator hooks
- [ ] Refine dual-pane / unfolded layouts for foldables and tablets

---

## License

This project is licensed under the **Creative Commons Attribution-NonCommercial-ShareAlike 4.0 International (CC BY-NC-SA 4.0)** license.

See [creativecommons.org/licenses/by-nc-sa/4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) for full terms.
