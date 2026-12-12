package io.github.dailystruggle.rtp.neoforge.server;

import io.github.dailystruggle.rtp.api.RTPAPI;
import io.github.dailystruggle.rtp.api.entity.RTPCommandSender;
import io.github.dailystruggle.rtp.api.entity.RTPPlayer;
import io.github.dailystruggle.rtp.api.scheduling.RTPScheduler;
import io.github.dailystruggle.rtp.api.selection.ILocationGenerator;
import io.github.dailystruggle.rtp.api.server.RTPServerAccessor;
import io.github.dailystruggle.rtp.api.world.RTPLocation;
import io.github.dailystruggle.rtp.api.world.RTPWorld;
import io.github.dailystruggle.rtp.common.RTP;
import io.github.dailystruggle.rtp.common.bit.PlatformHookBitComponent;
import io.github.dailystruggle.rtp.common.configuration.ActiveConfigs;
import net.leaf.yaml.configuration.ConfigParser;
import io.github.dailystruggle.rtp.common.factory.FactoryNames;
import io.github.dailystruggle.rtp.common.factory.FactoryRegistry;
import io.github.dailystruggle.rtp.common.metrics.CoreMetrics;
import io.github.dailystruggle.rtp.common.mock.MockPlayerRegistry;
import io.github.dailystruggle.rtp.common.selection.region.LocationGenerator;
import io.github.dailystruggle.rtp.common.world.BiomeOverride;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.enums.GenericMemoryShapeParams;
import io.github.dailystruggle.rtp.common.selection.region.selectors.shapes.Shape;
import io.github.dailystruggle.rtp.common.selection.worldborder.WorldBorder;
import io.github.dailystruggle.rtp.common.tasks.RTPTaskPipe;
import io.github.dailystruggle.rtp.common.tasks.TimeBoundTaskPipe;
import io.github.dailystruggle.rtp.common.placeholders.PlaceholderProvider;
import io.github.dailystruggle.rtp.neoforge.player.NeoForgeRTPPlayer;
import io.github.dailystruggle.rtp.neoforge.scheduling.NeoForgeScheduler;
import io.github.dailystruggle.rtp.neoforge.tools.NeoForgeAnsiText;
import io.github.dailystruggle.rtp.neoforge.tools.NeoForgeLegacyText;
import io.github.dailystruggle.rtp.neoforge.world.NeoForgeRTPWorld;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.logging.Level;
/**
 * NeoForge platform implementation of {@link RTPServerAccessor},
 * the NeoForge analogue of {@code FabricServerAccessor}.
 *
 * <p><b>Mojmap-at-runtime simplification.</b> NeoForge ships Mojang-mapped names
 * at runtime, so this class compiles directly against {@code net.minecraft} and
 * constructs {@link NeoForgeRTPWorld} / {@link NeoForgeRTPPlayer} directly -
 * none of Fabric's reflective obf/deobf carrier dispatch is needed.</p>
 *
 * <p>No {@code org.bukkit.*} imports.</p>
 */
