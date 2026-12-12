# Potential Bugs Backlog

A queue of incidental discoveries — suspected bugs, latent races, missing validations, stale comments — that were spotted while working on an **unrelated** task and deliberately **not** fixed in-line, per the *Stay-On-Task Policy* in [`.junie/AGENTS.md`](../../.junie/AGENTS.md).

This file is a backlog, not a tracker. Promote an entry to a Linear issue (`RTP-<n>`, see *Issue Tracking (Linear)* in [`.junie/AGENTS.md`](../../.junie/AGENTS.md)) or fold it into a future task's `Effective Issue` when it is ready to be worked on. Once filed, the entry keeps its technical detail and gains a `**Linear:**` line; Linear owns its status from then on. Once an entry is resolved, **delete it** — this file does not maintain a resolved-bug archive.

## What this file is — and is not

**Yes:** "I was doing X, I noticed Y looks broken, Y is *not* part of X, and I am walking away from Y. Recording it here so a future task can pick it up."

**No** — do not use this file for any of:

- Work you are doing or just finished as part of the current task. Use the `<UPDATE>` checklist, the `submit` summary, the commit message, and `CHANGELOG.md` for user-visible changes.
- A diary of your own fix attempts, build outputs, packaging chains, or per-session follow-ups. If you opened the entry and resolved it in the same session, **delete the entry** — it never belonged here. Do not annotate it with `**Resolved:**` / `**Follow-up:**` bullets.
- Durable engineering lore or repro recipes → [`LESSONS_LEARNED.md`](LESSONS_LEARNED.md).
- Roadmap items or deferred design → the relevant plan doc or an ADR.
- Session resumption state → your `<UPDATE>` checklist or `docs/dev/scratch/CHECKLIST-<slug>.md`.
- Test failures or CI noise from the current change → fix them or escalate; not here.

A correct entry describes **someone else's future problem** that the current task is choosing not to solve. If you catch yourself writing a multi-paragraph resolution log on an entry you authored this session, that is the misuse signature — remove the entry instead.

## How to add an entry

Append to the *Open* section below using the template. Keep entries short — one paragraph each. If a deeper analysis is warranted, link to a separate doc rather than inlining it here.

Entries in the *Open* section are ordered by **priority** (highest first): runtime crashes and safety/thread-safety hazards first, then correctness/maintainability and operator-facing config issues, then performance, and finally cosmetic / log-noise / test-noise findings. When adding a new entry, insert it at the position matching its severity rather than strictly by date.

### Template

```markdown
### YYYY-MM-DD — <short title>

- **Severity:** Critical | High | Medium | Low | Cosmetic
- **Status:** Open | Triaged | Under Investigation | In Progress | Blocked
- **Discovered during:** <issue ref / short task description>
- **Location:** `<path/to/File.java>` line <N> (or symbol name)
- **Symptom / hypothesis:** <one or two sentences>
- **Impact:** <user-visible effect, best guess>
- **Suggested next step:** <minimal investigation or fix sketch>
- **Linear:** RTP-<n> (add only once filed; omit before)
```

## Open

### 2026-11-19 — `lcv_native_encode_superblock_rgba` / `lcv_layered_variance_proof.c` glibc heap corruption on scaled inputs

- **Severity:** High
- **Status:** Open
- **Discovered during:** `leaf-video-ADR-005` blind-wire evaluation (`2026-11-15 03-20-47.mp4 @60s`)
- **Location:** `resource/LeafVideo/native/lcv_accel.c` (`lcv_native_encode_superblock_rgba`) and `resource/LeafVideo/native/lcv_layered_variance_proof.c`
- **Symptom / hypothesis:** Probing scaled inputs via `lcv_native_encode_superblock_rgba` (and `lcv_layered_variance_proof.c`) triggers glibc heap corruption (`free(): invalid next size` / `corrupted size vs. prev_size`) on `2026-11-15 03-20-47.mp4 @60s`, whereas `lcv_native_encode_superblock_rgba16` succeeds cleanly on the same input.
- **Impact:** Native crash / memory corruption on affected 8-bit `RGBA` superblock encodes; prerequisite blocker before promoting `leaf-video-ADR-005` native encoder paths into production.
- **Suggested next step:** Reproduce under ASan/UBSan (`-fsanitize=address,undefined`) on `2026-11-15 03-20-47.mp4 @60s` to pinpoint the out-of-bounds write or buffer sizing mismatch in `lcv_native_encode_superblock_rgba` vs. `lcv_native_encode_superblock_rgba16`.

