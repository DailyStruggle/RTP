package io.github.dailystruggle.rtp.common.tasks.teleport;

import io.github.dailystruggle.rtp.api.configuration.enums.PlayerMessages;
import io.github.dailystruggle.rtp.api.entity.RTPCommandSender;
import io.github.dailystruggle.rtp.api.entity.RTPPlayer;
import io.github.dailystruggle.rtp.api.selection.GenerationContext;
import io.github.dailystruggle.rtp.api.selection.GenerationResult;
import io.github.dailystruggle.rtp.api.world.ChunkReservation;
import io.github.dailystruggle.rtp.api.world.ChunkSet;
import io.github.dailystruggle.rtp.api.world.RTPCoords;
import io.github.dailystruggle.rtp.api.world.RTPLocation;
import io.github.dailystruggle.rtp.api.world.RTPWorld;
import io.github.dailystruggle.rtp.common.RTP;
import io.github.dailystruggle.rtp.common.configuration.ActiveConfigs;
import net.leaf.yaml.configuration.ConfigParser;
import io.github.dailystruggle.rtp.common.configuration.Configs;
import io.github.dailystruggle.rtp.common.configuration.enums.BlocksKeys;
import io.github.dailystruggle.rtp.common.configuration.enums.ConfigKeys;
import io.github.dailystruggle.rtp.common.configuration.enums.PerformanceKeys;
import io.github.dailystruggle.rtp.common.configuration.enums.SafetyKeys;
import io.github.dailystruggle.rtp.common.governor.ComputeGovernor;
import io.github.dailystruggle.rtp.common.governor.ConsumerLedger;
import io.github.dailystruggle.rtp.common.metrics.CoreMetrics;
import io.github.dailystruggle.rtp.common.mock.SyntheticSideEffects;
import io.github.dailystruggle.rtp.common.playerData.TeleportData;
import io.github.dailystruggle.rtp.common.playerData.TeleportSessions;
import io.github.dailystruggle.rtp.common.runtime.RTPRuntime;
import io.github.dailystruggle.rtp.common.selection.ActiveSelection;
import net.leaf.units.TemporalUnit;
import io.github.dailystruggle.rtp.common.tasks.ChunkTicketHolder;
import io.github.dailystruggle.rtp.common.tasks.RTPRunnable;
import io.github.dailystruggle.rtp.common.tasks.TrackableTask;
import io.github.dailystruggle.rtp.common.tools.SupportLogger;
import io.github.dailystruggle.rtp.common.selection.region.GlobalRegionVerifiers;
import io.github.dailystruggle.rtp.common.selection.region.Region;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.logging.Level;

public final class TeleportPipelineTask extends RTPRunnable implements TrackableTask {
  public enum Phase {
    SETUP,
    LOAD,
    TELEPORT,
    CLEANUP
  }

  private final java.util.concurrent.atomic.AtomicBoolean handledInFlight = new java.util.concurrent.atomic.AtomicBoolean(false);
  /** Wall-clock start (nanos) for {@code avgPipelineMs} histogram, recorded once on cleanup. */
  private final long pipelineStartNanos = System.nanoTime();
  /**
   * ADR-053 section 2a: whether this teleport was served immediately (unqueued) rather than from the
   * at-rate public wait queue. {@code true} for the {@code QueueTask.unqueuedFast} / custom /
   * on-event immediate paths; {@code false} only for the queue-drain serve path (the 4-arg
   * constructor used exclusively by {@code Region.execute}). The slow-teleport latency audit
   * is gated to immediate teleports because a queued task's elapsed window would otherwise be
   * contaminated by at-rate queue-wait time and false-positive on every queued teleport.
   */
  private final boolean immediateTeleport;
  private final java.util.concurrent.atomic.AtomicBoolean pipelineHistogramRecorded = new java.util.concurrent.atomic.AtomicBoolean(false);
  public static final List<Consumer<TeleportPipelineTask>> setupPreActions = new CopyOnWriteArrayList<>();
  public static final List<BiConsumer<TeleportPipelineTask, Boolean>> setupPostActions =
      new CopyOnWriteArrayList<>();
  public static final List<Consumer<TeleportPipelineTask>> loadPreActions = new CopyOnWriteArrayList<>();
  public static final List<Consumer<TeleportPipelineTask>> loadPostActions = new CopyOnWriteArrayList<>();
  public static final List<Consumer<TeleportPipelineTask>> teleportPreActions = new CopyOnWriteArrayList<>();
  public static final List<Consumer<TeleportPipelineTask>> teleportPostActions = new CopyOnWriteArrayList<>();
  public static final List<Consumer<TeleportPipelineTask>> cleanupPreActions = new CopyOnWriteArrayList<>();
  public static final List<Consumer<TeleportPipelineTask>> cleanupPostActions = new CopyOnWriteArrayList<>();

  /**
   * Ticks a successful arrival keeps its destination reservation after {@code setLocation}.
   * Releasing in the teleport tick lets the landing chunk unload (e.g. Paper
   * {@code delay-chunk-unloads-by: 0s}) before the player's own chunk ticket holds it, so the
   * player's first tick sync-loads it on the main thread (S-005). Spans several player
   * chunk-loader cycles; tickets are reference-counted, so overlapping holds are safe.
   */
  static final long ARRIVAL_HOLD_TICKS = 20L;
  /** Arrival reservations awaiting their deferred release, by world; drained by {@code RTP.stop} (S-002). */
  private static final Map<ChunkReservation, RTPWorld<?>> pendingArrivalReleases = new ConcurrentHashMap<>();

  /**
   * Defers {@code held.close()} by {@link #ARRIVAL_HOLD_TICKS} on the destination chunk's thread.
   * Falls back to an immediate release when the hold cannot be scheduled.
   */
  static void holdArrivalReservation(ChunkReservation held, RTPWorld<?> world, int cx, int cz) {
    if (held == null) return;
    if (RTPRuntime.scheduler() == null || world == null) {
      held.close();
      return;
    }
    pendingArrivalReleases.put(held, world);
    try {
      RTPRuntime.scheduler().runTaskLater(world, cx, cz, () -> releaseArrivalReservation(held), ARRIVAL_HOLD_TICKS);
    } catch (Throwable t) {
      RTPRuntime.log(Level.WARNING, "[RTP] arrival chunk hold could not be scheduled; releasing now", t);
      releaseArrivalReservation(held);
    }
  }

  /** Map removal gates the close, so the delayed task and a shutdown flush never both release. */
  private static boolean releaseArrivalReservation(ChunkReservation held) {
    if (pendingArrivalReleases.remove(held) == null) return false;
    try {
      held.close();
    } catch (Throwable t) {
      RTPRuntime.log(Level.WARNING, "[RTP] arrival chunk release failed", t);
    }
    return true;
  }

  /**
   * Releases every pending arrival reservation now. Delayed tasks do not run after disable.
   *
   * @return number of reservations released
   */
  public static int flushArrivalReservations() {
    int released = 0;
    for (ChunkReservation held : pendingArrivalReleases.keySet()) {
      if (releaseArrivalReservation(held)) released++;
    }
    return released;
  }

  /**
   * Chunk keys pinned by pending arrival holds, per world. MemoryTracker treats these as live so
   * its orphan sweep neither counts them as a leak nor releases them early.
   */
  public static Map<RTPWorld<?>, Set<Long>> arrivalHoldChunkKeys() {
    Map<RTPWorld<?>, Set<Long>> keys = new java.util.HashMap<>();
    for (Map.Entry<ChunkReservation, RTPWorld<?>> e : pendingArrivalReleases.entrySet()) {
      ChunkSet set = e.getKey().getChunkSet();
      if (set == null) continue;
      long key = ((long) set.getX() & 0xffffffffL) | ((long) set.getZ() << 32);
      keys.computeIfAbsent(e.getValue(), w -> new java.util.HashSet<>()).add(key);
    }
    return keys;
  }

  static {
    ChunkTicketHolder.heldChunkTicketCounter = TeleportPipelineTask::pendingArrivalReleaseCount;
    ChunkTicketHolder.arrivalHoldKeysSupplier = TeleportPipelineTask::arrivalHoldChunkKeys;
  }

  /** Pending deferred arrival releases; diagnostics and tests. */
  public static int pendingArrivalReleaseCount() {
    return pendingArrivalReleases.size();
  }

  public static class ConfigCache {
    public record Snapshot(
        String unsafe,
        String teleportMessage,
        long viewDistanceTeleport,
        long viewDistanceRestoreInterval,
        boolean postTeleportQueueing,
        boolean setRespawnOnTeleport,
        long lockAfterUses,
        long lockAfterResetMillis) {}

    public static String unsafe = "";
    public static String teleportMessage = "";
    public static long viewDistanceTeleport = 0;
    /**
     * ADR-072: total ticks over which a teleported player's clamped view distance is ramped
     * back up to its pre-teleport value. {@code 0} disables the view-distance clamp entirely.
     */
    public static long viewDistanceRestoreInterval = 200;
    public static boolean postTeleportQueueing = false;
    /** BetterRTP SetAsRespawn parity: anchor the player's respawn to the landed location. */
    public static boolean setRespawnOnTeleport = false;
    /** BetterRTP LockAfter parity: usage cap (0 disables). */
    public static long lockAfterUses = 0;
    /** BetterRTP LockAfter parity: rolling window length in milliseconds (0 = never resets). */
    public static long lockAfterResetMillis = 0;

    static {
      Configs.onReload(ConfigCache::reload);
      if (!RTP.reloading.get()) reload();
    }

    private ConfigCache() {}

