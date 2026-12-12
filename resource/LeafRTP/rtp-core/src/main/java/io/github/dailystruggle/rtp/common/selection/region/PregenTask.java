package io.github.dailystruggle.rtp.common.selection.region;

import io.github.dailystruggle.rtp.api.selection.GenerationResult;
import io.github.dailystruggle.rtp.api.world.*;
import io.github.dailystruggle.rtp.common.configuration.enums.PerformanceKeys;
import io.github.dailystruggle.rtp.common.governor.RegionShareAllocator;
import io.github.dailystruggle.rtp.common.runtime.RTPRuntime;
import io.github.dailystruggle.rtp.common.tools.CfDiag;
import io.github.dailystruggle.rtp.common.tools.GenerationBudget;
import io.github.dailystruggle.rtp.common.tools.ServerHealthGate;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.MemoryShape;
import io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.AbstractVerticalAdjustor;
import io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.TerrainShapeCheck;
import io.github.dailystruggle.rtp.common.selection.worldborder.WorldBorder;
import io.github.dailystruggle.rtp.common.selection.model.FailTypes;
import io.github.dailystruggle.rtp.common.selection.model.BiomeNames;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * State machine for the pregen path of {@link LocationGenerator}. One task instance
 * drives the attempt loop, rescheduling across async stages (chunk I/O, verifiers)
 * to avoid blocking worker threads.
 *
 * <p>Preserves all {@link FailTypes} attributions from the blocking
 * implementation.
 */
final class PregenTask implements Runnable {

    private final PregenState state;
    private final CompletableFuture<GenerationResult> result;
    private long i;

    // Trampoline state. `inRunAttempt` is true while the while-loop in run() is
    // executing a single attempt. When a synchronous rejection path asks to
    // advance to the next attempt, it sets `needsReschedule=true` rather than
    // recursing, and the while-loop picks that up on the next iteration. If an
    // async callback lands after run()'s while-loop has already returned, the
    // callback invokes run() itself on its own thread, starting a fresh loop.
    private volatile boolean inRunAttempt = false;
    private volatile boolean needsReschedule = false;

    // Biome-recall draw tables, gathered from the shape's per-biome run tables and held for as
    // long as MemoryShape.biomeTableVersion() is unchanged. The tables themselves are the shape's
    // own arrays (never copied), so a gather costs one map lookup per requested biome; without
    // this the whole gather - plus a derived widths array and a boxed entry per recorded run -
    // was rebuilt on every attempt of every request.
    private long biomeTablesVersion = Long.MIN_VALUE;
    private MemoryShape.BiomeUnionTable.BiomeView[] biomeDrawViews = null;
    private double[] biomeDrawWeights = null;
    private int biomeDrawCount = 0;
    private double biomeDrawPGray = 0.0d;
    // Flattened (key, width) run list for the legacy uniform-over-runs draw. Built only when
    // biomeWeighted is off, since the weighted path never reads it.
    private long[] flatDrawKeys = null;
    private long[] flatDrawWidths = null;

    // ADR-110: true while this attempt holds a pin slot (native loads allowed, result pinned).
    private final java.util.concurrent.atomic.AtomicBoolean pinHeld = new java.util.concurrent.atomic.AtomicBoolean();
    // ADR-110: true once this attempt fell back to an unpinned native load (no slot free). The
    // attempt stays readOnly() so its result skips the ring and lands unpinned in the cold queue.
    private final java.util.concurrent.atomic.AtomicBoolean unpinnedLoad = new java.util.concurrent.atomic.AtomicBoolean();
    // ADR-114: permit held during on-demand native load / generation.
    private final java.util.concurrent.atomic.AtomicReference<ImmediateLoadGovernor.GenerationPermit> immediatePermit = new java.util.concurrent.atomic.AtomicReference<>(null);
    // ADR-028: backlog entry this attempt took; returned to the backlog if the attempt defers.
    private volatile BacklogLocationBuffer.BacklogEntry takenFromBacklog;

    private static final java.util.concurrent.atomic.AtomicLong inlineFallbackCount =
            new java.util.concurrent.atomic.AtomicLong(0L);

    static long inlineFallbackCount() {
        return inlineFallbackCount.get();
    }

    static void resetInlineFallbackCount() {
        inlineFallbackCount.set(0L);
    }

    /**
     * Completes {@link #result} off the calling region thread via the async scheduler so
     * placement-free dependent stages never run inline on a tick region thread (ADR-123 Section 2 and 11).
     */
    private void completeOffRegion(@org.jetbrains.annotations.Nullable GenerationResult value) {
        try {
            if (RTPRuntime.serverAccessor() != null && RTPRuntime.serverAccessor().getScheduler() != null) {
                RTPRuntime.serverAccessor().getScheduler().runTaskAsynchronously(() -> result.complete(value));
                return;
            }
        } catch (Throwable t) {
            inlineFallbackCount.incrementAndGet();
            RTPRuntime.log(Level.FINE, "[RTP] PregenTask off-region completion rejected; falling back inline: " + t);
        }
        result.complete(value);
    }

    /**
     * Evaluates whether a speculative background candidate at chunk {@code (cx, cz)} should be
     * deferred by Folia region steering, honoring the 60 s / 8-deferral Invariant I9 aging bound
     * and never deferring interactive player-facing work (Invariant I4, ADR-123 Section 7).
     */
    boolean shouldDeferBySteering(
            int cx,
            int cz,
            RegionShareAllocator.RegionSteeringWeight weight,
            boolean pausedOrZeroQuota,
            long nowNanos
    ) {
        if (state == null || !speculative() || state.region == null) {
            return false;
        }
        return state.region.shouldDeferBackgroundCandidate(cx, cz, weight, pausedOrZeroQuota, nowNanos);
    }

    PregenTask(PregenState state, CompletableFuture<GenerationResult> result, long initialAttempt) {
        this.state = state;
        this.result = result;
        this.i = initialAttempt;
        result.whenComplete((r, ex) -> {
            releasePin();
            releaseImmediatePermit();
        });
    }

    private boolean speculative() {
        return state.purpose == LoadPurpose.SPECULATIVE;
    }

    /** Speculative and not yet pinned: resident chunks and region-file reads only (ADR-110). */
    private boolean readOnly() {
        return speculative() && !pinHeld.get();
    }

    private LiveLoadGate gate() {
        Region r = state.region;
        return LiveLoadGate.of((r == null) ? null : r.name);
    }

    /** Claims a pin slot bounded by the kept queue's capacity (governed by ComputeBudget#hotCap); idempotent per attempt. */
    private boolean tryPin() {
        if (pinHeld.get()) return true;
        Region r = state.region;
        if (r == null || r.queueManager == null) return false;
        int cap;
        try {
            int cfgCap = Math.min(Integer.MAX_VALUE, r.getSettings().activeChunkCap());
            cap = gate().effectiveHotCap(cfgCap);
        } catch (Throwable t) {
            return false;
        }
        if (!gate().tryAcquirePin(r.queueManager.keptLocations::size, cap)) return false;
        if (!pinHeld.compareAndSet(false, true)) gate().releasePin();
        gate().onPinnedLoad();
        return true;
    }

    private void releasePin() {
        if (pinHeld.compareAndSet(true, false)) gate().releasePin();
    }

    private void releaseImmediatePermit() {
        ImmediateLoadGovernor.GenerationPermit p = immediatePermit.getAndSet(null);
        if (p != null) p.close();
    }

    /**
     * Grants this attempt native loads: a pin slot first, else an unpinned load of center and
     * safety neighbours. Fresh worlds have no region file to read, and the load also generates
     * the chunk, so a pin-only rule left the cold queue permanently empty. Refused only under heap
     * pressure. Idempotent per attempt.
     */
    private boolean tryNativeLoad() {
        if (pinHeld.get() || unpinnedLoad.get()) return true;
        if (tryPin()) return true;
        if (io.github.dailystruggle.rtp.common.tools.HeapPressureMonitor.underPressure()) return false;
        if (unpinnedLoad.compareAndSet(false, true)) gate().onUnpinnedLoad();
        return true;
    }

    /**
     * Ends the run without the exhaustion dump: the candidate needs a native load, refused under
     * heap pressure. A backlog entry goes back as UNKNOWN; a later fill retries it.
     */
    private void completeDeferred() {
        releasePin();
        releaseImmediatePermit();
        Region r = state.region;
        RTPRuntime.log(Level.FINE, "[RTP] [" + ((r == null) ? "" : r.name)
                + "] speculative fill deferred (" + state.purpose + ") at attempt " + i);
        BacklogLocationBuffer.BacklogEntry taken = takenFromBacklog;
        takenFromBacklog = null;
        if (taken != null && state.backlog != null) {
            BacklogLocationBuffer.BacklogEntry back = state.backlog.offerUnverified(taken.location());
            if (back != null) back.setValidity(BacklogLocationBuffer.Validity.UNKNOWN);
        }
        result.complete(new GenerationResult(null, i, null));
    }

    /**
     * Advance to the next attempt. Synchronous paths set a flag for the loop in {@link #run()};
     * async callback paths submit a fresh task to prevent {@link CompletableFuture} graph growth.
     */
    private void rescheduleNextAttempt() {
        i++;
        releasePin();
        releaseImmediatePermit();
        unpinnedLoad.set(false);
        takenFromBacklog = null;
        if (state.purpose == LoadPurpose.IMMEDIATE) {
            ImmediateLoadGovernor immGov = immediateGovernor();
            if (immGov != null) immGov.recordOutcome(true);
        }
        if (result.isDone()) return;
        CfDiag.pregenReschedule.increment();
        if (inRunAttempt) {
            needsReschedule = true;
        } else {
            // Prevent CompletableFuture graph leak: do not call run() directly from callbacks.
            // Fresh submission bounds BiApply/CoCompletion chain depth (see LESSONS_LEARNED.md).
            RTPRuntime.serverAccessor().getScheduler().runTaskAsynchronously(this);
        }
    }

    /**
     * Record a per-attempt outcome breadcrumb in {@link PregenState#attemptOutcomes}.
     * Always runs regardless of {@code verbose}, so a failing log always reveals the
     * code path even if the {@code failMap} bucketing is ambiguous.
     */
    private void recordOutcome(String name) {
        try {
            state.attemptOutcomes.add("attempt=" + i + " outcome=" + name);
        } catch (Throwable ignored) {
            // best-effort breadcrumb; never let diagnostics break the pipeline
        }
        // Always-on outcome metrics (independent of verbose). The breadcrumb name
        // begins with the cause token ("biome/...", "safetyExternal/...", etc.) or
        // "success ..." - parse the leading token and feed the process-global
        // accumulator so success/failure rates and the per-cause breakdown fill
        // from real traffic. Best-effort: never let metrics break the pipeline.
        try {
            recordOutcomeMetric(name);
        } catch (Throwable ignored) {
            // defensive: metrics accounting must never affect generation
        }
    }