### 2026-11-08 — `lcv_vlc_demux_open` calls `lcv_sys_index_file_superblocks` with stale 10-argument signature

- **Severity:** High
- **Status:** Open
- **Discovered during:** `:leaf-video` ADR/LICENSE/build portability cleanup (`:leaf-video:compileAndRunNativeGate1`)
- **Location:** `resource/LeafVideo/native/lcv_codec_system_plugins.c` `lcv_vlc_demux_open` (line 1781) vs. `lcv_sys_index_file_superblocks` (line 235)
- **Symptom / hypothesis:** `lcv_sys_index_file_superblocks` was refactored to take 7 arguments `(FILE *fp, uint64_t file_size, uint64_t *out_offsets, size_t *out_lengths, uint8_t *out_k_vals, uint8_t *out_first_hdr64, size_t max_sbs)` (as used by `lcv_probe_stream_file` and `lcv_decode_file_frame_rgba8`), but `lcv_vlc_demux_open` still passes 10 arguments `(psz_file, &sb_offs, &sb_lens, &sb_ks, &sb_count, &w, &h, &fps, &fps_num, &fps_den)`.
- **Impact:** Native compilation of `resource/LeafVideo/native/lcv_codec_system_plugins.c` fails in `:leaf-video:compileAndRunNativeGate1` and `:resource:LeafVideo:compileNativeAccel`.
- **Suggested next step:** In `lcv_vlc_demux_open`, open `psz_file` with `fopen(psz_file, "rb")`, determine `file_size` via `fseeko`/`ftello`, allocate `sb_offs`/`sb_lens`/`sb_ks` up to `LCV_MAX_SCAN_SUPERBLOCKS`, call the 7-argument `lcv_sys_index_file_superblocks(fp, (uint64_t)fsz, sb_offs, sb_lens, sb_ks, hdr0, LCV_MAX_SCAN_SUPERBLOCKS)`, and parse `w`, `h`, `fps_num`, `fps_den` from `hdr0` + `lcv_sys_resolve_tracks_or_obs_fps`.

### 2026-12-11 — `PlaceholderProvider` `requirePermission` / `override` world-context fallback ignores `MultiConfigParser<WorldKeys>`

- **Severity:** Medium
- **Status:** Open
- **Discovered during:** PR #63 SonarCloud `java:S1854` cleanup (`PlaceholderProvider.java`)
- **Location:** `resource/LeafRTP/rtp-core/src/main/java/io/github/dailystruggle/rtp/common/placeholders/PlaceholderProvider.java` lines 1078–1096 (`requirePermission`, `override`) and `Configs#getConfigValue` (`Configs.java:179`)
- **Symptom / hypothesis:** Commit `4db7186104` replaced `parser.getConfigValue(WorldKeys.*, ...)` with `ActiveConfigs.get().getConfigValue(WorldKeys.*, ...)`, leaving `worlds`/`parser` unused. Because `WorldKeys` is stored in `multiConfigParserMap` as a `MultiConfigParser<WorldKeys>` rather than a `ConfigParser`, `Configs#getConfigValue` does not match `fv instanceof ConfigParser<?>` and always returns the hardcoded fallback (`false` / `"[0]"`).
- **Impact:** In world-only placeholder context (no active `RegionContext.region()`), `[requirePermission]` always resolves to `"false"` and `[override]` always resolves to world index `0` instead of the world's configured values in `definitions/worlds/<world>.yml`.
- **Suggested next step:** Resolve the per-world `ConfigParser<WorldKeys>` via `MultiConfigParser<WorldKeys>` with null-guards on `worlds` and `parser`, read `parser.getConfigValue(WorldKeys.requirePermission, false)` / `parser.getConfigValue(WorldKeys.override, "[0]")`, and add a regression test in `PlaceholderProviderTest`.

### 2026-12-10 — `resource/LeafDesk/` missing from `scripts/pre_push_guard.py` private markers