    public static Snapshot snapshot() {
      return new Snapshot(
          unsafe,
          teleportMessage,
          viewDistanceTeleport,
          viewDistanceRestoreInterval,
          postTeleportQueueing,
          setRespawnOnTeleport,
          lockAfterUses,
          lockAfterResetMillis);
    }

    public static void reload() {
      Configs configs = ActiveConfigs.get();
      if (configs == null) return;
      Object unsafeVal = configs.getConfigValue(PlayerMessages.unsafe, "");
      unsafe = (unsafeVal != null) ? unsafeVal.toString() : "";
      Object teleportMsgVal = configs.getConfigValue(PlayerMessages.teleportMessage, "");
      teleportMessage = (teleportMsgVal != null) ? teleportMsgVal.toString() : "";

      ConfigParser<PerformanceKeys> perf =
          (ConfigParser<PerformanceKeys>) configs.getParser(PerformanceKeys.class);
      if (perf != null) {
        viewDistanceTeleport = perf.getNumber(PerformanceKeys.viewDistanceTeleport, 0L).longValue();
        viewDistanceRestoreInterval = perf.getDuration(PerformanceKeys.viewDistanceRestoreInterval,
            TemporalUnit.TICK, TemporalUnit.TICK, 200L);
        Object postQueueVal = perf.getConfigValue(PerformanceKeys.postTeleportQueueing, false);
        postTeleportQueueing = postQueueVal != null && Boolean.parseBoolean(postQueueVal.toString());
      }

      ConfigParser<ConfigKeys> cfg =
          (ConfigParser<ConfigKeys>) configs.getParser(ConfigKeys.class);
      if (cfg != null) {
        Object setRespawnVal = cfg.getConfigValue(ConfigKeys.setRespawnOnTeleport, false);
        setRespawnOnTeleport = setRespawnVal != null && Boolean.parseBoolean(setRespawnVal.toString());
        lockAfterUses = cfg.getNumber(ConfigKeys.lockAfterUses, 0L).longValue();
        Object lockAfterResetSeconds = cfg.getConfigValue(ConfigKeys.lockAfterResetSeconds, 0L);
        lockAfterResetMillis = ConfigParser.parseSecondsDurationMillis(
            lockAfterResetSeconds, Long.MIN_VALUE);
        if (lockAfterResetMillis == Long.MIN_VALUE) {
          RTPRuntime.log(Level.WARNING,
              "[RTP] invalid config value for lockAfterResetSeconds: " + lockAfterResetSeconds
                  + "; using 0 (never resets)");
          lockAfterResetMillis = 0L;
        }
      }
    }
  }

  static {
    setupPreActions.add(task -> task.isRunning.set(true));
    setupPostActions.add((task, success) -> { if (!success) task.isRunning.set(false); });
    loadPreActions.add(task -> task.isRunning.set(true));
    teleportPostActions.add(task -> task.isRunning.set(false));
    cleanupPostActions.add(task -> task.isRunning.set(false));
  }
  private Phase currentPhase = Phase.SETUP;
  private final GenerationContext context;
  private final ConfigCache.Snapshot configSnapshot = ConfigCache.snapshot();

  private volatile Region region;
  private volatile RTPCoords coords;
  private volatile TeleportData teleportData;
  private volatile ChunkReservation reservation;
  private volatile ChunkSet chunkSet;

  public final Map<String, String> placeholderMap = new ConcurrentHashMap<>();
  private volatile double distance = 0.0;
  private volatile double distanceFromCenter = 0.0;
  private volatile RTPLocation destination = null;
  // First pre-teleport player location; the post-teleport recompute would otherwise read the
  // player at the destination and report 0 when teleportData.originalCoords is absent.
  private RTPLocation originSnapshot = null;

  /**
   * ADR-058 - region-specific schematic paste. When a {@code schematics/<region>.schem} file
   * is present, {@link #runLoad} (off the region thread) kicks off the decode into this future
   * and {@link #runTeleport} (on the region thread) pastes the result in place of the emergency
   * platform. Both stay {@code null} when no schematic file exists for the region.
   */
  private java.util.concurrent.CompletableFuture<
      net.leaf.schematics.schematic.LoadedSchematic> schematicLoad;
  private io.github.dailystruggle.rtp.api.schematic.SchematicPaster schematicPaster;
  /**
   * ADR-058 / S-004 - the schematic source resolved for this teleport, kept so {@link #runTeleport}
   * can emit an operator-visible WARNING if a region had a schematic file on disk but it never
   * reached a successful paste (decode failure, no paster, or zero placed blocks). Stays
   * {@code null} when no {@code schematics/<region>.schem} file exists (the silent, expected case).
   */
  private net.leaf.schematics.schematic.SchematicSource schematicSource;
  /**
   * ADR-058 / REQ-RTP-S-003: footprint claim verdict, started off-thread in {@link #runLoad} once
   * the schematic decodes, so the destination region thread never joins a claim verifier.
   * Read in {@link #runTeleport} only when done; pending, failed or {@code false} suppresses the
   * paste (fail-safe) and the default platform runs instead.
   */
  private volatile java.util.concurrent.CompletableFuture<Boolean> schematicFootprint;

  /** ADR-058 arrival paste options; shared by the off-thread footprint check and the paste. */
  static net.leaf.schematics.schematic.PasteOptions arrivalPasteOptions() {
    // SURFACE_CENTER: the player lands on a standable floor in the schematic's center column.
    return new net.leaf.schematics.schematic.PasteOptions(
        net.leaf.schematics.schematic.PasteAnchor.SURFACE_CENTER, false, true);
  }

  /**
   * ADR-058 / S-004: regions where platform-level schematic fallback was logged.
   * Collapses duplicate warnings for unsupported paster formats. Keyed {@code <regionName>|<reason>}.
   */
  private static final java.util.Set<String> loggedSchematicPlatformFallback =
      java.util.concurrent.ConcurrentHashMap.newKeySet();

  public volatile boolean deathEffectTriggered = false;

  /**
   * ADR-026 / ADR-058: addon-bound arrival platform creator ({@code RTPHooks#platformCreator()}).
   * Prepared off-thread in {@link #runLoad} and applied on-thread in {@link #buildArrivalPlatform}.
   */
  private io.github.dailystruggle.rtp.api.platform.PlatformCreator platformCreator;
  private java.util.concurrent.CompletableFuture<?> platformPrepare;

  private void initTracking() {
    if (this.trackingId == null) {
      this.trackingId = io.github.dailystruggle.rtp.common.tools.MemoryTracker.track(
          this, "TeleportPipelineTask", 300000L);
    }
  }

  public TeleportPipelineTask(GenerationContext context) {
    this.context = context;
    this.immediateTeleport = true;
    initTracking();
  }

  public TeleportPipelineTask(GenerationContext context, Region region) {
    this.context = context;
    this.region = region;
    this.immediateTeleport = true;
    initTracking();
  }

  public TeleportPipelineTask(GenerationContext context, Region region, RTPCoords preSelectedCoords) {
    this.context = context;
    this.region = region;
    this.coords = preSelectedCoords;
    this.currentPhase = Phase.LOAD;
    this.immediateTeleport = true;
    initTracking();
    computeDistance();
  }

  public TeleportPipelineTask(GenerationContext context, Region region, RTPCoords preSelectedCoords, ChunkReservation reservation) {
    this.context = context;
    this.region = region;
    this.coords = preSelectedCoords;
    this.reservation = reservation;
    this.currentPhase = Phase.LOAD;
    // Queue-drain serve path (Region.execute): this is the at-rate public-queue path, so the
    // slow-teleport latency audit (ADR-053 section 2a) must NOT apply. Backpressure on this path is
    // covered separately by the queue-growth audit (section 2b).
    this.immediateTeleport = false;
    initTracking();
    computeDistance();
  }

  /** Spark-profiler frame tag (diagram 01 / 08). See {@link RTPRunnable#sparkFrameName()}. */
  @Override
  protected String sparkFrameName() { return "rtp_pipeline_attempt"; }

  public Phase getPhase() {
    return this.currentPhase;
  }

  @Override
  public String phaseName() {
    return this.currentPhase != null ? this.currentPhase.name() : "";
  }

  public double getDistance() {
    return distance;
  }

  public double getDistanceFromCenter() {
    return distanceFromCenter;
  }

  public RTPLocation getDestination() {
    return destination;
  }

  public Map<String, String> getPlaceholderMap() {
    return placeholderMap;
  }

  /**
   * Recompute distance placeholders. Never throws: it runs inside the teleport success callback
   * ahead of invulnerability/tracking cleanup, so a cosmetic failure must not skip that cleanup.
   */
  public void computeDistance() {
    try {
      computeDistanceUnchecked();
    } catch (RuntimeException e) {
      RTPRuntime.log(Level.WARNING, "[RTP] distance placeholder computation failed; continuing teleport", e);
    }
  }

