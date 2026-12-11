package io.github.dailystruggle.rtp.bukkit.bukkitListeners;

import io.github.dailystruggle.rtp.api.RTPAPI;
import io.github.dailystruggle.rtp.api.configuration.enums.PlayerMessages;
import io.github.dailystruggle.rtp.api.entity.RTPCommandSender;
import io.github.dailystruggle.rtp.api.entity.RTPPlayer;
import io.github.dailystruggle.rtp.api.selection.GenerationContext;
import io.github.dailystruggle.rtp.api.world.RTPCoords;
import io.github.dailystruggle.rtp.api.world.RTPWorld;
import io.github.dailystruggle.rtp.common.RTP;
import io.github.dailystruggle.rtp.common.configuration.ActiveConfigs;
import net.leaf.yaml.configuration.ConfigParser;
import io.github.dailystruggle.rtp.common.configuration.enums.ConfigKeys;
import io.github.dailystruggle.rtp.common.configuration.enums.LoggingKeys;
import io.github.dailystruggle.rtp.common.playerData.TeleportData;
import io.github.dailystruggle.rtp.api.selection.GenerationResult;
import io.github.dailystruggle.rtp.common.playerData.TeleportSessions;
import io.github.dailystruggle.rtp.common.runtime.RTPRuntime;
import io.github.dailystruggle.rtp.common.selection.ActiveSelection;
import io.github.dailystruggle.rtp.common.selection.region.RTPLocation;
import io.github.dailystruggle.rtp.common.selection.region.Region;
import io.github.dailystruggle.rtp.common.tasks.teleport.DeathTeleports;
import io.github.dailystruggle.rtp.common.tasks.teleport.RTPTeleportCancel;
import io.github.dailystruggle.rtp.common.tasks.teleport.TeleportPipelineTask;
import io.github.dailystruggle.rtp.common.tools.ParsePermissions;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.*;

public class OnEventTeleports implements Listener {
  private final ConcurrentSkipListSet<UUID> respawningPlayers = new ConcurrentSkipListSet<>();
  private final Map<UUID, Double> playerMoveDistances = new ConcurrentHashMap<>();

  private static boolean checkPerms(Player player, String... permissions) {
    return ParsePermissions.hasPerm(
        RTPRuntime.serverAccessor().getSender(player.getUniqueId()), "rtp.onevent.", permissions);
  }

  private static void teleportAction(Player player) {
    if (TeleportSessions.current().processingPlayers.contains(player.getUniqueId())) return;
    TeleportSessions.current().processingPlayers.add(player.getUniqueId());
    TeleportData teleportData = TeleportSessions.current().latestTeleportData.get(player.getUniqueId());
    if (teleportData != null) {
      if (!teleportData.completed) return;
      TeleportSessions.current().priorTeleportData.put(player.getUniqueId(), teleportData);
    }
    TeleportSessions.current().latestTeleportData.remove(player.getUniqueId());
    io.github.dailystruggle.rtp.api.entity.RTPPlayer rtpPlayer =
        RTPRuntime.serverAccessor().getPlayer(player.getUniqueId());
    TeleportPipelineTask pipelineTask = new TeleportPipelineTask(new GenerationContext(rtpPlayer, rtpPlayer, null), ActiveSelection.get().getRegion(rtpPlayer));
    pipelineTask.setDelay(10);
    pipelineTask.region().inFlightCalculations.incrementAndGet();
    RTPRuntime.scheduler().runTaskAsynchronously(pipelineTask);
  }

  @EventHandler(priority = EventPriority.NORMAL)
  public void onPlayerChangeWorld(PlayerChangedWorldEvent event) {
    Player player = event.getPlayer();
    // skip world-change events that were triggered by an RTP teleport itself
    if (TeleportSessions.current().invulnerablePlayers.containsKey(player.getUniqueId())) return;
    if (checkPerms(event.getPlayer(), "changeworld")) {
      ConfigParser<LoggingKeys> logging =
          (ConfigParser<LoggingKeys>) ActiveConfigs.get().getParser(LoggingKeys.class);
      boolean verbose = false;
      if (logging != null) {
        Object o = logging.getConfigValue(LoggingKeys.event_join, false);
        if (o instanceof Boolean) {
          verbose = (Boolean) o;
        } else {
          verbose = Boolean.parseBoolean(o.toString());
        }
      }
      if (verbose)
        RTP.log(Level.INFO, "#0080FF[RTP] teleporting player:" + player + " on world change");

      teleportAction(player);
    }
  }