- **Severity:** Medium
- **Status:** Open
- **Discovered during:** Maven-mode public product export validation (`LeafAnvil` projection)
- **Location:** `scripts/pre_push_guard.py` (`PRIVATE_PATH_PREFIXES` and `PRIVATE_GRADLE_MARKERS`) vs. `settings.gradle` line 568 (`include 'resource:LeafDesk'`)
- **Symptom / hypothesis:** `resource/LeafDesk` is a private resource included in `settings.gradle`, but `scripts/pre_push_guard.py` does not yet list `"resource/LeafDesk/"` in `PRIVATE_PATH_PREFIXES` or `"resource:LeafDesk"` in `PRIVATE_GRADLE_MARKERS`. `sync_public_oss_pr.py` now strips non-target `resource:<Other>` includes structurally, so projected repos do not include it, but `pre_push_guard.py` itself will not flag an accidental commit touching `resource/LeafDesk/`.
- **Impact:** Missing defense-in-depth leak audit coverage for `resource/LeafDesk/` in `pre_push_guard.py`.
- **Suggested next step:** Add `"resource/LeafDesk/"` to `PRIVATE_PATH_PREFIXES` and `"resource:LeafDesk"` / `"resource/LeafDesk"` to `PRIVATE_GRADLE_MARKERS` in `scripts/pre_push_guard.py`, with a corresponding assertion in `scripts/tests/test_sync_public_oss_pr.py`.

### 2026-10-08 — Probe governor's probe time includes coalescer queue wait

- **Severity:** Medium
- **Status:** In Progress
- **Discovered during:** stress run `20261008-170548` (`[RTP][probe-gov]` lines: `Tp = 10.2 ms` vs `Tf|direct = 8.5 ms` at `p = 0.073`)
- **Location:** `rtp-core/.../selection/region/ProbeFirstGovernor.java` (sample recording) and the probe call sites in `PregenTask` / `QueueTask`
- **Symptom / hypothesis:** `Tp` is measured from dispatch to result, so a probe parked in the per-region-file coalescer counts idle wait as cost. In skip mode the 1-in-32 trial probes rarely join a group and each pays a full open, so the losing option is sampled at its worst (ADR-109 measurement section).
- **Impact:** The fill path can settle on skipping the probe for the wrong reason on fresh worlds, where same-file grouping is worth the most.
- **Suggested next step:** Fix pending bench verification: probes carry their drain's per-chunk share and `groupSize` (`ColumnProbe` / `ChunkColumnProbe.groupSize()`); `ProbeFirstGovernor` fits `Tp(g) = perChunk + open/g` and evaluates it at the default-probing group size; SKIP-mode trials run up to 8 candidates of one region file (`binKey`); `ScanTask` completion resets the region's governors (reload already did). Covered by `ProbeFirstGovernorTest.groupedTrialsJudgedAtDefaultGroupSize`. Remove this entry once a fresh-world stress run shows `[RTP][probe-gov]` `Tp` near the PROBE-mode value while in SKIP (and a flip back where `p` warrants it).

### 2026-10-08 — StressTestRTP spark thread selector matches no thread; saved profiles are empty

- **Severity:** Medium
- **Status:** In Progress
- **Discovered during:** Linux A/B stress runs `20261009-005522` and `20261009-010359` (spark async mode, "save complete" logged)
- **Location:** `helpers/StressTestRTP/.../SparkHook.java` `buildStartCommand` (~175-178); default `spark.threads: "Server thread,RTP-Anvil-IO"` in `config.yml`
- **Symptom / hypothesis:** The comma list is appended as a single `--thread Server thread,RTP-Anvil-IO`. Spark re-joins space-split tokens (the space is harmless) but takes the whole comma list as one name, so no thread matches. The `.sparkprofile` holds only server metadata (config, plugins, datapacks) and no thread samples. The pool threads are named `RTP-Anvil-IO-<n>`, so an exact name would not match them either.
- **Impact:** Every profiled run since the selector default was added has produced no samples; `thread_cpu_top` in the summary is empty. Runs remain valid as unprofiled benchmarks.
- **Suggested next step:** Fix pending bench verification: `buildStartCommand` emits one `--thread` per entry (unquoted; quotes would become part of the name) and adds `--regex` when an entry has a `*` glob, since spark resolves exact names to thread IDs once at start and would miss pool threads spawned later. Default is now `Server thread,RTP-Anvil-IO-*`; covered by `SparkHookTest`. Remove this entry once a saved profile shows non-zero thread nodes for both threads.