  private void computeDistanceUnchecked() {
    if (coords == null) return;
    RTPWorld<?> world = RTPRuntime.serverAccessor().getRTPWorld(coords.worldName());
    if (world == null && region != null) world = region.getWorld();
    this.destination = new RTPLocation(world, coords.x(), coords.y(), coords.z(), reservation);

    RTPLocation origin = null;
    if (teleportData != null && teleportData.originalCoords != null) {
      RTPWorld<?> origWorld = RTPRuntime.serverAccessor().getRTPWorld(teleportData.originalCoords.worldName());
      origin = new RTPLocation(origWorld, teleportData.originalCoords.x(), teleportData.originalCoords.y(), teleportData.originalCoords.z());
    } else if (originSnapshot != null) {
      origin = originSnapshot;
    } else if (context != null && context.player() != null) {
      origin = context.player().getLocation();
      originSnapshot = origin;
    }

    if (origin != null) {
      this.distance = Math.hypot((double) this.destination.x() - origin.x(), (double) this.destination.z() - origin.z());
    } else {
      this.distance = 0.0;
    }

    // Distance from region center (for fixed region references)
    double[] center = getRegionCenter(region);
    this.distanceFromCenter = Math.hypot(this.destination.x() - center[0], this.destination.z() - center[1]);

    RTPPlayer player = (context != null) ? context.player() : null;
    UUID playerId = (player != null) ? player.uuid() : null;
    TeleportData targetData = teleportData;
    if (targetData == null && playerId != null && TeleportSessions.current() != null) {
      targetData = TeleportSessions.current().latestTeleportData.get(playerId);
    }

    if (targetData != null) {
      targetData.distance = this.distance;
      targetData.distanceFromCenter = this.distanceFromCenter;
    }

    updatePlaceholderMap();
  }

  public static double[] getRegionCenter(Region region) {
    if (region == null) return new double[] {0.0, 0.0};
    io.github.dailystruggle.rtp.common.selection.region.selectors.shapes.Shape<?> shape = region.getShape();
    if (shape != null) {
      double cx = Double.NaN;
      double cz = Double.NaN;
      for (Map.Entry<? extends Enum<?>, Object> entry : shape.getData().entrySet()) {
        String name = entry.getKey().name();
        if ((name.equalsIgnoreCase("centerX") || name.equalsIgnoreCase("center_x") || name.equalsIgnoreCase("cx"))
            && entry.getValue() instanceof Number n) {
          cx = n.doubleValue();
        } else if ((name.equalsIgnoreCase("centerZ") || name.equalsIgnoreCase("center_z") || name.equalsIgnoreCase("cz"))
            && entry.getValue() instanceof Number n) {
          cz = n.doubleValue();
        }
      }
      if (!Double.isNaN(cx) && !Double.isNaN(cz)) {
        if (shape instanceof io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.MemoryShape<?>) {
          return new double[] {cx * 16.0, cz * 16.0};
        }
        return new double[] {cx, cz};
      }
    }
    return new double[] {0.0, 0.0};
  }

  private void updatePlaceholderMap() {
    String formattedDistance = String.format(java.util.Locale.US, "%.1f", this.distance);
    String formattedDistanceBlocks = String.valueOf(Math.round(this.distance));
    String formattedDistanceCenter = String.format(java.util.Locale.US, "%.1f", this.distanceFromCenter);
    String formattedDistanceCenterBlocks = String.valueOf(Math.round(this.distanceFromCenter));

    placeholderMap.put("<distance>", formattedDistance);
    placeholderMap.put("<distance_blocks>", formattedDistanceBlocks);
    placeholderMap.put("<distance_center>", formattedDistanceCenter);
    placeholderMap.put("<distance_center_blocks>", formattedDistanceCenterBlocks);
    placeholderMap.put("distance", formattedDistance);
    placeholderMap.put("distance_blocks", formattedDistanceBlocks);
    placeholderMap.put("distance_center", formattedDistanceCenter);
    placeholderMap.put("distance_center_blocks", formattedDistanceCenterBlocks);
    placeholderMap.put("[distance]", formattedDistance);
    placeholderMap.put("[distance_blocks]", formattedDistanceBlocks);
    placeholderMap.put("%distance%", formattedDistance);
    placeholderMap.put("%distance_blocks%", formattedDistanceBlocks);
  }

  private static final String[] ORDERED_TOKENS = new String[] {
      "<distance_center_blocks>",
      "[distance_center_blocks]",
      "%distance_center_blocks%",
      "<distance_blocks>",
      "[distance_blocks]",
      "%distance_blocks%",
      "<distance_center>",
      "[distance_center]",
      "%distance_center%",
      "<distance>",
      "[distance]",
      "%distance%"
  };

  public String formatWithPlaceholders(String text, UUID playerId) {
    if (text == null || text.isEmpty()) return text;
    // Replace delimited tokens first (longer tokens first to avoid partial collision)
    for (String token : ORDERED_TOKENS) {
      String val = placeholderMap.get(token);
      if (val != null) {
        text = text.replace(token, val);
      }
    }
    return io.github.dailystruggle.rtp.common.placeholders.PlaceholderProvider.fillPlaceholders(text, playerId);
  }

  public void setPhase(Phase phase) {
    this.currentPhase = phase;
  }

  @Override
  public void setCancelled(boolean cancel) {
    super.setCancelled(cancel);
    if (cancel) {
      if (this.trackingId != null) {
        io.github.dailystruggle.rtp.common.tools.MemoryTracker.untrack(this.trackingId);
        this.trackingId = null;
      }
      if (player() != null) {
        UUID pid = player().uuid();
        DeathTeleports.effectInFlight().remove(pid);
        DeathTeleports.pending().remove(pid);
      }
    }
  }

  @Override
  public void run() {
    RTPRuntime.log(Level.FINER, "[PIPELINE_TRACE] dispatch phase=" + currentPhase
            + " cancelled=" + isCancelled()
            + " thread=" + Thread.currentThread().getName());
    long spanStartNanos = System.nanoTime();
    try {
      if (isCancelled()) {
        currentPhase = Phase.CLEANUP;
        runCleanup();
        return;
      }
      switch (currentPhase) {
        case SETUP:
          runSetup();
          break;
        case LOAD:
          runLoad();
          break;
        case TELEPORT:
          runTeleport();
          break;
        case CLEANUP:
          runCleanup();
          break;
      }
    } finally {
      RTPPlayer p = (context != null) ? context.player() : null;
      if (p != null && p.uuid() != null) {
        long nowNanos = System.nanoTime();
        ConsumerLedger.active().recordPlayerCharge(p.uuid(), Math.max(0L, nowNanos - spanStartNanos), nowNanos);
      }
    }
  }

  private void runSetup() {
    setupPreActions.forEach(consumer -> consumer.accept(this));
    if (isCancelled()) {
      currentPhase = Phase.CLEANUP;
      runCleanup();
      return;
    }

    RTPPlayer player = context.player();
    if (player == null) {
      currentPhase = Phase.CLEANUP;
      runCleanup();
      return;
    }
    UUID playerId = player.uuid();

    if (region == null) {
      region = ActiveSelection.get().getRegion(player);
    }

    boolean success = false;
    try {
      teleportData = TeleportSessions.current().latestTeleportData.get(playerId);
      if (teleportData == null) {
        teleportData = new TeleportData();
        io.github.dailystruggle.rtp.common.tools.MemoryTracker.track(teleportData, "TeleportData-" + playerId.toString(), 120000L);
        teleportData.sender = (context.sender() != null) ? context.sender() : player;
        teleportData.completed = false;
        teleportData.time = System.currentTimeMillis();
        teleportData.delay = RTP.getDelay(teleportData.sender, region != null ? region.getSettings() : null);
        teleportData.targetRegion = region;
        teleportData.originWorldName = player.getLocation().world().name();
        teleportData.originServerId =
                (io.github.dailystruggle.rtp.common.network.NetworkModeBootstrap.LIVE != null)
                        ? io.github.dailystruggle.rtp.common.network.NetworkModeBootstrap.LIVE.serverId()
                        : null;
        teleportData.originalCoords =
                new RTPCoords(
                        player.getLocation().world().name(),
                        player.getLocation().x(),
                        player.getLocation().y(),
                        player.getLocation().z());
        TeleportSessions.current().latestTeleportData.put(playerId, teleportData);
      }
      recordOriginIfMissing(player);
      teleportData.nextTask = this;
      teleportData.targetRegion = region;

      RTPRuntime.log(java.util.logging.Level.FINE, "[ENQUEUE_TRACE] TeleportPipelineTask.runSetup invoking getLocation playerId=" + player.uuid() + " region=" + (region != null ? region.name : "null") + " thread=" + Thread.currentThread().getName());
      CompletableFuture<GenerationResult> locationFuture = RTPRuntime.serverAccessor().getLocationGenerator().getLocation(region, context);
      if (locationFuture.isDone()) {
        processGenerationResult(locationFuture.join());
      } else {
        locationFuture.thenAcceptAsync(this::processGenerationResult, TeleportPipelineTask::continueOffRegion)
            .exceptionally(e -> {
              SupportLogger.logException(Level.WARNING, "Error in getLocationFuture", e);
              currentPhase = Phase.CLEANUP;
              runCleanup();
              return null;
            });
      }
    } catch (Exception e) {
      SupportLogger.logException(Level.WARNING, "Error in runSetup", e);
      new RTPTeleportCancel(player.uuid()).run();
      currentPhase = Phase.CLEANUP;
      runCleanup();
    }
  }

  /**
   * Folia completes generation results on whichever region thread finished the last chunk read;
   * the result handling (messages, addon hooks, destination chunk-set setup) has no region
   * affinity, so it continues off that thread instead of stacking on it (ADR-112). Elsewhere
   * it runs inline, as before.
   */
  static void continueOffRegion(Runnable r) {
    try {
      if (RTPRuntime.serverAccessor() != null && RTPRuntime.scheduler() != null
          && "Folia".equals(RTPRuntime.serverAccessor().getPlatform()) && RTPRuntime.serverAccessor().isPrimaryThread()) {
        RTPRuntime.scheduler().runTaskAsynchronously(r);
        return;
      }
    } catch (Throwable t) {
      RTPRuntime.log(Level.FINE, "[RTP] off-region hop unavailable; continuing inline: " + t);
    }
    r.run();
  }