  @EventHandler(priority = EventPriority.LOW)
  public void onPlayerDeath(PlayerDeathEvent event) {
    Player player = event.getEntity();
    UUID id = player.getUniqueId();

    if (DeathTeleports.pending().containsKey(id) || DeathTeleports.effectInFlight().contains(id)) {
      // Intentional death effect in active teleport pipeline:
      // Do NOT cancel the teleport, do NOT refund, and do NOT generate or recycle a respawn location.
      // The destination coordinate was anchored as the player's respawn location.
      return;
    }

    TeleportData senderData = TeleportSessions.current().latestTeleportData.get(id);

    RTPCommandSender sender = RTPRuntime.serverAccessor().getSender(id);
    if (senderData != null) {
      if (senderData.sender == null) {
        senderData.sender = sender;
      }

      long dt = System.currentTimeMillis() - senderData.time;

      if (dt < 0) dt = Long.MAX_VALUE + dt;

      if (dt < sender.cooldown()) {
        return;
      }
    }

    // cancel previous teleport
    new RTPTeleportCancel(id).run();

    if (!checkPerms(player, "respawn")) return;

    ConfigParser<LoggingKeys> logging =
        (ConfigParser<LoggingKeys>) ActiveConfigs.get().getParser(LoggingKeys.class);
    boolean verbose = false;
    if (logging != null) {
      Object o = logging.getConfigValue(LoggingKeys.event_join, false);
      if (o instanceof Boolean) {
        verbose = (Boolean) o;
      } else {
        verbose = Boolean.parseBoolean(o.toString());
      }
    }
    if (verbose)
      RTP.log(
          Level.INFO,
          "#0080FF[RTP] generating respawn location for player:" + player + " on death");

    respawningPlayers.add(id);

    Region region = ActiveSelection.get().getRegion(RTPRuntime.serverAccessor().getPlayer(player.getUniqueId()));

    // I don't know how this can happen, but in case player dies twice, don't reprocess
    if (region.queueManager.fastLocations.containsKey(id)) return;

    CompletableFuture<RTPLocation> future = new CompletableFuture<>();
    region.queueManager.fastLocations.put(id, future);

    if (TeleportSessions.current().latestTeleportData.containsKey(id)) {
      TeleportSessions.current().priorTeleportData.put(id, TeleportSessions.current().latestTeleportData.get(id));
    }

    // prep location so it's ready when they respawn or shortly after
    TeleportData teleportData = new TeleportData();
    io.github.dailystruggle.rtp.common.tools.MemoryTracker.track(teleportData, "TeleportData-" + id.toString(), 120000L);
    TeleportSessions.current().latestTeleportData.put(id, teleportData);
    region.miscPipeline.add(
        () -> attemptRespawnLocation(region, id, teleportData, future, 0));
  }

  static final int MAX_RESPAWN_GENERATION_ATTEMPTS = 10;