### 2026-10-06 — ACCUMULATE repeats used chunks; landing spacing loosens on dense learned bad area

- **Severity:** Medium
- **Status:** Triaged
- **Discovered during:** cross-plugin destination chart for the Paper 26.2 stress run `20261006-135938`
- **Location:** `MemoryShape.resolve` (ACCUMULATE good-index remap; uniquePlacements gated on `expand`); `AbstractDualLayerShape.selectL3Candidate` / `keyForCounter` (BINNED_AMORTIZED)
- **Symptom / hypothesis:** In teleport order, 79 of LeafRTP's 4,096 landings fell within 256 blocks of one of the previous 64 (35 by the same player), against about 69 for a random scatter. Modelled by `ConsecutiveLandingSpacingSimTest` on the shipped default circle (P=32, S=1024 now that the stride cap is the full bin, ADR-088). The raw draw order keeps spacing: no lane holds two keys under 256 blocks apart, and there are 0 back-to-back pairs under 256 blocks per 4,096 draws (uniform 0.88). Per 4,096 landings with ~40% synthetic bad terrain (uniform: back-to-back 1.13, 64-lookback 64.1, repeats 3.94):
  - **Spacing holds under rejection and cache mixing:** cold-only ACCUMULATE gives back-to-back 0.06 and 64-lookback 50.0; FAST/COLD interleaving gives 0.06 and 54.4. The remap offset between two nearby picks is only the rejections learned between them, a few Hilbert steps, so the P-chunk lattice is nudged, not lost; the exact stride residue (0.5% kept) is stricter than spacing. FAST and COLD share one `rand()` stream, so mixing adds no repeats (3.56 against 4.44 cold-only). The 64-lookback metric is not a lane promise: windows of 16-64 draws change lane.
  - **Repeats under ACCUMULATE (known limit):** every merged rejection renumbers good indices, so a used chunk can reappear at an undrawn index; with `expand: false` landings are never marked, so repeats sit at the uniform rate (4.44 vs 3.94, about 0.1% of landings). REROLL never renumbers. Marking landings is gated on `expand` on purpose: without expand the range never grows back, so uniquePlacements marks drain the good domain until search tasks pile up without finding a location (`MemoryShape.resolve`).
  - **Dense learned bad area (open, not simulated):** where scan or pregen has learned large bad regions, the offset difference between nearby picks approaches a full bin (1,024) and in-bin spacing falls back toward uniform.
  - **BINNED_AMORTIZED (open):** this non-default backlog runs its own counter, stride rule (capped at 256, no phase windows) and per-draw phase, so it collides with the main ordering and comes out worse than uniform (1.19x).
  - No model reproduces the stress run's excess over uniform (79 vs ~69); real terrain clustering is the likely cause.
- **Impact:** With `expand: false`, consecutive players can land on a chunk an earlier player used, about as often as with random picks. Back-to-back spacing holds on typical terrain and loosens where learned bad area is dense. Disclosed in `docs/admin/configuration/REGIONS.md` (*Spacing, repeats and worst case by mode*); FRONT_PAGE.md links there.
- **Suggested next step:** Keep the repeat limit documented; both obvious fixes are ruled out. Physical-order lanes need per-lane occupancy state instead of run tables (the encoding that failed earlier performance tests, and it breaks C8), and marking landings without `expand` exhausts the region. Any future fix must consume no good area and keep the run encoding. Route BINNED_AMORTIZED through the main counter and phase windows. Flip the `dups > 0` pin in `ConsecutiveLandingSpacingSimTest.terrainRejectionKeepsBackToBackSpacing` only with such a fix.
- **Linear:** RTP-2

### 2026-10-06 — Weekly Jazzer job fuzzes one Anvil target for 2 s and passes