    /**
     * Maps an outcome breadcrumb to the process-global
     * {@link io.github.dailystruggle.rtp.common.metrics.RtpOutcomeStats}.
     * The leading token (up to the first {@code '/'} or space) is either
     * {@code "success"} or the name of a {@link FailTypes}
     * constant. Unrecognised tokens are bucketed as {@code FailTypes.misc}.
     */
    private static void recordOutcomeMetric(String name) {
        if (name == null || name.isEmpty()) return;
        int cut = name.length();
        for (int idx = 0; idx < name.length(); idx++) {
            char c = name.charAt(idx);
            if (c == '/' || c == ' ') { cut = idx; break; }
        }
        String token = name.substring(0, cut);
        if (token.equals("success")) {
            RtpOutcomeStats.GLOBAL.recordSuccess();
            return;
        }
        // Run-control breadcrumbs, not verdicts: the candidate was neither accepted nor rejected.
        if (token.equals("deferred") || token.equals("drained")) return;
        FailTypes cause;
        try {
            cause = FailTypes.valueOf(token);
        } catch (IllegalArgumentException ex) {
            cause = FailTypes.misc;
        }
        RtpOutcomeStats.GLOBAL.recordFailure(cause);
    }

    /**
     * Null-safe reservation close. Anvil-backed candidates evaluate with
     * {@code reservation == null}; live-backed candidates hold a non-null
     * reservation that must be released on every exit path.
     */
    private static void closeIfPresent(@org.jetbrains.annotations.Nullable ChunkReservation reservation) {
        if (reservation != null) reservation.close();
    }

    /**
     * ADR-062 bounded biome-probability weighted draw.
     * Selects a target biome with equal probability among those in spatial memory,
     * then a run within that biome weighted by run width, then a uniform offset.
     *
     * @param perBiome non-empty list of {@code {keys, widths}} parallel-array pairs.
     * @return drawn 1D location index.
     */
    static long drawWeightedBiome(List<long[][]> perBiome) {
        return drawWeightedBiome(perBiome, null);
    }

    /**
     * ADR-062 weighted-biome overload. Selects target biome in proportion to
     * {@code biomeWeights}. Falls back to equal pick if weights are null or sum <= 0.
     *
     * @param perBiome parallel {@code {keys, widths}} array list.
     * @param biomeWeights optional per-biome weights.
     * @return drawn 1D location index.
     */
    static long drawWeightedBiome(List<long[][]> perBiome, double @org.jetbrains.annotations.Nullable [] biomeWeights) {
        int count = perBiome.size();
        long[][] keys = new long[count][];
        long[][] sums = new long[count][];
        for (int b = 0; b < count; b++) {
            long[][] pair = perBiome.get(b);
            long[] widths = pair[1];
            long[] prefix = new long[widths.length];
            long acc = 0L;
            for (int k = 0; k < widths.length; k++) {
                acc += Math.max(0L, widths[k]);
                prefix[k] = acc;
            }
            keys[b] = pair[0];
            sums[b] = prefix;
        }
        return drawWeightedBiome(keys, sums, count, biomeWeights);
    }

    /**
     * ADR-062 weighted-biome draw over the run tables as {@link MemoryShape} already stores them:
     * start keys plus prefix sums of run width. Allocation-free, and the within-biome run pick is
     * a binary search over the prefix sums rather than a running sum over per-run widths.
     *
     * @param perBiomeKeys run start keys per biome; first {@code count} entries are used.
     * @param perBiomeSums prefix sums of run width per biome, aligned 1:1 with the keys.
     * @param count number of populated biome entries.
     * @param biomeWeights optional per-biome weights; equal pick when null, wrong-length or sum <= 0.
     * @return drawn 1D location index.
     */
    static long drawWeightedBiome(
            long[][] perBiomeKeys,
            long[][] perBiomeSums,
            int count,
            double @org.jetbrains.annotations.Nullable [] biomeWeights) {
        int chosenIdx;
        if (biomeWeights == null || biomeWeights.length < count) {
            chosenIdx = LocationGenerator.rng().nextInt(count);
        } else {
            double totalW = 0.0d;
            for (int idx = 0; idx < count; idx++) totalW += Math.max(0.0d, biomeWeights[idx]);
            if (totalW <= 0.0d) {
                chosenIdx = LocationGenerator.rng().nextInt(count);
            } else {
                double pick = LocationGenerator.rng().nextDouble() * totalW;
                double acc = 0.0d;
                chosenIdx = count - 1;
                for (int idx = 0; idx < count; idx++) {
                    acc += Math.max(0.0d, biomeWeights[idx]);
                    if (pick < acc) {
                        chosenIdx = idx;
                        break;
                    }
                }
            }
        }
        long[] keys = perBiomeKeys[chosenIdx];
        long[] sums = perBiomeSums[chosenIdx];

        long total = sums[sums.length - 1];
        int k;
        if (total <= 0L) {
            // Degenerate: all runs are zero-width. Fall back to a uniform run pick.
            k = LocationGenerator.rng().nextInt(keys.length);
        } else {
            long pick = (long) (LocationGenerator.rng().nextDouble() * total);
            k = firstRunAbove(sums, pick);
        }

        long width = sums[k] - ((k > 0) ? sums[k - 1] : 0L);
        return keys[k] + (width > 0L ? (long) (LocationGenerator.rng().nextDouble() * width) : 0L);
    }

    /**
     * ADR-062 weighted-biome draw over {@link MemoryShape} run views. Identical semantics to the
     * {@code long[][]} form - the views read the shape's blocked union rather than a per-biome
     * {@code long[]} pair, so no run table is duplicated to serve the draw.
     *
     * @param views per-biome run views; first {@code count} entries are used.
     * @param count number of populated entries.
     * @param biomeWeights optional per-biome weights; equal pick when null, wrong-length or sum &lt;= 0.
     * @return drawn 1D location index.
     */
    static long drawWeightedBiome(
            MemoryShape.BiomeUnionTable.BiomeView[] views,
            int count,
            double @org.jetbrains.annotations.Nullable [] biomeWeights) {
        MemoryShape.BiomeUnionTable.BiomeView view = views[chooseBiome(count, biomeWeights)];
        int runs = view.length();
        long total = view.sumAt(runs - 1);
        int k;
        if (total <= 0L) {
            // Degenerate: all runs are zero-width. Fall back to a uniform run pick.
            k = LocationGenerator.rng().nextInt(runs);
        } else {
            long pick = (long) (LocationGenerator.rng().nextDouble() * total);
            k = firstRunAbove(view, runs, pick);
        }

        long width = view.widthAt(k);
        return view.keyAt(k)
                + (width > 0L ? (long) (LocationGenerator.rng().nextDouble() * width) : 0L);
    }

    /**
     * ADR-062 biome pick: proportional to {@code biomeWeights}, equal otherwise.
     *
     * @param count number of candidate biomes.
     * @param biomeWeights optional weights; equal pick when null, wrong-length or sum &lt;= 0.
     * @return chosen index in {@code [0, count)}.
     */
    private static int chooseBiome(int count, double @org.jetbrains.annotations.Nullable [] biomeWeights) {
        if (biomeWeights == null || biomeWeights.length < count) {
            return LocationGenerator.rng().nextInt(count);
        }
        double totalW = 0.0d;
        for (int idx = 0; idx < count; idx++) totalW += Math.max(0.0d, biomeWeights[idx]);
        if (totalW <= 0.0d) return LocationGenerator.rng().nextInt(count);
        double pick = LocationGenerator.rng().nextDouble() * totalW;
        double acc = 0.0d;
        for (int idx = 0; idx < count; idx++) {
            acc += Math.max(0.0d, biomeWeights[idx]);
            if (pick < acc) return idx;
        }
        return count - 1;
    }

    /**
     * {@link #firstRunAbove(long[], long)} over a run view.
     *
     * @param view the biome's run view.
     * @param runs the view's run count.
     * @param pick draw value in {@code [0, totalWidth)}.
     * @return run index in {@code [0, runs)}.
     */
    private static int firstRunAbove(
            MemoryShape.BiomeUnionTable.BiomeView view, int runs, long pick) {
        int lo = 0;
        int hi = runs - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (view.sumAt(mid) > pick) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return lo;
    }

    /**
     * Index of the first run whose prefix sum is strictly greater than {@code pick} - i.e. the run
     * a width-weighted draw of {@code pick} lands in.
     *
     * <p>Explicit binary search rather than {@link java.util.Arrays#binarySearch}: zero-width runs
     * make the prefix sums non-strictly increasing, and duplicates have to resolve to the first
     * such index for the draw to stay width-proportional.
     *
     * @param sums prefix sums of run width, non-decreasing.
     * @param pick draw value in {@code [0, sums[last])}.
     * @return run index in {@code [0, sums.length)}.
     */
    private static int firstRunAbove(long[] sums, long pick) {
        int lo = 0;
        int hi = sums.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (sums[mid] > pick) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return lo;
    }

    /**
     * Gather the requested biomes' run tables for the recall draw, reusing the previous gather
     * while the shape's tables are unchanged ({@link MemoryShape#biomeTableVersion()}).
     *
     * <p>The gather references the shape's own {@code long[]} arrays, so nothing is copied and the
     * ADR-062 weights and gray-space probability - which depend only on the tables and on config -
     * are computed once per table version instead of once per attempt.
     *
     * @param memoryShape the region's spatial memory
     * @return {@code true} when at least one requested biome has recorded runs to draw from
     */
    private boolean refreshBiomeDrawTables(MemoryShape<?> memoryShape) {
        long version = memoryShape.biomeTableVersion();
        if (version == biomeTablesVersion) return biomeDrawCount > 0;
        biomeTablesVersion = version;

        int requested = state.biomeNames.size();
        MemoryShape.BiomeUnionTable.BiomeView[] viewsOut =
                new MemoryShape.BiomeUnionTable.BiomeView[requested];
        double[] weightsOut = new double[requested];
        boolean[] recorded = new boolean[requested];
        int count = 0;
        int flatRuns = 0;
        double recordedWeight = 0.0d;
        double grayWeight = 0.0d;

        int at = 0;
        for (String biomeName : state.biomeNames) {
            int slot = at++;
            MemoryShape.BiomeUnionTable.BiomeView view = memoryShape.biomeRunView(biomeName);
            if (view == null || view.length() == 0) continue;
            recorded[slot] = true;
            double cfg = state.biomeWeights.getOrDefault(
                    biomeName.toUpperCase(java.util.Locale.ROOT), 1.0d);
            double gf = grayFraction(view.length(), GRAY_SPACE_MIN_RUNS);
            viewsOut[count] = view;
            weightsOut[count] = cfg * (1.0d - gf);
            recordedWeight += weightsOut[count];
            grayWeight += cfg * gf;
            count++;
            flatRuns += view.length();
        }

        // Requested biomes with no recorded runs defer their whole weight to spiral exploration,
        // but only when the world can actually produce them.
        at = 0;
        for (String biomeName : state.biomeNames) {
            if (recorded[at++]) continue;
            String up = biomeName.toUpperCase(java.util.Locale.ROOT);
            boolean registered = state.worldBiomeRegistry.isEmpty()
                    || state.worldBiomeRegistry.contains(up)
                    || state.worldBiomeRegistry.contains("MINECRAFT:" + up);
            if (!registered) continue; // true 0: world cannot produce it
            double cfg = state.biomeWeights.getOrDefault(up, 1.0d);
            if (cfg <= 0.0d) continue; // explicitly suppressed
            grayWeight += cfg;
        }

        biomeDrawViews = viewsOut;
        biomeDrawWeights = weightsOut;
        biomeDrawCount = count;
        biomeDrawPGray = graySpaceProbability(recordedWeight, grayWeight);

        if (count > 0 && !state.biomeWeighted) {
            long[] fk = new long[flatRuns];
            long[] fw = new long[flatRuns];
            int at2 = 0;
            for (int b = 0; b < count; b++) {
                MemoryShape.BiomeUnionTable.BiomeView view = viewsOut[b];
                for (int k = 0; k < view.length(); k++) {
                    fk[at2] = view.keyAt(k);
                    fw[at2] = view.widthAt(k);
                    at2++;
                }
            }
            flatDrawKeys = fk;
            flatDrawWidths = fw;
        } else {
            flatDrawKeys = null;
            flatDrawWidths = null;
        }
        return count > 0;
    }