  @SuppressWarnings("java:S2093") // ChunkReservation ownership is transferred into this instance; closing in try-with-resources would invalidate chunk reservations
  private void processGenerationResult(GenerationResult res) {
    try {
      RTPPlayer player = context.player();
      if (player == null) {
        currentPhase = Phase.CLEANUP;
        runCleanup();
        return;
      }
      UUID playerId = player.uuid();
      RTPRuntime.log(java.util.logging.Level.FINE, "[ENQUEUE_TRACE] TeleportPipelineTask.processGenerationResult ENTER playerId=" + playerId
              + " resNull=" + (res == null)
              + " inProcessing=" + TeleportSessions.current().processingPlayers.contains(playerId)
              + " inQueuedPlayers=" + TeleportSessions.current().queuedPlayers.contains(playerId)
              + " thread=" + Thread.currentThread().getName());

      boolean success = false;
      try {
        if (res == null) {
          // Queued: the enqueue branch registered the player in queuedPlayers, and
          // Region.execute() spawns a new pipeline task when a location is ready.
          // processingPlayers is not a discriminator: /rtp always holds it here.
          if (TeleportSessions.current().queuedPlayers.contains(playerId)) {
            RTPRuntime.log(java.util.logging.Level.FINE, "[ENQUEUE_TRACE] TeleportPipelineTask silent-halt (queued) playerId=" + playerId);
            if (region != null && handledInFlight.compareAndSet(false, true)) {
              region.inFlightCalculations.getAndDecrement();
            }
            // This task is done; the queue owns the wait. Untracked so the leak sweep cannot
            // force-close it mid-wait and tear down the queued player's TeleportData.
            if (this.trackingId != null) {
              io.github.dailystruggle.rtp.common.tools.MemoryTracker.untrack(this.trackingId);
              this.trackingId = null;
            }
            return;
          }

          // Otherwise generation failed (start failure, biome search miss): S-004 - tell the
          // player, refund, and release the busy lock so the next /rtp is not refused.
          RTPRuntime.log(Level.WARNING, "[RTP] location generation returned no result for player "
                  + playerId + " region=" + (region != null ? region.name : "null")
                  + "; teleport aborted (S-004)");
          RTPCommandSender failSender = sender();
          RTPRuntime.serverAccessor().sendMessage(
                  failSender != null ? failSender.uuid() : playerId, playerId, configSnapshot.unsafe());
          RTPTeleportCancel.refund(playerId);
          TeleportSessions.current().processingPlayers.remove(playerId);
          currentPhase = Phase.CLEANUP;
          runCleanup();
          return;
        }

        coords = res.coords();
        long attempts = res.attempts();
        this.reservation = res.reservation();

        if (coords == null) {
          teleportData.attempts = attempts;
          RTPRuntime.serverAccessor().sendMessage(sender().uuid(), player.uuid(), configSnapshot.unsafe());
          RTPTeleportCancel.refund(player.uuid());
          currentPhase = Phase.CLEANUP;
          runCleanup();
          return;
        }

        teleportData.selectedCoords = coords;
        teleportData.attempts = attempts;
        computeDistance();
        if (player.uuid() != null) {
          ComputeGovernor gov = ComputeGovernor.active();
          double unitCostNanos = gov.estimatedUnitCostNanos();
          gov.consumerLedger().recordConsumption(
              region != null ? region.name : null, player.uuid(), unitCostNanos, System.nanoTime());
        }
        success = true;
      } catch (Exception e) {
        SupportLogger.logException(Level.WARNING, "Error in runSetup", e);
        new RTPTeleportCancel(player.uuid()).run();
        currentPhase = Phase.CLEANUP;
        runCleanup();
      } finally {
        boolean finalSuccess = success;
        setupPostActions.forEach(consumer -> consumer.accept(this, finalSuccess));
        if (success) {
          currentPhase = Phase.LOAD;

          RTPWorld<?> rtpWorld = RTPRuntime.serverAccessor().getRTPWorld(coords.worldName());
          if (rtpWorld == null) rtpWorld = region.getWorld();

          if (this.reservation == null) {
            long radius2 = configSnapshot.viewDistanceTeleport();
            int cx = coords.x() >> 4;
            int cz = coords.z() >> 4;
            int radius = (int) radius2;
            List<CompletableFuture<Long>> chunks = new ArrayList<>();
            for (int x = -radius; x <= radius; x++) {
              for (int z = -radius; z <= radius; z++) {
                rtpWorld.recordChunkLoadOrigin("TeleportPipelineTask.viewDistance");
                chunks.add(rtpWorld.getChunkAt(cx + x, cz + z));
              }
            }
            io.github.dailystruggle.rtp.common.tools.CfDiag.chunkSetPipeline.increment();
            this.chunkSet = new ChunkSet(rtpWorld, cx, cz, chunks, new CompletableFuture<>());
            this.reservation = new ChunkReservation(chunkSet, rtpWorld);
          } else {
            this.chunkSet = this.reservation.getChunkSet();
          }

          if (chunkSet.complete().isDone()) {
            RTPRuntime.scheduler().runTask(rtpWorld, coords.x() >> 4, coords.z() >> 4, this);
          } else {
            RTPRuntime.scheduler().runTaskAsynchronously(this);
          }
        }
      }
    } catch (Exception e) {
      SupportLogger.logException(Level.SEVERE, "Error in processGenerationResult", e);
      new RTPTeleportCancel(player().uuid()).run();
      currentPhase = Phase.CLEANUP;
      runCleanup();
      TeleportSessions.current().processingPlayers.remove(player().uuid());
    }
  }