- **Severity:** Medium
- **Status:** In Progress
- **Discovered during:** v3.3.0 pre-release audit (Jazzer fuzz targets)
- **Location:** `.github/workflows/fuzzing.yml`; `api/anvil-api/src/test/.../AnvilRegionFuzzTest.java` and its `AnvilRegionFuzzTestInputs/` seeds; root `build.gradle` `tasks.withType(Test)`
- **Symptom / hypothesis:** Jazzer 0.30.0 fuzzes one `@FuzzTest` per run, the old workflow set a property the forked test JVM never saw, and a cached `:anvil-api:test` result could skip fuzzing entirely.
- **Impact:** The fuzzing badge gave false assurance until the workflow ran each target for its configured duration.
- **Suggested next step:** Fix pending the first scheduled CI run: the workflow runs one job per `@FuzzTest` method with `JAZZER_MAX_DURATION`, the root `Test` config declares the Jazzer env vars as inputs and disables up-to-date checks in fuzz mode, and `fuzzReadChunkView` / `fuzzReadColumnProbe` carry real-region seeds (local 15 s runs of both passed). Remaining: seeds for the LZ4 and NBT targets (needs extracted payloads); crash reproducers go under `<Class>Inputs/`. Remove this entry once a CI run shows all five jobs fuzzing for the set duration.
- **Linear:** RTP-21

### 2026-10-18 - Web editor paints whole walk-path squares red when hazard runs exceed the cap

- **Severity:** Medium
- **Status:** Open
- **Discovered during:** user report of solid red squares on the walk path (SQUARE region, radius 830c, centerRadius 121, P=16, Paper 26.2)
- **Location:** `rtp-core/.../commands/editor/EditorCurveModel.java` `MAX_HAZARD_RUN_BYTES`; `EditorSessionManager.generateVisualizationPayload` (`hazardRunsSkipped: "hazard-cap"`); `EditorLiveFeed` / `HazardTiles`; `docs/editor/index.html` `pathHazardSampler`
- **Symptom / hypothesis:** 100,140 bad runs exceed the 256 KiB cap, so the page colours the path from the export-time 2D grid (128x128 cells, about 13 chunks each); one bad chunk turns a whole cell red, and live hazard updates stop. Curve, scan data and `ScanTask` checked and ruled out; at 512c the exact runs fit and the render is correct.
- **Impact:** Misleading solid-red blocks in the editor on large regions; display only, selection unaffected.
- **Suggested next step:** Ship hazard runs coarse to fine like biomes (`BiomeBinCodec` levels 32/4/1, finer levels bin by bin via a level field on `hazard-delta`, bad share per stretch). Stopgap: raise the cap to about 1 MiB.
- **Linear:** RTP-72

### 2026-10-14 - Folia arrival platform writes blocks in one unbudgeted destination-region task

- **Severity:** Medium
- **Status:** Open
- **Discovered during:** dividing Folia region-thread work per region (ADR-112)
- **Location:** `platforms/folia/folia-common/.../entity/FoliaRTPPlayer.java` `teleportAsync(...).thenCompose` (~188-228); `FoliaRTPWorld#platform` (~1029-1105)
- **Symptom / hypothesis:** After `teleportAsync` completes on the destination region, the emergency platform is built inline with nested `runTask` per chunk and `setType` loops sized by `platformRadius`. It is player-facing, so the new per-region budget only charges it.
- **Impact:** Many simultaneous arrivals in one region with large platforms can still extend that region's tick.
- **Suggested next step:** Measure with the stress harness; if it shows, split block writes across ticks per chunk or cap writes per tick.
- **Linear:** RTP-93

### 2026-11-14 - `MixinSerializableChunkData` skips `ZeroBitShellEvictor` attachment on cold-read chunks

- **Severity:** Medium
- **Status:** Open
- **Discovered during:** live `.mca` vs `.lca` multi-platform server & bot benchmark (`scripts/bench_lca_vs_mca_live.py`)
- **Location:** `resource/LeafAnvil/leafanvil-{fabric,neoforge}/src/main/java/net/leaf/anvil/{fabric,neoforge}/mixin/MixinSerializableChunkData.java` lines 137–165
- **Symptom / hypothesis:** `MixinSerializableChunkData#leafanvil$onReadReturn` records chunk-level `beginColdChunkFrame` without attaching `LcaSectionBacking[]`, so `-Dleafanvil.memory.serverEvictZeroBitShell=true` sees `lca_section_backing_count == 0` on cold-read chunks and leaves `SimpleBitStorage` `long[]` arrays resident.
- **Impact:** Opt-in `serverEvictZeroBitShell=true` on Fabric/NeoForge does not reclaim `SimpleBitStorage` `long[]` on cold-read chunks.
- **Suggested next step:** Wire cold-shell eviction in `MixinSerializableChunkData` / `FabricLeafAnvilMod` when `serverEvictZeroBitShell` is enabled.

