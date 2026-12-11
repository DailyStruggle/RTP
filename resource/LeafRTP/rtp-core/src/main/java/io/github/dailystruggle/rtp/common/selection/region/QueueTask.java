package io.github.dailystruggle.rtp.common.selection.region;

import io.github.dailystruggle.rtp.api.RTPAPI;
import io.github.dailystruggle.rtp.api.configuration.enums.PlayerMessages;
import io.github.dailystruggle.rtp.api.entity.RTPCommandSender;
import io.github.dailystruggle.rtp.api.entity.RTPPlayer;
import net.leaf.tags.safety.SafetyCompilationCache;
import io.github.dailystruggle.rtp.api.selection.GenerationResult;
import io.github.dailystruggle.rtp.api.server.RTPServerAccessor;
import io.github.dailystruggle.rtp.api.world.*;
import io.github.dailystruggle.rtp.common.configuration.ActiveConfigs;
import net.leaf.yaml.configuration.ConfigParser;
import io.github.dailystruggle.rtp.common.configuration.enums.BlocksKeys;
import io.github.dailystruggle.rtp.common.configuration.enums.SafetyKeys;
import io.github.dailystruggle.rtp.common.playerData.TeleportData;
import io.github.dailystruggle.rtp.common.playerData.TeleportSessions;
import io.github.dailystruggle.rtp.common.runtime.RTPRuntime;
import io.github.dailystruggle.rtp.common.selection.ActiveSelection;
import io.github.dailystruggle.rtp.common.tools.MemoryTracker;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.stream.Collectors;

/**
 * Non-blocking state machine evaluating queued pre-generated locations.
 */
final class QueueTask {

    private final Region region;
    private final RTPCommandSender sender;
    private final RTPPlayer player;
    private final @Nullable Set<String> biomeNames;
    private final CompletableFuture<GenerationResult> result;
    private final UUID playerId;
    private final boolean custom;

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
    private void completeOffRegion(@Nullable GenerationResult value) {
        try {
            if (RTPRuntime.serverAccessor() != null && RTPRuntime.serverAccessor().getScheduler() != null) {
                RTPRuntime.serverAccessor().getScheduler().runTaskAsynchronously(() -> result.complete(value));
                return;
            }
        } catch (Throwable t) {
            inlineFallbackCount.incrementAndGet();
            RTPRuntime.log(Level.FINE, "[RTP] QueueTask off-region completion rejected; falling back inline: " + t);
        }
        result.complete(value);
    }

    QueueTask(
            Region region,
            RTPCommandSender sender,
            RTPPlayer player,
            @Nullable Set<String> biomeNames,
            CompletableFuture<GenerationResult> result) {
        this.region = region;
        this.sender = sender;
        this.player = player;
        this.biomeNames = biomeNames;
        this.result = result;
        this.playerId = player.uuid();
        this.custom = biomeNames != null && !biomeNames.isEmpty();
    }

    void start() {
        try {
            region.getShape();
            RTPRuntime.log(Level.FINE, "[ENQUEUE_TRACE] LocationGenerator.getLocation ENTER playerId=" + playerId
                    + " region=" + region.name
                    + " custom=" + custom
                    + " biomeNames=" + biomeNames
                    + " hasUnqueuedPerm=" + (sender != null && sender.hasPermission("rtp.unqueued"))
                    + " thread=" + Thread.currentThread().getName());
            if (custom) {
                fallback();
                return;
            }
            pollNext();
        } catch (Throwable t) {
            RTPRuntime.log(Level.WARNING, "[RTP] QueueTask.start failed: " + t, t);
            result.complete(null);
        }
    }