  /**
   * Asynchronously generates a respawn destination without blocking the
   * {@code AsyncTaskProcessing} worker thread (REQ-RTP-S-004, REQ-RTP-S-005).
   * Closes any unconsumed chunk reservation if the respawn future is already
   * completed or coords are missing (REQ-RTP-S-002).
   */
  static void attemptRespawnLocation(
      Region region,
      UUID playerId,
      TeleportData teleportData,
      CompletableFuture<RTPLocation> future,
      int attempt) {
    if (future.isDone()) return;
    if (attempt >= MAX_RESPAWN_GENERATION_ATTEMPTS) {
      RTP.log(Level.WARNING, "#0080FF[RTP] failed to generate respawn location");
      future.complete(null);
      return;
    }
    RTPPlayer rtpPlayer = RTPRuntime.serverAccessor().getPlayer(playerId);
    if (rtpPlayer == null) {
      future.complete(null);
      return;
    }
    GenerationContext context = new GenerationContext(
        RTPRuntime.serverAccessor().getSender(RTPAPI.serverId),
        rtpPlayer,
        null);
    CompletableFuture<GenerationResult> genFuture;
    try {
      genFuture = RTPRuntime.serverAccessor().getLocationGenerator().getLocation(region, context);
    } catch (Throwable t) {
      RTP.log(Level.WARNING, "#0080FF[RTP] respawn location generation threw", t);
      attemptRespawnLocation(region, playerId, teleportData, future, attempt + 1);
      return;
    }
    if (genFuture == null) {
      attemptRespawnLocation(region, playerId, teleportData, future, attempt + 1);
      return;
    }
    genFuture.whenComplete((res, err) -> {
      if (err != null) {
        RTP.log(Level.WARNING, "#0080FF[RTP] respawn location generation failed", err);
      }
      if (future.isDone()) {
        if (res != null && res.reservation() != null) {
          res.reservation().close();
        }
        return;
      }
      if (err != null || res == null) {
        attemptRespawnLocation(region, playerId, teleportData, future, attempt + 1);
        return;
      }
      RTPLocation location = new RTPLocation(res.coords(), res.attempts(), res.reservation());
      if (location.coords() == null) {
        if (res.reservation() != null) {
          res.reservation().close();
        }
        future.complete(null);
        return;
      }
      teleportData.selectedCoords = location.coords();
      teleportData.attempts = location.attempts();
      if (!future.complete(location) && res.reservation() != null) {
        res.reservation().close();
      }
    });
  }

  @EventHandler(priority = EventPriority.HIGH)
  public void onPlayerRespawn(PlayerRespawnEvent event) {
    Player player = event.getPlayer();

    if (!respawningPlayers.contains(player.getUniqueId())) return;
    respawningPlayers.remove(player.getUniqueId());

    Region region = ActiveSelection.get().getRegion(RTPRuntime.serverAccessor().getPlayer(player.getUniqueId()));
    ConcurrentHashMap<UUID, CompletableFuture<RTPLocation>> respawnLocations =
        region.queueManager.fastLocations;
    if (!respawnLocations.containsKey(player.getUniqueId())) {
      RTPTeleportCancel.refund(player.getUniqueId());
      return;
    }

    CompletableFuture<RTPLocation> future =
        respawnLocations.get(player.getUniqueId());
    region.queueManager.fastLocations.remove(player.getUniqueId());

    if (event.isAnchorSpawn() || event.isBedSpawn()) {
      if (future.isDone()) {
        try {
          RTPLocation cachedLocation = future.getNow(null);
          if (cachedLocation != null) {
            region.queueManager.keptLocations.add(cachedLocation);
          }
        } catch (RuntimeException e) {
          RTP.log(Level.WARNING, e.getMessage(), e);
        }
      } else {
        future.thenAccept(cachedLocation -> {
          if (cachedLocation != null) {
            region.queueManager.keptLocations.add(cachedLocation);
          }
        });
      }
      RTPTeleportCancel.refund(player.getUniqueId());
      return;
    }

    TeleportData teleportData = TeleportSessions.current().latestTeleportData.get(player.getUniqueId());
    if (teleportData == null) {
      teleportData = new TeleportData();
      io.github.dailystruggle.rtp.common.tools.MemoryTracker.track(teleportData, "TeleportData-" + player.getUniqueId().toString(), 120000L);
      TeleportSessions.current().latestTeleportData.put(player.getUniqueId(), teleportData);
    }
    teleportData.completed = true;

    ConfigParser<LoggingKeys> logging =
        (ConfigParser<LoggingKeys>) ActiveConfigs.get().getParser(LoggingKeys.class);
    boolean verbose = false;
    if (logging != null) {
      Object o = logging.getConfigValue(LoggingKeys.event_respawn, false);
      if (o instanceof Boolean) {
        verbose = (Boolean) o;
      } else {
        verbose = Boolean.parseBoolean(o.toString());
      }
    }

    if (future.isDone()) {
      RTPLocation location;
      try {
        location = future.getNow(null);
      } catch (RuntimeException e) {
        RTP.log(Level.WARNING, e.getMessage(), e);
        RTPTeleportCancel.refund(player.getUniqueId());
        return;
      }

      if (location == null) {
        RTPTeleportCancel.refund(player.getUniqueId());
        return;
      }

      if (location.coords() == null) {
        RTPTeleportCancel.refund(player.getUniqueId());
        return;
      }

      RTPCoords rtpCoords = location.coords();

      RTPWorld rtpWorld = region.getWorld();
      org.bukkit.World world = Bukkit.getWorld(rtpWorld.id());
      if (world != null) {
        if (verbose)
          RTP.log(Level.INFO, "#0080FF[RTP] updating respawn location for player:" + player);
        event.setRespawnLocation(
            new Location(world, rtpCoords.x(), rtpCoords.y(), rtpCoords.z()));
        TeleportSessions.current().processingPlayers.remove(player.getUniqueId());
      } else throw new IllegalStateException("expected bukkit world");
      return;
    }

    boolean finalVerbose = verbose;
    future.thenAccept(
        location -> {
          if (location == null || location.coords() == null) {
            RTPTeleportCancel.refund(player.getUniqueId());
            return;
          }
          if (finalVerbose)
            RTP.log(
                Level.INFO, "#0080FF[RTP] teleporting player:" + player.getName() + " on respawn");
          RTPPlayer rtpPlayer = RTPRuntime.serverAccessor().getPlayer(player.getUniqueId());
          TeleportPipelineTask pipelineTask =
              new TeleportPipelineTask(
                  new GenerationContext(RTPRuntime.serverAccessor().getSender(RTPAPI.serverId), rtpPlayer, null), region);
          TeleportSessions.current().latestTeleportData.get(player.getUniqueId()).nextTask = pipelineTask;
          pipelineTask.region().inFlightCalculations.incrementAndGet();
          pipelineTask.run();
        });
  }