### 2026-10-14 - LocationGenerator.joinSafely waits on work queued to the same pool

- **Severity:** Low
- **Status:** Open
- **Discovered during:** bounding the Fabric/NeoForge async pools
- **Location:** `rtp-core/.../selection/region/LocationGenerator.java` `joinSafely`
- **Symptom / hypothesis:** Blocks a pool thread on a future whose work is submitted to the same bounded pool. Only tests call it today, and it has a timeout.
- **Impact:** None in production; a future production caller could stall a bounded pool until the timeout.
- **Suggested next step:** Remove it or make callers compose the future instead of joining.

### 2026-11-04 - LeafFuzz: Detect rebranded/stolen JARs and ZIP-path vs bytecode this_class mismatches in batch triage

- **Severity:** Low
- **Status:** Open
- **Discovered during:** empirical 453-JAR Modrinth batch triage validation (`Dynamics GUI-1.0.jar`, `ItemTeleporter (1).jar`)
- **Location:** `api/bytecode-api/src/main/java/io/github/dailystruggle/bytecode/JarConfigScanner.java`; `api/bytecode-api/src/main/java/io/github/dailystruggle/bytecode/BytecodeCausalGraphScanner.java`; `resource/LeafFuzz/leaffuzz-common/src/main/java/net/leaf/fuzz/common/cli/LeafFuzzBatchTriageRunner.java`
- **Symptom / hypothesis:** `JarConfigScanner` only checks whether the ZIP entry path for a declared `main:` class exists (`mainClassPresent`) and does not verify whether `.class` entries' compiled `this_class` constant-pool headers match their ZIP entry paths or whether embedded `META-INF/maven/<groupId>/<artifactId>/pom.properties` metadata conflicts with `plugin.yml` / `paper-plugin.yml` / `fabric.mod.json` identity.
- **Impact:** If an uploader renames a package directory inside a `.jar` and updates `plugin.yml` `main:` to match the renamed folder without recompiling the `.class` files, `mainClassPresent` passes even though the JVM throws `NoClassDefFoundError: ... (wrong name: ...)` on startup; uncompiled YAML rebrands over another author's build are also not surfaced as a dedicated triage finding.
- **Suggested next step:** Investigate three static signals in `:bytecode-api` and `LeafFuzzBatchTriageRunner`: (1) deterministic ZIP entry path vs. `ParsedClass#binaryClassName()` (`this_class`) mismatch check (`0%` false-positive rate, catches `wrong name` `NoClassDefFoundError`), (2) `META-INF/maven/.../pom.properties` (`groupId`/`artifactId`) vs. descriptor `name`/`author`/`main` package mismatch, and (3) normalized structural bytecode fingerprinting (`class hierarchy + field descriptor multiset + method opcode skeletons`) for recompiled clones.
- **Linear:** RTP-104

### 2026-11-07 - evaluate_causal_rules_on_sources omits bodyless SPI interface methods from causal chains

- **Severity:** Low
- **Status:** Open
- **Discovered during:** running `scripts/tests/test_repo_ast.py` (`test_causal_chaining_scanner_and_declarative_rules`)
- **Location:** `scripts/repo_ast.py` `evaluate_causal_rules_on_sources` (~12924-13015); `corpus-atlas/build_doc_index.py` `extract_java_method_shorthand_cards`
- **Symptom / hypothesis:** `extract_java_method_shorthand_cards` only extracts method scopes with `{ ... }` bodies, so abstract SPI interface declarations (`byte[] loadSector(String path);` in `SectorLoaderSPI`) are not added to `method_nodes` in `evaluate_causal_rules_on_sources`. As a result, `CAUSAL-MAIN-IO` resolves the 2-hop chain `['TeleportController#onCommand', 'DiskSectorLoader#loadSector']` via `short_method_lookup` instead of the 3-hop SPI bridge chain `['TeleportController#onCommand', 'SectorLoaderSPI#loadSector', 'DiskSectorLoader#loadSector']`.
- **Impact:** Causal chains across pure interfaces omit the intermediate `SPI#method` hop in `test_causal_chaining_scanner_and_declarative_rules`.
- **Suggested next step:** Synthesize stub `method_nodes` entries for bodyless `interface` method declarations in `evaluate_causal_rules_on_sources` (or `_extract_java_method_scopes`) so the `Closed-World SPI Dynamic Dispatch Bridge` connects `Caller -> SPI#method -> Impl#method`.

