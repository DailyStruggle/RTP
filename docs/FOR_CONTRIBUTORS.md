# Start Here — Core Contributors

This page guides developers who contribute to the RTP monorepo: standalone SDK modules (`api/*`), shared platform carriers (`platforms/*`), and products under `resource/*` (including `LeafRTP`'s `rtp-core`, `rtp-api`, and platform adapters, as well as sibling plugins/mods such as `LeafAnvil`, `LeafFuzz`, `LeafTreeGen`, `LeafSleuth`, `LeafConfig`, and `LeafSleep`).
If you are fixing a bug, adding a feature, or updating the architecture, start here.

---

## Recommended Reading Order

### 1. [CONTRIBUTING.md](../CONTRIBUTING.md)
Build instructions, code style rules, branch naming, the four-step requirement workflow, and CI expectations.
Read this before opening a pull request.

### 2. [ARCHITECTURE.md](dev/ARCHITECTURE.md)
Monorepo module breakdown and architectural boundaries: what belongs in standalone `api/*` SDKs, shared `platforms/*` carriers, and `resource/*` products (`rtp-core`, `rtp-api`, and platform adapters).
The architecture tests in `RTPArchitectureTest.java` enforce these boundaries — know them before writing code.

### 3. [CONCEPTS.md](../resource/LeafRTP/docs/dev/CONCEPTS.md)
Plain-language explanation of the teleport pipeline, queue system, and bounded selection algorithm.
Useful context before diving into the implementation.

### 4. [DESIGN.md](../resource/LeafRTP/docs/dev/DESIGN.md)
Deep-dive into bounded execution, the `CountBoundTaskPipe`, `MemoryTracker`, and fault-tolerance contracts.
The authoritative source on *why* the core is structured the way it is.

### 5. [REQUIREMENTS.md](../resource/LeafRTP/docs/dev/REQUIREMENTS.md)
Functional, non-functional, and architectural requirements with unique `REQ-*` IDs.
Every new feature or fix must trace to an existing requirement or introduce a new one.

### 6. [TRACEABILITY.md](../resource/LeafRTP/docs/dev/TRACEABILITY.md)
The requirement → design decision → implementing class → test matrix.
The `scripts/check_traceability.sh` CI script fails if any `REQ-*` ID lacks a row here — add the row before pushing.

### 7. [STAKEHOLDERS.md](../resource/LeafRTP/docs/dev/STAKEHOLDERS.md)
Actor definitions and their goals. Keeps requirements grounded in real user needs.

### 8. [GLOSSARY.md](../resource/LeafRTP/docs/dev/GLOSSARY.md)
Definitions for every domain term. Use these exact terms in code, comments, and commit messages for consistency.

### 9. [docs/adr/](adr/README.md)
Architecture Decision Records — the *why* behind key design choices and the alternatives that were rejected.
Read the relevant ADRs before changing anything the decisions describe.

### 10. [PULL_REQUEST_PROCESS.md](dev/PULL_REQUEST_PROCESS.md)
The end-to-end pull request lifecycle: branching conventions, local pre-PR verification gates, CI pipeline anatomy, and definition of ready to merge.

---

## Reference Material

- [PULL_REQUEST_PROCESS.md](dev/PULL_REQUEST_PROCESS.md) — pull request lifecycle, pre-PR verification checklist, and CI pipeline reference.
- [HAZARDS.md](../resource/LeafRTP/docs/dev/HAZARDS.md) — hazard register (also the per-component failure catalog); consult when a change touches chunk loading, scheduling, or memory management, or when writing or reviewing error-handling code.
- [CHANGELOG.md](../resource/LeafRTP/CHANGELOG.md) — release history; follow the existing format when adding an Unreleased entry.