  @EventHandler(priority = EventPriority.HIGH)
  public void onPlayerJoin(PlayerJoinEvent event) {
    Player player = event.getPlayer();

    long start = System.nanoTime();

    RTPCommandSender sender = RTPRuntime.serverAccessor().getSender(player.getUniqueId());
    if (sender == null) return;
    boolean hasFirstJoin = ParsePermissions.hasPerm(sender, "rtp.onevent.", "firstjoin");
    boolean hasJoin = ParsePermissions.hasPerm(sender, "rtp.onevent.", "join");

    long cooldownTime = sender.cooldown();

    ConfigParser<LoggingKeys> logging =
        (ConfigParser<LoggingKeys>) ActiveConfigs.get().getParser(LoggingKeys.class);
    boolean verbose = false;
    if (logging != null) {
      Object o = logging.getConfigValue(LoggingKeys.event_join, false);
      if (o instanceof Boolean) {
        verbose = (Boolean) o;
      } else {
        verbose = Boolean.parseBoolean(o.toString());
      }
    }

    if (hasFirstJoin && !player.hasPlayedBefore()) {
      if (verbose)
        RTP.log(Level.INFO, "#0080FF[RTP] teleporting player:" + player + " on first join");
      primeFromLoginCache(player);
      teleportAction(player);
    } else if (hasJoin) {
      TeleportData data = TeleportSessions.current().latestTeleportData.get(player.getUniqueId());
      long time = (data == null) ? 0 : data.time;
      if (!player.hasPermission("rtp.nocooldown") && (start - time) < cooldownTime) {
        RTPRuntime.serverAccessor().sendMessage(player.getUniqueId(), PlayerMessages.cooldownMessage);
        return;
      }
      if (verbose) RTP.log(Level.INFO, "#0080FF[RTP] teleporting player:" + player + " on join");
      primeFromLoginCache(player);
      teleportAction(player);
    }
  }