### 2026-11-14 - Untracked non-`Lca*` classes in `:anvil-api` pull `jacocoTestCoverageVerification` branch ratio to `0.76` (`< 0.77`)

- **Severity:** Low
- **Status:** Open
- **Discovered during:** `LcaSectionBacking` cold `baseFrame` fast-path verification (`python3 scripts/agent-gate.py --finalize --scoped :anvil-api`)
- **Location:** `build.gradle` lines 394–398 (`coverageFloors[':anvil-api']`); `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/{RawChunkFrameSnapshot,CompiledGpuStampAtlas,RegionSimilarityAuditor,StructureTemplateNbtLoader}.java`
- **Symptom / hypothesis:** `coverageFloors[':anvil-api']` excludes `io/github/dailystruggle/anvil/Lca*`, so newly added untracked non-`Lca*` classes in `api/anvil-api` are evaluated against the `0.77` branch floor and currently aggregate to `0.76`, failing `:anvil-api:jacocoTestCoverageVerification` by `0.01`.
- **Impact:** `:anvil-api:check` fails at `jacocoTestCoverageVerification` even when all `:anvil-api:test` suites pass.
- **Suggested next step:** Add branch-covering unit assertions for `RawChunkFrameSnapshot` (`equals`/`hashCode`/guard branches) and the new stamp/auditor helpers in `:anvil-api` tests so non-`Lca*` branch coverage clears `>= 0.77`.

### 2026-11-14 - Concurrent `recordDirtyVoxel` burst during victim write-back leaves `DirtyChunkLruCache` above `maxDirtyChunks` in `LcaAimd3dSlabCacheTest`

- **Severity:** Low
- **Status:** Open
- **Discovered during:** `:resource:LeafAnvil:leafanvil-common:test` verification for `LeafAnvilWorldConverter` pacing
- **Location:** `resource/LeafAnvil/leafanvil-common/src/main/java/net/leaf/anvil/common/LcaInMemoryChunkCoordinator.java`; `resource/LeafAnvil/leafanvil-common/src/test/java/net/leaf/anvil/common/LcaAimd3dSlabCacheTest.java` line 326
- **Symptom / hypothesis:** Under the 4-thread `64`-iteration `recordDirtyVoxel` + `touchDirtyChunkLru` burst in untracked `LcaAimd3dSlabCacheTest#dirtyLruAimdVictimEvictionConcurrentThreadSafetyAndUnloadPurge`, chunks re-dirtied while an asynchronous victim flush is already in flight remain in `DirtyChunkLruCache` after `awaitPendingBackgroundCompactions(5_000L)` without scheduling a follow-up eviction pass, leaving `dirtyChunkCount() > maxDirtyChunks` (`2`).
- **Impact:** `:resource:LeafAnvil:leafanvil-common:test` fails on `LcaAimd3dSlabCacheTest` line 326 when all 4 columns stay hot concurrently.
- **Suggested next step:** Re-check `dirtyChunkCount() > maxDirtyChunks` when an async victim compaction finishes in `LcaInMemoryChunkCoordinator` and schedule the next lowest-AIMD/LRU victim if capacity is still exceeded.