  private void runLoad() {
    try {
      RTPRuntime.log(Level.FINE, "[PIPELINE_TRACE] runLoad ENTER playerId="
              + (context != null && context.player() != null ? context.player().uuid() : "null")
              + " coordsNull=" + (coords == null)
              + " reservationNull=" + (reservation == null)
              + " thread=" + Thread.currentThread().getName());
      loadPreActions.forEach(consumer -> consumer.accept(this));
      if (isCancelled()) {
        currentPhase = Phase.CLEANUP;
        runCleanup();
        return;
      }

      if (teleportData == null) {
        RTPPlayer player = context.player();
        if (player == null) {
          currentPhase = Phase.CLEANUP;
          runCleanup();
          return;
        }
        UUID playerId = player.uuid();
        teleportData = TeleportSessions.current().latestTeleportData.get(playerId);
        if (teleportData == null) {
          // ... [Standard teleport data initialization]
          teleportData = new TeleportData();
          io.github.dailystruggle.rtp.common.tools.MemoryTracker.track(teleportData, "TeleportData-" + playerId.toString(), 120000L);
          teleportData.sender = (context.sender() != null) ? context.sender() : player;
          teleportData.completed = false;
          teleportData.time = System.currentTimeMillis();
          teleportData.delay = RTP.getDelay(teleportData.sender, region != null ? region.getSettings() : null);
          teleportData.targetRegion = region;
          teleportData.originWorldName = player.getLocation().world().name();
          teleportData.originServerId =
                  (io.github.dailystruggle.rtp.common.network.NetworkModeBootstrap.LIVE != null)
                          ? io.github.dailystruggle.rtp.common.network.NetworkModeBootstrap.LIVE.serverId()
                          : null;
          teleportData.originalCoords =
                  new RTPCoords(
                          player.getLocation().world().name(),
                          player.getLocation().x(),
                          player.getLocation().y(),
                          player.getLocation().z());
          TeleportSessions.current().latestTeleportData.put(playerId, teleportData);
        }
        recordOriginIfMissing(player);
        teleportData.nextTask = this;
        teleportData.targetRegion = region;
        teleportData.selectedCoords = coords;
        computeDistance();
      }

      if (coords == null && teleportData.selectedCoords != null) {
        coords = teleportData.selectedCoords;
      }

      if (region == null || coords == null) {
        currentPhase = Phase.CLEANUP;
        runCleanup();
        return;
      }

      // ADR-058 - region-specific schematic. The presence of <pluginDir>/schematics/<region>.schem
      // is the knob (no config key). The file read + decode is blocking I/O, so it is started here
      // on the load (non-region) thread; the resulting blocks are written on the region thread in
      // runTeleport. Resolution / decode failure is best-effort and never aborts the teleport
      // (S-004): a missing file leaves schematicLoad null and the default platform path runs.
      if (schematicLoad == null) {
        try {
          RTPWorld<?> schemWorld = RTPRuntime.serverAccessor().getRTPWorld(coords.worldName());
          if (schemWorld == null) schemWorld = region.getWorld();
          net.leaf.schematics.schematic.SchematicSource src =
              (schemWorld != null) ? RegionSchematicService.resolveSource(region.name) : null;
          if (src != null) {
            // A schematic file exists for this region: from here on, any failure to actually
            // paste it is operator-relevant and must be logged (S-004), not silently dropped.
            schematicSource = src;
            io.github.dailystruggle.rtp.api.schematic.SchematicPaster paster =
                schemWorld.schematicPaster();
            if (paster == null
                || paster instanceof io.github.dailystruggle.rtp.api.schematic.NoOpSchematicPaster) {
              // S-004 once-per-region: "no paster installed" is a static platform property, so it
              // is logged a single time per region rather than on every teleport (Fabric spam).
              if (loggedSchematicPlatformFallback.add(region.name + "|nopaster")) {
                RTPRuntime.log(Level.WARNING, "[RTP] region schematic '" + region.name + "' resolved to '"
                    + src.path() + "' but no schematic paster is installed on this platform "
                    + "(" + (paster == null ? "null" : paster.getClass().getSimpleName())
                    + "); falling back to default platform (S-004).");
              }
            } else if (!paster.supports(src)) {
              // S-004 once-per-region: format support is static for a platform + file, so log once.
              if (loggedSchematicPlatformFallback.add(
                  region.name + "|unsupported:" + src.formatHint())) {
                RTPRuntime.log(Level.WARNING, "[RTP] region schematic '" + region.name + "' file '"
                    + src.path() + "' (format '" + src.formatHint() + "') is not supported by "
                    + paster.getClass().getSimpleName()
                    + "; falling back to default platform (S-004).");
              }
            } else {
              schematicPaster = paster;
              schematicLoad = paster.load(src);
              final RTPLocation footprintAt =
                  new RTPLocation(schemWorld, coords.x(), coords.y(), coords.z());
              final String footprintWorld = coords.worldName();
              if (schematicLoad != null) {
                final boolean skipClaims = region.skipClaimChecks();
                schematicFootprint = schematicLoad.thenCompose(loaded -> loaded == null
                    ? CompletableFuture.completedFuture(Boolean.FALSE)
                    : schematicFootprintClearAsync(
                        loaded, footprintAt, arrivalPasteOptions(), footprintWorld, skipClaims));
              }
              // load() never throws (it returns a null-completed future on decode failure),
              // so detect that here and surface it; the underlying cause is logged by the
              // paster's load() implementation.
              if (schematicLoad != null && schematicLoad.isDone()
                  && schematicLoad.join() == null) {
                RTPRuntime.log(Level.WARNING, "[RTP] region schematic '" + region.name + "' file '"
                    + src.path() + "' failed to decode; falling back to default platform "
                    + "(S-004). See the preceding schematic-decode log line for the cause.");
              } else {
                RTPRuntime.log(Level.FINE, "[PIPELINE_TRACE] runLoad resolved region schematic '"
                    + region.name + "' from '" + src.path() + "'");
              }
            }
          }
        } catch (Exception e) {
          SupportLogger.logException(Level.WARNING,
              "region schematic load dispatch failed for region '" + region.name + "'", e);
        }
      }

      // ADR-026 - addon-bound arrival platform creator. Resolve it here, on the load (non-region)
      // thread, and kick off its blocking prepare() phase off-thread so the region-thread paste in
      // buildArrivalPlatform only has to write blocks (S-005). A bound SchematicPaster is driven
      // through this same two-phase path - it is no longer special-cased at the dispatch site; its
      // default prepare()/createPlatform() decline gracefully when no source applies.
      if (platformCreator == null) {
        try {
          platformCreator = io.github.dailystruggle.rtp.api.RTPAPI.hooks().platformCreator().current();
        } catch (IllegalStateException ignored) {
          // Hooks facade not loaded yet (REQ-RTP-S-006): no creator, use the default platform.
        } catch (Exception e) {
          SupportLogger.logException(Level.WARNING, "platform creator resolution failed", e);
        }
        if (platformCreator != null) {
          try {
            RTPWorld<?> platWorld = RTPRuntime.serverAccessor().getRTPWorld(coords.worldName());
            if (platWorld == null) platWorld = region.getWorld();
            RTPLocation platAt =
                new RTPLocation(platWorld, coords.x(), coords.y(), coords.z());
            platformPrepare = platformCreator.prepare(platAt);
          } catch (Exception e) {
            SupportLogger.logException(Level.WARNING, "platform creator '"
                + platformCreator.creatorName() + "' prepare() dispatch failed; "
                + "falling back to default platform (S-004)", e);
            platformPrepare = null;
          }
        }
      }

      if (chunkSet == null && reservation != null) {
        chunkSet = reservation.getChunkSet();
      }
      // Fallback to coordinates-based lookup at the region level if available.
      // RTPChunkManager no longer supports direct coordinate-based lookups.
      if (chunkSet == null) {
        // Cached location with no chunk set to await: the teleportDelay warmup still applies.
        long toTicks = remainingDelayTicks();
        currentPhase = Phase.TELEPORT;
        if (toTicks > 0) {
          RTPRuntime.scheduler().runTaskForPlayer(player(), this, toTicks);
        } else {
          RTPRuntime.scheduler().runTask(this);
        }
        return;
      }

      if(!chunkSet.complete().isDone()) RTPRuntime.serverAccessor().sendMessage(player().uuid(), PlayerMessages.chunkLoading);

      RTPRuntime.log(Level.FINER, "[PIPELINE_TRACE] runLoad awaiting chunkSet alreadyDone="
              + chunkSet.complete().isDone() + " cx=" + (coords.x() >> 4) + " cz=" + (coords.z() >> 4));

      chunkSet.complete().thenAccept(aBoolean -> {
                if (isCancelled()) {
                  currentPhase = Phase.CLEANUP;
                  this.run();
                  return;
                }

                if (aBoolean == null || !aBoolean) {
                  currentPhase = Phase.CLEANUP;
                  this.run();
                  return;
                }

                RTPRuntime.log(Level.FINER, "[PIPELINE_TRACE] runLoad chunkSet completed result=" + aBoolean);

                long toTicks = remainingDelayTicks();

                loadPostActions.forEach(consumer -> consumer.accept(this));
                currentPhase = Phase.TELEPORT;
                if (toTicks <= 0 && RTPRuntime.serverAccessor().isPrimaryThread()) {
                  this.run();
                } else {
                  RTPRuntime.scheduler().runTaskForPlayer(player(), this, toTicks);
                }
              });
    } catch (Exception e) {
      SupportLogger.logException(Level.SEVERE, "Error in runLoad", e);
      currentPhase = Phase.CLEANUP;
      runCleanup();
    }
  }

  /**
   * Adopted TeleportData (RTPCmd, Region.execute) carries only the sender; without an origin the
   * cancelDistance move check and /rtp back have nothing to measure from.
   */
  private void recordOriginIfMissing(RTPPlayer player) {
    if (teleportData.originalCoords != null) return;
    RTPLocation loc = player.getLocation();
    if (loc == null || loc.world() == null) return;
    teleportData.originalCoords = new RTPCoords(loc.world().name(), loc.x(), loc.y(), loc.z());
    if (teleportData.originWorldName == null) teleportData.originWorldName = loc.world().name();
    if (teleportData.originServerId == null
        && io.github.dailystruggle.rtp.common.network.NetworkModeBootstrap.LIVE != null) {
      teleportData.originServerId =
          io.github.dailystruggle.rtp.common.network.NetworkModeBootstrap.LIVE.serverId();
    }
  }

  /** Ticks left of the teleportDelay warmup measured from {@code teleportData.time}; never negative. */
  private long remainingDelayTicks() {
    long delay = RTP.getDelay(sender(), region != null ? region.getSettings() : null);
    long remainingTime = delay - (System.currentTimeMillis() - teleportData.time);
    return Math.max(remainingTime / 50, 0L);
  }

