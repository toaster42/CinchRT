# CinchRT

**An on-device, agentic mobile coding harness powered by LiteRT.**

![Status](https://img.shields.io/badge/status-concept-blue)
![Platform](https://img.shields.io/badge/platform-Android-green)
![Runtime](https://img.shields.io/badge/runtime-LiteRT-orange)
![License](https://img.shields.io/badge/license-CC%20BY--NC--SA%204.0-lightgrey)

---

## Overview

**CinchRT** brings full agentic software development to mobile devices. Built around a local-first architecture using **LiteRT** (inspired by the on-device runtime patterns of Google Edge Gallery), CinchRT lets developers inspect repositories, plan changes, apply diffs, and run tests directly from their phone or foldable—without requiring a constant cloud connection.

When heavier reasoning or remote orchestration is needed, CinchRT is designed to seamlessly bridge to optional cloud fallbacks and remote orchestrators, keeping your mobile device as the primary control center.

> **Project Status:** Concept / Early Design Phase. Specifications, tech stack decisions, and architecture are actively evolving.

---

## Key Planned Features

### On-Device Inference & Model Management
* **LiteRT Acceleration:** Hardware-accelerated local inference leveraging mobile **GPU and NPU** delegates.
* **In-App Model Manager:** Browse, download, and manage quantized coding models directly inside the app, with full support for importing locally downloaded model bundles.
* **Hybrid Fallbacks:** Local-first execution with planned support for routing complex tasks to remote/cloud models or external orchestrators.

### Agentic Coding & Safety
* **Tool Calling & MCP:** Planned support for the **Model Context Protocol (MCP)** alongside user-defined custom tools.
* **Human-in-the-Loop (HITL):** Configurable approval gates before the agent writes files, applies patches, or executes shell commands.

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

* **Target OS:** Android (initially)
* **Implementation Stack:** TBD (evaluating native Android/Kotlin + Jetpack Compose vs. cross-platform options that expose clean LiteRT and Termux bindings)
* **Execution Environment:** Termux (for local shell, build tools, and test runners)

---

## Roadmap

### Phase 0: Concept & Architecture (Current)
- [ ] Finalize Android tech stack and LiteRT integration strategy
- [ ] Define agent loop, tool schema, and HITL permission model
- [ ] Design phone-first and foldable-adaptive wireframes

### Phase 1: Runtime & Model Management
- [ ] Integrate LiteRT runtime with GPU + NPU delegation
- [ ] Benchmark Gemma 4-26B on Pixel Fold
- [ ] Build in-app model downloader and local bundle importer

### Phase 2: Workspace & Termux Bridge
- [ ] Implement local folder access and Git clone/commit workflows
- [ ] Build Termux command execution and test output capture bridge
- [ ] Add core file-reading, search, and patch-application tools

### Phase 3: Agentic UX & Mini-IDE
- [ ] Build chat-first interface with inline diff previews and HITL gates
- [ ] Implement backing mini-IDE (file explorer + code viewer/editor)
- [ ] Add MCP client support and custom tool definitions

### Phase 4: Hybrid Cloud & Adaptive Polish
- [ ] Add optional remote/cloud model fallbacks and orchestrator hooks
- [ ] Refine dual-pane / unfolded layouts for foldables and tablets

---

## License

This project is licensed under the **Creative Commons Attribution-NonCommercial-ShareAlike 4.0 International (CC BY-NC-SA 4.0)** license.

See [creativecommons.org/licenses/by-nc-sa/4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) for full terms.