    /**
     * ADR-062 minimum-diversity threshold: distinct recorded run count at which
     * a biome is treated as well-recorded. Below this, weight is partially deferred
     * to gray-space exploration to prevent single-run clustering.
     */
    static final long GRAY_SPACE_MIN_RUNS = 8L;

    /**
     * ADR-062: fraction of biome selection weight deferred to gray space.
     * Ramps linearly from 1.0 (unrecorded) to 0.0 (>= minRuns).
     *
     * @param runs distinct recorded run count for the biome.
     * @param minRuns well-recorded threshold (<= 0 disables ramp).
     * @return gray-space deferral fraction in {@code [0.0, 1.0]}.
     */
    static double grayFraction(long runs, long minRuns) {
        if (minRuns <= 0L) return 0.0d;
        if (runs >= minRuns) return 0.0d;
        if (runs <= 0L) return 1.0d;
        return (double) (minRuns - runs) / (double) minRuns;
    }

    /**
     * ADR-062: exploration probability for gray space (unrecorded / thinly recorded biomes)
     * versus recall memory draw.
     *
     * @param recordedWeight summed run-adjusted recall weight.
     * @param grayWeight summed gray-space exploration weight.
     * @return exploration probability in {@code [0.0, 1.0]}.
     */
    static double graySpaceProbability(double recordedWeight, double grayWeight) {
        if (grayWeight <= 0.0d) return 0.0d;
        double total = recordedWeight + grayWeight;
        if (total <= 0.0d) return 0.0d;
        return grayWeight / total;
    }