  private void runTeleport() {
    RTPRuntime.log(Level.FINE, "[PIPELINE_TRACE] runTeleport ENTER playerId="
            + (context != null && context.player() != null ? context.player().uuid() : "null")
            + " coords=" + (coords != null ? (coords.worldName() + "@" + coords.x() + "," + coords.y() + "," + coords.z()) : "null")
            + " thread=" + Thread.currentThread().getName());
    teleportPreActions.forEach(consumer -> consumer.accept(this));
    if (isCancelled()) {
      currentPhase = Phase.CLEANUP;
      runCleanup();
      return;
    }

    RTPPlayer player = player();
    if (player == null) {
      currentPhase = Phase.CLEANUP;
      runCleanup();
      return;
    }
    UUID playerId = player.uuid();

    // --- Optional PvP / combat-tag execution prefilter (ADR-055) -------------
    // Re-consult combat authority before applying destination. Aborts on combat if configured.
    io.github.dailystruggle.rtp.api.hooks.PvPCombatAction pvpAction;
    try {
      pvpAction = io.github.dailystruggle.rtp.common.pvp.PvPGate.evaluate(playerId);
    } catch (Throwable t) {
      RTPRuntime.log(Level.WARNING,
          "[RTP] PvP gate evaluation threw at execution prefilter; allowing teleport", t);
      pvpAction = io.github.dailystruggle.rtp.api.hooks.PvPCombatAction.ALLOW;
    }
    if (pvpAction != io.github.dailystruggle.rtp.api.hooks.PvPCombatAction.ALLOW) {
      RTPRuntime.serverAccessor().sendMessage(playerId, PlayerMessages.pvpInCombat);
      // S-004: the abort is never silent.
      RTPRuntime.log(Level.WARNING, "[RTP] PvP gate aborted teleport at execution prefilter for "
          + playerId + " (action=" + pvpAction + ", in combat)");
      TeleportSessions.current().processingPlayers.remove(playerId);
      currentPhase = Phase.CLEANUP;
      runCleanup();
      return;
    } else if (io.github.dailystruggle.rtp.common.pvp.PvPGate.isEnabled()
        && io.github.dailystruggle.rtp.common.pvp.PvPGate.isInCombat(playerId)) {
      // ALLOW-and-audit: operator wants visibility without changing behaviour.
      RTPRuntime.log(Level.INFO, "[RTP] PvP gate: " + playerId
          + " is in combat at execution but pvpOnCombat=ALLOW; permitting teleport");
    }
    // --- end PvP execution prefilter -----------------------------------------

    try {
      RTPWorld<?> world = RTPRuntime.serverAccessor().getRTPWorld(coords.worldName());
      if (world == null) world = region.getWorld();
      if (teleportData != null && teleportData.targetRegion == null && region != null) {
        teleportData.targetRegion = region;
      }
      RTPLocation location = new RTPLocation(world, coords.x(), coords.y(), coords.z());
      location.setReservation(reservation);
      boolean buildPlatform = shouldBuildPlatform(world, coords);
      RTPRuntime.log(Level.FINER, "[PIPELINE_TRACE] runTeleport platformDecision=" + buildPlatform
              + " worldNull=" + (world == null));

      // ADR-058 - region-specific schematic paste (region thread). When the region has a
      // schematic file, paste it at the arrival location instead of the emergency platform:
      // the schematic provides the footing the platform would have. The paste is best-effort
      // (S-004) - any skip/failure is audited and the default platform path still runs so the
      // player never lands without footing.
      net.leaf.schematics.schematic.LoadedSchematic loadedSchematic =
          (schematicLoad != null && schematicLoad.isDone()) ? schematicLoad.join() : null;
      // S-004 - a region with a schematic file on disk that nonetheless reaches this point
      // with nothing loaded must not fall through to the platform silently: tell the operator
      // why the island/structure they configured did not appear. The {@code schematicLoad == null}
      // sub-case (no paster installed / unsupported format) is deliberately NOT re-logged here:
      // runLoad already audited it once per region via loggedSchematicPlatformFallback, so
      // repeating it on every teleport would be the exact duplicate-spam this guard removes.
      if (loadedSchematic == null && schematicSource != null && schematicLoad != null) {
        RTPRuntime.log(Level.WARNING, "[RTP] region schematic '" + region.name + "' file '"
            + schematicSource.path() + "' was present but produced no loaded schematic ("
            + (!schematicLoad.isDone() ? "decode still pending at paste time"
                : "decode returned no data")
            + "); falling back to default platform (S-004).");
      }
      if (loadedSchematic != null && schematicPaster != null) {
        // Folia threading rule (and ADR-058): schematic block writes must run on the region
        // that owns the *destination* chunk(s), not on whatever scheduler thread invoked
        // runTeleport (typically the player's current entity-region thread). Pasting directly
        // here throws Folia's "Cannot read world asynchronously" TickThread check whenever the
        // destination region differs from the player's current region. Bounce the paste - and
        // its platform fallback - to the destination region via RTPRuntime.scheduler().runTask(location).
        // On non-Folia platforms this dispatches to the main thread / runs inline.
        // S-001: setLocation is chained after the paste/platform inside that task, so the
        // player never arrives before the footing exists; a throw there fails closed.
        final net.leaf.schematics.schematic.LoadedSchematic loadedFinal =
            loadedSchematic;
        final RTPLocation locFinal = location;
        final boolean buildPlatformFinal = buildPlatform;
        final String worldNameFinal = coords.worldName();
        // ADR-058 / REQ-RTP-S-003: verdict normally precomputed in runLoad; the fallback only
        // starts the verifier futures and is read non-blocking like the precomputed one.
        final CompletableFuture<Boolean> footprintFinal = (schematicFootprint != null)
            ? schematicFootprint
            : schematicFootprintClearAsync(
                loadedFinal, locFinal, arrivalPasteOptions(), worldNameFinal,
                region != null && region.skipClaimChecks());
        RTPRuntime.scheduler().runTask(locFinal, () -> {
          try {
            boolean pasted = false;
            net.leaf.schematics.schematic.PasteOptions pasteOptions =
                arrivalPasteOptions();
            // Footprint claim check (sanctioned GlobalRegionVerifiers registry, never an inline
            // claim-plugin call): any protected, pending or failed verdict suppresses the paste
            // and the default platform runs instead, so the paste never overwrites a claim.
            if (pasteOptions.claimAware() && !footprintVerdictClear(footprintFinal)) {
              RTPRuntime.log(Level.INFO, "[RTP] region schematic '" + region.name + "' "
                  + (footprintFinal.isDone() ? "footprint intersects a claim"
                      : "footprint claim check still pending at paste time")
                  + "; paste suppressed (S-003), falling back to default platform.");
            } else {
              try {
                net.leaf.schematics.schematic.PasteResult pasteResult =
                    schematicPaster.paste(loadedFinal, locFinal, pasteOptions);
                if (pasteResult != null && pasteResult.placed()) {
                  pasted = true;
                  RTPRuntime.log(Level.FINE, "[PIPELINE_TRACE] runTeleport pasted region schematic '"
                      + region.name + "'");
                } else {
                  RTPRuntime.log(Level.WARNING, "[RTP] region schematic '" + region.name
                      + "' not pasted (" + pasteResult + "); falling back to default platform "
                      + "(S-004). See the preceding schematic-paste log line for the per-block "
                      + "cause.");
                }
              } catch (Exception e) {
                SupportLogger.logException(Level.WARNING,
                    "region schematic paste failed for '" + region.name + "'", e);
              }
            }
            if (!pasted && buildPlatformFinal) {
              buildArrivalPlatform(locFinal);
            }
          } catch (Throwable t) {
            failArrivalFooting(playerId, t);
            return;
          }
          finishTeleport(player, playerId, locFinal);
        });
        return;
      }

      if (buildPlatform) {
        try {
          buildArrivalPlatform(location);
        } catch (Throwable t) {
          failArrivalFooting(playerId, t);
          return;
        }
      }
      finishTeleport(player, playerId, location);
    } catch (Exception e) {
      SupportLogger.logException(Level.SEVERE, "Error in runTeleport", e);
      currentPhase = Phase.CLEANUP;
      runCleanup();
    }
  }

  /**
   * S-001 / S-004: arrival footing (schematic paste or platform) could not be placed. The
   * player is not teleported; they are told, refunded and released, and the task cleans up.
   */
  private void failArrivalFooting(UUID playerId, Throwable cause) {
    try {
      SupportLogger.logException(Level.WARNING,
          "arrival footing failed for " + playerId + "; teleport aborted (S-001)", cause);
      RTPRuntime.serverAccessor().sendMessage(playerId, configSnapshot.unsafe());
      RTPTeleportCancel.refund(playerId);
    } finally {
      TeleportSessions.current().processingPlayers.remove(playerId);
      currentPhase = Phase.CLEANUP;
      runCleanup();
    }
  }

  /** Non-blocking read of a footprint verdict: only a completed {@code TRUE} is clear. */
  static boolean footprintVerdictClear(CompletableFuture<Boolean> verdict) {
    return verdict != null && verdict.isDone() && !verdict.isCompletedExceptionally()
        && Boolean.TRUE.equals(verdict.getNow(Boolean.FALSE));
  }

