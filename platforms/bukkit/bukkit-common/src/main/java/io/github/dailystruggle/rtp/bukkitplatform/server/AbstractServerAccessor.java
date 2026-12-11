package io.github.dailystruggle.rtp.bukkitplatform.server;

import io.github.dailystruggle.rtp.api.RTPAPI;
import io.github.dailystruggle.rtp.api.entity.RTPCommandSender;
import io.github.dailystruggle.rtp.api.entity.RTPPlayer;
import io.github.dailystruggle.rtp.api.selection.ILocationGenerator;
import io.github.dailystruggle.rtp.api.server.RTPServerAccessor;
import io.github.dailystruggle.rtp.api.world.RTPLocation;
import io.github.dailystruggle.rtp.api.world.RTPWorld;
import io.github.dailystruggle.rtp.common.RTP;
import io.github.dailystruggle.rtp.common.bit.PlatformHookBitComponent;
import io.github.dailystruggle.rtp.common.configuration.ActiveConfigs;
import net.leaf.yaml.configuration.ConfigParser;
import io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys;
import io.github.dailystruggle.rtp.common.factory.FactoryNames;
import io.github.dailystruggle.rtp.common.factory.FactoryRegistry;
import io.github.dailystruggle.rtp.common.metrics.CoreMetrics;
import io.github.dailystruggle.rtp.common.mock.MockPlayerRegistry;
import io.github.dailystruggle.rtp.common.network.NetworkHooks;
import io.github.dailystruggle.rtp.common.selection.ActiveSelection;
import io.github.dailystruggle.rtp.common.selection.region.LocationGenerator;
import io.github.dailystruggle.rtp.common.selection.region.Region;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.enums.GenericMemoryShapeParams;
import io.github.dailystruggle.rtp.common.selection.region.selectors.shapes.Shape;
import io.github.dailystruggle.rtp.common.selection.worldborder.WorldBorder;
import io.github.dailystruggle.rtp.common.tools.MessageTagger;
import io.github.dailystruggle.rtp.bukkitplatform.entity.BukkitRTPCommandSender;
import io.github.dailystruggle.rtp.bukkitplatform.entity.BukkitRTPPlayer;
import io.github.dailystruggle.rtp.bukkitplatform.world.BukkitRTPWorld;
import io.github.dailystruggle.rtp.common.tasks.RTPTaskPipe;
import io.github.dailystruggle.rtp.common.tasks.TimeBoundTaskPipe;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;