    /** Continue the current attempt inline (no scheduler hop). */
    private void continueInline(Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            RTPRuntime.log(Level.WARNING, "[RTP] PregenTask inline step failed: " + t, t);
            result.complete(null);
        }
    }

    @Override
    public void run() {
        while (!result.isDone()) {
            needsReschedule = false;
            inRunAttempt = true;
            try {
                runAttempt();
            } catch (Throwable t) {
                RTPRuntime.log(Level.WARNING, "[RTP] PregenTask attempt threw: " + t, t);
                result.complete(null);
                inRunAttempt = false;
                return;
            } finally {
                inRunAttempt = false;
            }
            if (!needsReschedule) {
                // Attempt is in flight on a future; the callback will re-invoke run().
                return;
            }
        }
    }

    private void runAttempt() {
        CfDiag.pregenAttemptStart.increment();
        if (i > state.maxAttempts) {
            completeExhausted();
            return;
        }
        io.github.dailystruggle.rtp.common.bit.PipelineCbitCounters.recordCandidateEvaluated();

        // --- shape select + biomeRecall ---
        long l = -1;
        int[] select;
        // ADR-028: the backlog's UNKNOWN entries (no on-disk data) are checked here instead of a
        // shape draw. Entries but none UNKNOWN: the rest await the prefilter or the cold drain.
        BacklogLocationBuffer.BacklogEntry backlogEntry = (state.backlog != null)
                ? state.backlog.pollOldest(BacklogLocationBuffer.Validity.UNKNOWN) : null;
        if (backlogEntry == null && state.backlog != null && state.backlog.size() > 0) {
            recordOutcome("drained/backlog");
            result.complete(new GenerationResult(null, i, null));
            return;
        }
        final boolean fromBacklog = backlogEntry != null;
        takenFromBacklog = backlogEntry;
        if (fromBacklog) {
            select = new int[] {backlogEntry.location().coords().x() >> 4,
                    backlogEntry.location().coords().z() >> 4};
            if (state.shape instanceof MemoryShape<?> memoryShape) {
                memoryShape.flushAndRebuildIfNeeded(state.resolution);
                l = memoryShape.xzToLocation(select[0], select[1]);
            }
        } else if (state.shape instanceof MemoryShape<?> memoryShape) {
            // Amortized: the attempt loop dirties the same flags it reads (every rejection marks
            // a bad chunk, every success records a biome), so an unconditional rebuild here cost
            // a full O(recorded runs) copy-on-write merge per attempt. Staleness is safe -
            // isKnownBad reads the pending marks directly.
            memoryShape.flushAndRebuildIfNeeded(state.resolution);
            if (state.biomeRecall && !state.defaultBiomes) {
                if (refreshBiomeDrawTables(memoryShape)) {
                    if (state.biomeWeighted) {
                        // ADR-062: pick biome weighted by config weight and run width.
                        // Thinly-recorded biomes defer weight (grayFraction) to spiral
                        // exploration, and unrecorded biomes contribute to grayWeight.
                        double pGray = biomeDrawPGray;
                        if (!state.biomeRecallForced
                                && pGray > 0.0d
                                && LocationGenerator.rng().nextDouble() < pGray) {
                            l = memoryShape.rand();
                        } else {
                            l = drawWeightedBiome(
                                    biomeDrawViews, biomeDrawCount, biomeDrawWeights);
                        }
                    } else {
                        int nextInt = LocationGenerator.rng().nextInt(flatDrawKeys.length);
                        long width = flatDrawWidths[nextInt];
                        l = flatDrawKeys[nextInt]
                                + (long) (LocationGenerator.rng().nextDouble() * width);
                    }
                } else if (state.biomeRecallForced) {
                    RTPRuntime.log(Level.WARNING,
                            "[RTP] invalid state, biome recall enabled but biomes are not in memory - "
                                    + Arrays.toString(state.biomeNames.toArray()));
                    result.complete(new GenerationResult(null, i, null));
                    return;
                } else {
                    l = memoryShape.rand();
                }
            } else {
                l = memoryShape.rand();
            }
            select = memoryShape.locationToXZ(l);
        } else {
            select = state.shape.select();
        }

        int blockX = (select[0] << 4) + 7;
        int blockZ = (select[1] << 4) + 7;
        if (state.verbose) {
            state.selections.add(new AbstractMap.SimpleEntry<>((long) select[0], (long) select[1]));
        }

        // --- worldborder ---
        // Null-guard: a platform adapter may return no border for a world (e.g. a
        // per-version Fabric RTPWorld impl that the common accessor's
        // createNativeWorldBorder doesn't recognise via its instanceof check).
        // Treat absent border as "no border in effect" - accept the candidate
        // rather than NPE'ing this attempt every tick. The downstream
        // shape/region constraints still bound the selection space.
        WorldBorder border = (WorldBorder) RTPRuntime.serverAccessor().getWorldBorder(state.world.name());
        io.github.dailystruggle.rtp.api.world.RTPLocation borderProbe =
                new io.github.dailystruggle.rtp.api.world.RTPLocation(
                        state.world,
                        blockX,
                        (state.vert.maxY() + state.vert.minY()) / 2,
                        blockZ);
        if (border != null && !border.isInside().apply(borderProbe)) {
            if (state.maxAttempts < state.maxAttemptsCeiling) state.maxAttempts++;
            state.worldBorderFails++;
            if (state.worldBorderFails > 1000L) {
                RTPRuntime.log(Level.WARNING,
                        "[RTP] 1000 worldborder checks failed. region/selection is likely outside the worldborder");
                result.complete(new GenerationResult(null, i, null));
                return;
            }
            if (state.verbose) {
                state.failMap.get(FailTypes.worldBorder)
                        .put("OUTSIDE_BORDER", state.worldBorderFails);
            }
            recordOutcome("worldBorder/OUTSIDE_BORDER");
            rescheduleNextAttempt();
            return;
        }

        int cx = select[0];
        int cz = select[1];
        final long finalL = l;

        // Probabilistically reject ungenerated chunks (PerformanceKeys.pregeneratedPreference).
        // Uses non-blocking RTPWorld.isChunkGenerated (S-005 safe).
        double pregenPref;
        try {
            Object o = state.performance.getConfigValue(PerformanceKeys.pregeneratedPreference, 0.0d);
            pregenPref = (o instanceof Number n) ? n.doubleValue() : Double.parseDouble(o.toString());
        } catch (Throwable t) {
            pregenPref = 0.0d;
        }
        // Backlog candidates already passed this draw at refill (Region.pregenPrefRejects).
        if (pregenPref > 0.0d && !fromBacklog && !state.world.isChunkGenerated(cx, cz)) {
            double clamped = Math.min(1.0d, pregenPref);
            if (clamped >= 1.0d || java.util.concurrent.ThreadLocalRandom.current().nextDouble() < clamped) {
                if (state.verbose) {
                    state.failMap.get(FailTypes.ungenerated)
                            .merge("UNGENERATED", 1L, Long::sum);
                }
                recordOutcome("ungenerated/UNGENERATED");
                rescheduleNextAttempt();
                return;
            }
        }

        // --- probe-first fast path (ADR-109: measured cost decides whether the probe runs) ---
        ProbeFirstGovernor gov = governor();
        boolean probeFirst = gov == null || gov.shouldProbe(ProbeFirstGovernor.binKey(cx, cz));
        if (probeFirst && tryProbeFirst(cx, cz, finalL, gov)) {
            // Probe rejected (reschedule queued) or async continuation owns the attempt.
            return;
        }

        // --- full path via ADR-016 section 13.1 precedence chain (cached → anvil → live) ---
        requestChunk(cx, cz, finalL, /*staleRetries*/ 0, gov, false);
    }

    private @org.jetbrains.annotations.Nullable ProbeFirstGovernor governor() {
        Region r = state.region;
        return (r == null) ? null : ProbeFirstGovernor.of(r.name, ProbeFirstGovernor.Path.FILL);
    }

    private @org.jetbrains.annotations.Nullable ImmediateLoadGovernor immediateGovernor() {
        Region r = state.region;
        return (r == null) ? null : ImmediateLoadGovernor.of(r.name);
    }

    /**
     * Probe-first gate (ADR-016 section 13). Attempts early reject using a lean
     * {@link io.github.dailystruggle.rtp.api.world.ChunkColumnProbe}.
     *
     * @return {@code true} if candidate was rejected and reschedule was queued;
     *         {@code false} on accept or unavailable probe.
     */
    private boolean tryProbeFirst(int cx, int cz, long finalL,
                                  @org.jetbrains.annotations.Nullable ProbeFirstGovernor gov) {
        io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.VerticalAdjustor<?> vert =
                state.vert;
        int minY = vert.minY();
        int maxY = vert.maxY();
        if (minY >= maxY) return false;

        CompletableFuture<io.github.dailystruggle.rtp.api.world.ChunkColumnProbe> fut;
        final long probeStart = System.nanoTime();
        try {
            // Widen probe window by one block below minY so that
            // LinearAdjustor/JumpAdjustor.adjustFromProbe (which consults the
            // block at y-1 for standing-surface safety) doesn't trivially
            // reject with probe.minY() > minY - 1. Without this, the fast path
            // would be inert on every candidate and every probe-accept would
            // degrade to a full chunk load.
            fut = state.world.probeChunkColumn(cx, cz, minY - 1, maxY);
        } catch (Throwable t) {
            // Adapter threw - treat as UNKNOWN, fall through to full path.
            RTPRuntime.log(Level.FINE,
                    "[RTP] probeChunkColumn threw for world=" + state.world.name()
                            + " chunk=(" + cx + "," + cz + "): " + t);
            return false;
        }
        if (fut == null) return false;

        // If the future is already complete (default no-op adapter), handle synchronously
        // to avoid scheduling overhead and preserve the synchronous runAttempt call shape.
        if (fut.isDone() && !fut.isCompletedExceptionally()) {
            io.github.dailystruggle.rtp.api.world.ChunkColumnProbe probe;
            try {
                probe = fut.getNow(null);
            } catch (Throwable ignored) {
                return false;
            }
            RTPCoords accepted = (probe != null) ? evaluateProbe(probe, cx, cz, finalL) : null;
            boolean rejected = accepted == PROBE_REJECTED;
            long probeNanos = System.nanoTime() - probeStart;
            long drain = (probe != null) ? probe.drainNanos() : 0L;
            long effectiveNanos = (drain > 0L) ? Math.min(drain, probeNanos) : probeNanos;
            int group = (probe != null) ? probe.groupSize() : 0;
            if (!rejected && accepted != null
                    && startProbeTerrain(probe, accepted, cx, cz, finalL, gov, effectiveNanos, group)) {
                return true;
            }
            if (gov != null) gov.recordProbe(effectiveNanos, group, rejected);
            if (!rejected && accepted != null) {
                requestChunk(cx, cz, finalL, /*staleRetries*/ 0, gov, true);
                return true;
            }
            return rejected;
        }

        // Async completion - dispatch the evaluation and return true to prevent the
        // caller from also invoking requestChunk. On UNKNOWN / accept, we re-enter
        // the full path from the callback via requestChunk; on reject we reschedule.
        fut.whenComplete((probe, ex) -> {
            long probeNanos = System.nanoTime() - probeStart;
            long drain = (probe != null) ? probe.drainNanos() : 0L;
            long effectiveNanos = (drain > 0L) ? Math.min(drain, probeNanos) : probeNanos;
            int group = (probe != null) ? probe.groupSize() : 0;
            if (ex != null) {
                RTPRuntime.log(Level.FINE,
                        "[RTP] probeChunkColumn failed for world=" + state.world.name()
                                + " chunk=(" + cx + "," + cz + "): "
                                + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                if (gov != null) gov.recordProbe(effectiveNanos, group, false);
                continueInline(() -> requestChunk(cx, cz, finalL, /*staleRetries*/ 0, gov, false));
                return;
            }
            if (probe == null) {
                if (gov != null) gov.recordProbe(effectiveNanos, group, false);
                continueInline(() -> requestChunk(cx, cz, finalL, /*staleRetries*/ 0, gov, false));
                return;
            }
            RTPCoords accepted = evaluateProbe(probe, cx, cz, finalL);
            boolean rejected = accepted == PROBE_REJECTED;
            if (!rejected && accepted != null
                    && startProbeTerrain(probe, accepted, cx, cz, finalL, gov, effectiveNanos, group)) {
                return;
            }
            if (gov != null) gov.recordProbe(effectiveNanos, group, rejected);
            if (rejected) {
                // reject already queued rescheduleNextAttempt via evaluateProbe.
                return;
            }
            continueInline(() -> requestChunk(cx, cz, finalL, /*staleRetries*/ 0, gov, accepted != null));
        });
        return true;
    }

    /** {@link #evaluateProbe} verdict: rejected, reschedule already queued. */
    private static final RTPCoords PROBE_REJECTED = new RTPCoords("", 0, Integer.MIN_VALUE, 0);

    /**
     * Evaluate a {@link io.github.dailystruggle.rtp.api.world.ChunkColumnProbe}:
     * run the adjustor's probe-backed Y scan, then biome + unsafe-block check on
     * the accepted Y. Returns {@link #PROBE_REJECTED} iff the probe produced a reject
     * verdict (caller must not fall through to the full path) and queues
     * {@link #rescheduleNextAttempt()}; {@code null} on adjustor-UNKNOWN (probe cannot
     * answer - fall back); otherwise the accepted landing.
     */
    private @org.jetbrains.annotations.Nullable RTPCoords evaluateProbe(
            io.github.dailystruggle.rtp.api.world.ChunkColumnProbe probe,
            int cx, int cz, long finalL) {
        RTPCoords picked = state.vert.adjustFromProbe(probe, state.world.name());
        if (picked == null) {
            if (state.vert instanceof AbstractVerticalAdjustor<?>) {
                io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.VerticalAdjustor.AdjustResult adj =
                        state.vert.adjustFromProbeWithReason(probe, state.world.name());
                if (adj.reason()
                        == io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.VerticalAdjustor.ProbeRejectReason.SCAN_MISS) {
                    if (state.defaultBiomes && state.shape instanceof MemoryShape && state.biomeRecall) {
                        ((MemoryShape<?>) state.shape).addBadChunk(finalL, FailTypes.vert);
                    }
                    if (state.verbose) {
                        state.failMap.get(FailTypes.vert)
                                .compute("biome=", (s, a) -> (a == null) ? 1L : a + 1L);
                    }
                    recordOutcome("vert/no-stand-y");
                    continueInline(this::rescheduleNextAttempt);
                    return PROBE_REJECTED;
                }
            }
            // UNKNOWN (e.g. WINDOW or LIGHT_GATE) - adjustor could not commit from probe data. Fall through.
            return null;
        }
        int py = picked.y();

        // Center-column biome check (ADR-016 section 13.1 - probe is equivalent to
        // post-chunk-load biomeAt at center column).
        String probeBiome = probe.biomeAt(py);
        if (probeBiome != null) {
            String ub = probeBiome.toUpperCase();
            if (BiomeNames.matches(state.biomeNames, ub) != state.biomeWhitelist) {
                if (state.maxAttempts < state.maxAttemptsCeiling) state.maxAttempts++;
                if (state.verbose) {
                    state.failMap.get(FailTypes.prefilterBiome)
                            .compute("biome=" + ub, (s, a) -> (a == null) ? 1L : a + 1L);
                }
                recordOutcome("prefilterBiome/" + ub);
                continueInline(this::rescheduleNextAttempt);
                return PROBE_REJECTED;
            }
        }

        // Center-column unsafe-block check. The authoritative safety pipeline still
        // runs on accepted candidates; this just rejects obvious losers early.
        String probeBlock = probe.blockAt(py);
        if (probeBlock != null && state.unsafeBlocks != null) {
            String ub = probeBlock.toUpperCase();
            if (MaterialNames.matches(state.unsafeBlocks, ub)) {
                if (state.maxAttempts < state.maxAttemptsCeiling) state.maxAttempts++;
                if (state.verbose) {
                    state.failMap.get(FailTypes.prefilterBlock)
                            .compute("block=" + ub, (s, a) -> (a == null) ? 1L : a + 1L);
                }
                recordOutcome("prefilterBlock/" + ub);
                continueInline(this::rescheduleNextAttempt);
                return PROBE_REJECTED;
            }
        }

        // Probe accepted. Full authoritative pipeline still runs via requestChunk.
        return picked;
    }

    /**
     * ADR-120 provisional terrain verdict for a probe that passed the cheap prefilters: one job in
     * the region file's drain reads the square on demand, so only the chunks the staged check
     * touches are decoded, and none for candidates the prefilters already rejected. Region edge
     * and corner chunks measure fewer directions; the live recheck decides those.
     *
     * @return {@code false} when the check is off (caller continues as before); else {@code true},
     *     with the governor sample, the reject (reschedule) or the full path queued on completion
     */
    private boolean startProbeTerrain(io.github.dailystruggle.rtp.api.world.ChunkColumnProbe probe,
                                      RTPCoords picked, int cx, int cz, long finalL,
                                      @org.jetbrains.annotations.Nullable ProbeFirstGovernor gov,
                                      long probeNanos, int group) {
        double hillAngle = maxHillAngle();
        if (hillAngle < 0) return false;
        double tan = TerrainShapeCheck.tanOf(hillAngle);
        int radius = TerrainShapeCheck.SQUARE_RADIUS;
        int y = picked.y();
        int lx = picked.x() & 15;
        int lz = picked.z() & 15;
        int minY = probe.minY() + 1;
        int maxY = probe.maxY();
        // Neighbours hold only the floor search window (feet-Y +-LAYER_WINDOW, plus y-1).
        int wMin = Math.max(probe.minY(), y - TerrainShapeCheck.LAYER_WINDOW - 1);
        int wMax = Math.min(maxY, y + TerrainShapeCheck.LAYER_WINDOW);
        CompletableFuture<TerrainShapeCheck.Verdict> job;
        final long jobStart = System.nanoTime();
        try {
            job = state.world.probeChunkSquare(cx, cz, wMin, wMax, square -> TerrainShapeCheck.evaluate(
                    TerrainShapeCheck.probeSquare(probe, square, radius), lx, lz, y, tan, minY, maxY));
        } catch (RuntimeException e) {
            RTPRuntime.log(Level.FINE, "[RTP] probeChunkSquare threw: " + e);
            return false;
        }
        if (job == null) return false;
        job.whenComplete((v, ex) -> {
            if (ex != null) {
                // Provisional only: a failed job falls through to the authoritative live recheck.
                RTPRuntime.log(Level.FINE, "[RTP] probe terrain check failed: " + ex);
            }
            boolean rejected = ex == null && v != null && v.reject(tan);
            if (gov != null) gov.recordProbe(probeNanos + (System.nanoTime() - jobStart), group, rejected);
            if (rejected) {
                recordProbeTerrainReject(v, finalL);
                continueInline(this::rescheduleNextAttempt);
            } else {
                continueInline(() -> requestChunk(cx, cz, finalL, /*staleRetries*/ 0, gov, true));
            }
        });
        return true;
    }

    /** Fail map, outcome and, for verdicts that measured all 8 directions, spatial memory. */
    private void recordProbeTerrainReject(TerrainShapeCheck.Verdict v, long finalL) {
        if (state.maxAttempts < state.maxAttemptsCeiling) state.maxAttempts++;
        if (state.verbose) {
            String why = "steep=" + v.steep() + "/" + v.measured() + (v.planeKnown() && !v.ruleRejects() ? " plane" : "");
            state.failMap.get(FailTypes.prefilterTerrain).compute(why, (s, a) -> (a == null) ? 1L : a + 1L);
        }
        recordOutcome("prefilterTerrain/steep dirs=" + v.steep() + "/" + v.measured());
        if (v.full() && state.shape instanceof MemoryShape) {
            ((MemoryShape<?>) state.shape).addBadChunk(finalL, FailTypes.terrain);
        }
    }

    /**
     * Request candidate chunk via {@link RTPWorld#getOrLoadChunk(int, int)}.
     * Anvil-backed chunks evaluate on async worker; live-backed chunks allocate
     * a {@link ChunkReservation} and dispatch to the region-owning thread.
     */
    private void requestChunk(int cx, int cz, long finalL, int staleRetries) {
        requestChunk(cx, cz, finalL, staleRetries, null, false);
    }

    /** As above; when {@code gov} is non-null the load's wall time feeds the ADR-109 governor. */
    private void requestChunk(int cx, int cz, long finalL, int staleRetries,
                              @org.jetbrains.annotations.Nullable ProbeFirstGovernor gov, boolean afterProbe) {
        if (readOnly()) {
            // ADR-110: speculative fill reads resident chunks / region files first. A miss loads
            // natively, pinned when a slot is free, else unpinned; defers only under heap pressure.
            final long readStart = System.nanoTime();
            state.world.getOrReadChunk(cx, cz).whenComplete((chunk, ex) -> {
                if (ex == null && chunk != null) {
                    gate().onReadResolved();
                    if (gov != null) gov.recordLoad(afterProbe, System.nanoTime() - readStart);
                    continueInline(() -> onChunkResolved(cx, cz, finalL, chunk, staleRetries));
                    return;
                }
                if (tryNativeLoad()) {
                    // Native-load time is not a region-file read: keep it out of ADR-109.
                    continueInline(() -> loadChunk(cx, cz, finalL, staleRetries, null, afterProbe));
                    return;
                }
                gate().onDeferredCenter();
                recordOutcome("deferred/needsLive chunk=(" + cx + "," + cz + ")");
                completeDeferred();
            });
            return;
        }

        if (state.purpose == LoadPurpose.IMMEDIATE) {
            requestChunkImmediate(cx, cz, finalL, staleRetries, gov, afterProbe);
            return;
        }

        loadChunk(cx, cz, finalL, staleRetries, speculative() ? null : gov, afterProbe);
    }

    private void requestChunkImmediate(int cx, int cz, long finalL, int staleRetries,
                                       @org.jetbrains.annotations.Nullable ProbeFirstGovernor gov, boolean afterProbe) {
        ImmediateLoadGovernor immGov = immediateGovernor();
        boolean isPredicateConstrained = (!state.defaultBiomes && state.biomeNames != null && !state.biomeNames.isEmpty());
        boolean hasAnvil = (state.world.anvilWorldFolder() != null);

        // Fast zero-decode MCA occupancy check (< 1 µs)
        boolean isGenerated = state.world.isChunkGenerated(cx, cz);

        if (!isGenerated) {
            // Mode B: Predicate-constrained queries (/rtp biome:...) prune ungenerated chunks off-thread
            if (isPredicateConstrained) {
                if (state.verbose) {
                    state.failMap.get(FailTypes.ungenerated)
                            .compute("reason=prunedUngeneratedPredicate", (s, a) -> (a == null) ? 1L : a + 1L);
                }
                recordOutcome("ungenerated/prunedUngeneratedPredicate chunk=(" + cx + "," + cz + ")");
                continueInline(this::rescheduleNextAttempt);
                return;
            }

            // Mode A: Blind Wilderness Teleports (pregenPref == 0.0, default)
            // Preserve 2D spatial distribution: do NOT discard ungenerated chunks.
            // Proceed to Tier 3 native generation under governor permit bounds.
            admitNativeLoadWithPermit(cx, cz, finalL, staleRetries, immGov, null, afterProbe);
            return;
        }

        // Chunk is generated on disk: evaluate thread-weighted deduplication threshold.
        // ADR-114 generation permits cap worldgen only; on-disk loads skip them so the
        // BYPASS route is not serialised behind a 1-per-region permit.
        double mspt = ServerHealthGate.lastMspt();
        boolean shouldPrefilter = hasAnvil && (immGov != null) && immGov.shouldPrefilter(isPredicateConstrained, mspt);

        if (!shouldPrefilter) {
            // Evaluate on-disk candidate via getOrLoadChunk (AnvilChunkView when available)
            // so PregenTask does not pin a 5x5 live ticket before candidate acceptance.
            loadChunk(cx, cz, finalL, staleRetries, gov, afterProbe);
            return;
        }

        // Tier 2: Off-Thread Anvil Pre-Filter Engaged (hazard shedding / tick distress)
        final long readStart = System.nanoTime();
        state.world.getOrReadChunk(cx, cz).whenComplete((chunk, ex) -> {
            long readDuration = System.nanoTime() - readStart;
            if (immGov != null && ex == null) {
                immGov.recordFileRead(readDuration / 1_000_000.0);
            }
            if (ex == null && chunk != null && chunk.isSelfContained()) {
                if (gov != null) gov.recordLoad(afterProbe, readDuration);
                continueInline(() -> onChunkResolved(cx, cz, finalL, chunk, staleRetries));
                return;
            }
            // Fallback to native load if file read returns null/fails (skip re-probing getChunkAt)
            unpinnedLoad.set(true);
            continueInline(() -> loadChunk(cx, cz, finalL, staleRetries, null, afterProbe));
        });
    }

    /** Native load of an ungenerated chunk, gated by an ADR-114 generation permit. */
    private void admitNativeLoadWithPermit(int cx, int cz, long finalL, int staleRetries,
                                          @org.jetbrains.annotations.Nullable ImmediateLoadGovernor immGov,
                                          @org.jetbrains.annotations.Nullable ProbeFirstGovernor gov,
                                          boolean afterProbe) {
        if (immGov == null) {
            unpinnedLoad.set(true);
            loadChunk(cx, cz, finalL, staleRetries, gov, afterProbe);
            return;
        }
        immGov.acquirePermit(ServerHealthGate::lastMspt, 1200).whenComplete((permit, ex) -> {
            if (ex != null) {
                if (state.verbose) {
                    state.failMap.get(FailTypes.timeout)
                            .compute("reason=generationThrottledTimeout", (s, a) -> (a == null) ? 1L : a + 1L);
                }
                recordOutcome("timeout/generationThrottledTimeout chunk=(" + cx + "," + cz + ")");
                completeDeferred();
                return;
            }
            immediatePermit.set(permit);
            unpinnedLoad.set(true);
            continueInline(() -> loadChunk(cx, cz, finalL, staleRetries, gov, afterProbe));
        });
    }

    private CompletableFuture<RTPChunk<?>> resolveImmediateLiveChunk(int cx, int cz) {
        if (state.world.anvilWorldFolder() == null) {
            return state.world.getOrLoadChunk(cx, cz, "PregenTask.requestChunk");
        }
        final long key = (cx & 0xffffffffL) | ((long) cz << 32);
        if (state.world.isChunkLoaded(cx, cz)) {
            RTPChunk<?> cached = state.world.getCachedChunk(key);
            if (cached != null && !cached.isSelfContained()) {
                return CompletableFuture.completedFuture(cached);
            }
        }
        state.world.recordChunkLoadOrigin("PregenTask.requestChunk");
        return state.world.getChunkAtAsync(cx, cz).thenApply(chunkSet -> {
            if (chunkSet == null) return null;
            return state.world.getCachedChunk(key);
        });
    }

    private void loadChunk(int cx, int cz, long finalL, int staleRetries,
                           @org.jetbrains.annotations.Nullable ProbeFirstGovernor gov, boolean afterProbe) {
        // Per-attempt chunk-load: per-chunk deadline lives in the world adapter
        // (it knows when the server is incapable of loading a particular chunk).
        // Letting the future complete naturally means slow loads still warm
        // rtpChunkCache for the next attempt; rejection on null/exception still
        // routes through the existing FailTypes.nullChunk attribution path.
        final long loadStart = System.nanoTime();
        final boolean forceLive = (state.purpose == LoadPurpose.IMMEDIATE) && unpinnedLoad.compareAndSet(true, false);
        GenerationBudget.withReservation(
                state.generationSlot,
                () -> forceLive
                        ? resolveImmediateLiveChunk(cx, cz)
                        : state.world.getOrLoadChunk(cx, cz, "PregenTask.requestChunk"))
                .whenComplete((chunk, ex) -> {
                    // Failed loads are charged too: dropping the slowest outcomes biases cost low.
                    long duration = System.nanoTime() - loadStart;
                    if (gov != null) gov.recordLoad(afterProbe, duration);
                    ImmediateLoadGovernor immGov = immediateGovernor();
                    if (immGov != null && (chunk == null || !chunk.isSelfContained())) {
                        immGov.recordNativeLoad(duration / 1_000_000.0, 1.0);
                    }
                    if (ex != null) {
                        RTPRuntime.log(Level.WARNING,
                                "[RTP] getOrLoadChunk failed for world=" + state.world.name()
                                        + " chunk=(" + cx + "," + cz + "): "
                                        + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                        if (state.verbose) {
                            state.failMap.get(FailTypes.nullChunk)
                                    .compute("reason=ticketFailed", (s, a) -> (a == null) ? 1L : a + 1L);
                        }
                        recordOutcome("nullChunk/ticketFailed");
                        continueInline(this::rescheduleNextAttempt);
                        return;
                    }
                    if (chunk == null) {
                        if (state.verbose) {
                            state.failMap.get(FailTypes.nullChunk)
                                    .compute("reason=asyncLoadNull", (s, a) -> (a == null) ? 1L : a + 1L);
                        }
                        recordOutcome("nullChunk/asyncLoadNull chunk=(" + cx + "," + cz + ")");
                        continueInline(this::rescheduleNextAttempt);
                        return;
                    }
                    continueInline(() -> onChunkResolved(cx, cz, finalL, chunk, staleRetries));
                });
    }

    /**
     * Branch on {@link RTPChunk#isSelfContained()}.
     * Anvil chunks evaluate inline on async worker; live chunks await reservation
     * readiness then dispatch to the region thread for stale guard and evaluation.
     */
    @SuppressWarnings("resource")
    private void onChunkResolved(int cx, int cz, long finalL, RTPChunk<?> chunk, int staleRetries) {
        if (chunk.isSelfContained()) {
            // Anvil / view hit: no reservation, no stale guard, no region-thread hop.
            continueInline(() -> proceedWithEvaluation(cx, cz, finalL, chunk, /*reservation*/ null));
            return;
        }

        // Live-backed: allocate reservation + await ticket apply, then dispatch
        // to the region-owning thread for the stale guard and block reads.
        final long chunkKey = ((long) cx & 0xffffffffL) | ((long) cz << 32);
        CfDiag.chunkSetPregenLive.increment();
        ChunkSet ticket = new ChunkSet(
                state.world, cx, cz,
                Collections.singletonList(CompletableFuture.completedFuture(chunkKey)),
                new CompletableFuture<>());
        final ChunkReservation reservation = new ChunkReservation(ticket, state.world);

        final long ticketStart = System.nanoTime();
        reservation.readyFuture().orTimeout(2, TimeUnit.SECONDS).whenComplete((v, ex) -> {
            if (ex != null) {
                ImmediateLoadGovernor immGov = immediateGovernor();
                if (immGov != null) {
                    immGov.recordNativeLoad((System.nanoTime() - ticketStart) / 1_000_000.0, 1.0);
                }
                RTPRuntime.log(Level.WARNING,
                        "[RTP] Chunk ticket application did not complete within 2s ("
                                + state.world.name() + " " + cx + "," + cz
                                + "); rejecting candidate.");
                if (state.verbose) {
                    state.failMap.get(FailTypes.timeout)
                            .compute("reason=ticketApplyTimeout", (s, a) -> (a == null) ? 1L : a + 1L);
                }
                recordOutcome("timeout/ticketApplyTimeout");
                closeIfPresent(reservation);
                continueInline(this::rescheduleNextAttempt);
                return;
            }
            dispatchLiveEvaluation(cx, cz, finalL, chunk, reservation, staleRetries);
        });
    }

    /**
     * Dispatch the live-backed candidate's block evaluation to the region-owning
     * thread. On Folia this is the region scheduler; on Spigot/Paper this is the
     * main thread. Runs the stale-chunk guard authoritatively (ADR-015), then
     * proceeds inline within the region-thread runnable.
     */
    private void dispatchLiveEvaluation(
            int cx, int cz, long finalL,
            RTPChunk<?> chunk, ChunkReservation reservation, int staleRetries) {
        io.github.dailystruggle.rtp.api.world.RTPLocation targetLoc =
                new io.github.dailystruggle.rtp.api.world.RTPLocation(
                        state.world, (cx << 4) + 7, 0, (cz << 4) + 7);
        try {
            RTPRuntime.serverAccessor().getScheduler().runTask(targetLoc, () -> {
                try {
                    // Stale-chunk guard on the region-owning thread, where
                    // isChunkLoaded is authoritative and legal to call.
                    if (!state.world.isChunkLoaded(cx, cz)) {
                        io.github.dailystruggle.rtp.common.bit.PipelineCbitCounters.recordStaleChunkGuardTripped(
                                state.world.name(), cx, cz);
                        closeIfPresent(reservation);
                        if (staleRetries < state.staleChunkRetryLimit) {
                            RTPRuntime.log(Level.FINE,
                                    "[RTP] Stale chunk detected on region-thread dispatch ("
                                            + state.world.name() + " " + cx + "," + cz
                                            + "); re-requesting (attempt " + (staleRetries + 1)
                                            + "/" + state.staleChunkRetryLimit + ")");
                            // Bounce back to async pool - the async scheduler is
                            // where the CF chain is safe.
                            RTPRuntime.serverAccessor().getScheduler().runTaskAsynchronously(
                                    () -> requestChunk(cx, cz, finalL, staleRetries + 1));
                        } else {
                            if (state.verbose) {
                                state.failMap.get(FailTypes.nullChunk)
                                        .compute("reason=staleChunkBeforeVert", (s, a) -> (a == null) ? 1L : a + 1L);
                            }
                            recordOutcome("nullChunk/staleChunkBeforeVert chunk=(" + cx + "," + cz + ")");
                            RTPRuntime.serverAccessor().getScheduler().runTaskAsynchronously(this::rescheduleNextAttempt);
                        }
                        return;
                    }
                    proceedWithEvaluation(cx, cz, finalL, chunk, reservation);
                } catch (Throwable t) {
                    RTPRuntime.log(Level.WARNING,
                            "[RTP] Region-thread evaluation threw: " + t, t);
                    closeIfPresent(reservation);
                    RTPRuntime.serverAccessor().getScheduler().runTaskAsynchronously(this::rescheduleNextAttempt);
                }
            });
        } catch (Throwable t) {
            RTPRuntime.log(Level.WARNING,
                    "[RTP] Failed to dispatch region-thread evaluation: " + t, t);
            closeIfPresent(reservation);
            continueInline(this::rescheduleNextAttempt);
        }
    }

    /**
     * Evaluate the resolved chunk: vert adjust → biome filter → neighbour
     * grid load → safety y-scan → global verifiers → completeSuccess.
     * {@code reservation} may be {@code null} when the chunk is Anvil-backed
     * ({@link RTPChunk#isSelfContained()}). Every rejection path calls
     * {@link ChunkReservation#close()} only when the reservation is non-null.
     */
    private void proceedWithEvaluation(int cx, int cz, long finalL, RTPChunk<?> chunk,
                                       @org.jetbrains.annotations.Nullable ChunkReservation reservation) {

        // Defensive re-resolve: for live-backed chunks
        // a window exists between the dispatchLiveEvaluation isChunkLoaded guard
        // and this consumer reading block state. Re-fetch the cached reference;
        // on null, reject via existing FailTypes.nullChunk attribution. Anvil
        // (isSelfContained) snapshots can't go stale and bypass the guard.
        if (chunk != null && !chunk.isSelfContained()) {
            long centerKey = ((long) cx & 0xffffffffL) | ((long) cz << 32);
            RTPChunk<?> live = state.world.getCachedChunk(centerKey);
            if (live == null || !state.world.isChunkLoaded(cx, cz)) {
                if (state.verbose) {
                    state.failMap.get(FailTypes.nullChunk)
                            .compute("reason=staleAfterDispatch", (s, a) -> (a == null) ? 1L : a + 1L);
                }
                recordOutcome("nullChunk/staleAfterDispatch chunk=(" + cx + "," + cz + ")");
                closeIfPresent(reservation);
                rescheduleNextAttempt();
                return;
            }
            chunk = live;
        }

        // --- vert.adjust ---
        if (chunk == null) {
            closeIfPresent(reservation);
            rescheduleNextAttempt();
            return;
        }
        RTPCoords res = state.vert.adjust(chunk);
        if (res == null) {
            if (state.defaultBiomes && state.shape instanceof MemoryShape && state.biomeRecall) {
                // addBadChunk: chunk-uniform - within a chunk the per-column selection order
                // is deterministic, so the twin spiral index picks the same column and
                // vert.adjust returns null identically.
                ((MemoryShape<?>) state.shape).addBadChunk(finalL, FailTypes.vert);
            }
            if (state.verbose) {
                state.failMap.get(FailTypes.vert)
                        .compute("biome=", (s, a) -> (a == null) ? 1L : a + 1L);
            }
            recordOutcome("vert/no-stand-y");
            closeIfPresent(reservation);
            rescheduleNextAttempt();
            return;
        }

        final int finalX = res.x();
        final int finalY = res.y();
        final int finalZ = res.z();

        // --- biome filter (ADR-016 section 13.1 - read from the resolved chunk) ---
        String currBiome = chunk.getBiome(finalX, finalY, finalZ).toUpperCase();
        if (BiomeNames.matches(state.biomeNames, currBiome) != state.biomeWhitelist) {
            if (state.maxAttempts < state.maxAttemptsCeiling) state.maxAttempts++;
            if (state.defaultBiomes && state.shape instanceof MemoryShape && state.biomeRecall) {
                // addBadChunk: chunk-uniform - biome is a per-chunk property; the twin spiral
                // index decodes to the same chunk and is guaranteed to fail the same biome check.
                ((MemoryShape<?>) state.shape).addBadChunk(finalL, FailTypes.biome);
            }
            if (state.verbose) {
                String cb = currBiome;
                state.failMap.get(FailTypes.biome)
                        .compute("biome=" + cb, (s, a) -> (a == null) ? 1L : a + 1L);
            }
            recordOutcome("biome/" + currBiome);
            closeIfPresent(reservation);
            rescheduleNextAttempt();
            return;
        }

        final String resBiome = currBiome;

        loadSafetyNeighbours(
                new SafetyCandidate(cx, cz, finalL, finalX, finalY, finalZ, resBiome), chunk, reservation);
    }

    /** Candidate under safety check: center chunk, shape index, block position and resolved biome. */
    private record SafetyCandidate(int cx, int cz, long l, int x, int y, int z, String biome) {}

    /**
     * safetyCheck: load the (2r+1)² neighbour grid, then y-scan. ADR-110: while speculative and
     * without native-load rights, neighbours resolve from resident chunks / region files only; a
     * miss escalates to native loads (pinned or unpinned) and re-runs, or defers under heap pressure.
     */
    private void loadSafetyNeighbours(SafetyCandidate candidate, RTPChunk<?> chunk,
                                      @org.jetbrains.annotations.Nullable ChunkReservation reservation) {
        final int cx = candidate.cx();
        final int cz = candidate.cz();
        final boolean readOnlyNow = readOnly() && !unpinnedLoad.get();
        int safe = state.safetyRadius;
        int chunkSafe = (safe <= 0) ? 0 : ((safe + 15) >> 4);
        int gridSize = chunkSafe * 2 + 1;
        int centerChunkX = chunk.x();
        int centerChunkZ = chunk.z();
        final RTPChunk<?>[] localChunks = new RTPChunk<?>[gridSize * gridSize];
        localChunks[chunkSafe * gridSize + chunkSafe] = chunk;

        List<CompletableFuture<Long>> neighbourFutures = new ArrayList<>();
        List<int[]> neighbourIdx = new ArrayList<>();
        for (int dx = -chunkSafe; dx <= chunkSafe; dx++) {
            for (int dz = -chunkSafe; dz <= chunkSafe; dz++) {
                if (dx == 0 && dz == 0) continue;
                int ncx = centerChunkX + dx;
                int ncz = centerChunkZ + dz;
                int idx = (dx + chunkSafe) * gridSize + (dz + chunkSafe);
                state.world.recordChunkLoadOrigin("PregenTask.safetyNeighbourGrid");
                neighbourFutures.add(readOnlyNow
                        ? state.world.getChunkIfReadable(ncx, ncz)
                        : state.world.getChunkAt(ncx, ncz));
                neighbourIdx.add(new int[]{idx});
            }
        }

        if (neighbourFutures.isEmpty()) {
            // safetyRadius == 0: no neighbours to load, evaluate immediately.
            evaluateSafety(candidate, localChunks, gridSize, centerChunkX, centerChunkZ, reservation);
            return;
        }

        // Safety neighbour grid: 5s outer timeout prevents hanging futures from
        // permanently retaining the allOf dependents graph if a load drops.
        CfDiag.pregenAllOfDispatch.increment();
        CompletableFuture.allOf(neighbourFutures.toArray(new CompletableFuture[0]))
                .orTimeout(5, TimeUnit.SECONDS)
                .whenComplete((v, ex) -> {
                    if (ex != null) {
                        CfDiag.pregenAllOfTimeout.increment();
                        RTPRuntime.log(Level.WARNING,
                                "[RTP] Safety-check neighbour loads failed ("
                                        + state.world.name() + " center=(" + cx + "," + cz + ")): " + ex);
                        if (state.verbose) {
                            state.failMap.get(FailTypes.nullChunk)
                                    .compute("reason=neighborNull", (s, a) -> (a == null) ? 1L : a + 1L);
                        }
                        recordOutcome("nullChunk/neighborNull-allOf");
                        closeIfPresent(reservation);
                        continueInline(this::rescheduleNextAttempt);
                        return;
                    }
                    // Populate the localChunks grid from the resolved neighbour keys.
                    boolean ok = true;
                    for (int idxI = 0; idxI < neighbourFutures.size(); idxI++) {
                        Long nkey;
                        try {
                            nkey = neighbourFutures.get(idxI).getNow(null);
                        } catch (Throwable t) {
                            nkey = null;
                        }
                        RTPChunk<?> nchunk = (nkey != null) ? state.world.getCachedChunk(nkey) : null;
                        if (nchunk == null) {
                            ok = false;
                            break;
                        }
                        localChunks[neighbourIdx.get(idxI)[0]] = nchunk;
                    }
                    if (!ok && readOnlyNow) {
                        if (tryNativeLoad()) {
                            continueInline(() -> loadSafetyNeighbours(candidate, chunk, reservation));
                            return;
                        }
                        gate().onDeferredNeighbour();
                        recordOutcome("deferred/neighbourNeedsLive chunk=(" + cx + "," + cz + ")");
                        closeIfPresent(reservation);
                        completeDeferred();
                        return;
                    }
                    if (!ok) {
                        if (state.verbose) {
                            state.failMap.get(FailTypes.nullChunk)
                                    .compute("reason=neighborNull", (s, a) -> (a == null) ? 1L : a + 1L);
                        }
                        recordOutcome("nullChunk/neighborNull-cacheMiss");
                        closeIfPresent(reservation);
                        continueInline(this::rescheduleNextAttempt);
                        return;
                    }
                    Runnable eval = () -> evaluateSafety(
                            candidate, localChunks, gridSize, centerChunkX, centerChunkZ, reservation);
                    if (isFoliaPlatform() && (reservation != null || hasLiveChunk(localChunks))) {
                        // Folia neighbour loads complete off the region thread (ADR-112): live
                        // block reads re-enter the owning region through the budgeted scheduler;
                        // dispatchToRegion attributes and logs any failure (S-004).
                        dispatchToRegion(cx, cz, reservation, eval);
                    } else {
                        continueInline(eval);
                    }
                });
    }

    private static boolean hasLiveChunk(RTPChunk<?>[] chunks) {
        if (chunks == null) return false;
        for (RTPChunk<?> c : chunks) {
            if (c != null && !c.isSelfContained()) return true;
        }
        return false;
    }

    /** Runs {@code body} on the region owning chunk (cx, cz); a failure rejects the candidate (S-004). */
    private void dispatchToRegion(int cx, int cz, ChunkReservation reservation, Runnable body) {
        io.github.dailystruggle.rtp.api.world.RTPLocation at =
                new io.github.dailystruggle.rtp.api.world.RTPLocation(
                        state.world, (cx << 4) + 7, 0, (cz << 4) + 7);
        try {
            RTPRuntime.serverAccessor().getScheduler().runTask(at, () -> {
                try {
                    body.run();
                } catch (Throwable t) {
                    RTPRuntime.log(Level.WARNING, "[RTP] Region-thread safety scan threw: " + t, t);
                    closeIfPresent(reservation);
                    RTPRuntime.serverAccessor().getScheduler().runTaskAsynchronously(this::rescheduleNextAttempt);
                }
            });
        } catch (Throwable t) {
            RTPRuntime.log(Level.WARNING, "[RTP] Failed to dispatch region-thread safety scan: " + t, t);
            closeIfPresent(reservation);
            continueInline(this::rescheduleNextAttempt);
        }
    }

    private static boolean isFoliaPlatform() {
        try {
            return RTPRuntime.serverAccessor() != null && "Folia".equals(RTPRuntime.serverAccessor().getPlatform());
        } catch (Throwable t) {
            return false;
        }
    }

    private void evaluateSafety(SafetyCandidate candidate,
                                RTPChunk<?>[] localChunks, int L,
                                int centerChunkX, int centerChunkZ,
                                @org.jetbrains.annotations.Nullable ChunkReservation reservation) {
        final long finalL = candidate.l();
        final int finalX = candidate.x();
        final int finalY = candidate.y();
        final int finalZ = candidate.z();
        int safe = state.safetyRadius;
        int chunkSafe = (L - 1) / 2;
        // ADR-015 Folia-follow-up: no redundant stale-guard here. For the
        // live-backed branch the guard already fired on the region-owning
        // thread inside dispatchLiveEvaluation; for the Anvil-backed branch
        // there is no live chunk state to be stale against. A post-dispatch
        // race manifests organically via neighbour getCachedChunk returning
        // null (reason=neighborNull) so we still cannot false-accept.
        boolean pass = true;

        safetyCheck:
        for (int x = finalX - safe; pass && x <= finalX + safe; x++) {
            int chunkX = x >> 4;
            int xx = x & 15;
            int dcX = chunkX - centerChunkX;
            for (int z = finalZ - safe; z <= finalZ + safe; z++) {
                int chunkZ = z >> 4;
                int zz = z & 15;
                int dcZ = chunkZ - centerChunkZ;

                int idx = (dcX + chunkSafe) * L + (dcZ + chunkSafe);
                RTPChunk<?> c1 = (idx >= 0 && idx < localChunks.length) ? localChunks[idx] : null;
                if (c1 == null) {
                    if (state.verbose) {
                        state.failMap.get(FailTypes.nullChunk)
                                .compute("reason=neighborNull", (s, a) -> (a == null) ? 1L : a + 1L);
                    }
                    pass = false;
                    break safetyCheck;
                }
                for (int y = finalY - safe; y <= finalY + safe; y++) {
                    if (y > state.world.getMaxHeight() || y < state.world.getMinHeight()) continue;
                    if (!c1.isSafe(xx, y, zz, state.unsafeBlocks)) {
                        pass = false;
                        break safetyCheck;
                    }
                }
            }
        }

        if (!pass) {
            if (state.verbose) {
                final int fx = finalX, fy = finalY, fz = finalZ;
                state.failMap.get(FailTypes.safety)
                        .compute("location=(" + fx + "," + fy + "," + fz + ")",
                                (s, a) -> (a == null) ? 1L : a + 1L);
            }
            recordOutcome("safety/unsafeBlock (" + finalX + "," + finalY + "," + finalZ + ")");
            if (state.shape instanceof MemoryShape) {
                // addBadChunk: chunk-uniform - within a chunk the per-column selection order
                // is deterministic, so the twin spiral index picks the same column and the
                // same (2r+1)^3 safety scan rejects it again.
                ((MemoryShape<?>) state.shape).addBadChunk(finalL, FailTypes.safety);
            }
            closeIfPresent(reservation);
            rescheduleNextAttempt();
            return;
        }

        double hillAngle = maxHillAngle();
        if (hillAngle >= 0) {
            recheckTerrain(candidate, localChunks, L, centerChunkX, centerChunkZ, reservation, hillAngle);
            return;
        }
        runGlobalVerifiers(candidate, reservation);
    }

    /** Vert's {@code maxHillAngle} in degrees, or -1 when the terrain shape check is off (ADR-120). */
    private double maxHillAngle() {
        return (state.vert instanceof AbstractVerticalAdjustor<?> av) ? av.maxHillAngle() : -1;
    }

    /**
     * ADR-120 authoritative terrain recheck over the 3x3 square the server already holds around
     * the candidate (one RTP ticket keeps it resident; never loads, S-005). Runs where the safety
     * scan ran: inline when the safety grid covers the square, else after the resident lookups,
     * on the centre's region on Folia. Missing chunks count as unmeasured.
     */
    private void recheckTerrain(SafetyCandidate candidate, RTPChunk<?>[] localChunks, int sideLen,
                                int centerChunkX, int centerChunkZ,
                                @org.jetbrains.annotations.Nullable ChunkReservation reservation,
                                double hillAngle) {
        CompletableFuture<RTPChunk<?>[]> square;
        try {
            square = TerrainShapeCheck.residentSquare(state.world, centerChunkX, centerChunkZ, localChunks, sideLen,
                    TerrainShapeCheck.SQUARE_RADIUS);
        } catch (RuntimeException e) {
            RTPRuntime.log(Level.WARNING, "[RTP] Terrain recheck setup failed: " + e, e);
            recordOutcome("terrain/setupFailed");
            closeIfPresent(reservation);
            rescheduleNextAttempt();
            return;
        }
        if (square.isDone()) {
            RTPChunk<?>[] completedGrid = square.getNow(new RTPChunk<?>[0]);
            Runnable eval = () -> evaluateTerrain(candidate, completedGrid, reservation, hillAngle);
            if (isFoliaPlatform() && reservation == null && hasLiveChunk(completedGrid)) {
                dispatchToRegion(candidate.cx(), candidate.cz(), null, eval);
            } else {
                eval.run();
            }
            return;
        }
        square.whenComplete((grid, ex) -> {
            Runnable eval = () -> evaluateTerrain(candidate, grid, reservation, hillAngle);
            if (isFoliaPlatform() && (reservation != null || hasLiveChunk(grid))) {
                dispatchToRegion(candidate.cx(), candidate.cz(), reservation, eval);
            } else {
                continueInline(eval);
            }
        });
    }

    /**
     * Rejects through the safety-reject path (S-004) with {@link FailTypes#terrain}; marks spatial
     * memory only for verdicts that measured all 8 directions, so a partial square never retires
     * a chunk.
     */
    private void evaluateTerrain(SafetyCandidate candidate, RTPChunk<?>[] grid,
                                 @org.jetbrains.annotations.Nullable ChunkReservation reservation,
                                 double hillAngle) {
        final int fx = candidate.x(), fy = candidate.y(), fz = candidate.z();
        double tan = TerrainShapeCheck.tanOf(hillAngle);
        TerrainShapeCheck.Verdict v;
        try {
            TerrainShapeCheck.SquareReader reader = TerrainShapeCheck.within(TerrainShapeCheck.chunkSquare(grid),
                    TerrainShapeCheck.SQUARE_RADIUS);
            v = TerrainShapeCheck.evaluate(reader, fx & 15, fz & 15, fy, tan,
                    state.world.getMinHeight() + 1, state.world.getMaxHeight() - 1);
        } catch (RuntimeException e) {
            // A neighbour unloaded or refused a read mid-check: reject this attempt, never accept (S-004).
            RTPRuntime.log(Level.WARNING, "[RTP] Terrain recheck threw at (" + fx + "," + fy + "," + fz + "): " + e, e);
            recordOutcome("terrain/readFailed");
            closeIfPresent(reservation);
            rescheduleNextAttempt();
            return;
        }
        if (!v.reject(tan)) {
            runGlobalVerifiers(candidate, reservation);
            return;
        }
        if (state.verbose) {
            String why = "steep=" + v.steep() + "/" + v.measured() + (v.planeKnown() && !v.ruleRejects() ? " plane" : "");
            state.failMap.get(FailTypes.terrain).compute(why, (s, a) -> (a == null) ? 1L : a + 1L);
        }
        recordOutcome("terrain/steep (" + fx + "," + fy + "," + fz + ") dirs=" + v.steep() + "/" + v.measured());
        if (v.full() && state.shape instanceof MemoryShape) {
            // Same chunk-uniform reasoning as the safety mark: the twin index picks the same column.
            ((MemoryShape<?>) state.shape).addBadChunk(candidate.l(), FailTypes.terrain);
        }
        closeIfPresent(reservation);
        rescheduleNextAttempt();
    }

    private void runGlobalVerifiers(SafetyCandidate candidate,
                                    @org.jetbrains.annotations.Nullable ChunkReservation reservation) {
        final long finalL = candidate.l();
        final int finalX = candidate.x();
        final int finalY = candidate.y();
        final int finalZ = candidate.z();
        final String resBiome = candidate.biome();
        // --- GlobalRegionVerifiers (non-blocking) ---
        RTPCoords resCoords = new RTPCoords(state.world.name(), finalX, finalY, finalZ);
        if (state.region != null && state.region.skipClaimChecks()) {
            continueInline(() -> completeSuccess(finalL, finalX, finalY, finalZ, resBiome, resCoords, reservation));
            return;
        }
        GlobalRegionVerifiers.checkGlobalRegionVerifiersDetailed(resCoords)
                .whenComplete((verResult, verEx) -> {
                    if (verEx != null || verResult == null || !verResult.passed()) {
                        Class<?> failedClass = (verResult != null) ? verResult.failedVerifierClass() : null;
                        String className = (failedClass != null) ? failedClass.getSimpleName() : "verifier";
                        if (state.verbose) {
                            final int fx = finalX, fy = finalY, fz = finalZ;
                            state.failMap.get(FailTypes.safetyExternal)
                                    .compute("location=(" + fx + "," + fy + "," + fz + ")[verifier=" + className + "]",
                                            (s, a) -> (a == null) ? 1L : a + 1L);
                        }
                        recordOutcome("safetyExternal[" + className + "] ex=" + (verEx == null ? "null" : verEx.getClass().getSimpleName()));
                        if (state.shape instanceof MemoryShape) {
                            RegionClaimTracker.encapsulateClaim(
                                    (MemoryShape<?>) state.shape, state.world.name(), finalX, finalZ, failedClass);
                        }
                        closeIfPresent(reservation);
                        continueInline(this::rescheduleNextAttempt);
                        return;
                    }
                    // SUCCESS
                    continueInline(() -> completeSuccess(finalL, finalX, finalY, finalZ, resBiome, resCoords, reservation));
                });
    }

    private void completeSuccess(long finalL, int finalX, int finalY, int finalZ,
                                 String resBiome, RTPCoords resCoords,
                                 ChunkReservation reservation) {
        releaseImmediatePermit();
        if (state.purpose == LoadPurpose.IMMEDIATE) {
            ImmediateLoadGovernor immGov = immediateGovernor();
            if (immGov != null) immGov.recordOutcome(false);
        }
        recordOutcome("success (" + finalX + "," + finalY + "," + finalZ + ")");
        if (state.shape instanceof MemoryShape && finalL > 0) {
            ((MemoryShape<?>) state.shape).addBiomeLocation(finalL, state.resolution, resBiome);
        }
        long viewDistanceRadius = state.performance.getNumber(PerformanceKeys.viewDistanceSelect, 0L).longValue();
        int radius = Math.max(0, (int) viewDistanceRadius);
        int ccx = resCoords.x() >> 4;
        int ccz = resCoords.z() >> 4;
        if (readOnly()) {
            // ADR-110: an unpinned result would lose its ring to unload before use; the
            // teleport-time preload (viewDistanceTeleport) loads it when a player is waiting.
            if (radius > 0) gate().onRingSkipped();
            closeIfPresent(reservation);
            completeOffRegion(new GenerationResult(resCoords, i, null));
            return;
        }
        List<CompletableFuture<Long>> chunks = new ArrayList<>();
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                if (!speculative() && x == 0 && z == 0) {
                    long centerKey = (ccx & 0xffffffffL) | ((long) ccz << 32);
                    chunks.add(CompletableFuture.completedFuture(centerKey));
                } else {
                    state.world.recordChunkLoadOrigin("PregenTask.viewDistanceSuccess");
                    chunks.add(state.world.getChunkAt(ccx + x, ccz + z));
                }
            }
        }
        CfDiag.chunkSetPregenVerified.increment();
        ChunkSet verifiedChunks = new ChunkSet(state.world, ccx, ccz, chunks, new CompletableFuture<>());
        if (speculative() || (state.transferReservation && reservation != null)) {
            // ADR-110 pinned fill / immediate pipeline handoff: reuse the per-iteration reservation
            // directly when radius == 0, or take a new pin before dropping the per-iteration ticket
            // (ref-counted, so the center never goes unticketed).
            ChunkReservation pin = (reservation != null && radius == 0)
                    ? reservation
                    : new ChunkReservation(verifiedChunks, state.world);
            if (pin != reservation) {
                closeIfPresent(reservation);
            }
            completeOffRegion(new GenerationResult(resCoords, i, verifiedChunks, pin));
            return;
        }
        // Close the per-iteration reservation; ownership of the verifiedChunks set
        // transfers via the returned GenerationResult (matches the prior contract).
        closeIfPresent(reservation);
        completeOffRegion(new GenerationResult(resCoords, i, verifiedChunks));
    }

    private void completeExhausted() {
        releaseImmediatePermit();
        long reported = Math.min(i, state.maxAttempts);
        // Verbose failure summary - preserves the historical log shape.
        if (state.verbose && i >= state.maxAttempts) {
            RTPRuntime.log(Level.INFO,
                    "#00ff80[RTP] ["
                            + state.region.name
                            + "] failed to generate a location within "
                            + state.maxAttempts
                            + " tries. Adjust your configuration.");
            for (Map.Entry<FailTypes, Map<String, Long>> mapEntry : state.failMap.entrySet()) {
                Map<String, Long> map = mapEntry.getValue();
                String[] output = new String[map.size()];
                int pos = 0;
                long count = 0;
                for (Map.Entry<String, Long> entry : map.entrySet()) {
                    output[pos] = "#00ff80[RTP] [" + state.region.name + "]  cause="
                            + mapEntry.getKey() + " " + entry.getKey() + " fails=" + entry.getValue();
                    count += entry.getValue();
                    pos++;
                }
                RTPRuntime.log(Level.INFO,
                        "#00ff80[RTP] [" + state.region.name + "]  cause=" + mapEntry.getKey() + " fails=" + count);
                for (String out : output) {
                    RTPRuntime.log(Level.INFO, out);
                }
            }

            StringBuilder selectionsStr = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<Long, Long> entry : state.selections) {
                if (!first) selectionsStr.append(",");
                first = false;
                selectionsStr.append("(").append(entry.getKey()).append(",").append(entry.getValue()).append(")");
            }
            selectionsStr.append("}");
            RTPRuntime.log(Level.INFO, "#0f0080[RTP] [" + state.region.name + "] selections: " + selectionsStr);

            // Per-attempt outcome breadcrumb - always printed (diagnostic: reveals
            // which code path actually fired when the failMap bucketing is
            // ambiguous or appears silent).
            if (state.attemptOutcomes.isEmpty()) {
                RTPRuntime.log(Level.INFO,
                        "#ff8040[RTP] [" + state.region.name
                                + "] attemptOutcomes: <empty — no rescheduleNextAttempt site fired;"
                                + " investigate CF callback suppression or task re-entry>");
            } else {
                RTPRuntime.log(Level.INFO,
                        "#ff8040[RTP] [" + state.region.name + "] attemptOutcomes ("
                                + state.attemptOutcomes.size() + "):");
                for (String outcome : state.attemptOutcomes) {
                    RTPRuntime.log(Level.INFO, "#ff8040[RTP] [" + state.region.name + "]   " + outcome);
                }
            }
        } else if (i >= state.maxAttempts) {
            // [PROMOTE_DIAG] Always-on (verbose-independent) compact exhaustion
            // summary. Without this a non-verbose location generation that fails
            // every attempt completes null silently, so a /rtp that never finds a
            // safe spot looks identical to a hang. attemptOutcomes is populated by
            // recordOutcome regardless of verbose, so aggregate it into a per-cause
            // tally that proves WHICH stage rejected every candidate.
            java.util.Map<String, Integer> causeTally = new java.util.LinkedHashMap<>();
            for (String outcome : state.attemptOutcomes) {
                // breadcrumb shape: "attempt=<n> outcome=<cause>/<detail>"
                String cause = outcome;
                int oc = outcome.indexOf("outcome=");
                if (oc >= 0) cause = outcome.substring(oc + "outcome=".length());
                int slash = cause.indexOf('/');
                int space = cause.indexOf(' ');
                int cut = cause.length();
                if (slash >= 0) cut = Math.min(cut, slash);
                if (space >= 0) cut = Math.min(cut, space);
                cause = cause.substring(0, cut);
                causeTally.merge(cause, 1, Integer::sum);
            }
            RTPRuntime.log(Level.INFO,
                    "[RTP][PROMOTE_DIAG] [" + state.region.name + "] location generation FAILED after "
                            + state.maxAttempts + " attempts (every candidate rejected). "
                            + "Per-cause tally=" + causeTally
                            + " (enable verbose for per-location detail). A dominant"
                            + " safety/nullChunk/ungenerated cause here is the same chunk-read"
                            + " failure that leaves the hot kept cache empty.");
        }
        result.complete(new GenerationResult(null, reported, null));
    }
}