  /** Arrival tail, run once the footing exists: death hold, bookkeeping, setLocation. */
  private void finishTeleport(RTPPlayer player, UUID playerId, RTPLocation location) {
    try {
      if (deathEffectTriggered || DeathTeleports.effectInFlight().contains(playerId)) {
        RTPRuntime.log(Level.FINE, "[PIPELINE_TRACE] runTeleport deathEffect active playerId=" + playerId
            + "; putting teleport on hold until respawn");
        DeathTeleports.pending().put(playerId, this);
        if (teleportData != null) {
          teleportData.processingTime = System.currentTimeMillis() - teleportData.time;
          if (teleportData.sender != null) {
            SyntheticSideEffects.persistTeleportData(playerId, teleportData);
          }
        }
        TeleportSessions.current().processingPlayers.remove(playerId);
        return;
      }

      TeleportSessions.current().invulnerablePlayers.put(playerId, System.currentTimeMillis());

      teleportData.completed = true;
      teleportData.processingTime = System.currentTimeMillis() - teleportData.time;
      SyntheticSideEffects.recordSharedLastTeleport(playerId, teleportData.time);
      if (region != null && region.name != null) {
        RTP.setLastRegionTeleportTime(playerId, region.name, teleportData.time);
      }
      TeleportSessions.current().processingPlayers.remove(playerId);

      // ADR-072: clamp the player's view distance immediately before the teleport so the engine's
      // implicit placement/chunk-tracking ring is small, then steadily restore it. Applied here
      // (before setLocation) so it shrinks the very burst the feature exists to smooth. No-ops when
      // disabled, unsupported by the platform, or when the clamp would not actually shrink the view.
      ViewDistanceRestoreTask.clampAndSchedule(
          player, (int) configSnapshot.viewDistanceTeleport(), configSnapshot.viewDistanceRestoreInterval());

      CompletableFuture<Boolean> setLocation = player.setLocation(location);
      RTPRuntime.log(Level.FINE, "[PIPELINE_TRACE] runTeleport setLocation dispatched playerId=" + playerId
              + " attempts=" + teleportData.attempts
              + " processingTime=" + teleportData.processingTime + "ms");
      // Gate null-checks the accessor: a throw here would skip the completion callback below
      // (arrival hold, S-004 audit).
      SyntheticSideEffects.persistTeleportData(playerId, teleportData);

      setLocation.whenComplete(
          (aBoolean, throwable) -> {
            try {
              RTPRuntime.log(Level.FINER, "[PIPELINE_TRACE] runTeleport setLocation completed playerId=" + playerId
                      + " success=" + aBoolean
                      + " throwable=" + (throwable != null ? throwable.getClass().getSimpleName() : "none"));
              if (reservation != null) {
                ChunkReservation held = reservation;
                this.reservation = null;
                if (throwable == null && aBoolean != null && aBoolean) {
                  holdArrivalReservation(held, location.world(), location.x() >> 4, location.z() >> 4);
                } else {
                  held.close();
                }
              }
              if (throwable != null) {
                SupportLogger.logException(Level.SEVERE, "Error in setLocation callback", throwable);
              }
              if (aBoolean != null && aBoolean) {
                teleportData.processingTime = System.currentTimeMillis() - teleportData.time;
                computeDistance();
                // ADR-104 heatmap layer; ADR-121 s11: mock landings go to BitTeleportLog instead
                SyntheticSideEffects.recordLanding(
                    playerId, region != null ? region.name : null, location, teleportData);

                // BetterRTP SetAsRespawn parity: anchor the player's respawn to the
                // landed location. Runs on the teleport completion thread (the owning
                // thread of the destination), so the native call is region-safe. S-004:
                // a failure is logged, never silently swallowed, and never aborts cleanup.
                if (configSnapshot.setRespawnOnTeleport()) {
                  try {
                    player.setRespawnLocation(location);
                  } catch (Throwable t) {
                    RTPRuntime.log(Level.WARNING,
                        "[RTP] setRespawnOnTeleport failed for " + playerId, t);
                  }
                }

                // BetterRTP LockAfter parity: count this successful use toward the
                // per-player cap. No-op while lockAfterUses <= 0.
                if (configSnapshot.lockAfterUses() > 0) {
                  SyntheticSideEffects.recordLimitUse(playerId,
                      configSnapshot.lockAfterUses(), configSnapshot.lockAfterResetMillis(),
                      System.currentTimeMillis());
                }

                String message = formatWithPlaceholders(configSnapshot.teleportMessage(), playerId);
                RTPRuntime.serverAccessor().sendMessage(playerId, message);
              } else if (DeathTeleports.effectInFlight().contains(playerId)) {
                // Player died deliberately via DEATH effect in pipeline; respawn location was
                // anchored to target and this teleport is completed rather than failed.
                if (teleportData != null) {
                  teleportData.completed = true;
                }
              } else {
                RTPRuntime.serverAccessor().sendMessage(playerId, configSnapshot.unsafe());
              }

              // Null-safe fetch to prevent silent CompletableFuture crashes in test environments
              long durationTicks = 0L;
              ConfigParser<SafetyKeys> safetyParser = (ConfigParser<SafetyKeys>) ActiveConfigs.get().getParser(SafetyKeys.class);
              if (safetyParser != null) {
                durationTicks = safetyParser.getDuration(SafetyKeys.invulnerabilityTime,
                    TemporalUnit.SECOND, TemporalUnit.TICK, 0L);
              }

              if (durationTicks > 0) {
                TeleportSessions.current().invulnerablePlayers.put(playerId, System.currentTimeMillis());
                RTPRuntime.scheduler().runTaskLater(() -> {
                  TeleportSessions.current().invulnerablePlayers.remove(playerId);
                }, durationTicks);
              } else {
                TeleportSessions.current().invulnerablePlayers.remove(playerId);
              }

              teleportPostActions.forEach(consumer -> {
                try {
                  consumer.accept(this);
                } catch (Exception e) {
                  SupportLogger.logException(Level.WARNING, "Error in teleportPostAction", e);
                }
              });

              // postTeleportQueueing: opportunistically schedule one cache-refill
              // task on the region's cachePipeline after a successful teleport.
              // Mirrors the periodic deficit loop in Region (Region.java:720); the
              // task self-gates on cache fullness, so this is at worst a no-op
              // when the cache is already at cacheCap. Default off (PerformanceKeys).
              if (aBoolean != null && aBoolean
                  && configSnapshot.postTeleportQueueing()
                  && region != null
                  && region.cachePipeline != null) {
                try {
                  region.cachePipeline.add(
                      new io.github.dailystruggle.rtp.common.selection.region.RegionCacheTask(
                          region, 1_000_000L));
                } catch (Throwable t) {
                  RTPRuntime.log(Level.WARNING,
                      "[RTP] postTeleportQueueing dispatch failed: " + t, t);
                }
              }

            } catch (Exception e) {
              SupportLogger.logException(Level.SEVERE, "Fatal error in teleport callback", e);
            } finally {
              currentPhase = Phase.CLEANUP;
              this.run();
            }
          });

    } catch (Exception e) {
      SupportLogger.logException(Level.SEVERE, "Error in runTeleport", e);
      currentPhase = Phase.CLEANUP;
      runCleanup();
    }
  }

  /**
   * Finalizes a held teleport that was suspended because a DEATH effect was active.
   *
   * @param respawned {@code true} if player respawned, {@code false} if disconnected or cancelled.
   */
  public void completeDeathTeleport(boolean respawned) {
    UUID playerId = (context != null && context.player() != null) ? context.player().uuid() : null;
    if (playerId != null) {
      DeathTeleports.effectInFlight().remove(playerId);
      DeathTeleports.pending().remove(playerId);
    }
    try {
      if (respawned) {
        if (teleportData != null) {
          teleportData.completed = true;
        }
        if (playerId != null) {
          computeDistance();
          if (destination != null) {
            SyntheticSideEffects.recordLanding(
                playerId, region != null ? region.name : null, destination, teleportData);
          }
          if (configSnapshot.lockAfterUses() > 0) {
            SyntheticSideEffects.recordLimitUse(playerId,
                configSnapshot.lockAfterUses(), configSnapshot.lockAfterResetMillis(),
                System.currentTimeMillis());
          }

          String message = formatWithPlaceholders(configSnapshot.teleportMessage(), playerId);
          RTPRuntime.serverAccessor().sendMessage(playerId, message);

          // Invulnerability duration on respawn
          long durationTicks = 0L;
          ConfigParser<SafetyKeys> safetyParser = (ConfigParser<SafetyKeys>) ActiveConfigs.get().getParser(SafetyKeys.class);
          if (safetyParser != null) {
            durationTicks = safetyParser.getDuration(SafetyKeys.invulnerabilityTime,
                TemporalUnit.SECOND, TemporalUnit.TICK, 0L);
          }
          if (durationTicks > 0) {
            TeleportSessions.current().invulnerablePlayers.put(playerId, System.currentTimeMillis());
            RTPRuntime.scheduler().runTaskLater(() -> {
              TeleportSessions.current().invulnerablePlayers.remove(playerId);
            }, durationTicks);
          } else {
            TeleportSessions.current().invulnerablePlayers.remove(playerId);
          }
        }

        teleportPostActions.forEach(consumer -> {
          try {
            consumer.accept(this);
          } catch (Exception e) {
            SupportLogger.logException(Level.WARNING, "Error in teleportPostAction", e);
          }
        });

        if (configSnapshot.postTeleportQueueing()
            && region != null
            && region.cachePipeline != null) {
          try {
            region.cachePipeline.add(
                new io.github.dailystruggle.rtp.common.selection.region.RegionCacheTask(
                    region, 1_000_000L));
          } catch (Throwable t) {
            RTPRuntime.log(Level.WARNING,
                "[RTP] postTeleportQueueing dispatch failed: " + t, t);
          }
        }
      }
    } catch (Exception e) {
      SupportLogger.logException(Level.SEVERE, "Fatal error in completeDeathTeleport", e);
    } finally {
      currentPhase = Phase.CLEANUP;
      runCleanup();
    }
  }

  /**
   * Decide whether emergency arrival platform is required (ADR-015, REQ-RTP-S-005).
   * Checks cached chunk without triggering synchronous chunk I/O.
   */
  private static boolean shouldBuildPlatform(RTPWorld<?> world, RTPCoords coords) {
    if (world == null || coords == null) return false;
    try {
      @SuppressWarnings("unchecked")
      ConfigParser<SafetyKeys> safety =
          (ConfigParser<SafetyKeys>) ActiveConfigs.get().getParser(SafetyKeys.class);
      int radius = (safety == null) ? 0 : safety.getNumber(SafetyKeys.platformRadius, 0).intValue();
      // Honour the documented "disable platforms" contract in safety.yml up front, so we never
      // charge the cost of a safety check when the operator has opted out entirely.
      if (radius < 0) return false;

      int x = coords.x();
      int y = coords.y();
      int z = coords.z();
      int cx = x >> 4;
      int cz = z >> 4;
      long key = ((long) cx & 0xffffffffL) | (((long) cz & 0xffffffffL) << 32);
      io.github.dailystruggle.rtp.api.world.RTPChunk<?> chunk = world.getCachedChunk(key);
      if (chunk == null) return false;

      java.util.Set<String> unsafe = new java.util.HashSet<>();
      if (safety != null) {
        Object raw = ActiveConfigs.get().getConfigValue(BlocksKeys.unsafeBlocks, new ArrayList<>());
        if (raw instanceof java.util.Collection<?> col) {
          for (Object o : col) if (o != null) unsafe.add(o.toString().toUpperCase());
        }
      }

      int lx = x & 15;
      int lz = z & 15;
      int minY = world.getMinHeight();

      // Landing block itself unsafe (unsafe-material list covers lava/fire/magma/void_air/etc.)
      // - build platform to preserve S-001 semantics when the vert-adjustor placed us on top of
      // or inside an unsafe block.
      if (!chunk.isSafe(lx, y, lz, unsafe)) return true;

      // Block directly below is air or liquid - vert-adjustor gave us an airborne or swimming
      // landing; platform provides footing. Uses isAir for air/void_air and the unsafe set for
      // lava (which is the common water/lava case; pure water will fall through to `false`,
      // which is the prior behaviour for swim-spawn configs).
      int belowY = y - 1;
      if (belowY < minY) return true;
      if (chunk.isAir(lx, belowY, lz)) return true;
      if (!chunk.isSafe(lx, belowY, lz, unsafe)) return true;

      return false;
    } catch (Exception e) {
      // Never let the platform heuristic itself abort a teleport.
      SupportLogger.logException(Level.FINE, "shouldBuildPlatform evaluation failed", e);
      return false;
    }
  }