import java.io.File;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.command.CommandSender;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public abstract class AbstractServerAccessor extends BukkitPluginServerAccessor
    implements RTPServerAccessor {
  protected static final Pattern versionPattern =
      Pattern.compile("[-+^.a-zA-Z]*", Pattern.CASE_INSENSITIVE);
  protected final Map<UUID, RTPWorld<?>> worldMap = new ConcurrentHashMap<>();
  protected final Map<String, RTPWorld<?>> worldMapStr = new ConcurrentHashMap<>();
  protected Function<String, Shape<?>> shapeFunction;
  protected String version = null;
  protected Function<RTPWorld<?>, Set<String>> biomes = BukkitRTPWorld::getBiomes;
  private record CachedNativeBorder(RTPWorld<?> world, WorldBorder border) {}

  protected Function<String, ?> worldBorderFunction = this::createNativeWorldBorder;
  private final Map<String, CachedNativeBorder> nativeWorldBorderCache = new ConcurrentHashMap<>();

  private File dataFolder;

  protected @Nullable WorldBorder createNativeWorldBorder(String worldName) {
    if (worldName == null) return null;
    RTPWorld<?> rtpWorld = getRTPWorld(worldName);
    if (!(rtpWorld instanceof BukkitRTPWorld bukkitWorld)) {
      nativeWorldBorderCache.remove(worldName);
      return null;
    }
    CachedNativeBorder cached = nativeWorldBorderCache.get(worldName);
    if (cached != null && cached.world() == rtpWorld) {
      return cached.border();
    }
    World world = bukkitWorld.world();
    org.bukkit.WorldBorder initialBorder;
    try {
      initialBorder = world.getWorldBorder();
    } catch (Throwable t) {
      io.github.dailystruggle.rtp.common.bit.PlatformHookBitComponent.recordWorldBorderDegraded(
          worldName, t.getClass().getSimpleName() + ": " + t.getMessage());
      log(Level.WARNING, "[RTP] Failed to resolve native WorldBorder for world " + worldName + ": " + t.getMessage(), t);
      return null;
    }
    //noinspection ConstantValue
    if (initialBorder == null) {
      io.github.dailystruggle.rtp.common.bit.PlatformHookBitComponent.recordWorldBorderDegraded(
          worldName, "world.getWorldBorder() returned null");
      return null;
    }
    WorldBorder border = WorldBorder.fromBlockBounds(
        () -> {
          org.bukkit.WorldBorder wb = world.getWorldBorder();
          Location center = wb.getCenter();
          return new WorldBorder.BlockBounds(wb.getSize() / 2.0, center.getX(), center.getZ());
        },
        rtpLocation -> {
          Location location = new Location(world, rtpLocation.x(), rtpLocation.y(), rtpLocation.z());
          return world.getWorldBorder().isInside(location);
        });
    nativeWorldBorderCache.put(worldName, new CachedNativeBorder(rtpWorld, border));
    return border;
  }

  public AbstractServerAccessor() {
    // ADR-058: install the platform-neutral (WorldEdit-free) region-schematic paster. It drives
    // the world's native block-write primitives (BukkitRTPWorld#setBlocks /
    // #restoreBlockEntities), so a single shared translator serves every platform. Inert until a
    // region's `schematic` knob is set and rtp-core invokes it on the confirmed-arrival path.
    BukkitRTPWorld.setSchematicPaster(
        new io.github.dailystruggle.rtp.api.schematic.WorldBlockSchematicPaster());
    shapeFunction =
        s -> {
          World world = Bukkit.getWorld(s);
          if (world == null) return null;
          Region region = ActiveSelection.get().getRegion(Objects.requireNonNull(getRTPWorld(world.getUID())));
          if (region == null) throw new IllegalStateException();
          Object o = region.getData(RegionKeys.shape);
          if (!(o instanceof Shape<?>)) throw new IllegalStateException();
          return (Shape<?>) o;
        };
  }

  @Override
  public @NotNull String getServerVersion() {
    if (version == null) {
      version = Bukkit.getServer().getClass().getPackage().getName();
      if (!version.contains("1_")) {
        String bukkitVersion = Bukkit.getServer().getBukkitVersion();
        int end = bukkitVersion.indexOf("-R");
        if (end < 0) end = bukkitVersion.indexOf(".build");
        if (end < 0) end = bukkitVersion.indexOf('-');
        if (end < 0 && !bukkitVersion.startsWith("26.") && !bukkitVersion.startsWith("1.")) {
          return "1_13_2";
        }
        if (end > 0) bukkitVersion = bukkitVersion.substring(0, end);
        bukkitVersion = bukkitVersion.replace(".", "_");
        return bukkitVersion;
      } else version = versionPattern.matcher(version).replaceAll("");
    }
    return version;
  }

  @Override
  public @NotNull String getPluginVersion() {
    Plugin bukkitPlugin = this.plugin;
    if (bukkitPlugin == null) {
      throw new IllegalStateException(
          "[RTP] AbstractServerAccessor has no Bukkit Plugin bound; start(Object) must be called with a Plugin instance first.");
    }
    PluginDescriptionFile description = bukkitPlugin.getDescription();
    return description.getVersion();
  }

  /**
   * Canonical platform brand ("Folia", "Paper", or "Spigot") as resolved by the
   * entrypoint ({@code BukkitServerProvider.resolveServerModel}) and published via
   * {@link #setPlatform(String)} at wire time. When set, it is the authoritative
   * answer and is returned verbatim; the class-probe path below is only a fallback
   * for contexts that instantiate the accessor without going through the entrypoint
   * (e.g. unit tests).
   */
  private String resolvedPlatform = null;

  /**
   * Publish the server type decided at the entrypoint. The entrypoint already
   * performs the Paper/Folia probing to select the accessor/scheduler pair, so the
   * accessor adopts that decision rather than independently re-detecting it.
   */
  public void setPlatform(String platform) {
    this.resolvedPlatform = platform;
  }

  @Override
  public @NotNull String getPlatform() {
    if (resolvedPlatform != null) return resolvedPlatform;
    if (isFolia()) return "Folia";
    if (isPaper()) return "Paper";
    return "Spigot";
  }

  @Override
  public @NotNull io.github.dailystruggle.server.api.PlatformFamily getPlatformFamily() {
    // Bukkit/Spigot and every Bukkit-derived fork (Paper, Folia, Purpur, ...) share the
    // org.bukkit API surface, so they all classify as the BUKKIT family.
    return io.github.dailystruggle.server.api.PlatformFamily.BUKKIT;
  }

  private static boolean isPaper() {
    try {
      Class.forName("com.destroystokyo.paper.PaperConfig");
      return true;
    } catch (ClassNotFoundException e) {
      return false;
    }
  }

  private static boolean isFolia() {
    try {
      Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
      return true;
    } catch (ClassNotFoundException e) {
      return false;
    }
  }

  @Override
  public @Nullable RTPWorld<?> getRTPWorld(String name) {
    World liveWorld = Bukkit.getWorld(name);
    if (worldMapStr.containsKey(name)) {
      RTPWorld<?> rtpWorld = worldMapStr.get(name);
      boolean stale = rtpWorld.isInactive()
          || (rtpWorld instanceof BukkitRTPWorld bw && liveWorld != null && bw.world() != liveWorld);
      if (stale) {
        worldMapStr.remove(name);
        worldMap.remove(rtpWorld.id());
        nativeWorldBorderCache.remove(name);
      } else return rtpWorld;
    }
    if (liveWorld == null) return null;
    RTPWorld<?> rtpWorld = new BukkitRTPWorld(liveWorld);
    worldMap.put(liveWorld.getUID(), rtpWorld);
    worldMapStr.put(name, rtpWorld);
    return rtpWorld;
  }

  @Override
  public @Nullable RTPWorld<?> getRTPWorld(UUID id) {
    World liveWorld = Bukkit.getWorld(id);
    if (worldMap.containsKey(id)) {
      RTPWorld<?> rtpWorld = worldMap.get(id);
      boolean stale = rtpWorld.isInactive()
          || (rtpWorld instanceof BukkitRTPWorld bw && liveWorld != null && bw.world() != liveWorld);
      if (stale) {
        worldMap.remove(id);
        worldMapStr.remove(rtpWorld.name());
        nativeWorldBorderCache.remove(rtpWorld.name());
      } else return rtpWorld;
    }
    if (liveWorld == null) return null;
    RTPWorld<?> rtpWorld = new BukkitRTPWorld(liveWorld);
    worldMap.put(id, rtpWorld);
    worldMapStr.put(liveWorld.getName(), rtpWorld);
    return rtpWorld;
  }

  @Override
  public @Nullable Object getShape(String name) {
    return shapeFunction.apply(name);
  }

  @Override
  public boolean isPrimaryThread() {
    return Bukkit.isPrimaryThread();
  }

  @Override
  public @Nullable Object getWorldBorder(String worldName) {
    Object res = worldBorderFunction.apply(worldName);
    if (res == null) res = createNativeWorldBorder(worldName);
    return res;
  }

  @Override
  public void invalidateWorldCache(String worldName) {
    if (worldName == null) return;
    CachedNativeBorder removedBorder = nativeWorldBorderCache.remove(worldName);
    RTPWorld<?> removedWorld = worldMapStr.remove(worldName);
    if (removedWorld != null) {
      worldMap.remove(removedWorld.id());
      nativeWorldBorderCache.values().removeIf(entry -> entry.world() == removedWorld);
    } else if (removedBorder != null) {
      worldMap.remove(removedBorder.world().id());
      nativeWorldBorderCache.values().removeIf(entry -> entry.world() == removedBorder.world());
    }
  }

  @Override
  public @NotNull List<RTPWorld<?>> getRTPWorlds() {
    return Bukkit.getWorlds().stream()
        .map(world -> getRTPWorld(world.getUID()))
        .collect(Collectors.toList());
  }

  /**
   * Wraps a live Bukkit {@link Player} in the platform's {@link RTPPlayer} implementation. The
   * Bukkit base returns a {@link BukkitRTPPlayer}; Paper-family adapters override this to return a
   * Paper-specific player that can call paper-api directly (e.g. the per-player send-view-distance
   * pin used by ADR-072 to suppress the teleport view-distance flash).
   */
  protected RTPPlayer wrapPlayer(Player player) {
    return new BukkitRTPPlayer(player);
  }

  @Override
  public @Nullable RTPPlayer getPlayer(UUID uuid) {
    // ADR-121: registered BIT mocks shadow native lookup; the registry is empty in production.
    RTPPlayer mock = MockPlayerRegistry.get(uuid);
    if (mock != null) return mock;
    Player player = Bukkit.getPlayer(uuid);
    if (player == null) return null;
    return wrapPlayer(player);
  }

  @Override
  public @Nullable RTPPlayer getPlayer(String name) {
    RTPPlayer mock = MockPlayerRegistry.getByName(name);
    if (mock != null) return mock;
    Player player = Bukkit.getPlayer(name);
    if (player == null) return null;
    return wrapPlayer(player);
  }

  @Override
  public @Nullable RTPPlayer getConsolePlayer() {
    return getPlayer(RTPAPI.serverId);
  }

  @Override
  public @NotNull RTPCommandSender getSender(UUID uuid) {
    if (uuid.equals(RTPAPI.serverId)) return new BukkitRTPCommandSender(Bukkit.getConsoleSender());
    RTPPlayer mock = MockPlayerRegistry.get(uuid);
    if (mock != null) return mock;
    Player player = Bukkit.getPlayer(uuid);
    if (player == null) {
      OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(uuid);
      String offlineName = offlinePlayer.getName();
      String name = (offlineName != null) ? offlineName : uuid.toString();
      return new BukkitRTPCommandSender(uuid, name, 0, 0, java.util.Collections.emptySet());
    }
    return wrapPlayer(player);
  }

  @Override
  public long overTime() {
    return 0;
  }

  @Override
  public @NotNull File getPluginDirectory() {
    return dataFolder;
  }

  @Override
  public Integer getScoreboardScore(UUID playerId, String objective) {
    if (playerId == null || objective == null || objective.isBlank()) return null;
    try {
      org.bukkit.scoreboard.ScoreboardManager sm = Bukkit.getScoreboardManager();
      if (sm == null) return null;
      org.bukkit.scoreboard.Scoreboard sb = sm.getMainScoreboard();
      org.bukkit.scoreboard.Objective obj = sb.getObjective(objective);
      if (obj == null) return null;
      Player player = Bukkit.getPlayer(playerId);
      String entry = (player != null) ? player.getName() : Bukkit.getOfflinePlayer(playerId).getName();
      if (entry == null) return null;
      org.bukkit.scoreboard.Score score = obj.getScore(entry);
      return score.isScoreSet() ? score.getScore() : null;
    } catch (Throwable t) {
      return null;
    }
  }

  @Override
  public Optional<Boolean> hasScoreboardObjective(String objective) {
    if (objective == null || objective.isBlank()) return Optional.empty();
    org.bukkit.scoreboard.ScoreboardManager manager = Bukkit.getScoreboardManager();
    if (manager == null) return Optional.empty();
    return Optional.of(manager.getMainScoreboard().getObjective(objective) != null);
  }

  @Override
  public void sendMessage(UUID target, Enum<?> msgType, String tag) {
    Object cv = ActiveConfigs.get().getConfigValue(msgType, "");
    String message = cv == null ? "" : cv.toString();
    RTP.log(Level.FINE, "[ENQUEUE_TRACE] AbstractServerAccessor.sendMessage(UUID, Enum) target=" + target
            + " msgType=" + msgType
            + " resolvedLen=" + (message == null ? -1 : message.length())
            + " resolvedEmpty=" + (message == null || message.isEmpty())
            + " preview=\"" + (message == null ? "null" : (message.length() > 80 ? message.substring(0, 80) + "..." : message)) + "\"");
    sendMessage(target, message, tag);
  }

  @Override
  public void sendMessage(UUID target1, UUID target2, Enum<?> msgType, String tag) {
    Object cv = ActiveConfigs.get().getConfigValue(msgType, "");
    String message = cv == null ? "" : cv.toString();
    sendMessage(target1, target2, message, tag);
  }

  @Override
  public void sendMessage(UUID target, String message, String tag) {
    message = tagMessage(message, tag);
    if (target.equals(RTPAPI.serverId)) {
      RTP.log(Level.FINE, "[ENQUEUE_TRACE] AbstractServerAccessor.sendMessage routing target=SERVER -> console");
      io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.sendMessage(Bukkit.getConsoleSender(), message);
      return;
    }
    Player player = Bukkit.getPlayer(target);
    RTP.log(Level.FINE, "[ENQUEUE_TRACE] AbstractServerAccessor.sendMessage(UUID, String) target=" + target
            + " bukkitPlayerNonNull=" + (player != null)
            + " msgEmpty=" + (message == null || message.isEmpty())
            + " thread=" + Thread.currentThread().getName());
    if (player != null) {
      io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.sendMessage(player, message);
    } else {
      RTP.log(Level.FINE, "[ENQUEUE_TRACE] AbstractServerAccessor.sendMessage DROPPED (Bukkit.getPlayer returned null) target=" + target);
    }
  }

  @Override
  public void sendMessageAndSuggest(UUID target, String message, String suggestion) {
    message = tagMessage(message, null);
    RTPCommandSender sender = getSender(target);
    // Routes the suggestion safely as a click event via your formatting pipeline
    io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.sendMessage(sender, message, "", suggestion);
  }

  @Override
  public void sendMessage(UUID target1, UUID target2, String message, String tag) {
    message = tagMessage(message, tag);

    if (target1.equals(RTPAPI.serverId)) {
      io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.sendMessage(Bukkit.getConsoleSender(), message);
    } else {
      Player p1 = Bukkit.getPlayer(target1);
      if (p1 != null) io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.sendMessage(p1, message);
    }

    // Prevent double sending if target1 and target2 are the exact same entity
    if (target1.equals(target2)) return;

    if (target2.equals(RTPAPI.serverId)) {
      io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.sendMessage(Bukkit.getConsoleSender(), message);
    } else {
      Player p2 = Bukkit.getPlayer(target2);
      if (p2 != null) io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.sendMessage(p2, message);
    }
  }

  @Override
  public void sendMessage(RTPCommandSender target, String message, String hover, String click, String tag) {
    io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.sendMessage(target, tagMessage(message, tag), hover, click);
  }

  @Override
  public void sendMessageWithRunCommand(
      RTPCommandSender target, String message, String hover, String runCommand, String tag) {
    // ADR-050 Stage 3β.D.2b (2026-05-24): menu fragment clicks dispatch the
    // literal /rtp menu ... command, so use RUN_COMMAND rather than the
    // SUGGEST_COMMAND used by the sibling sendMessage(...) above.
    io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.sendMessage(
        target,
        tagMessage(message, tag),
        hover,
        runCommand,
        net.md_5.bungee.api.chat.ClickEvent.Action.RUN_COMMAND);
  }

  @Override
  public String format(@Nullable UUID player, String text) {
    OfflinePlayer bukkitPlayer = (player != null) ? Bukkit.getOfflinePlayer(player) : null;
    return io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.format(bukkitPlayer, text);
  }

  @Override
  public String formatNoColor(@Nullable UUID player, String text) {
    OfflinePlayer bukkitPlayer = (player != null) ? Bukkit.getOfflinePlayer(player) : null;
    return io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.formatNoColor(bukkitPlayer, text);
  }

  @Override
  public void log(Level level, String msg) {
    io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.log(level, msg);
  }

  @Override
  public void log(Level level, String msg, Throwable throwable) {
    io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.log(level, msg, throwable);
  }

  @Override
  public void announce(String msg, String permission, String tag) {
    msg = tagMessage(msg, tag);
    for (Player player : Bukkit.getOnlinePlayers()) {
      if (player.hasPermission(permission)) {
        io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.sendMessage(player, msg);
      }
    }

    // Route to console via the formatting pipeline
    io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage.sendMessage(Bukkit.getConsoleSender(), msg);
  }

  private String tagMessage(String message, @Nullable String tag) {
    return MessageTagger.tagMessage(message, tag);
  }

  @Override
  public @NotNull Set<String> getOnlinePlayerNames() {
    Set<String> names = new HashSet<>();
    for (Player player : Bukkit.getOnlinePlayers()) {
      if (MockPlayerRegistry.isMock(player.getUniqueId())) continue;
      names.add(player.getName());
    }
    return names;
  }

  @Override
  public @NotNull Set<String> getBiomes(RTPWorld<?> rtpWorld) {
    return biomes.apply(rtpWorld);
  }

  @Override
  public @NotNull Set<String> getBiomes() {
    return biomes.apply(null);
  }

  @Override
  public @NotNull Set<String> materials() {
    return Arrays.stream(Material.values())
        .map(material -> material.name().toUpperCase())
        .collect(Collectors.toSet());
  }

  /**
   * Lazy-initialised snapshot of the Bukkit block-tag registry, published under
   * the ADR-017 {@code namespace:path} key form. {@code volatile} because the
   * reference is swapped atomically on {@link #rebuildBlockTagSnapshot()}; the
   * map itself is deeply immutable so readers can safely iterate without
   * locking.
   */
  private volatile Map<String, Set<String>> blockTagSnapshot;

  @Override
  public @NotNull Map<String, Set<String>> blockTagSnapshot() {
    Map<String, Set<String>> snap = this.blockTagSnapshot;
    if (snap != null) return snap;
    synchronized (this) {
      snap = this.blockTagSnapshot;
      if (snap != null) return snap;
      snap = buildBlockTagSnapshot();
      this.blockTagSnapshot = snap;
      return snap;
    }
  }

  @Override
  public void rebuildBlockTagSnapshot() {
    synchronized (this) {
      this.blockTagSnapshot = buildBlockTagSnapshot();
    }
  }

  /**
   * Iterate {@code Bukkit.getTags(Tag.REGISTRY_BLOCKS, Material.class)} and
   * produce an immutable {@code namespace:path → upper-case material name}
   * snapshot. Any failure (e.g. a server that hasn't loaded the tag registry
   * yet, or a pre-1.13 fork that doesn't implement the Tag API) is logged at
   * WARNING and falls through to an empty snapshot - never a null reference.
   */
  private Map<String, Set<String>> buildBlockTagSnapshot() {
    Map<String, Set<String>> out = new HashMap<>();
    int totalTags = 0;
    int totalEmpty = 0;
    try {
      Iterable<Tag<Material>> tags = Bukkit.getTags(Tag.REGISTRY_BLOCKS, Material.class);
      for (Tag<Material> tag : tags) {
        totalTags++;
        NamespacedKey key = tag.getKey();
        String tagId = key.getNamespace() + ":" + key.getKey();
        Set<Material> values;
        try {
          values = tag.getValues();
        } catch (Throwable t) {
          io.github.dailystruggle.rtp.common.bit.PlatformHookBitComponent.recordPaletteReconcilerDegraded(
              tagId,
              t.getClass().getSimpleName() + ": " + t.getMessage());
          log(Level.WARNING,
              "[RTP] tag.getValues() threw for key="
                  + tagId
                  + " (" + t.getClass().getName() + ": " + t.getMessage() + ")");
          totalEmpty++;
          continue;
        }
        if (values.isEmpty()) {
          totalEmpty++;
          continue;
        }
        Set<String> members = new HashSet<>(values.size());
        for (Material m : values) members.add(m.name());
        out.put(
            tagId,
            Collections.unmodifiableSet(members));
      }
    } catch (Throwable e) {
      // Catch Throwable (not just RuntimeException) - Bukkit.getTags can throw
      // NoSuchMethodError / NoClassDefFoundError on forks where the Tag API
      // signature differs, and those would otherwise silently escape our handler
      // with no operator-visible log line.
      io.github.dailystruggle.rtp.common.bit.PlatformHookBitComponent.recordPaletteReconcilerDegraded(
          "Tag.REGISTRY_BLOCKS", e.getClass().getSimpleName() + ": " + e.getMessage());
      log(Level.WARNING,
          "[RTP] Failed to snapshot block tag registry: "
              + e.getClass().getName() + ": " + e.getMessage(), e);
      return Collections.emptyMap();
    }
    if (out.isEmpty()) {
      io.github.dailystruggle.rtp.common.bit.PlatformHookBitComponent.recordPaletteReconcilerDegraded(
          "Tag.REGISTRY_BLOCKS", "empty-tag-snapshot(iterated=" + totalTags + ",empty=" + totalEmpty + ")");
      log(Level.WARNING,
          "[RTP] Bukkit block-tag registry yielded no usable tags (iterated="
              + totalTags + ", empty=" + totalEmpty
              + "); #tag tokens in safety.airBlocks/unsafeBlocks will not be flattened.");
    }
    return Collections.unmodifiableMap(out);
  }

  // ADR-049 - platform-agnostic player join/quit dispatcher. Constructed lazily
  // and exposed via getPlayerLifecycleHook(); the Bukkit Listener registration
  // happens in start(Object) once the owning Plugin is known.
  private final BukkitPlayerLifecycleHook playerLifecycleHook = new BukkitPlayerLifecycleHook();
  private boolean playerLifecycleHookRegistered = false;

  @Override
  public void stop() {
    io.github.dailystruggle.rtp.common.runtime.RTPRuntime.closeColumnProbeCoalescer();
    shutdownBlockingIo(java.time.Duration.ofSeconds(5));
    for (RTPWorld<?> rtpWorld : worldMap.values()) {rtpWorld.forgetChunks();}
    nativeWorldBorderCache.clear();
  }

  @Override
  public void start() {
    start(plugin);
  }

  @Override
  public void start(Object plugin) {
    Objects.requireNonNull(plugin);
    // See getPluginVersion(): plugin is Object in the API but is always a Bukkit
    // Plugin at runtime on this adapter. Avoid reflection and fail fast with a
    // descriptive IllegalStateException if someone wires in the wrong type.
    if (!(plugin instanceof Plugin bukkitPlugin)) {
      throw new IllegalStateException(
          "[RTP] AbstractServerAccessor.start(Object) requires an org.bukkit.plugin.Plugin instance, got: "
              + plugin.getClass().getName());
    }
    bindPlugin(bukkitPlugin);
    reopenBlockingIo();
    this.dataFolder = bukkitPlugin.getDataFolder();
    if (!playerLifecycleHookRegistered) {
      playerLifecycleHook.register(bukkitPlugin);
      playerLifecycleHookRegistered = true;
    }
    // ADR-049: install the platform backend-heartbeat sampler factory so the
    // platform-neutral NetworkModeBootstrap (rtp-core) can build a sampler
    // without importing this Bukkit-family class. Idempotent across reloads.
    NetworkHooks.setBackendStateSamplerFactory(
        io.github.dailystruggle.rtp.bukkitplatform.network.BukkitBackendStateSampler::new);
    // rtp-proxy-ADR-016: install the tier-1 (DB-free) plugin-message bridge
    // factory so NetworkModeBootstrap can open the plugin-message / auto
    // transports without importing this Bukkit-family class. Idempotent across
    // reloads; a fresh bridge per call re-registers the channel cleanly.
    NetworkHooks.setBridgeFactory(() ->
        new io.github.dailystruggle.rtp.bukkitplatform.network.BukkitNetworkBridge(bukkitPlugin));
  }

  @Override
  public io.github.dailystruggle.rtp.api.server.PlayerLifecycleHook getPlayerLifecycleHook() {
    return playerLifecycleHook;
  }

  @Override
  @SuppressWarnings("unchecked")
  public boolean setShapeFunction(Function<String, ?> shapeFunction) {
      this.shapeFunction = (Function<String, Shape<?>>) shapeFunction;
    return true;
  }

  @Override
  public boolean setWorldBorderFunction(Function<String, ?> function) {
    this.worldBorderFunction = function;
    return true;
  }

  @Override
  public RTPTaskPipe createTaskPipe() {
    return new TimeBoundTaskPipe();
  }

  @Override
  public Object createCachePipe() {
    return new TimeBoundTaskPipe();
  }

  @Override
  public Object getPlugin() {
    return plugin;
  }

  @Override
  public ILocationGenerator getLocationGenerator() {
    return new LocationGenerator();
  }

  @Override
  public io.github.dailystruggle.rtp.api.scheduling.RTPScheduler getScheduler() {
    return io.github.dailystruggle.rtp.common.runtime.RTPRuntime.scheduler();
  }

  @Override
  public double getTPS(int ticks) {
    // When a non-NOOP MetricsBinding is installed the canonical TPS source is the
    // metrics facade. Read the snapshot first; if the binding is the M0 NOOP (all
    // scalars NaN) fall back to the reflective recentTps lookup that has
    // shipped on Bukkit since pre-Metrics days.
    try {
      io.github.dailystruggle.metrics.api.MetricsSnapshot s =
          CoreMetrics.instance().snapshot();
      double v = (ticks >= 600) ? s.tps15m : (ticks >= 100 ? s.tps5m : s.tps1m);
      if (!Double.isNaN(v)) return v;
    } catch (Throwable ignored) {
      // snapshot() is contract-bound non-throwing, but stay defensive on
      // pre-bind classpath drift.
    }
    try {
      Object server = Bukkit.getServer();
      java.lang.reflect.Field field = server.getClass().getField("recentTps");
      double[] tps = (double[]) field.get(server);
      return tps[0];
    } catch (Exception e) {
      return 20.0;
    }
  }

  @Override
  public void setBiomeGetter(Function<RTPLocation, String> getter) {
    BukkitRTPWorld.setBiomeGetter(
        location ->
            getter.apply(
                new RTPLocation(
                    getRTPWorld(Objects.requireNonNull(location.getWorld()).getUID()),
                    location.getBlockX(),
                    location.getBlockY(),
                    location.getBlockZ())));
  }

  @Override
  public void setBiomesGetter(Function<RTPWorld<?>, Set<String>> getter) {
    this.biomes = getter;
    BukkitRTPWorld.setBiomesGetter(getter);
  }

  // ---------------------------------------------------------------------------
  // Progress-bar surface (platform-neutral on-screen progress feedback)
  //
  // Renders RTPServerAccessor#updateProgressBars / #clearProgressBars as Bukkit
  // BossBars. The platform-agnostic caller (e.g. core ScanProgressBars) supplies
  // only ProgressBar value objects; all BossBar/BarColor/Player handling lives
  // here so no Bukkit UI type leaks into core or the neutral adapters.
  // ---------------------------------------------------------------------------

  /** Active boss-bars keyed by caller-chosen id. Accessed only on the primary thread. */
  private final Map<String, org.bukkit.boss.BossBar> activeProgressBars = new HashMap<>();

  @Override
  public void updateProgressBars(Map<String, io.github.dailystruggle.rtp.api.server.ProgressBar> bars) {
    if (bars == null || bars.isEmpty()) {
      clearProgressBars();
      return;
    }

    // Hide bars that are no longer requested.
    Set<String> stale = new HashSet<>();
    for (String id : activeProgressBars.keySet()) {
      if (!bars.containsKey(id)) stale.add(id);
    }
    for (String id : stale) {
      org.bukkit.boss.BossBar bar = activeProgressBars.remove(id);
      if (bar != null) bar.removeAll();
    }

    for (Map.Entry<String, io.github.dailystruggle.rtp.api.server.ProgressBar> entry : bars.entrySet()) {
      String id = entry.getKey();
      io.github.dailystruggle.rtp.api.server.ProgressBar spec = entry.getValue();
      if (spec == null) continue;

      org.bukkit.boss.BarColor color = barColorFromTemplate(spec.title());
      String title = sanitizeBarTitle(spec.title());
      double progress = Math.max(0.0, Math.min(1.0, spec.progress()));

      org.bukkit.boss.BossBar bar = activeProgressBars.get(id);
      if (bar == null) {
        bar = Bukkit.createBossBar(title, color, org.bukkit.boss.BarStyle.SOLID);
        activeProgressBars.put(id, bar);
      } else {
        bar.setTitle(title);
        bar.setColor(color);
      }
      bar.setProgress(progress);

      // Reconcile visible players against the bar's viewer permission.
      String permission = spec.viewerPermission();
      Set<Player> eligible = new HashSet<>();
      for (Player player : Bukkit.getOnlinePlayers()) {
        if (permission == null || permission.isEmpty() || player.hasPermission(permission)) {
          eligible.add(player);
        }
      }
      Set<Player> current = new HashSet<>(bar.getPlayers());
      for (Player p : eligible) {
        if (!current.contains(p)) bar.addPlayer(p);
      }
      for (Player p : current) {
        if (!eligible.contains(p)) bar.removePlayer(p);
      }
    }
  }

  @Override
  public void clearProgressBars() {
    for (org.bukkit.boss.BossBar bar : activeProgressBars.values()) {
      bar.removeAll();
    }
    activeProgressBars.clear();
  }

  /**
   * Strips legacy {@code &x} / {@code §x} color codes and {@code #RRGGBB} / {@code &#RRGGBB} hex
   * codes from a bar title (BossBar titles render as plain text on most clients) and truncates to
   * Bukkit's 64-character title limit. Regex-free: runs on every bar update.
   */
  private static String sanitizeBarTitle(String title) {
    if (title == null) return "";
    String out = io.github.dailystruggle.rtp.common.text.LegacyColorStrip.strip(title);
    return out.length() > 64 ? out.substring(0, 64) : out;
  }

  /**
   * Maps the first legacy color code ({@code &x}) found in {@code template} to a
   * {@link org.bukkit.boss.BarColor}. Returns {@link org.bukkit.boss.BarColor#GREEN} when no
   * recognizable color code is present.
   */
  private static org.bukkit.boss.BarColor barColorFromTemplate(String template) {
    if (template == null) return org.bukkit.boss.BarColor.GREEN;
    for (int i = 0; i + 1 < template.length(); i++) {
      if (template.charAt(i) != '&') continue;
      char c = Character.toLowerCase(template.charAt(i + 1));
      switch (c) {
        case '4':
        case 'c':
          return org.bukkit.boss.BarColor.RED;
        case '6':
        case 'e':
          return org.bukkit.boss.BarColor.YELLOW;
        case '2':
        case 'a':
          return org.bukkit.boss.BarColor.GREEN;
        case '1':
        case '3':
        case '9':
        case 'b':
          return org.bukkit.boss.BarColor.BLUE;
        case '5':
          return org.bukkit.boss.BarColor.PURPLE;
        case 'd':
          return org.bukkit.boss.BarColor.PINK;
        case 'f':
        case '7':
        case '8':
        case '0':
          return org.bukkit.boss.BarColor.WHITE;
        default:
          // Formatting code (k/l/m/n/o/r) or unknown: keep scanning.
          break;
      }
    }
    return org.bukkit.boss.BarColor.GREEN;
  }

  // ---------------------------------------------------------------------------
  // Menu platform surface (ADR-048)
  // ---------------------------------------------------------------------------

  @Override
  public java.util.function.Predicate<String> menuPermissionProbe(UUID player) {
    return node -> {
      if (player == null || node == null) return false;
      try {
        Player p = Bukkit.getPlayer(player);
        if (p != null) return p.hasPermission(node);
        // Offline / unresolved: fall back to op-status on the OfflinePlayer.
        OfflinePlayer off = Bukkit.getOfflinePlayer(player);
        return off != null && off.isOp();
      } catch (RuntimeException | LinkageError t) {
        PlatformHookBitComponent.recordWorldHookDegraded(
            "AbstractServerAccessor#menuPermissionProbe",
            t.getClass().getSimpleName() + ": " + t.getMessage());
        return false;
      }
    };
  }

  @Override
  public Set<String> menuEffectivePermissions(UUID player) {
    if (player == null) return Collections.emptySet();
    try {
      Player p = Bukkit.getPlayer(player);
      if (p == null) return Collections.emptySet();
      return p.getEffectivePermissions().stream()
          .filter(pai -> pai.getValue())
          .map(pai -> pai.getPermission())
          .collect(Collectors.toUnmodifiableSet());
    } catch (RuntimeException | LinkageError t) {
      PlatformHookBitComponent.recordWorldHookDegraded(
          "AbstractServerAccessor#menuEffectivePermissions",
          t.getClass().getSimpleName() + ": " + t.getMessage());
      return Collections.emptySet();
    }
  }

  @Override
  public String menuLocale(UUID player) {
    if (player == null) return "en_us";
    try {
      Player p = Bukkit.getPlayer(player);
      if (p == null) return "en_us";
      String loc = p.getLocale();
      return loc.isEmpty() ? "en_us" : loc;
    } catch (RuntimeException | LinkageError t) {
      PlatformHookBitComponent.recordWorldHookDegraded(
          "AbstractServerAccessor#menuLocale",
          t.getClass().getSimpleName() + ": " + t.getMessage());
      return "en_us";
    }
  }

  @Override
  public String menuRegionDescriptor(UUID player) {
    if (player == null) return "";
    try {
      Player p = Bukkit.getPlayer(player);
      if (p == null) return "";
      World w = p.getWorld();
      return w.getName();
    } catch (RuntimeException | LinkageError t) {
      PlatformHookBitComponent.recordWorldHookDegraded(
          "AbstractServerAccessor#menuRegionDescriptor",
          t.getClass().getSimpleName() + ": " + t.getMessage());
      return "";
    }
  }

  @Override
  public java.util.Collection<io.github.dailystruggle.rtp.api.entity.RTPPlayer> getOnlinePlayers() {
    try {
      java.util.Collection<? extends Player> players = Bukkit.getOnlinePlayers();
      if (players.isEmpty()) return Collections.emptyList();
      java.util.List<io.github.dailystruggle.rtp.api.entity.RTPPlayer> list = new java.util.ArrayList<>(players.size());
      for (Player p : players) {
        if (p == null || MockPlayerRegistry.isMock(p.getUniqueId())) continue;
        io.github.dailystruggle.rtp.api.entity.RTPPlayer rp = getPlayer(p.getUniqueId());
        if (rp != null) list.add(rp);
      }
      return Collections.unmodifiableList(list);
    } catch (RuntimeException | LinkageError t) {
      PlatformHookBitComponent.recordWorldHookDegraded(
          "AbstractServerAccessor#getOnlinePlayers",
          t.getClass().getSimpleName() + ": " + t.getMessage());
      return Collections.emptyList();
    }
  }

  // ---------------------------------------------------------------------------
  // Command registration & execution SPI
  // ---------------------------------------------------------------------------

  @Override
  public void registerCommands(Object rootCommand, String... aliases) {
    if (!(rootCommand instanceof io.github.dailystruggle.commandsapi.common.localCommands.TreeCommand treeCommand)) {
      return;
    }
    Plugin bukkitPlugin = this.plugin;
    if (bukkitPlugin == null) {
      return;
    }
    io.github.dailystruggle.rtp.bukkitplatform.commands.BukkitCommandRegistrar registrar;
    if (treeCommand instanceof io.github.dailystruggle.rtp.common.commands.CoreRtpRoot coreRtpRoot) {
      registrar = new io.github.dailystruggle.rtp.bukkitplatform.commands.BukkitCommandRegistrar(
          bukkitPlugin, treeCommand, coreRtpRoot::dispatchString);
    } else {
      registrar = new io.github.dailystruggle.rtp.bukkitplatform.commands.BukkitCommandRegistrar(
          bukkitPlugin, treeCommand, null);
    }
    registrar.register(aliases);
  }

  @Override
  public boolean executeCommand(UUID senderId, String commandLine) {
    if (commandLine == null || commandLine.isBlank()) return false;
    CommandSender sender;
    if (senderId == null || senderId.equals(RTPAPI.serverId)) {
      sender = Bukkit.getConsoleSender();
    } else {
      sender = Bukkit.getPlayer(senderId);
      if (sender == null) return false;
    }
    Plugin bp = this.plugin;
    if (!Bukkit.isPrimaryThread() && bp != null && bp.isEnabled()) {
      java.util.concurrent.CompletableFuture<Boolean> f = new java.util.concurrent.CompletableFuture<>();
      Bukkit.getScheduler().runTask(bp, () -> {
        try {
          f.complete(Bukkit.dispatchCommand(sender, commandLine));
        } catch (Throwable t) {
          f.completeExceptionally(t);
        }
      });
      try {
        return f.get(5, java.util.concurrent.TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      } catch (Exception e) {
        return false;
      }
    }
    try {
      return Bukkit.dispatchCommand(sender, commandLine);
    } catch (Throwable t) {
      log(Level.WARNING, "[RTP] Command execution threw exception for '" + commandLine + "': " + t.getMessage(), t);
      return false;
    }
  }

  @Override
  public boolean executeCommandWithCapture(String commandLine, java.util.function.Consumer<String> lineConsumer) {
    if (commandLine == null || commandLine.isBlank()) return false;
    CommandSender console = Bukkit.getConsoleSender();
    if (console == null) return false;
    java.util.concurrent.atomic.AtomicLong lastMessageTime = new java.util.concurrent.atomic.AtomicLong(0L);
    java.util.function.Consumer<String> trackingConsumer = s -> {
      lastMessageTime.set(System.currentTimeMillis());
      if (lineConsumer != null) lineConsumer.accept(s);
    };

    boolean isLuckPermsCmd = commandLine.trim().toLowerCase(java.util.Locale.ROOT).startsWith("lp")
        || commandLine.trim().toLowerCase(java.util.Locale.ROOT).startsWith("luckperms");

    // Scoped log listener to capture providers (like LuckPerms) that route console output
    // to their plugin logger or the root/server logger when executing from console.
    java.util.logging.Handler logHandler = null;
    java.util.logging.Logger rootLogger = null;
    Object log4jAppender = null;
    Object log4jRootLogger = null;
    try {
      rootLogger = java.util.logging.Logger.getLogger("");
      logHandler = new java.util.logging.Handler() {
        @Override
        public void publish(java.util.logging.LogRecord record) {
          if (record == null) return;
          String loggerName = record.getLoggerName();
          if (loggerName != null) {
            String lowerLogger = loggerName.toLowerCase(java.util.Locale.ROOT);
            if (isLuckPermsCmd && !lowerLogger.contains("luckperms")) {
              return;
            }
            if (!isLuckPermsCmd && !lowerLogger.contains("luckperms") && !lowerLogger.contains("rtp")) {
              return;
            }
          }
          String msg = record.getMessage();
          if (msg != null && !msg.isBlank()) {
            trackingConsumer.accept(msg);
          }
        }
        @Override public void flush() {
          // No buffered log records to flush in transient command output listener
        }
        @Override public void close() throws SecurityException {
          // No resource cleanup required for transient log handler
        }
      };
      rootLogger.addHandler(logHandler);
    } catch (Throwable ignored) {}

    try {
      Class<?> logManagerClass = Class.forName("org.apache.logging.log4j.LogManager");
      Class<?> appenderInterface = Class.forName("org.apache.logging.log4j.core.Appender");
      java.lang.reflect.Method getRootLoggerMethod = logManagerClass.getMethod("getRootLogger");
      log4jRootLogger = getRootLoggerMethod.invoke(null);

      log4jAppender = java.lang.reflect.Proxy.newProxyInstance(
          appenderInterface.getClassLoader(),
          new Class<?>[] { appenderInterface },
          (proxy, method, args) -> {
            String mName = method.getName();
            if ("getName".equals(mName)) return "RTPCaptureAppender";
            if ("isStarted".equals(mName)) return true;
            if ("isStopped".equals(mName)) return false;
            if ("append".equals(mName) && args != null && args.length > 0) {
              Object event = args[0];
              if (event != null) {
                try {
                  java.lang.reflect.Method getLoggerNameMethod = event.getClass().getMethod("getLoggerName");
                  Object lNameObj = getLoggerNameMethod.invoke(event);
                  if (lNameObj != null) {
                    String lower = lNameObj.toString().toLowerCase(java.util.Locale.ROOT);
                    if (isLuckPermsCmd && !lower.contains("luckperms")) {
                      return null;
                    }
                    if (!isLuckPermsCmd && !lower.contains("luckperms") && !lower.contains("rtp")) {
                      return null;
                    }
                  }
                  java.lang.reflect.Method getMessageMethod = event.getClass().getMethod("getMessage");
                  Object messageObj = getMessageMethod.invoke(event);
                  if (messageObj != null) {
                    java.lang.reflect.Method getFormattedMethod = messageObj.getClass().getMethod("getFormattedMessage");
                    Object formatted = getFormattedMethod.invoke(messageObj);
                    if (formatted != null) {
                      trackingConsumer.accept(formatted.toString());
                    }
                  }
                } catch (Throwable ignored) {}
              }
              return null;
            }
            return null;
          });

      java.lang.reflect.Method addAppenderMethod = log4jRootLogger.getClass().getMethod("addAppender", appenderInterface);
      addAppenderMethod.invoke(log4jRootLogger, log4jAppender);
    } catch (Throwable ignored) {}

    CommandSender capturingSender = createCapturingConsoleSender(console, trackingConsumer);
    boolean isPrimary = false;
    try {
      isPrimary = Bukkit.isPrimaryThread();
    } catch (Throwable ignored) {}

    try {
      boolean dispatched;
      Plugin bukkitPlugin = this.plugin;
      if (!isPrimary && bukkitPlugin != null && bukkitPlugin.isEnabled()) {
        java.util.concurrent.CompletableFuture<Boolean> dispatchFuture = new java.util.concurrent.CompletableFuture<>();
        Bukkit.getScheduler().runTask(bukkitPlugin, () -> {
          try {
            dispatchFuture.complete(Bukkit.dispatchCommand(capturingSender, commandLine));
          } catch (Throwable t) {
            dispatchFuture.completeExceptionally(t);
          }
        });
        try {
          dispatched = dispatchFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          log(Level.WARNING, "[RTP] Async command dispatch interrupted for '" + commandLine + "': " + e.getMessage(), e);
          return false;
        } catch (Throwable t) {
          log(Level.WARNING, "[RTP] Async command dispatch failed for '" + commandLine + "': " + t.getMessage(), t);
          return false;
        }
      } else {
        dispatched = Bukkit.dispatchCommand(capturingSender, commandLine);
      }

      if (dispatched && !isPrimary) {
        // Providers like LuckPerms execute command callbacks on asynchronous worker threads.
        // On async worker threads, wait up to 1000ms for initial response, and then debounce until output ceases.
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < 1000 && lastMessageTime.get() == 0L) {
          try {
            Thread.sleep(50);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            break;
          }
        }
        if (lastMessageTime.get() > 0L) {
          while (System.currentTimeMillis() - lastMessageTime.get() < 250 && System.currentTimeMillis() - start < 3000) {
            try {
              Thread.sleep(50);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              break;
            }
          }
        }
      }
      return dispatched;
    } catch (Throwable t) {
      log(Level.WARNING, "[RTP] Capturing command execution threw exception for '" + commandLine + "': " + t.getMessage(), t);
      return false;
    } finally {
      if (rootLogger != null && logHandler != null) {
        try {
          rootLogger.removeHandler(logHandler);
        } catch (Throwable ignored) {}
      }
      if (log4jRootLogger != null && log4jAppender != null) {
        try {
          Class<?> appenderInterface = Class.forName("org.apache.logging.log4j.core.Appender");
          java.lang.reflect.Method removeAppenderMethod = log4jRootLogger.getClass().getMethod("removeAppender", appenderInterface);
          removeAppenderMethod.invoke(log4jRootLogger, log4jAppender);
        } catch (Throwable ignored) {}
      }
    }
  }

  private CommandSender createCapturingConsoleSender(CommandSender delegate, java.util.function.Consumer<String> lineConsumer) {
    Class<?>[] interfaces = delegate.getClass().getInterfaces();
    boolean hasSender = false;
    for (Class<?> itf : interfaces) {
      if (org.bukkit.command.ConsoleCommandSender.class.isAssignableFrom(itf)) {
        hasSender = true;
        break;
      }
    }
    Class<?>[] proxyInterfaces;
    if (hasSender) {
      proxyInterfaces = interfaces;
    } else {
      proxyInterfaces = new Class<?>[interfaces.length + 1];
      System.arraycopy(interfaces, 0, proxyInterfaces, 0, interfaces.length);
      proxyInterfaces[interfaces.length] = org.bukkit.command.ConsoleCommandSender.class;
    }
    return (CommandSender) java.lang.reflect.Proxy.newProxyInstance(
        delegate.getClass().getClassLoader(),
        proxyInterfaces,
        (proxy, method, args) -> {
          String name = method.getName();
          if ("isOp".equals(name)) return true;
          if ("hasPermission".equals(name)) return true;
          if ("isPermissionSet".equals(name)) return true;
          if ("sendMessage".equals(name) && args != null && args.length > 0) {
            if (lineConsumer != null) {
              for (Object arg : args) {
                if (arg instanceof String s) {
                  lineConsumer.accept(s);
                } else if (arg instanceof String[] arr) {
                  for (String s : arr) {
                    if (s != null) lineConsumer.accept(s);
                  }
                } else if (arg != null) {
                  String text = extractPlainTextFromComponent(arg);
                  if (text != null && !text.isBlank()) {
                    lineConsumer.accept(text);
                  }
                }
              }
            }
            return null;
          }
          if ("sendFeedback".equals(name) && args != null && args.length > 0) {
            if (lineConsumer != null && args[0] != null) {
              lineConsumer.accept(args[0].toString());
            }
            return null;
          }
          return method.invoke(delegate, args);
        });
  }

  private static String extractPlainTextFromComponent(Object comp) {
    if (comp == null) return null;
    try {
      // 1. Spigot BaseComponent toPlainText()
      java.lang.reflect.Method m = comp.getClass().getMethod("toPlainText");
      return (String) m.invoke(comp);
    } catch (Throwable ignored) {}

    try {
      // 2. Adventure PlainTextComponentSerializer.plainText().serialize(Component)
      Class<?> serializerClass = Class.forName("net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer");
      java.lang.reflect.Method plainTextGetter = serializerClass.getMethod("plainText");
      Object instance = plainTextGetter.invoke(null);
      Class<?> compClass = Class.forName("net.kyori.adventure.text.Component");
      java.lang.reflect.Method serializeMethod = serializerClass.getMethod("serialize", compClass);
      return (String) serializeMethod.invoke(instance, comp);
    } catch (Throwable ignored) {}

    return comp.toString();
  }

  @Override
  public Set<String> getScoreboardTags(UUID playerId) {
    if (playerId == null) return Collections.emptySet();
    try {
      Player player = Bukkit.getPlayer(playerId);
      if (player == null) return Collections.emptySet();
      Set<String> tags = player.getScoreboardTags();
      if (tags.isEmpty()) return Collections.emptySet();
      return Collections.unmodifiableSet(new java.util.HashSet<>(tags));
    } catch (RuntimeException | LinkageError t) {
      PlatformHookBitComponent.recordWorldHookDegraded(
          "AbstractServerAccessor#getScoreboardTags",
          t.getClass().getSimpleName() + ": " + t.getMessage());
      return Collections.emptySet();
    }
  }

  @Override
  public boolean addScoreboardTag(UUID playerId, String tag) {
    if (playerId == null || tag == null || tag.isBlank()) return false;
    try {
      Player player = Bukkit.getPlayer(playerId);
      if (player == null) return false;
      return player.addScoreboardTag(tag);
    } catch (RuntimeException | LinkageError t) {
      PlatformHookBitComponent.recordWorldHookDegraded(
          "AbstractServerAccessor#addScoreboardTag:" + tag,
          t.getClass().getSimpleName() + ": " + t.getMessage());
      return false;
    }
  }

  @Override
  public boolean removeScoreboardTag(UUID playerId, String tag) {
    if (playerId == null || tag == null || tag.isBlank()) return false;
    try {
      Player player = Bukkit.getPlayer(playerId);
      if (player == null) return false;
      return player.removeScoreboardTag(tag);
    } catch (RuntimeException | LinkageError t) {
      PlatformHookBitComponent.recordWorldHookDegraded(
          "AbstractServerAccessor#removeScoreboardTag:" + tag,
          t.getClass().getSimpleName() + ": " + t.getMessage());
      return false;
    }
  }

  @Override
  public void ensureScoreboardObjective(String objective, @Nullable String criteria) {
    if (objective == null || objective.isBlank()) return;
    try {
      org.bukkit.scoreboard.ScoreboardManager mgr = Bukkit.getScoreboardManager();
      if (mgr == null) return;
      org.bukkit.scoreboard.Scoreboard board = mgr.getMainScoreboard();
      if (board.getObjective(objective) == null) {
        String crit = (criteria != null && !criteria.isBlank()) ? criteria : "dummy";
        board.registerNewObjective(objective, crit, objective);
      }
    } catch (RuntimeException | LinkageError t) {
      PlatformHookBitComponent.recordWorldHookDegraded(
          "AbstractServerAccessor#ensureScoreboardObjective:" + objective,
          t.getClass().getSimpleName() + ": " + t.getMessage());
    }
  }

  @Override
  public void setScoreboardScore(UUID playerId, String objective, int score) {
    if (playerId == null || objective == null || objective.isBlank()) return;
    try {
      org.bukkit.scoreboard.ScoreboardManager mgr = Bukkit.getScoreboardManager();
      if (mgr == null) return;
      org.bukkit.scoreboard.Scoreboard board = mgr.getMainScoreboard();
      org.bukkit.scoreboard.Objective obj = board.getObjective(objective);
      if (obj == null) {
        obj = board.registerNewObjective(objective, "dummy", objective);
      }
      Player player = Bukkit.getPlayer(playerId);
      String entry = (player != null) ? player.getName() : playerId.toString();
      obj.getScore(entry).setScore(score);
    } catch (RuntimeException | LinkageError t) {
      PlatformHookBitComponent.recordWorldHookDegraded(
          "AbstractServerAccessor#setScoreboardScore:" + objective,
          t.getClass().getSimpleName() + ": " + t.getMessage());
    }
  }

  @Override
  public void resetScoreboardScore(UUID playerId, @Nullable String objective) {
    if (playerId == null) return;
    try {
      org.bukkit.scoreboard.ScoreboardManager mgr = Bukkit.getScoreboardManager();
      if (mgr == null) return;
      org.bukkit.scoreboard.Scoreboard board = mgr.getMainScoreboard();
      Player player = Bukkit.getPlayer(playerId);
      String entry = (player != null) ? player.getName() : playerId.toString();
      if (objective != null && !objective.isBlank()) {
        org.bukkit.scoreboard.Objective obj = board.getObjective(objective);
        if (obj != null) {
          resetObjectiveScore(board, obj, entry);
        }
      } else {
        board.resetScores(entry);
      }
    } catch (RuntimeException | LinkageError t) {
      PlatformHookBitComponent.recordWorldHookDegraded(
          "AbstractServerAccessor#resetScoreboardScore",
          t.getClass().getSimpleName() + ": " + t.getMessage());
    }
  }

  /**
   * Clears {@code entry} from {@code obj} only. {@code Scoreboard.resetScores(entry)} wipes the entry
   * from every objective on the board (kill counters, datapack economies), so it is used only after
   * snapshotting the entry's other scores, which are then restored. {@code Score.resetScore()} (1.20.4+)
   * is preferred when present; the compile target (1.20.1) lacks it, hence reflection.
   */
  static void resetObjectiveScore(
      org.bukkit.scoreboard.Scoreboard board, org.bukkit.scoreboard.Objective obj, String entry) {
    org.bukkit.scoreboard.Score target = obj.getScore(entry);
    if (!target.isScoreSet()) return;
    try {
      // Resolve on the API interface: CraftScore is package-private, so its own Method is not invokable.
      java.lang.reflect.Method reset = org.bukkit.scoreboard.Score.class.getMethod("resetScore");
      reset.invoke(target);
      return;
    } catch (ReflectiveOperationException | LinkageError ignored) {
      // Pre-1.20.4 server: fall through to snapshot-and-restore.
    }
    Map<org.bukkit.scoreboard.Objective, Integer> others = new HashMap<>();
    for (org.bukkit.scoreboard.Objective other : board.getObjectives()) {
      if (other.getName().equals(obj.getName())) continue;
      org.bukkit.scoreboard.Score s = other.getScore(entry);
      if (s.isScoreSet()) others.put(other, s.getScore());
    }
    board.resetScores(entry);
    for (Map.Entry<org.bukkit.scoreboard.Objective, Integer> e : others.entrySet()) {
      e.getKey().getScore(entry).setScore(e.getValue());
    }
  }

  // ---------------------------------------------------------------------------
  // Per-player WorldBorder packet SPI (ADR-093 confinement visuals)
  // ---------------------------------------------------------------------------

  @Override
  public void sendWorldBorder(UUID playerId, double centerX, double centerZ, double size) {
    sendWorldBorder(playerId, centerX, centerZ, size, size, 0L);
  }

  @Override
  public void sendWorldBorder(
      UUID playerId, double centerX, double centerZ, double oldSize, double newSize, long shrinkSeconds) {
    sendWorldBorder(playerId, centerX, centerZ, oldSize, newSize, shrinkSeconds, 0.0, 0.0);
  }

  @Override
  public void sendWorldBorder(
      UUID playerId,
      double centerX,
      double centerZ,
      double oldSize,
      double newSize,
      long shrinkSeconds,
      double damageAmount,
      double damageBuffer) {
    if (playerId == null) return;
    try {
      Player player = Bukkit.getPlayer(playerId);
      if (player == null || !player.isOnline()) return;
      org.bukkit.WorldBorder border = Bukkit.createWorldBorder();
      border.setCenter(centerX, centerZ);
      double start = Math.max(1.0, oldSize);
      double end = Math.max(1.0, newSize);
      border.setSize(start);
      if (shrinkSeconds > 0L && Double.compare(start, end) != 0) {
        border.setSize(end, shrinkSeconds);
      }
      if (damageAmount > 0.0) {
        try {
          border.setDamageAmount(damageAmount);
          border.setDamageBuffer(damageBuffer);
        } catch (Throwable ignored) {
          // Methods setDamageAmount/setDamageBuffer may not exist on all Bukkit versions.
        }
      }
      player.setWorldBorder(border);
    } catch (Throwable t) {
      log(Level.FINE, "[RTP] Failed to send per-player world border to " + playerId, t);
    }
  }

  @Override
  public void damagePlayer(UUID playerId, double amount) {
    if (playerId == null || amount <= 0.0) return;
    try {
      Player player = Bukkit.getPlayer(playerId);
      if (player == null || !player.isOnline()) return;
      io.github.dailystruggle.rtp.api.entity.RTPPlayer rtpPlayer = wrapPlayer(player);

      io.github.dailystruggle.rtp.common.tasks.RTPRunnable damageTask =
          new io.github.dailystruggle.rtp.common.tasks.RTPRunnable() {
            @Override
            public void run() {
              try {
                if (player.isOnline() && !player.isDead()) {
                  player.damage(amount);
                }
              } catch (Throwable ignored) {
                // Player damage may fail if player disconnected or became invalid.
              }
            }
          };

      if (io.github.dailystruggle.rtp.common.runtime.RTPRuntime.scheduler() != null) {
        io.github.dailystruggle.rtp.common.runtime.RTPRuntime.scheduler().runTaskForPlayer(rtpPlayer, damageTask, 0L);
      } else {
        damageTask.run();
      }
    } catch (Throwable t) {
      log(Level.FINE, "[RTP] Failed to apply damage to player " + playerId, t);
    }
  }

  @Override
  public void resetWorldBorder(UUID playerId) {
    if (playerId == null) return;
    try {
      Player player = Bukkit.getPlayer(playerId);
      if (player == null || !player.isOnline()) return;
      player.setWorldBorder(null);
    } catch (Throwable t) {
      log(Level.FINE, "[RTP] Failed to reset per-player world border for " + playerId, t);
    }
  }

  // ---------------------------------------------------------------------------
  // Palette identifier normalization & reconciliation SPI
  // ---------------------------------------------------------------------------

  /**
   * Raw palette name to reconciled name. {@code Material.matchMaterial} compiles a regex per
   * call and safety scans hit it per block name; the material set is fixed for the server's
   * lifetime, so answers never go stale.
   */
  private final java.util.concurrent.ConcurrentHashMap<String, String> paletteIdentifierMemo =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** Bound on memoized names; palettes carry a few thousand distinct block ids at most. */
  private static final int PALETTE_MEMO_MAX = 8192;

  @Override
  public String reconcilePaletteIdentifier(String raw) {
    if (raw == null) return null;
    String memo = paletteIdentifierMemo.get(raw);
    if (memo != null) return memo;
    String reconciled = reconcilePaletteIdentifierUncached(raw);
    if (reconciled != null && paletteIdentifierMemo.size() < PALETTE_MEMO_MAX) {
      paletteIdentifierMemo.putIfAbsent(raw, reconciled);
    }
    return reconciled;
  }

  private static String reconcilePaletteIdentifierUncached(String raw) {
    try {
      Material material = Material.matchMaterial(raw);
      if (material != null) return material.name();
    } catch (Exception ignored) {
      // Material lookup threw; fall back to normalizer
    }
    return io.github.dailystruggle.anvil.PaletteIdentifierNormalizer.normalize(raw);
  }

  // ---------------------------------------------------------------------------
  // Cartography MapBinding SPI (ADR-047 / REQ-RTP-MAP-006)
  // ---------------------------------------------------------------------------

  @Override
  public void setupMapBinding() {
    try {
      io.github.dailystruggle.mapsapi.bukkit.BukkitMapBinding binding =
          new io.github.dailystruggle.mapsapi.bukkit.BukkitMapBinding();
      io.github.dailystruggle.rtp.common.commands.maps.MapDispatch.setMapBinding(binding);
      RTP.log(Level.FINE,
          "[RTP] setupMapBinding installed " + binding.getClass().getSimpleName()
              + " via MapDispatch");
    } catch (Throwable t) {
      RTP.log(Level.WARNING,
          "[RTP] setupMapBinding failed; MapDispatch will fall back to NoopMapBinding", t);
    }
  }

  // ---------------------------------------------------------------------------
  // Effects target & command dispatch SPI (ADR-116 Decision 2)
  // ---------------------------------------------------------------------------

  @Override
  public Object wrapEffectPlayer(Object player) {
    return player == null
        ? null
        : io.github.dailystruggle.effectsapi.bukkit.BukkitHandles.getInstance().wrapPlayer(player);
  }

  @Override
  public Object wrapEffectLocation(Object location) {
    return location == null
        ? null
        : io.github.dailystruggle.effectsapi.bukkit.BukkitHandles.getInstance()
            .wrapLocation(location);
  }

  @Override
  public Object resolveEffectPlayerAt(Object location) {
    return location instanceof io.github.dailystruggle.effectsapi.common.spi.LocationHandle lh
        ? io.github.dailystruggle.effectsapi.bukkit.BukkitHandles.getInstance().playerAt(lh)
        : null;
  }

  @Override
  public void dispatchConsoleCommand(String command) {
    if (command != null && !command.isEmpty()) {
      io.github.dailystruggle.effectsapi.bukkit.BukkitHandles.getInstance()
          .dispatchConsoleCommand(command);
    }
  }
}
