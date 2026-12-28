# SPEC-015: Keep the Workspace selection across layout changes

- **Status**: `gate1_approved`
- **Target Project**: `.`
- **Owner / Requester**: CinchRT / 0G Industries
- **Created**: 2026-12-27
- **Track**: feature

## 1. Problem Statement

A developer selects a token, then unfolds the device or narrows a tablet window. The editor moves between two composition branches. It remembers the line but reconstructs a collapsed caret at its start. The next keystroke can insert text in the wrong place. This is a source-level prediction. Require a failing regression test before changing production code.

## 2. Target Users & Context

Android users editing an open file across phone and expanded layouts or an Activity recreation in the same process.

## 3. Scope

### In Scope

Keep the exact caret or directional selection of the same live tab through a layout change. Retain the current destination, Editor inspector, file, edits and dirty state. Keep the existing compact and expanded layouts.

### Domain scenarios and design decisions

The same unchanged buffer should restore both selection endpoints. A different workspace with an identically named file must never inherit them. A new targeted cursor jump wins. See the [technical plan](SPEC-015-adaptive-editor-selection-tech-spec.md).

### Public Docs & Project Page Impact

None planned. Existing adaptive editing behavior is being corrected. No new settings, commands or usage steps. Leave the broader Phase 4 checklist open.

### Roadmap Alignment Check

- **Roadmap File**: [factory/knowledge/ROADMAP.md](../knowledge/ROADMAP.md#next)
- **Matches Existing Roadmap Item?**: Yes, Phase 4 foldable and tablet refinement in the [README](../../README.md#phase-4-hybrid-cloud--adaptive-polish).
- **Classification**: `roadmap_feature`
- **Roadmap Spec Number Adjustment**: None

### Non-Goals

No navigation redesign, breakpoint changes, pixel scroll restoration, keyboard or composing-text restoration, process-death recovery, cross-tab history, device benchmark or CI change.

## 4. Functional Requirements & User Stories

After I resize while editing, typing should still replace the selected text or insert at the same caret. If my original editor session is gone, use the normal safe initial position.

## 5. Acceptance Criteria

- **AC-1**: Open Main.kt in Workspace > Editor. Start with `abc` followed by a newline and `defghi`. Append ! without saving. Place a caret at offset 7. Switch from 412x915 dp to 840x900 dp and back. At each step assert range (7,7), unchanged dirty content, path, destination and inspector. Typing X must yield second line defXghi!.
- **AC-2**: Repeat from expanded to compact with selection (5,8), then (8,5) in a separate case. Check both endpoints in order after each transition. Replacing either selection with X yields dXhi! on line two. No selection-only edit creates an undo entry or writes the file.
- **AC-3**: Recreate the Activity while the same dirty file is open in each layout. Preserve range and content. Compact shows one usable editor with the expanded side pane absent. Expanded shows the file pane and exactly one editor. Verify existing empty-editor and compact navigation behavior.
- **AC-4**: A new Find or Go to Line target for the active tab overrides the saved selection once. Move the caret again and resize twice. The old jump must not recur. Closing and reopening, switching workspaces with the same relative path, or replacing the buffer externally must never apply stale offsets. Keep offsets in bounds.
- **AC-5**: Demonstrate a failing pre-fix resize or recreation case, then pass the relevant editor, Workspace and adaptive navigation regressions. If the failure cannot be reproduced, stop and revise the diagnosis before implementation.

## 6. Security, Privacy & Operational Requirements

Keep endpoints in memory only. No extra text copy, saved-state payload containing the buffer, logging, disk writes, network calls or added dependencies.

## 7. Open Questions & Decisions

Recommend preserving selection for the same active buffer only. No unresolved design questions. The local implementation decision is separate from any hosted trial.

## 8. Gate 1 Approval

- **Approved By**: Pending
- **Approved At**: Pending
- **Run ID**: `RUN-20261227-002`