public final class NeoForgeServerAccessor
        extends io.github.dailystruggle.server.api.AbstractModServerAccessor
        implements RTPServerAccessor {

    private record CachedNativeBorder(RTPWorld<?> world, WorldBorder border) {}

    private final NeoForgeScheduler scheduler = new NeoForgeScheduler();
    private final Map<String, CachedNativeBorder> nativeWorldBorderCache = new ConcurrentHashMap<>();
    private Function<String, ?> worldBorderFunction = this::createNativeWorldBorder;
    private Function<String, ?> shapeFunction = this::createNativeShape;
    private Function<RTPWorld<?>, Set<String>> biomesGetter = this::defaultBiomesFor;

    private final Map<UUID, RTPPlayer> playersById = new ConcurrentHashMap<>();
    private final Map<String, RTPPlayer> playersByName = new ConcurrentHashMap<>();
    private final Map<String, RTPWorld<?>> worldsByName = new ConcurrentHashMap<>();
    private final Map<UUID, RTPWorld<?>> worldsById = new ConcurrentHashMap<>();
    private volatile @Nullable MinecraftServer server;

    private final NeoForgePlayerLifecycleHook playerLifecycleHook =
            new NeoForgePlayerLifecycleHook();

    /** Bind the running server; rebuild the block-tag snapshot now the registry is live. */
    public void bindServer(MinecraftServer server) {
        this.server = server;
        this.scheduler.setServer(server);
        try {
            rebuildBlockTagSnapshot();
        } catch (Throwable t) {
            log(Level.WARNING,
                    "[RTP][NeoForge] Post-start block-tag snapshot rebuild failed: "
                            + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    public @Nullable MinecraftServer getServer() {
        return this.server;
    }

    public void unbindServer() {
        for (RTPWorld<?> w : worldsByName.values()) {
            try {
                w.forgetChunks();
            } catch (Throwable ignored) {
            }
        }
        this.scheduler.clearServer();
        this.server = null;
        this.playersById.clear();
        this.playersByName.clear();
        this.worldsByName.clear();
        this.worldsById.clear();
        this.nativeWorldBorderCache.clear();
    }

    // ---------------------------------------------------------------------------
    // World / player registration (typed - Mojmap, no reflective dispatch)
    // ---------------------------------------------------------------------------

    public NeoForgeRTPWorld registerWorld(ServerLevel level) {
        NeoForgeRTPWorld w = new NeoForgeRTPWorld(level);
        worldsByName.put(w.name(), w);
        worldsById.put(w.id(), w);
        return w;
    }

    public void unregisterWorld(ServerLevel level) {
        if (level == null) return;
        // Resolve via the same helper used at registration so the name matches
        // exactly (incl. the 1.21.11 parsed-name fallback when the reflective
        // identifier accessor returns null).
        String name = NeoForgeRTPWorld.resolveDimensionName(level, false);
        RTPWorld<?> removed = worldsByName.remove(name);
        nativeWorldBorderCache.remove(name);
        if (removed != null) {
            worldsById.remove(removed.id());
            nativeWorldBorderCache.values().removeIf(entry -> entry.world() == removed);
            try {
                removed.forgetChunks();
            } catch (Throwable ignored) {
            }
        }
    }

    public RTPPlayer registerPlayer(ServerPlayer player) {
        RTPPlayer existing = playersById.get(player.getUUID());
        if (existing != null) {
            if (existing instanceof NeoForgeRTPPlayer np) np.rebind(player);
            return existing;
        }
        NeoForgeRTPPlayer wrapper = new NeoForgeRTPPlayer(player);
        playersById.put(wrapper.uuid(), wrapper);
        playersByName.put(wrapper.name(), wrapper);
        return wrapper;
    }

    public void unregisterPlayer(UUID uuid) {
        RTPPlayer removed = playersById.remove(uuid);
        if (removed != null) {
            playersByName.remove(removed.name());
            if (removed instanceof NeoForgeRTPPlayer np) np.unbind();
        }
    }

    // ---------------------------------------------------------------------------
    // Location generator (REQ-RTP-S-006 require-by-contract)
    // ---------------------------------------------------------------------------

    @Override
    public ILocationGenerator getLocationGenerator() {
        if (RTP.getInstance() == null) {
            throw new IllegalStateException(
                "[RTP] NeoForgeServerAccessor.getLocationGenerator() called before rtp-core is initialized."
                    + " This violates REQ-RTP-S-006 (require-by-contract API entry points).");
        }
        return new LocationGenerator();
    }

    @Override
    public String getServerVersion() {
        MinecraftServer s = server;
        return s == null ? "unknown" : s.getServerVersion();
    }

    @Override
    public String getPluginVersion() {
        try {
            return net.neoforged.fml.ModList.get().getModContainerById("rtp")
                .map(c -> c.getModInfo().getVersion().toString())
                .orElse("unknown");
        } catch (RuntimeException | LinkageError t) {
            PlatformHookBitComponent.recordWorldHookDegraded(
                    "NeoForgeServerAccessor#getPluginVersion",
                    t.getClass().getSimpleName() + ": " + t.getMessage());
            return "unknown";
        }
    }

    @Override
    public String getPlatform() {
        return "neoforge";
    }

    @Override
    public io.github.dailystruggle.server.api.PlatformFamily getPlatformFamily() {
        return io.github.dailystruggle.server.api.PlatformFamily.NEOFORGE;
    }

    @Override
    public RTPWorld<?> getRTPWorld(String name) {
        if (name == null) return null;
        RTPWorld<?> w = worldsByName.get(name);
        if (w != null) return w;
        for (RTPWorld<?> candidate : worldsByName.values()) {
            if (candidate.name().equals(name) || candidate.name().endsWith(":" + name)) {
                return candidate;
            }
        }
        return null;
    }

    @Override
    public RTPWorld<?> getRTPWorld(UUID id) {
        return id == null ? null : worldsById.get(id);
    }

    @Override
    public List<RTPWorld<?>> getRTPWorlds() {
        return new ArrayList<>(worldsByName.values());
    }

    @Override
    public RTPPlayer getPlayer(UUID uuid) {
        if (uuid == null) return null;
        // ADR-121: registered BIT mocks shadow native lookup; the registry is empty in production.
        RTPPlayer mock = MockPlayerRegistry.get(uuid);
        if (mock != null) return mock;
        RTPPlayer cached = playersById.get(uuid);
        if (cached != null) return cached;
        return lazyResolveByUuid(uuid);
    }

    @Override
    public RTPPlayer getPlayer(String name) {
        if (name == null) return null;
        RTPPlayer mock = MockPlayerRegistry.getByName(name);
        if (mock != null) return mock;
        RTPPlayer cached = playersByName.get(name);
        if (cached != null) return cached;
        MinecraftServer s = server;
        if (s == null) return null;
        ServerPlayer sp = s.getPlayerList().getPlayerByName(name);
        return sp == null ? null : registerPlayer(sp);
    }

    private RTPPlayer lazyResolveByUuid(UUID uuid) {
        MinecraftServer s = server;
        if (s == null) return null;
        ServerPlayer sp = s.getPlayerList().getPlayer(uuid);
        return sp == null ? null : registerPlayer(sp);
    }

    @Override
    public Set<String> getOnlinePlayerNames() {
        if (playersByName.isEmpty()) return Collections.emptySet();
        return new HashSet<>(playersByName.keySet());
    }

    @Override
    public RTPPlayer getConsolePlayer() {
        return null;
    }

    @Override
    public RTPCommandSender getSender(UUID uuid) {
        if (uuid == null) return null;
        if (uuid.equals(RTPAPI.serverId)) {
            return new NeoForgeConsoleSender(server);
        }
        RTPPlayer mock = MockPlayerRegistry.get(uuid);
        if (mock != null) return mock;
        RTPPlayer cached = playersById.get(uuid);
        if (cached != null) return cached;
        return lazyResolveByUuid(uuid);
    }

    @Override
    public File getPluginDirectory() {
        File dir = net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get().resolve("rtp").toFile();
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            RTP.log(Level.WARNING,
                    "NeoForgeServerAccessor: failed to create plugin directory " + dir.getAbsolutePath());
        }
        return dir;
    }

    @Override
    public io.github.dailystruggle.rtp.api.server.PlayerLifecycleHook getPlayerLifecycleHook() {
        return playerLifecycleHook;
    }

    /**
     * Typed accessor for the NeoForge lifecycle hook, used by
     * {@code NeoForgeEventBridge} to fan join / quit UUID events out to
     * platform-agnostic subscribers (ADR-049).
     */
    public NeoForgePlayerLifecycleHook getNeoForgePlayerLifecycleHook() {
        return playerLifecycleHook;
    }

    public io.github.dailystruggle.server.api.DispatchingWorldEventHook getNeoForgeWorldEventHook() {
        return dispatchingWorldEventHook();
    }

    // ---------------------------------------------------------------------------
    // Messaging
    // ---------------------------------------------------------------------------

    @Override
    public void sendMessage(UUID target, Enum<?> msgType, String tag) {
        if (target == null || msgType == null) return;
        String template = lookupMessageTemplate(msgType);
        if (template == null) return;
        sendMessage(target, template, tag);
    }

    @Override
    public void sendMessage(UUID target1, UUID target2, Enum<?> msgType, String tag) {
        if (msgType == null) return;
        String template = lookupMessageTemplate(msgType);
        if (template == null) return;
        if (target1 != null) sendMessage(target1, template, tag);
        if (target2 != null && !target2.equals(target1)) sendMessage(target2, template, tag);
    }

    @Override
    public void sendMessage(UUID target, String message, String tag) {
        if (target == null || message == null) return;
        RTPCommandSender sender = getSender(target);
        if (sender == null) return;
        sender.sendMessage(format(target, message));
    }

    @Override
    public void sendMessageAndSuggest(UUID target, String message, String suggestion) {
        if (target == null || message == null) return;
        String formattedMsg = format(target, message);
        try {
            RTPPlayer player = getPlayer(target);
            if (player instanceof NeoForgeRTPPlayer np && np.isOnline()) {
                np.sendComponent(NeoForgeLegacyText.parseInteractive(formattedMsg, null, suggestion));
                return;
            }
            if (player != null && player.isOnline()) {
                player.sendMessage(formattedMsg);
                return;
            }
        } catch (Throwable t) {
            RTP.log(Level.WARNING,
                    "[RTP] sendMessageAndSuggest interactive path failed ("
                            + t.getClass().getSimpleName() + "): " + t.getMessage());
        }
        String composed = (suggestion == null || suggestion.isEmpty())
                ? formattedMsg : formattedMsg + " " + suggestion;
        RTPCommandSender sender = getSender(target);
        if (sender != null) sender.sendMessage(composed);
    }

    @Override
    public void sendMessage(UUID sender, UUID target, String message, String tag) {
        if (target != null) sendMessage(target, message, tag);
        if (sender != null && !sender.equals(target)) sendMessage(sender, message, tag);
    }

    @Override
    public void sendMessage(RTPCommandSender target, String message, String hover, String click,
                            String tag) {
        sendInteractiveMessage(target, message, hover, click, NeoForgeLegacyText.ClickKind.SUGGEST);
    }

    @Override
    public void sendMessageWithRunCommand(RTPCommandSender target, String message,
                                          String hover, String runCommand, String tag) {
        sendInteractiveMessage(target, message, hover, runCommand, NeoForgeLegacyText.ClickKind.RUN);
    }

    private void sendInteractiveMessage(RTPCommandSender target, String message,
                                        String hover, String click,
                                        NeoForgeLegacyText.ClickKind clickKind) {
        if (target == null || message == null) return;
        String formattedMsg = format(target.uuid(), message);
        String formattedHover = (hover == null) ? null : format(target.uuid(), hover);
        try {
            RTPPlayer player = getPlayer(target.uuid());
            if (player instanceof NeoForgeRTPPlayer np && np.isOnline()) {
                np.sendComponent(
                        NeoForgeLegacyText.parseInteractive(formattedMsg, formattedHover, click, clickKind));
                return;
            }
            if (player != null && player.isOnline()) {
                player.sendMessage(formattedMsg);
                return;
            }
        } catch (Throwable t) {
            RTP.log(Level.WARNING,
                    "[RTP] sendMessage(hover/click) interactive path failed ("
                            + t.getClass().getSimpleName() + "): " + t.getMessage());
        }
        target.sendMessage(formattedMsg);
    }

    @Override
    public String format(UUID player, String text) {
        if (text == null) return "";
        UUID uuid = (player != null) ? player : RTPAPI.serverId;
        text = PlaceholderProvider.fillPlaceholders(text, uuid);
        if (configsLoaded()) {
            text = PlaceholderProvider.fillNumericPlaceholders(text);
        }
        return text;
    }

    @Override
    public String formatNoColor(UUID player, String text) {
        if (text == null) return "";
        UUID uuid = (player != null) ? player : RTPAPI.serverId;
        text = PlaceholderProvider.fillPlaceholders(text, uuid);
        if (configsLoaded()) {
            text = PlaceholderProvider.fillNumericPlaceholders(text);
        }
        return NeoForgeAnsiText.stripColor(text);
    }

    private static boolean configsLoaded() {
        return ActiveConfigs.get() != null;
    }

    private static @Nullable String lookupMessageTemplate(Enum<?> key) {
        if (ActiveConfigs.get() == null) return null;
        Object v = ActiveConfigs.get().getConfigValue(key, "");
        return v == null ? null : v.toString();
    }

    // ---------------------------------------------------------------------------
    // Logging
    // ---------------------------------------------------------------------------

    @Override
    public void log(Level level, String msg) {
        if (!isLoggable(level)) return;
        String formatted = (msg == null) ? "" : formatForLog(msg);
        String plain = NeoForgeAnsiText.stripColor(prefixForLevel(level) + formatted);
        org.apache.logging.log4j.LogManager.getLogger("RTP").log(toLog4jLevel(level), plain);
    }

    @Override
    public void log(Level level, String msg, Throwable throwable) {
        if (!isLoggable(level)) return;
        String formatted = (msg == null) ? "" : formatForLog(msg);
        String plain = NeoForgeAnsiText.stripColor(prefixForLevel(level) + formatted);
        org.apache.logging.log4j.LogManager.getLogger("RTP").log(toLog4jLevel(level), plain, throwable);
    }

    private String formatForLog(String msg) {
        try {
            return format(null, msg);
        } catch (Throwable t) {
            return msg;
        }
    }

    private static volatile String cachedMinLevelRaw = "ALL";
    private static volatile Level cachedMinLevel = Level.ALL;

    private static boolean isLoggable(Level level) {
        if (level == null) return true;
        return level.intValue() >= resolveMinLevel().intValue();
    }

    @SuppressWarnings("unchecked")
    private static Level resolveMinLevel() {
        try {
            if (ActiveConfigs.get() == null) return Level.ALL;
            ConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.LoggingKeys> logging =
                    (ConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.LoggingKeys>)
                            ActiveConfigs.get().getParser(
                                    io.github.dailystruggle.rtp.common.configuration.enums.LoggingKeys.class);
            if (logging == null) return Level.ALL;
            Object raw = logging.getConfigValue(
                    io.github.dailystruggle.rtp.common.configuration.enums.LoggingKeys.min_level, "ALL");
            String name = (raw == null) ? "ALL" : raw.toString().trim().toUpperCase(java.util.Locale.ROOT);
            if (name.isEmpty()) name = "ALL";
            if (name.equals(cachedMinLevelRaw)) return cachedMinLevel;
            Level parsed;
            try {
                parsed = Level.parse(name);
            } catch (IllegalArgumentException ex) {
                parsed = Level.ALL;
            }
            cachedMinLevelRaw = name;
            cachedMinLevel = parsed;
            return parsed;
        } catch (Throwable t) {
            return Level.ALL;
        }
    }

    private static org.apache.logging.log4j.Level toLog4jLevel(Level level) {
        if (level == null) return org.apache.logging.log4j.Level.INFO;
        int v = level.intValue();
        if (v >= 1000) return org.apache.logging.log4j.Level.ERROR;
        if (v >= 900)  return org.apache.logging.log4j.Level.WARN;
        return org.apache.logging.log4j.Level.INFO;
    }

    private static String prefixForLevel(Level level) {
        if (level == null) return "";
        int v = level.intValue();
        if (v >= 1000) return "&c";
        if (v >= 900)  return "&e";
        if (v >= 800)  return "";
        if (v >= 700)  return "&a";
        if (v >= 500)  return "&b";
        return "";
    }

    @Override
    public void announce(String msg, String permission, String tag) {
        if (msg == null) return;
        for (RTPPlayer p : playersById.values()) {
            if (permission == null || permission.isEmpty() || p.hasPermission(permission)) {
                p.sendMessage(format(p.uuid(), msg));
            }
        }
        org.apache.logging.log4j.LogManager.getLogger("RTP")
                .info(NeoForgeAnsiText.stripColor(format(null, msg)));
    }

    // ---------------------------------------------------------------------------
    // Progress-bar surface (platform-neutral on-screen progress feedback)
    //
    // Delegates to NeoForgeProgressBars, which holds all ServerBossEvent / Component
    // handling. Keeping the net.minecraft.network.chat.Component reference out of this
    // class is deliberate: this accessor is instantiated by pure unit tests whose
    // classpath does not include the full Minecraft client UI classes, and HotSpot
    // would otherwise NoClassDefFoundError at verify time. The helper is only loaded
    // when a bar is actually rendered at runtime.
    // ---------------------------------------------------------------------------

    /** Lazily-instantiated boss-bar renderer; created on first use to avoid eager MC UI linking. */
    private NeoForgeProgressBars progressBars;

    @Override
    public void updateProgressBars(Map<String, io.github.dailystruggle.rtp.api.server.ProgressBar> bars) {
        MinecraftServer s = this.server;
        if (s == null) {
            clearProgressBars();
            return;
        }
        if (progressBars == null) progressBars = new NeoForgeProgressBars();
        progressBars.update(s, this::eligibleViewerIds, bars);
    }

    @Override
    public void clearProgressBars() {
        if (progressBars != null) progressBars.clear();
    }

    /** Collects the uuids of online players who hold {@code permission} (or all if blank). */
    private Set<UUID> eligibleViewerIds(String permission) {
        Set<UUID> out = new HashSet<>();
        for (RTPPlayer p : playersById.values()) {
            if (permission == null || permission.isEmpty() || p.hasPermission(permission)) {
                out.add(p.uuid());
            }
        }
        return out;
    }

    // ---------------------------------------------------------------------------
    // Biomes / materials / block tags (typed Mojmap)
    // ---------------------------------------------------------------------------

    @Override
    public Set<String> getBiomes(RTPWorld<?> rtpWorld) {
        return biomesGetter.apply(rtpWorld);
    }

    @Override
    public Set<String> getBiomes() {
        return biomesGetter.apply(null);
    }

    @Override
    public boolean isPrimaryThread() {
        MinecraftServer s = server;
        if (s == null) return false;
        try {
            return s.isSameThread();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public Set<String> materials() {
        Set<String> out = new HashSet<>();
        // keySet() element type is the (renamable) identifier class; iterate as
        // Object so no checkcast to a version-volatile type is emitted.
        for (Object key : BuiltInRegistries.BLOCK.keySet()) {
            if (key != null) out.add(key.toString().toUpperCase());
        }
        return out;
    }

    private volatile Map<String, Set<String>> blockTagSnapshot;

    @Override
    public Map<String, Set<String>> blockTagSnapshot() {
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

    private Map<String, Set<String>> buildBlockTagSnapshot() {
        if (this.server == null) {
            return Collections.emptyMap();
        }
        Map<String, Set<String>> out = new java.util.HashMap<>();
        try {
            for (net.minecraft.world.level.block.Block block : BuiltInRegistries.BLOCK) {
                String materialName = io.github.dailystruggle.rtp.neoforge.tools.NeoForgeResourceIds
                        .registryKeyString(BuiltInRegistries.BLOCK, block);
                if (materialName == null) continue;
                materialName = materialName.toUpperCase();
                net.minecraft.core.Holder.Reference<net.minecraft.world.level.block.Block> holder;
                try {
                    holder = block.builtInRegistryHolder();
                } catch (Throwable t) {
                    continue;
                }
                if (holder == null) continue;
                java.util.stream.Stream<net.minecraft.tags.TagKey<net.minecraft.world.level.block.Block>>
                        tagStream;
                try {
                    tagStream = holder.tags();
                } catch (Throwable t) {
                    continue;
                }
                if (tagStream == null) continue;
                java.util.Iterator<net.minecraft.tags.TagKey<net.minecraft.world.level.block.Block>> it =
                        tagStream.iterator();
                while (it.hasNext()) {
                    net.minecraft.tags.TagKey<net.minecraft.world.level.block.Block> tagKey = it.next();
                    if (tagKey == null) continue;
                    Object tagId = io.github.dailystruggle.rtp.neoforge.tools.NeoForgeResourceIds
                            .location(tagKey);
                    if (tagId == null) continue;
                    String key = io.github.dailystruggle.rtp.neoforge.tools.NeoForgeResourceIds.namespace(tagId)
                            + ":" + io.github.dailystruggle.rtp.neoforge.tools.NeoForgeResourceIds.path(tagId);
                    out.computeIfAbsent(key, k -> new HashSet<>()).add(materialName);
                }
            }
        } catch (Throwable e) {
            log(Level.WARNING,
                    "[RTP][NeoForge] Failed to snapshot block tag registry: "
                            + e.getClass().getName() + ": " + e.getMessage(), e);
            return Collections.emptyMap();
        }
        if (out.isEmpty()) return Collections.emptyMap();
        Map<String, Set<String>> immutable = new java.util.HashMap<>(out.size());
        for (Map.Entry<String, Set<String>> e : out.entrySet()) {
            immutable.put(e.getKey(), Collections.unmodifiableSet(e.getValue()));
        }
        return Collections.unmodifiableMap(immutable);
    }

    @Override
    public void setBiomeGetter(Function<RTPLocation, String> getter) {
        BiomeOverride.set(getter);
    }

    @Override
    public void setBiomesGetter(Function<RTPWorld<?>, Set<String>> getter) {
        this.biomesGetter = getter;
    }


    private Set<String> defaultBiomesFor(@Nullable RTPWorld<?> rtpWorld) {
        MinecraftServer s = server;
        if (s == null) return Collections.emptySet();
        Set<String> out = new HashSet<>();
        try {
            net.minecraft.core.HolderLookup.RegistryLookup<net.minecraft.world.level.biome.Biome> biomeLookup =
                    s.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.BIOME);
            biomeLookup.listElementIds().forEach(rk -> {
                if (rk == null) return;
                // ResourceKey#location() was renamed to getValue() on the MC
                // 1.21.11 / 26.x mappings (ResourceLocation -> Identifier rename),
                // so calling location() directly throws NoSuchMethodError at
                // runtime. Route through the reflective helper, which tries both
                // accessor names.
                String raw = io.github.dailystruggle.rtp.neoforge.tools.NeoForgeResourceIds.locationString(rk);
                if (raw == null) return;
                String n = io.github.dailystruggle.rtp.api.configuration
                        .PaletteIdentifierNormalizer.normalize(raw);
                if (n != null && !n.isEmpty()) out.add(n);
                if (!raw.isEmpty()) out.add(raw);
            });
        } catch (Throwable t) {
            log(Level.WARNING, "[RTP][NeoForge] defaultBiomesFor failed: " + t.getMessage());
        }
        return out;
    }

    // ---------------------------------------------------------------------------
    // World border / shape
    // ---------------------------------------------------------------------------

    protected @Nullable WorldBorder createNativeWorldBorder(String worldName) {
        if (worldName == null) return null;
        RTPWorld<?> rtpWorld = getRTPWorld(worldName);
        if (!(rtpWorld instanceof NeoForgeRTPWorld nw)) {
            nativeWorldBorderCache.remove(worldName);
            return null;
        }
        CachedNativeBorder cached = nativeWorldBorderCache.get(worldName);
        if (cached != null && cached.world() == rtpWorld) {
            return cached.border();
        }
        ServerLevel level = nw.level();
        WorldBorder border = WorldBorder.fromBlockBounds(
                () -> {
                    net.minecraft.world.level.border.WorldBorder mcBorder = level.getWorldBorder();
                    return new WorldBorder.BlockBounds(
                            mcBorder.getSize() / 2.0, mcBorder.getCenterX(), mcBorder.getCenterZ());
                },
                rtpLocation ->
                        level.getWorldBorder().isWithinBounds((double) rtpLocation.x(), (double) rtpLocation.z()));
        nativeWorldBorderCache.put(worldName, new CachedNativeBorder(rtpWorld, border));
        return border;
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
        CachedNativeBorder removed = nativeWorldBorderCache.remove(worldName);
        if (removed != null) {
            nativeWorldBorderCache.values().removeIf(entry -> entry.world() == removed.world());
        }
    }

    protected @Nullable Shape<?> createNativeShape(String worldName) {
        RTPWorld<?> rtpWorld = getRTPWorld(worldName);
        if (!(rtpWorld instanceof NeoForgeRTPWorld nw)) return null;
        net.minecraft.world.level.border.WorldBorder mcBorder = nw.level().getWorldBorder();
        return WorldBorder.createNativeSquareShape(
                mcBorder.getSize(), mcBorder.getCenterX(), mcBorder.getCenterZ());
    }

    @Override
    public @Nullable Object getShape(String name) {
        return shapeFunction.apply(name);
    }

    @Override
    public boolean setWorldBorderFunction(Function<String, ?> function) {
        this.worldBorderFunction = function;
        return true;
    }

    @Override
    public boolean setShapeFunction(Function<String, ?> shapeFunction) {
        this.shapeFunction = shapeFunction;
        return true;
    }

    // ---------------------------------------------------------------------------
    // Pipes / plugin / scheduler / lifecycle
    // ---------------------------------------------------------------------------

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
        try {
            return net.neoforged.fml.ModList.get().getModContainerById("rtp").orElse(null);
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public RTPScheduler getScheduler() {
        return scheduler;
    }

    /**
     * Typed accessor for the NeoForge scheduler, used by {@code RTPNeoForgeMod}
     * to drain the tick-driven task map from the server-tick event. The
     * {@link #getScheduler()} contract returns only the platform-neutral
     * {@link RTPScheduler} interface, which has no {@code tick} method.
     */
    public NeoForgeScheduler getNeoForgeScheduler() {
        return scheduler;
    }

    @Override
    public void stop() {
        io.github.dailystruggle.rtp.common.runtime.RTPRuntime.closeColumnProbeCoalescer();
        shutdownBlockingIo(java.time.Duration.ofSeconds(5));
        unbindServer();
    }

    @Override
    public void start() {
        // Lifecycle is event-driven on NeoForge (RTPNeoForgeMod). No-op.
    }

    @Override
    public void start(Object plugin) {
        start();
    }

    @Override
    public double getTPS(int ticks) {
        try {
            io.github.dailystruggle.metrics.api.MetricsSnapshot snap = CoreMetrics.instance().snapshot();
            double v = (ticks >= 600) ? snap.tps15m : (ticks >= 100 ? snap.tps5m : snap.tps1m);
            if (!Double.isNaN(v)) return v;
        } catch (RuntimeException | LinkageError e) {
            PlatformHookBitComponent.recordWorldHookDegraded(
                    "NeoForgeServerAccessor#getTPS:snapshot",
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        MinecraftServer s = server;
        if (s == null) return 20.0;
        try {
            long nanos = s.getAverageTickTimeNanos();
            if (nanos > 0L) return Math.min(1_000_000_000.0 / nanos, 20.0);
        } catch (RuntimeException | LinkageError e) {
            PlatformHookBitComponent.recordWorldHookDegraded(
                    "NeoForgeServerAccessor#getAverageTickTimeNanos",
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return 20.0;
    }

    // ---------------------------------------------------------------------------
    // Menu platform surface (ADR-048)
    // ---------------------------------------------------------------------------

    @Override
    public java.util.function.Predicate<String> menuPermissionProbe(UUID player) {
        return node -> {
            if (player == null || node == null) return false;
            try {
                RTPCommandSender sender = getSender(player);
                return sender != null && sender.hasPermission(node);
            } catch (RuntimeException | LinkageError t) {
                PlatformHookBitComponent.recordWorldHookDegraded(
                        "NeoForgeServerAccessor#menuPermissionProbe",
                        t.getClass().getSimpleName() + ": " + t.getMessage());
                return false;
            }
        };
    }

    @Override
    public Set<String> menuEffectivePermissions(UUID player) {
        if (player == null) return Collections.emptySet();
        try {
            RTPCommandSender sender = getSender(player);
            if (sender == null) return Collections.emptySet();
            Set<String> perms = sender.getEffectivePermissions();
            return perms == null ? Collections.emptySet() : perms;
        } catch (RuntimeException | LinkageError t) {
            PlatformHookBitComponent.recordWorldHookDegraded(
                    "NeoForgeServerAccessor#menuEffectivePermissions",
                    t.getClass().getSimpleName() + ": " + t.getMessage());
            return Collections.emptySet();
        }
    }

    @Override
    public String menuLocale(UUID player) {
        return "en_us";
    }

    @Override
    public String menuRegionDescriptor(UUID player) {
        if (player == null) return "";
        try {
            RTPPlayer p = getPlayer(player);
            if (p instanceof NeoForgeRTPPlayer np) {
                ServerPlayer sp = np.handle();
                if (sp != null) {
                    // Mojmap drift: ServerPlayer.serverLevel() was removed in the
                    // 1.21.11 mappings; the inherited Entity.level() is a
                    // ServerLevel at runtime for an online player.
                    net.minecraft.world.level.Level lvl = sp.level();
                    if (lvl instanceof ServerLevel sl) {
                        return io.github.dailystruggle.rtp.neoforge.tools.NeoForgeResourceIds
                                .locationString(sl.dimension());
                    }
                }
            }
        } catch (RuntimeException | LinkageError t) {
            PlatformHookBitComponent.recordWorldHookDegraded(
                    "NeoForgeServerAccessor#menuRegionDescriptor",
                    t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        return "";
    }

    /** Minimal console sender backed by the bound {@link MinecraftServer}. */
    private static final class NeoForgeConsoleSender implements RTPCommandSender {
        private final @Nullable MinecraftServer server;

        NeoForgeConsoleSender(@Nullable MinecraftServer server) {
            this.server = server;
        }

        @Override public UUID uuid() { return RTPAPI.serverId; }
        @Override public String name() { return "Console"; }
        @Override public boolean hasPermission(String permission) { return true; }
        @Override public Set<String> getEffectivePermissions() {
            // Console is op-equivalent: full closed-namespace grant set, no
            // LuckPerms / hasPermission probe (rtp-fabric-ADR-011 console variant).
            return io.github.dailystruggle.rtp.neoforge.player
                    .NeoForgeEffectivePermissionsResolver.resolveConsole();
        }
        @Override public long cooldown() { return 0L; }
        @Override public long delay() { return 0L; }

        @Override
        public void performCommand(@Nullable RTPPlayer player, String command) {
            MinecraftServer s = server;
            if (s == null || command == null) return;
            try {
                s.getCommands().performPrefixedCommand(s.createCommandSourceStack(), command);
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        }

        @Override
        public void sendMessage(String message) {
            if (message == null) return;
            org.apache.logging.log4j.LogManager.getLogger("RTP")
                    .info(NeoForgeAnsiText.stripColor(message));
        }

        @Override public RTPCommandSender clone() { return new NeoForgeConsoleSender(server); }
    }

    /** Upper bound an off-thread caller waits for a captured command to run on the server thread. */
    private static final long CAPTURE_TIMEOUT_SECONDS = 10L;

    @Override
    public boolean executeCommand(UUID senderId, String commandLine) {
        if (commandLine == null || commandLine.isBlank()) return false;
        MinecraftServer s = server;
        if (s == null) return false;
        if (!isPrimaryThread()) {
            // Command dispatch mutates single-threaded server state; queue it onto the server thread.
            // Off-thread, true means "dispatched"; failures are logged by dispatchCommandNow.
            s.execute(() -> dispatchCommandNow(s, senderId, commandLine));
            return true;
        }
        return dispatchCommandNow(s, senderId, commandLine);
    }

    private boolean dispatchCommandNow(MinecraftServer s, UUID senderId, String commandLine) {
        try {
            if (senderId != null && !senderId.equals(RTPAPI.serverId)) {
                RTPPlayer player = getPlayer(senderId);
                if (player != null) {
                    player.performCommand(null, commandLine);
                    return true;
                }
            }
            new NeoForgeConsoleSender(s).performCommand(null, commandLine);
            return true;
        } catch (Throwable t) {
            log(Level.WARNING, "[RTP][NeoForge] executeCommand failed for '" + commandLine + "': " + t.getMessage(), t);
            return false;
        }
    }

    @Override
    public boolean executeCommandWithCapture(String commandLine, java.util.function.Consumer<String> lineConsumer) {
        if (commandLine == null || commandLine.isBlank()) return false;
        MinecraftServer s = server;
        if (s == null) return false;
        if (!isPrimaryThread()) {
            // Callers consume the captured lines synchronously, so block on the server-thread run.
            java.util.concurrent.atomic.AtomicBoolean timedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
            java.util.function.Consumer<String> guardedConsumer = sLine -> {
                if (!timedOut.get() && lineConsumer != null) {
                    lineConsumer.accept(sLine);
                }
            };
            java.util.concurrent.CompletableFuture<Boolean> done = new java.util.concurrent.CompletableFuture<>();
            s.execute(() -> {
                if (!timedOut.get()) {
                    done.complete(captureCommandNow(s, commandLine, guardedConsumer));
                }
            });
            try {
                return done.get(CAPTURE_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                timedOut.set(true);
                Thread.currentThread().interrupt();
                log(Level.WARNING, "[RTP][NeoForge] executeCommandWithCapture interrupted for '" + commandLine + "'", e);
                return false;
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                timedOut.set(true);
                log(Level.WARNING, "[RTP][NeoForge] executeCommandWithCapture did not complete on the server thread for '"
                        + commandLine + "': " + e, e);
                return false;
            }
        }
        return captureCommandNow(s, commandLine, lineConsumer);
    }

    private boolean captureCommandNow(MinecraftServer s, String commandLine,
                                      java.util.function.Consumer<String> lineConsumer) {
        try {
            RTPCommandSender capturingSender = new NeoForgeCapturingConsoleSender(s, lineConsumer);
            capturingSender.performCommand(null, commandLine);
            return true;
        } catch (Throwable t) {
            log(Level.WARNING, "[RTP][NeoForge] executeCommandWithCapture failed for '" + commandLine + "': " + t.getMessage(), t);
            return false;
        }
    }

    private static final class NeoForgeCapturingConsoleSender implements RTPCommandSender {
        private final @Nullable MinecraftServer server;
        private final java.util.function.Consumer<String> lineConsumer;

        NeoForgeCapturingConsoleSender(@Nullable MinecraftServer server, java.util.function.Consumer<String> lineConsumer) {
            this.server = server;
            this.lineConsumer = lineConsumer;
        }

        @Override public UUID uuid() { return RTPAPI.serverId; }
        @Override public String name() { return "Console"; }
        @Override public boolean hasPermission(String permission) { return true; }
        @Override public Set<String> getEffectivePermissions() {
            return io.github.dailystruggle.rtp.neoforge.player
                    .NeoForgeEffectivePermissionsResolver.resolveConsole();
        }
        @Override public long cooldown() { return 0L; }
        @Override public long delay() { return 0L; }
        @Override public void performCommand(@Nullable RTPPlayer player, String command) {
            new NeoForgeConsoleSender(server).performCommand(player, command);
        }
        @Override public void sendMessage(String message) {
            if (message != null && lineConsumer != null) {
                lineConsumer.accept(message);
            }
        }
        @Override public RTPCommandSender clone() { return new NeoForgeCapturingConsoleSender(server, lineConsumer); }
    }

    // ---------------------------------------------------------------------------
    // Command registration SPI
    // ---------------------------------------------------------------------------

    private record CommandRegistrationEntry(Object root, String[] aliases) {
        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof CommandRegistrationEntry that)) return false;
            return java.util.Objects.equals(root, that.root) && java.util.Arrays.equals(aliases, that.aliases);
        }

        @Override
        public int hashCode() {
            int result = java.util.Objects.hashCode(root);
            result = 31 * result + java.util.Arrays.hashCode(aliases);
            return result;
        }

        @Override
        public String toString() {
            return "CommandRegistrationEntry[root=" + root + ", aliases=" + java.util.Arrays.toString(aliases) + "]";
        }
    }
    private final List<CommandRegistrationEntry> pendingCommandRegistrations = new ArrayList<>();
    private com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack> activeDispatcher;

    @SuppressWarnings("unchecked")
    private com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack> resolveRuntimeDispatcher() {
        if (server != null) {
            net.minecraft.commands.Commands commands = server.getCommands();
            if (commands != null) {
                for (java.lang.reflect.Method m : commands.getClass().getMethods()) {
                    if ("getDispatcher".equals(m.getName()) && m.getParameterCount() == 0) {
                        try {
                            Object d = m.invoke(commands);
                            if (d instanceof com.mojang.brigadier.CommandDispatcher<?> cd) {
                                return (com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>) cd;
                            }
                        } catch (ReflectiveOperationException t) {
                            PlatformHookBitComponent.recordWorldHookDegraded(
                                    "NeoForgeServerAccessor#registerCommands", t);
                            log(Level.WARNING, "[RTP][NeoForge] Reflective Commands#getDispatcher lookup failed: " + t.getMessage());
                        }
                        break;
                    }
                }
            }
        }
        return activeDispatcher;
    }

    @Override
    public void registerCommands(Object rootCommand, String... aliases) {
        if (rootCommand == null) return;
        synchronized (this) {
            pendingCommandRegistrations.add(new CommandRegistrationEntry(rootCommand, aliases));
            if (server != null) {
                try {
                    com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack> dispatcher =
                        resolveRuntimeDispatcher();
                    if (dispatcher != null) {
                        io.github.dailystruggle.rtp.neoforge.commands.NeoForgeCommandRegistrar
                            .register(dispatcher, rootCommand, aliases);
                        for (net.minecraft.server.level.ServerPlayer player : server.getPlayerList().getPlayers()) {
                            server.getCommands().sendCommands(player);
                        }
                    }
                } catch (RuntimeException | LinkageError t) {
                    PlatformHookBitComponent.recordWorldHookDegraded(
                            "NeoForgeServerAccessor#registerCommands", t);
                    log(Level.WARNING, "[RTP][NeoForge] Dynamic runtime command registration failed: " + t.getMessage());
                }
            }
        }
    }

    /**
     * Drains all registered command trees into the active Brigadier dispatcher.
     *
     * @param dispatcher vanilla Brigadier dispatcher supplied by RegisterCommandsEvent
     */
    public void registerToDispatcher(com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack> dispatcher) {
        if (dispatcher == null) return;
        synchronized (this) {
            this.activeDispatcher = dispatcher;
            if (pendingCommandRegistrations.isEmpty()) {
                // Default fallback if no command trees were registered yet: build default /rtp
                io.github.dailystruggle.rtp.neoforge.commands.NeoForgeCommandRegistrar.register(dispatcher);
                return;
            }
            for (CommandRegistrationEntry entry : pendingCommandRegistrations) {
                io.github.dailystruggle.rtp.neoforge.commands.NeoForgeCommandRegistrar
                    .register(dispatcher, entry.root, entry.aliases);
            }
        }
    }
}