### 2026-11-15 - Pre-staged `PSI-INCOMPATIBLE-COLLECTION-KEY`, `S-002-DOUBLE-RELEASE`, and `PROCESS_NOTE` lint hits block `pre_commit.py`
- **Severity:** Low
- **Status:** Open
- **Discovered during:** `LeafGen` / `LeafAnvil` cave sky-light and `PlacedFeature` parity verification (`python3 scripts/agent-gate.py --finalize`)
- **Location:** `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/CompiledGpuStampAtlas.java` line 120; `resource/LeafAnvil/leafanvil-common/src/main/java/net/leaf/anvil/common/LeafAnvilWorldConverter.java` line 997; `resource/LeafGen/leafgen-common/src/main/java/net/leaf/gen/common/LeafGenChunkStatusInterceptor.java` line 10559; `resource/LeafGen/leafgen-common/src/main/java/net/leaf/gen/common/LeafGenBenchmarkHarness.java` lines 25 and 571
- **Symptom / hypothesis:** Pre-staged code from earlier sessions triggers `PSI-INCOMPATIBLE-COLLECTION-KEY` (`decMap.containsKey(stamp)` with `LcaStructureStamp` on `IdentityHashMap<LcaDecoratorStamp, ...>` and `LIVE_TREE_ANCHOR_CACHE.containsKey(k)` with `SwappedWorldgenKernel` on `ConcurrentHashMap<Long, Integer>`), `S-002-DOUBLE-RELEASE` (`inFlightGate.release()` inside `dispatchBoundedWave()`), and two `"Step 1"` Javadoc `PROCESS_NOTE` strings in `LeafGenBenchmarkHarness`.
- **Impact:** `scripts/pre_commit.py --check` exits `1` on those pre-staged files even when newly edited methods have zero violations.
- **Suggested next step:** Key `LIVE_TREE_ANCHOR_CACHE` / `decMap` with matching types, remove the duplicate `inFlightGate.release()` path in `LeafAnvilWorldConverter#dispatchBoundedWave`, and replace `"Step 1"` with `"Stage 1"` in `LeafGenBenchmarkHarness`.

### 2026-11-16 - `test_adr126_release_workflows_and_support_bot_manifest` still asserts `leafsleuth:` is absent from `discord-support-bot` manifest

- **Severity:** Low
- **Status:** Open
- **Discovered during:** `FRONT_PAGE.md` DRY cleanup (`python3 -m unittest discover -s scripts/tests -p "test_build_front_pages.py"`)
- **Location:** `scripts/tests/test_build_front_pages.py` line 569 (`test_adr126_release_workflows_and_support_bot_manifest`)
- **Symptom / hypothesis:** After `leafsleuth` was promoted to a published product in `discord-support-bot` and `.github/workflows/release-sleuth.yml`, `test_adr126_release_workflows_and_support_bot_manifest` still asserts `assertNotIn("  leafsleuth:", manifest)`.
- **Impact:** Running `scripts/tests/test_build_front_pages.py` fails 1 of 57 tests on that outdated negative assertion while `build_front_pages.py --all` passes cleanly.
- **Suggested next step:** Update `test_adr126_release_workflows_and_support_bot_manifest` in `scripts/tests/test_build_front_pages.py` to expect `leafsleuth:` alongside the other published products.

### 2026-12-11 - `Wave2AdrCompletionTest#backpressurePacesGenerationRateWithoutShrinkingSendDistance` flakes when test JVM heap >= 85%

- **Severity:** Low
- **Status:** Open
- **Discovered during:** `GoldLeafTestSuite` verification after streaming default promotion
- **Location:** `GoldLeaf/folia-server/src/test/java/dev/leafcraft/goldleaf/Wave2AdrCompletionTest.java` lines 73–99
- **Symptom / hypothesis:** `backpressurePacesGenerationRateWithoutShrinkingSendDistance` evaluates `AdaptiveChunkGenBackpressure.DEFAULT` against live test-JVM heap occupancy; if prior tests in the same JUnit worker temporarily push live heap `>= 0.85` (`chunkGenHeapHardRatio`), `evaluateOrDefault` legitimately returns `0L`, tripping `assertTrue(pacedMaxGens >= 1L && pacedMaxGens < 16L)`.
- **Impact:** Occasional non-deterministic failure in `GoldLeafTestSuite` under heavy JUnit JVM heap usage (passes cleanly on fresh `--rerun-tasks` run).
- **Suggested next step:** Construct an isolated `AdaptiveChunkGenBackpressure` with a deterministic heap-occupancy supplier (e.g., `() -> 0.50D`) or test against the deterministic constructor instead of live `Runtime` heap in `Wave2AdrCompletionTest`.

<!-- Append new entries above this comment, ordered by priority (highest severity first). Resolved entries are deleted, not archived. -->