    private void pollNext() {
        CompletableFuture<RTPLocation> poll = region.queueManager.poll(playerId);
        if (poll == null) {
            fallback();
            return;
        }
        // Hot path: RegionQueueManager.poll returns CompletableFuture.completedFuture(loc)
        // for kept / per-player / fast entries. Staying on the caller thread here
        // satisfies architecture/01-teleport-execution-pipeline.md "cache_check -->
        // ReqTicket : Cache Hot" (no scheduler hop). Only unresolved polls (rare)
        // trampoline through the async pool.
        if (poll.isDone()) {
            RTPLocation pair;
            try {
                pair = poll.getNow(null);
            } catch (Throwable ex) {
                RTPRuntime.log(Level.WARNING, ex.getMessage(), ex);
                pollNext();
                return;
            }
            handlePair(pair);
            return;
        }
        poll.whenComplete((pair, ex) -> {
            if (ex != null) {
                RTPRuntime.log(Level.WARNING, ex.getMessage(), ex);
                // Match prior semantics: exception on poll → treat as null pair, try next poll.
                reenterAsync(this::pollNext);
                return;
            }
            reenterAsync(() -> handlePair(pair));
        });
    }

    private void reenterAsync(Runnable r) {
        try {
            RTPRuntime.serverAccessor().getScheduler().runTaskAsynchronously(r);
        } catch (Throwable t) {
            RTPRuntime.log(Level.WARNING, "[RTP] QueueTask reenter failed: " + t, t);
            result.complete(null);
        }
    }

    private void handlePair(@Nullable RTPLocation pair) {
        if (pair == null || pair.coords() == null) {
            // Previous loop broke out immediately on null pair → fallback.
            // But if the pair was non-null with null coords, it also fell back.
            // We pollNext again to drain any remaining queued futures if available,
            // then fallback when the queue is truly empty.
            if (pair == null) {
                fallback();
                return;
            }
            pollNext();
            return;
        }

        RTPCoords left = pair.coords();
        RTPWorld<?> world = region.getWorld();
        int cx = left.x() >> 4;
        int cz = left.z() >> 4;

        // ADR-110 evidence: is the queued chunk still resident at use (pinned vs unpinned)?
        try {
            LiveLoadGate.of(region.name).onUse(pair.reservation() != null, world.isChunkLoaded(cx, cz));
        } catch (Throwable ignored) {
            // diagnostics only
        }

        ChunkReservation preReservation = pair.reservation();
        if (preReservation != null) {
            // Pre-acquired reservation from the queue: chunk is already loaded + pinned.
            Long resolvedKey = null;
            try {
                resolvedKey = preReservation.getChunkSet().chunks().get(0).getNow(null);
            } catch (Throwable ignored) { /* fall through to resolve via getCachedChunk */ }
            RTPChunk<?> cachedChunk = (resolvedKey != null) ? world.getCachedChunk(resolvedKey) : null;
            if (cachedChunk != null) {
                afterChunkResolved(pair, left, world, cx, cz, cachedChunk, preReservation);
            } else {
                // Unusual: reservation held but chunk not in cache. Use probe + livefallback.
                // Per-attempt chunk-load: do NOT race with .orTimeout here. The world
                // adapter is the canonical owner of any per-chunk deadline (it knows when
                // the server is incapable of loading a particular chunk). Letting the
                // future complete naturally means slow loads still warm rtpChunkCache for
                // the next attempt at the same coordinate. Rejection on null/exception
                // routes through the existing FailTypes.nullChunk attribution path.
                world.getOrLoadChunk(cx, cz, "QueueTask.preReservedFallback")
                        .whenComplete((chunk, ex) -> afterChunkResolved(pair, left, world, cx, cz,
                                (ex == null) ? chunk : null, preReservation));
            }
            return;
        }

        // Probe-first gate: try to reject candidate from lean column probe
        // before paying for full chunk decode. ADR-109: measured cost decides
        // whether the probe runs at all.
        ProbeFirstGovernor gov = ProbeFirstGovernor.of(region.name, ProbeFirstGovernor.Path.CONSUME);
        boolean probeFirst = gov.shouldProbe(ProbeFirstGovernor.binKey(cx, cz));
        if (probeFirst && tryProbeFirstQueue(pair, left, world, cx, cz, gov)) {
            return;
        }
        runFullLoadAndResolve(pair, left, world, cx, cz, gov, probeFirst);
    }