  /**
   * Build arrival platform at {@code at}, preferring addon-bound
   * {@link io.github.dailystruggle.rtp.api.platform.PlatformCreator} (ADR-026/ADR-058).
   */
  private void buildArrivalPlatform(RTPLocation at) {
    if (at == null || at.world() == null) return;
    if (platformCreator != null) {
      boolean built;
      try {
        // The prepare() future was kicked off off-thread in runLoad; join its handle only if it
        // has already completed so the region thread never blocks (S-005). A still-pending or
        // failed prepare yields a null handle, which a well-behaved creator treats as "decline".
        Object prepared =
            (platformPrepare != null && platformPrepare.isDone()) ? platformPrepare.join() : null;
        built = platformCreator.createPlatform(at, prepared);
      } catch (Exception e) {
        SupportLogger.logException(Level.WARNING,
            "platform creator '" + platformCreator.creatorName()
                + "' threw; falling back to default platform (S-004)", e);
        built = false;
      }
      if (built) {
        RTPRuntime.log(Level.FINE, "[PIPELINE_TRACE] arrival platform built by '"
            + platformCreator.creatorName() + "'");
        return;
      }
      RTPRuntime.log(Level.FINE, "[PIPELINE_TRACE] platform creator '" + platformCreator.creatorName()
          + "' declined; using default platform");
    }
    // Reservation-free copy: platform() implementations close the location's reservation, which
    // would drop the arrival ticket before setLocation. The pipeline owns that release.
    at.world().platform(new RTPLocation(at.world(), at.x(), at.y(), at.z()));
  }

  /**
   * ADR-058 / REQ-RTP-S-003: footprint claim guard for region schematic pastes.
   *
   * Never joins: the per-cell verifier futures are combined, so the caller (off-thread in
   * {@link #runLoad}) does not block and the region thread only reads the completed verdict.
   *
   * @return future of {@code true} when footprint is clear (or no verifiers registered);
   *     {@code false} when any cell is protected or any check errors (fail-safe)
   */
  static CompletableFuture<Boolean> schematicFootprintClearAsync(
      net.leaf.schematics.schematic.LoadedSchematic schematic,
      RTPLocation at,
      net.leaf.schematics.schematic.PasteOptions options,
      String fallbackWorldName) {
    return schematicFootprintClearAsync(schematic, at, options, fallbackWorldName, false);
  }

  static CompletableFuture<Boolean> schematicFootprintClearAsync(
      net.leaf.schematics.schematic.LoadedSchematic schematic,
      RTPLocation at,
      net.leaf.schematics.schematic.PasteOptions options,
      String fallbackWorldName,
      boolean skipClaimChecks) {
    if (skipClaimChecks) {
      return CompletableFuture.completedFuture(Boolean.TRUE);
    }
    int width = schematic.width();
    int length = schematic.length();
    if (width <= 0 || length <= 0) {
      return CompletableFuture.completedFuture(Boolean.TRUE);
    }
    int baseX;
    int baseZ;
    switch (options.anchor()) {
      case ORIGIN:
        baseX = at.x() + schematic.offsetX();
        baseZ = at.z() + schematic.offsetZ();
        break;
      case CENTER:
      case BOTTOM_CENTER:
      default:
        baseX = at.x() - (width - 1) / 2;
        baseZ = at.z() - (length - 1) / 2;
        break;
    }
    String worldName = (at.world() != null) ? at.world().name() : fallbackWorldName;
    int y = at.y();
    List<CompletableFuture<Boolean>> checks = new ArrayList<>(width * length);
    for (int dz = 0; dz < length; dz++) {
      for (int dx = 0; dx < width; dx++) {
        RTPCoords cell = new RTPCoords(worldName, baseX + dx, y, baseZ + dz);
        try {
          CompletableFuture<Boolean> check =
              GlobalRegionVerifiers.checkGlobalRegionVerifiers(cell);
          if (check == null) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
          }
          // A cell already known protected short-circuits without issuing the rest.
          if (check.isDone() && !check.isCompletedExceptionally()
              && Boolean.FALSE.equals(check.getNow(null))) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
          }
          checks.add(check);
        } catch (Throwable t) {
          // Fail-safe (S-003): if the footprint claim check itself errors, treat the cell as
          // protected and suppress the paste rather than risk overwriting a claim.
          SupportLogger.logException(Level.FINE,
              "schematic footprint claim check failed; suppressing paste", t);
          return CompletableFuture.completedFuture(Boolean.FALSE);
        }
      }
    }
    return CompletableFuture.allOf(checks.toArray(new CompletableFuture[0]))
        .handle((ignored, err) -> {
          if (err != null) {
            SupportLogger.logException(Level.FINE,
                "schematic footprint claim check failed; suppressing paste", err);
            return Boolean.FALSE;
          }
          for (CompletableFuture<Boolean> check : checks) {
            // All complete normally here; getNow never blocks.
            if (Boolean.FALSE.equals(check.getNow(null))) {
              return Boolean.FALSE;
            }
          }
          return Boolean.TRUE;
        });
  }

  private void runCleanup() {
    // Record this attempt's wall-clock duration into the global pipeline
    // histogram exactly once. Cleanup is the unique terminal phase for every code
    // path (success, cancel, exception, GC sweep), so this is the right place. The
    // try/catch is defensive: a metrics record must never abort cleanup (S-004).
    if (pipelineHistogramRecorded.compareAndSet(false, true)) {
      try {
        long elapsedMs = (System.nanoTime() - pipelineStartNanos) / 1_000_000L;
        CoreMetrics.instance().pipelineHistogram().record(elapsedMs);
        // ADR-053 section 2a (REQ-RTP-OBS-005): audit a slow latency only for immediate/unqueued
        // teleports. Queued (at-rate) teleports are excluded because their elapsed window
        // includes queue-wait time and would false-positive; their degradation signal is the
        // queue-growth audit (section 2b). The counter/WARN live on CoreMetrics; the audit is opt-out
        // (slowPipelineThresholdMs <= 0 disables) and never aborts cleanup (S-004 posture).
        if (immediateTeleport) {
          UUID auditId = (context != null && context.player() != null)
                  ? context.player().uuid() : null;
          String auditCtx = "player=" + auditId
                  + " region=" + (region != null ? region.name : "null");
          CoreMetrics.instance().auditImmediateTeleport(elapsedMs, auditCtx);
        }
      } catch (Throwable ignored) {
        // intentionally swallowed: metrics must not interfere with teardown.
      }
    }
    RTPRuntime.log(Level.FINE, "[PIPELINE_TRACE] runCleanup ENTER playerId="
            + (context != null && context.player() != null ? context.player().uuid() : "null")
            + " reservationNull=" + (reservation == null)
            + " handledInFlight=" + handledInFlight.get()
            + " thread=" + Thread.currentThread().getName());
    cleanupPreActions.forEach(consumer -> consumer.accept(this));
    if (this.teleportData != null) {
      if (this.teleportData.sender != null) {
        this.teleportData.sender = this.teleportData.sender.toPureData();
      }
      if (this.teleportData.targetRegion != null) {
        this.teleportData.targetRegionName = this.teleportData.targetRegion.name;
      }
    }
    try {
      // Explicitly untrack the data to prevent false positive leak alerts
      if (this.teleportData != null) {
        io.github.dailystruggle.rtp.common.tools.MemoryTracker.untrack(this.teleportData);
      }

      // Add untracking for the pipeline task itself
      if (this.trackingId != null) {
        io.github.dailystruggle.rtp.common.tools.MemoryTracker.untrack(this.trackingId);
        this.trackingId = null;
      }

      if (player() != null) {
        UUID pid = player().uuid();
        DeathTeleports.effectInFlight().remove(pid);
        DeathTeleports.pending().remove(pid);
        TeleportData data = TeleportSessions.current().latestTeleportData.get(pid);

        // Strict reference verification prevents overwriting subsequent requests
        if (data != null && data == this.teleportData && !data.completed) {
          TeleportSessions.current().latestTeleportData.remove(pid);
        }
      }

      if (reservation != null) {
        RTPWorld<?> rtpWorld = (coords != null) ? RTPRuntime.serverAccessor().getRTPWorld(coords.worldName()) : null;
        if (rtpWorld == null && region != null) rtpWorld = region.getWorld();
        RTPRuntime.log(Level.FINER, "[PIPELINE_TRACE] runCleanup releasing reservation world=" + rtpWorld);
        reservation.close();
        reservation = null;
      }
      cleanupPostActions.forEach(consumer -> consumer.accept(this));
    } finally {
      // Atomic gating prevents double-decrements on concurrent thread crashes
      if (region != null && handledInFlight.compareAndSet(false, true)) {
        region.inFlightCalculations.getAndDecrement();
      }
      if (this.teleportData != null && this.teleportData.nextTask == this) {
        this.teleportData.nextTask = null;
      }
      // Deliver the public-API completion outcome exactly once AFTER untracking
      // TeleportData/trackingId, releasing chunk reservations, and clearing
      // in-flight counters so callers waking on RTPAPI.teleport's future never
      // observe unreleased resources (REQ-RTP-S-002, REQ-RTP-S-004).
      if (this.teleportData != null) {
        this.teleportData.fireOnComplete();
        this.teleportData.onComplete = null;
      }
    }
  }

  public RTPPlayer player() {
    return context.player();
  }

  public RTPCommandSender sender() {
    return context.sender();
  }

  public Region region() {
    return region;
  }

  public RTPCoords coords() {
    return coords;
  }
}