  /**
   * ADR-023 - pre-fill the player's {@code fastLocations} entry with a
   * pre-generated location from the default-world region's login reserve
   * cache, when {@code PerformanceKeys.loginCacheEnabled=true}.
   *
   * <p>If the cache is empty, the toggle is off, or the player's region has no
   * login buffer (i.e. is not the default-world region), this is a no-op and
   * the existing {@code teleportAction} pipeline runs unchanged.
   */
  private static void primeFromLoginCache(Player player) {
    try {
      io.github.dailystruggle.rtp.api.entity.RTPPlayer rtpPlayer =
          RTPRuntime.serverAccessor().getPlayer(player.getUniqueId());
      if (rtpPlayer == null) return;
      Region region = ActiveSelection.get().getRegion(rtpPlayer);
      if (region == null) return;
      io.github.dailystruggle.rtp.common.selection.region.LockFreeLocationBuffer login =
          region.queueManager.loginLocations;
      if (login == null || login.isEmpty()) return;
      RTPLocation loc = login.poll();
      if (loc == null) return;
      java.util.concurrent.CompletableFuture<RTPLocation> future =
          new java.util.concurrent.CompletableFuture<>();
      future.complete(loc);
      region.queueManager.fastLocations.put(player.getUniqueId(), future);
    } catch (Throwable t) {
      // Login-cache priming is an optimization; never block the join path.
      RTP.log(Level.FINE, "[RTP] login-cache prime skipped: " + t.getClass().getSimpleName());
    }
  }

  @EventHandler(priority = EventPriority.LOW)
  public void onPlayerMove(PlayerMoveEvent event) {
    Location to = event.getTo();
    if (to == null) return;
    Location from = event.getFrom();
    if (from.distance(to) == 0.0d) return;
    Player player = event.getPlayer();

    ConfigParser<?> parser = ActiveConfigs.get().configParserMap.get(ConfigKeys.class);
    if (!parser.myClass.equals(ConfigKeys.class)) {
      RTP.log(Level.WARNING, "unexpected class for configParser: " + parser.myClass);
      return;
    }
    @SuppressWarnings("unchecked")
    ConfigParser<ConfigKeys> configParser = (ConfigParser<ConfigKeys>) parser;

    playerMoveDistances.putIfAbsent(player.getUniqueId(), 0D);
    playerMoveDistances.compute(
        player.getUniqueId(), (uuid, aDouble) -> aDouble += from.distance(to));
    double distance = playerMoveDistances.get(player.getUniqueId());
    if (distance
        < configParser.getNumber(ConfigKeys.cancelDistance, Double.MAX_VALUE).doubleValue()) return;

    playerMoveDistances.put(player.getUniqueId(), 0D);

    if (checkPerms(player, "move")) {
      ConfigParser<LoggingKeys> logging =
          (ConfigParser<LoggingKeys>) ActiveConfigs.get().getParser(LoggingKeys.class);
      boolean verbose = false;
      if (logging != null) {
        Object o = logging.getConfigValue(LoggingKeys.event_move, false);
        if (o instanceof Boolean) {
          verbose = (Boolean) o;
        } else {
          verbose = Boolean.parseBoolean(o.toString());
        }
      }
      if (verbose) RTP.log(Level.INFO, "#0080FF[RTP] teleporting player:" + player + " on move");
      teleportAction(player);
    }
  }

  @EventHandler(priority = EventPriority.LOWEST)
  public void onPlayerTeleport(PlayerTeleportEvent event) {
    Player player = event.getPlayer();
    if (checkPerms(player, "teleport")) {
      ConfigParser<LoggingKeys> logging =
          (ConfigParser<LoggingKeys>) ActiveConfigs.get().getParser(LoggingKeys.class);
      boolean verbose = false;
      if (logging != null) {
        Object o = logging.getConfigValue(LoggingKeys.event_teleport, false);
        if (o instanceof Boolean) {
          verbose = (Boolean) o;
        } else {
          verbose = Boolean.parseBoolean(o.toString());
        }
      }
      if (verbose)
        RTP.log(Level.INFO, "#0080FF[RTP] teleporting player:" + player + " on teleport");
      RTPRuntime.scheduler().runTaskLater(() -> teleportAction(player), 5L);
    }
  }

  @EventHandler(priority = EventPriority.MONITOR)
  public void onPlayerQuit(PlayerQuitEvent event) {
    UUID uuid = event.getPlayer().getUniqueId();
    playerMoveDistances.remove(uuid);
    respawningPlayers.remove(uuid);
  }
}