    /**
     * Probe-first gate for the location caching loop.
     *
     * <p>Returns {@code true} iff the probe committed a verdict that the caller
     * must honour without running the full load path.
     *
     * <p>A {@code null} adjustor result means miss/unknown (see
     * {@code VerticalAdjustor#adjustFromProbe}): the full load decides, as in
     * {@code PregenTask}. This gate therefore never rejects on its own; the
     * governor measures that and skips the probe when it only adds cost.</p>
     *
     * <p>S-005: all probe work stays on the async pool.</p>
     */
    private boolean tryProbeFirstQueue(
            RTPLocation pair, RTPCoords left, RTPWorld<?> world, int cx, int cz,
            ProbeFirstGovernor gov) {
        io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.VerticalAdjustor<?> vert;
        try {
            vert = region.getVert();
        } catch (Throwable t) {
            return false;
        }
        if (vert == null) return false;
        int minY = vert.minY();
        int maxY = vert.maxY();
        if (minY >= maxY) return false;

        CompletableFuture<io.github.dailystruggle.rtp.api.world.ChunkColumnProbe> fut;
        final long probeStart = System.nanoTime();
        try {
            // Widen window by one block below minY so adjustFromProbe's
            // standing-surface y-1 read doesn't trivially reject.
            fut = world.probeChunkColumn(cx, cz, minY - 1, maxY);
        } catch (Throwable t) {
            RTPRuntime.log(Level.FINE,
                    "[RTP] QueueTask probeChunkColumn threw for world=" + world.name()
                            + " chunk=(" + cx + "," + cz + "): " + t);
            return false;
        }
        if (fut == null) return false;

        // Synchronous fast path: default no-op adapter returns completedFuture(null);
        // real adapters with a warm cache frequently complete inline as well.
        if (fut.isDone() && !fut.isCompletedExceptionally()) {
            // Accept or unknown alike: caller runs the full load.
            io.github.dailystruggle.rtp.api.world.ChunkColumnProbe probe = fut.getNow(null);
            long probeNanos = System.nanoTime() - probeStart;
            long drain = (probe != null) ? probe.drainNanos() : 0L;
            long effectiveNanos = (drain > 0L) ? Math.min(drain, probeNanos) : probeNanos;
            gov.recordProbe(effectiveNanos, (probe != null) ? probe.groupSize() : 0, false);
            return false;
        }

        // Async completion: we've committed to this candidate; continuation happens
        // from the whenComplete callback.
        fut.whenComplete((probe, ex) -> {
            long probeNanos = System.nanoTime() - probeStart;
            long drain = (probe != null) ? probe.drainNanos() : 0L;
            long effectiveNanos = (drain > 0L) ? Math.min(drain, probeNanos) : probeNanos;
            gov.recordProbe(effectiveNanos, (probe != null) ? probe.groupSize() : 0, false);
            if (ex != null) {
                RTPRuntime.log(Level.FINE,
                        "[RTP] QueueTask probeChunkColumn failed for world=" + world.name()
                                + " chunk=(" + cx + "," + cz + "): "
                                + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            }
            reenterAsync(() -> runFullLoadAndResolve(pair, left, world, cx, cz, gov, true));
        });
        return true;
    }

    private void runFullLoadAndResolve(
            RTPLocation pair, RTPCoords left, RTPWorld<?> world, int cx, int cz,
            ProbeFirstGovernor gov, boolean afterProbe) {
        // ADR-016 section 13.1 probe-first via getOrLoadChunk traffic-cop.
        // Anvil-backed candidates run inline with no reservation; live-backed
        // candidates allocate a reservation and dispatch to the region thread.
        // Per-attempt chunk-load: per-chunk deadline lives in the world adapter,
        // not here. See note in the pre-reserved branch above.
        final long loadStart = System.nanoTime();
        world.getOrLoadChunk(cx, cz, "QueueTask.runFullLoadAndResolve")
                .whenComplete((chunk, ex) -> {
                    if (ex == null) gov.recordLoad(afterProbe, System.nanoTime() - loadStart);
                    if (ex != null || chunk == null) {
                        if (ex != null) {
                            RTPRuntime.log(Level.WARNING,
                                    "[RTP] QueueTask getOrLoadChunk failed for world=" + world.name()
                                            + " chunk=(" + cx + "," + cz + "): "
                                            + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                        }
                        result.complete(new GenerationResult(null, 1, null));
                        return;
                    }
                    if (chunk.isSelfContained()) {
                        // Anvil branch: no reservation, no region-thread hop.
                        afterChunkResolved(pair, left, world, cx, cz, chunk, /*reservation*/ null);
                        return;
                    }
                    // Live branch: allocate reservation, await ticket apply, dispatch to region thread.
                    long chunkKey = ((long) cx & 0xffffffffL) | ((long) cz << 32);
                    ChunkSet ticket = new ChunkSet(
                            world, cx, cz,
                            Collections.singletonList(CompletableFuture.completedFuture(chunkKey)),
                            new CompletableFuture<>());
                    ChunkReservation reservation = new ChunkReservation(ticket, world);
                    reservation.readyFuture().orTimeout(2, TimeUnit.SECONDS).whenComplete((v, tex) -> {
                        if (tex != null) {
                            RTPRuntime.log(Level.WARNING,
                                    "[RTP] QueueTask ticket apply did not complete within 2s ("
                                            + world.name() + " " + cx + "," + cz + ")");
                            reservation.close();
                            result.complete(new GenerationResult(null, 1, null));
                            return;
                        }
                        io.github.dailystruggle.rtp.api.world.RTPLocation targetLoc =
                                new io.github.dailystruggle.rtp.api.world.RTPLocation(
                                        world, (cx << 4) + 7, 0, (cz << 4) + 7);
                        try {
                            RTPRuntime.serverAccessor().getScheduler().runTask(targetLoc, () -> {
                                try {
                                    if (!world.isChunkLoaded(cx, cz)) {
                                        io.github.dailystruggle.rtp.common.bit.PipelineCbitCounters.recordStaleChunkGuardTripped(
                                                world.name(), cx, cz);
                                        RTPRuntime.log(Level.FINE,
                                                "[RTP] Stale chunk on QueueTask region-thread dispatch ("
                                                        + world.name() + " " + cx + "," + cz + "); rejecting.");
                                        reservation.close();
                                        finishRejected(null);
                                        return;
                                    }
                                    afterChunkResolved(pair, left, world, cx, cz, chunk, reservation);
                                } catch (Throwable t) {
                                    RTPRuntime.log(Level.WARNING,
                                            "[RTP] QueueTask region-thread evaluation threw: " + t, t);
                                    reservation.close();
                                    finishRejected(null);
                                }
                            });
                        } catch (Throwable t) {
                            RTPRuntime.log(Level.WARNING,
                                    "[RTP] QueueTask failed to dispatch region-thread evaluation: " + t, t);
                            reservation.close();
                            finishRejected(null);
                        }
                    });
                });
    }

    @SuppressWarnings("unchecked")
    private void afterChunkResolved(
            RTPLocation pair,
            RTPCoords left,
            RTPWorld<?> world,
            int cx,
            int cz,
            @Nullable RTPChunk<?> chunk,
            @Nullable ChunkReservation reservation) {

        // Defensive re-resolve (Option 2+3, 2026-05-08): a chunk can be unloaded
        // between getOrLoadChunk completing and this consumer reading block state.
        // For live-backed chunks (isSelfContained==false) re-fetch the cached
        // reference and re-check isChunkLoaded - rejection routes through the
        // existing FailTypes.nullChunk attribution path. Anvil-backed chunks
        // (isSelfContained==true) are off-disk snapshots that cannot go stale,
        // so they bypass the guard and proceed unchanged.
        if (chunk != null && !chunk.isSelfContained()) {
            long centerKey = ((long) cx & 0xffffffffL) | ((long) cz << 32);
            RTPChunk<?> live = world.getCachedChunk(centerKey);
            if (live == null || !world.isChunkLoaded(cx, cz)) {
                RTPRuntime.log(Level.FINE,
                        "[RTP] QueueTask center chunk went stale before evaluateSafety ("
                                + world.name() + " " + cx + "," + cz + "); rejecting.");
                finishRejected(reservation);
                return;
            }
            chunk = live;
        }

        boolean pass = chunk != null;

        // Refresh unsafe-block cache (mirrors original inline logic).
        long t = System.currentTimeMillis();
        long dt = t - LocationGenerator.lastUpdate.get();
        Set<String> unsafeBlocks = LocationGenerator.unsafeBlocksCache;
        int safetyRadiusVal = LocationGenerator.safetyRadiusCache.get();
        if (dt > 5000 || dt < 0) {
            ConfigParser<SafetyKeys> safety =
                    (ConfigParser<SafetyKeys>) ActiveConfigs.get().getParser(SafetyKeys.class);
            Object value = ActiveConfigs.get().getConfigValue(BlocksKeys.unsafeBlocks, new ArrayList<>());
            if (value instanceof Collection<?> collection) {
                unsafeBlocks.clear();
                unsafeBlocks.addAll(
                        collection.stream()
                                .filter(Objects::nonNull)
                                .map(Object::toString)
                                .collect(Collectors.toSet()));
                RTPServerAccessor accessor = RTPAPI.serverAccessor;
                Map<String, Set<String>> tagSnapshot =
                        (accessor != null) ? accessor.blockTagSnapshot() : Collections.emptyMap();
                SafetyCompilationCache.getOrCompile(
                        unsafeBlocks,
                        tagSnapshot,
                        rejection ->
                                RTPRuntime.log(
                                        Level.WARNING,
                                        "[advanced/blocks.yml] rejected unsafe-blocks token '"
                                                + rejection.rawToken()
                                                + "': "
                                                + rejection.reason()));
            }
            LocationGenerator.lastUpdate.set(t);
            safetyRadiusVal = safety.getNumber(SafetyKeys.safetyRadius, 0).intValue();
            LocationGenerator.safetyRadiusCache.set(safetyRadiusVal);
            // Ground-sweep depth - reuses SafetyKeys.safetyRadius so it stays
            // distinct from SafetyKeys.platformDepth (which exclusively sizes the
            // platform-creation tool in BukkitRTPWorld.platform / FoliaRTPWorld.platform).
            // Floor of 1 so the live-chunk re-check in runSafetyScan always validates
            // the ground column even when safetyRadius:0 collapsed the cube scan to a
            // no-op (probe-vs-live drift such as ice→water or water flow-in cases).
            int platformDepthVal = Math.max(
                    1,
                    safety.getNumber(SafetyKeys.safetyRadius, 1).intValue());
            LocationGenerator.platformDepthCache.set(platformDepthVal);
        }

        if (!pass) {
            finishRejected(reservation);
            return;
        }

        int safe = safetyRadiusVal;
        int L = safe * 2 + 1;
        int centerChunkX = chunk.x();
        int centerChunkZ = chunk.z();
        final RTPChunk<?>[] localChunks = new RTPChunk<?>[L * L];
        localChunks[safe * L + safe] = chunk;

        // ADR-015 Folia-follow-up: no redundant stale-guard here. Live-backed
        // branch already guarded on the region thread in handlePair; anvil-
        // backed branch has no live chunk to race. A post-dispatch race
        // surfaces organically when neighbour getCachedChunk returns null.

        // Pre-load all needed neighbour chunks async.
        Set<Long> neighbourKeys = new LinkedHashSet<>();
        List<int[]> neighbourIdx = new ArrayList<>();
        for (int x = left.x() - safe; x <= left.x() + safe; x++) {
            int chunkX = x >> 4;
            int dcX = chunkX - centerChunkX;
            for (int z = left.z() - safe; z <= left.z() + safe; z++) {
                int chunkZ = z >> 4;
                int dcZ = chunkZ - centerChunkZ;
                int index = (dcX + safe) * L + (dcZ + safe);
                if (index < 0 || index >= localChunks.length) continue;
                if (localChunks[index] != null) continue;
                long packed = ((long) (chunkX + 0x80000000L) << 32) | (chunkZ + 0x80000000L);
                if (neighbourKeys.add(packed)) {
                    neighbourIdx.add(new int[]{chunkX, chunkZ, index});
                }
            }
        }

        if (neighbourIdx.isEmpty()) {
            evaluateSafety(pair, left, world, localChunks, L, centerChunkX, centerChunkZ, safe, unsafeBlocks, reservation);
            return;
        }

        List<CompletableFuture<Long>> nFutures = new ArrayList<>();
        for (int[] entry : neighbourIdx) {
            world.recordChunkLoadOrigin("QueueTask.replenishNeighbours");
            nFutures.add(world.getChunkAt(entry[0], entry[1]));
        }
        // Neighbour-grid load: per-chunk deadlines live inside the world adapter.
        // We orchestrate via allOf and let it complete naturally.
        CompletableFuture.allOf(nFutures.toArray(new CompletableFuture[0]))
                .whenComplete((v, ex) -> {
                    if (ex != null) {
                        finishRejected(reservation);
                        return;
                    }
                    for (int k = 0; k < nFutures.size(); k++) {
                        Long key = null;
                        try {
                            key = nFutures.get(k).getNow(null);
                        } catch (Throwable ignored) {
                            // leave null
                        }
                        RTPChunk<?> nchunk = (key != null) ? world.getCachedChunk(key) : null;
                        if (nchunk == null) {
                            finishRejected(reservation);
                            return;
                        }
                        localChunks[neighbourIdx.get(k)[2]] = nchunk;
                    }
                    evaluateSafety(pair, left, world, localChunks, L, centerChunkX, centerChunkZ, safe, unsafeBlocks, reservation);
                });
    }

    private void evaluateSafety(
            RTPLocation pair,
            RTPCoords left,
            RTPWorld<?> world,
            RTPChunk<?>[] localChunks,
            int L,
            int centerChunkX,
            int centerChunkZ,
            int safe,
            Set<String> unsafeBlocks,
            ChunkReservation reservation) {

        // Safety scan must run on the centre chunk's owning region thread on
        // Folia - live-backed RTPChunk.isSafe reads Level.getBlockState, which
        // is thread-local. On Spigot/Paper, RTPRuntime.scheduler().runTask(world,cx,cz,..)
        // hops to the MAIN server thread, which would dump a region-hop onto
        // the tick loop per candidate (unacceptable). Only Folia needs the
        // region-thread hop - dispatch inline on other platforms where the
        // current async-worker context is fine for the read.
        Runnable scan = () -> runSafetyScan(pair, left, world, localChunks, L,
            centerChunkX, centerChunkZ, safe, unsafeBlocks, reservation);
        if (isFoliaPlatform()) {
            RTPRuntime.scheduler().runTask(world, centerChunkX, centerChunkZ, scan);
        } else {
            scan.run();
        }
    }

    private static boolean isFoliaPlatform() {
        try {
            return "Folia".equals(RTPRuntime.serverAccessor().getPlatform());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void runSafetyScan(
            RTPLocation pair,
            RTPCoords left,
            RTPWorld<?> world,
            RTPChunk<?>[] localChunks,
            int L,
            int centerChunkX,
            int centerChunkZ,
            int safe,
            Set<String> unsafeBlocks,
            ChunkReservation reservation) {

        // Delegate the pure per-column safety verdict to the shared SafetyScan helper so this
        // queue path and the SubspaceShape group path share one definition of "safe column"
        // (S-001, no drift). Reservation/verifier orchestration stays here.
        boolean pass = SafetyScan.isColumnSafe(
                left, world, localChunks, L, centerChunkX, centerChunkZ, safe, unsafeBlocks);

        if (!pass) {
            finishRejected(reservation);
            return;
        }

        // Non-blocking global-region-verifiers stage.
        final RTPLocation fpair = pair;
        CompletableFuture<Boolean> verifierFuture =
                (region != null && region.skipClaimChecks())
                        ? CompletableFuture.completedFuture(Boolean.TRUE)
                        : GlobalRegionVerifiers.checkGlobalRegionVerifiers(left);
        verifierFuture
                .whenComplete((ok, ex) -> {
                    if (ex != null || !Boolean.TRUE.equals(ok)) {
                        finishRejected(reservation);
                        return;
                    }
                    // SUCCESS: for the live-backed branch, transfer ownership
                    // of the reservation's chunkSet via GenerationResult. For
                    // the anvil-backed branch (reservation==null), synthesise
                    // a fresh view-distance ChunkSet from anvil probes.
                    ChunkSet transferred;
                    if (reservation != null) {
                        // Do NOT transferOwnership() here: the reservation is still passed
                        // into GenerationResult and is closed by TeleportPipelineTask.runCleanup
                        // on every exit path. Calling transferOwnership() flips the
                        // reservation's `transferred` flag, which makes its later close()
                        // a no-op - leaking the kept entry's pinned chunk ticket on every
                        // successful queue-path teleport (kept count growth observed via
                        // /rtp info). The downstream load/verify code only needs the
                        // ChunkSet *view*, not ownership.
                        transferred = reservation.getChunkSet();
                    } else {
                        int ccx = left.x() >> 4;
                        int ccz = left.z() >> 4;
                        int radius = 1; // minimal view-distance analog for anvil branch
                        List<CompletableFuture<Long>> vd = new ArrayList<>();
                        for (int dx = -radius; dx <= radius; dx++) {
                            for (int dz = -radius; dz <= radius; dz++) {
                                world.recordChunkLoadOrigin("QueueTask.anvilViewDistance");
                                vd.add(world.getChunkAt(ccx + dx, ccz + dz));
                            }
                        }
                        transferred = new ChunkSet(world, ccx, ccz, vd, new CompletableFuture<>());
                    }
                    completeOffRegion(new GenerationResult(left, fpair.attempts(), transferred, reservation));
                });
    }

    private void finishRejected(@Nullable ChunkReservation reservation) {
        if (reservation != null) {
            try {
                reservation.close();
            } catch (Throwable ignored) {
                // best-effort close
            }
        }
        // Trampoline through the async pool rather than a direct call. When many
        // queued polls are already completed (e.g. a storm of rejected candidates
        // from an async pre-check) a direct pollNext() recurses pollNext ->
        // handlePair -> afterChunkResolved -> evaluateSafety -> finishRejected ->
        // pollNext on the same stack, which has been observed to exceed 50 frames
        // deep and blow past the tolerable call-stack budget. Re-enter via the
        // async pool to break the stack between rejections.
        reenterAsync(this::pollNext);
    }

    /**
     * Determines whether {@code region} is pumped by AsyncTaskProcessing.
     * Synthetic temp regions are not pumped and do not drain their waitlist.
     */
    private boolean isRegionPumped() {
        for (Region r : ActiveSelection.get().permRegionLookup.values()) {
            if (r == region) return true;
        }
        return false;
    }

    private void fallback() {
        // A region that is not pumped by AsyncTaskProcessing (every synthetic
        // temp region: shape/vert overrides and ADR-065 world-override regions)
        // can never drain its teleport waitlist, so enqueuing would trap the
        // player. Serve it through the pregen path so the teleport completes on
        // first use instead.
        boolean unqueuedFast = custom
                || !isRegionPumped()
                || (sender != null && sender.hasPermission("rtp.unqueued"));
        if (unqueuedFast) {
            RTPRuntime.log(Level.FINE,
                    "[ENQUEUE_TRACE] LocationGenerator taking UNQUEUED fast-path playerId=" + playerId);
            boolean hasPipelineOwner = playerId != null
                    && TeleportSessions.current().latestTeleportData.containsKey(playerId);
            LocationGenerator.getLocationFuture(
                    region, biomeNames, LoadPurpose.IMMEDIATE, null, null, hasPipelineOwner)
                    .whenComplete((res, ex) -> {
                RTPRuntime.log(Level.FINE,
                        "[ENQUEUE_TRACE] LocationGenerator UNQUEUED fast-path result playerId="
                                + playerId + " resNull=" + (res == null));
                if (ex != null) {
                    RTPRuntime.log(Level.WARNING, ex.getMessage(), ex);
                    result.complete(null);
                    return;
                }
                if (res == null) {
                    result.complete(null);
                    return;
                }
                long attempts = res.attempts();
                TeleportData data = TeleportSessions.current().latestTeleportData.get(playerId);
                if (data != null && !data.completed) {
                    data.attempts = attempts;
                }
                result.complete(new GenerationResult(
                        res.coords(), attempts, res.verifiedChunks(), res.reservation()));
            });
            return;
        }

        // Normal enqueue branch: no I/O, runs inline on the async worker.
        try {
            RTPRuntime.log(Level.FINE,
                    "[ENQUEUE_TRACE] LocationGenerator taking ENQUEUE branch playerId=" + playerId
                            + " region=" + region.name);
            TeleportSessions.current().processingPlayers.add(playerId);
            TeleportData data = TeleportSessions.current().latestTeleportData.get(playerId);
            if (data == null) {
                data = new TeleportData();
                MemoryTracker.track(data, "TeleportData-" + playerId.toString(), 120000L);
                data.sender = (sender != null) ? sender : player;
                data.completed = false;
                data.time = System.currentTimeMillis();
                data.delay = (sender != null) ? sender.delay() : player.delay();
                data.targetRegion = region;
                data.originalCoords = new RTPCoords(
                        player.getLocation().world().name(),
                        player.getLocation().x(),
                        player.getLocation().y(),
                        player.getLocation().z());
                TeleportSessions.current().latestTeleportData.put(playerId, data);
            }
            for (int j = 0; j < Region.onPlayerQueuePush.size(); j++) {
                Region.onPlayerQueuePush.get(j).accept(region, playerId);
            }
            region.queueManager.playerQueue.add(playerId);
            TeleportSessions.current().queuedPlayers.add(playerId);
            data.queueLocation = region.queueManager.playerQueue.size();
            RTPRuntime.log(Level.FINE,
                    "[ENQUEUE_TRACE] LocationGenerator ENQUEUED playerId=" + playerId
                            + " queueSize=" + data.queueLocation
                            + " -> calling sendMessage(queueUpdate)");
            RTPRuntime.serverAccessor().sendMessage(playerId, PlayerMessages.queueUpdate);
            RTPRuntime.log(Level.FINE,
                    "[ENQUEUE_TRACE] LocationGenerator sendMessage(queueUpdate) RETURNED playerId=" + playerId);
        } catch (Throwable t) {
            RTPRuntime.log(Level.WARNING, "[RTP] QueueTask enqueue branch failed: " + t, t);
        }
        result.complete(null);
    }
}
