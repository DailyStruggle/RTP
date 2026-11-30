package io.github.dailystruggle.helpers.flightspeed;

import io.papermc.paper.event.player.PlayerFailMoveEvent;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

/**
 * Standalone Paper and Folia helper plugin providing unclamped flight speed multipliers
 * beyond CraftBukkit's {@code [-1.0f, 1.0f]} ({@code 10x}) cap by writing directly to
 * {@code Abilities#setFlyingSpeed(float)} and flushing {@code ServerPlayer#onUpdateAbilities()}.
 *
 * @governedBy ADR-115
 * @trace REQ-RTP-S-004, REQ-RTP-S-005, REQ-RTP-S-007, REQ-FOLIA-ARCH-001
 */
public final class FlightSpeedHelperPlugin extends JavaPlugin
        implements CommandExecutor, TabCompleter, Listener {

    static final float VANILLA_ABILITIES_FLY_SPEED = 0.05f;
    static final float BUKKIT_MAX_MULTIPLIER = 10.0f;
    static final float MIN_MULTIPLIER = 0.1f;
    static final float DEFAULT_MAX_MULTIPLIER = 100.0f;

    private static final List<String> SPEED_SUGGESTIONS =
            List.of("reset", "1", "2", "5", "10", "15", "20", "30", "50");
    private static final List<String> FLY_SUGGESTIONS = List.of("toggle", "on", "off");
    private static final List<String> CRUISE_SUGGESTIONS =
            List.of("stop", "status", "64", "128", "180", "200", "240", "300");

    static final double MAX_CRUISE_SPEED_BPS = 1000.0d;
    static final double MAX_CRUISE_DURATION_S = 3600.0d;
    static final double MAX_WORLD_COORD = 30_000_000.0d;
    static final double STOP_Z_ARRIVAL_EPSILON = 0.5d;

    private static final class CruiseSession {
        final Player player;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        volatile Object taskHandle;

        CruiseSession(Player player) {
            this.player = player;
        }
    }

    private final Set<UUID> boostedPlayers = ConcurrentHashMap.newKeySet();
    private final Map<UUID, CruiseSession> activeCruises = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        bindCommand("flyspeed");
        bindCommand("fly");
        bindCommand("flycruise");
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("FlightSpeedHelper enabled (max-multiplier=" + resolveMaxMultiplier(getConfig()) + ").");
    }

    @Override
    public void onDisable() {
        for (UUID uuid : new ArrayList<>(activeCruises.keySet())) {
            CruiseSession session = activeCruises.get(uuid);
            if (session != null && session.player != null) {
                session.player.setGravity(true);
            }
            cancelCruiseTask(uuid);
        }
        activeCruises.clear();
        boostedPlayers.clear();
    }

    private void bindCommand(String name) {
        PluginCommand cmd = getCommand(name);
        if (cmd == null) {
            getLogger().log(Level.WARNING, "Command '" + name + "' missing from plugin.yml");
            return;
        }
        cmd.setExecutor(this);
        cmd.setTabCompleter(this);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        FileConfiguration cfg = getConfig();
        if (!sender.hasPermission("flightspeedhelper.use")) {
            sendConfigured(sender, cfg, "messages.no-permission", "&cNo permission.", Map.of());
            return true;
        }

        String cmdName = command.getName().toLowerCase(Locale.ROOT);
        if ("fly".equals(cmdName)) {
            return handleFlyCommand(sender, cfg, label, args);
        }
        if ("flycruise".equals(cmdName)) {
            return handleFlyCruiseCommand(sender, cfg, label, args);
        }
        return handleFlySpeedCommand(sender, cfg, label, args);
    }

    boolean handleFlySpeedCommand(
            CommandSender sender, FileConfiguration cfg, String label, String[] args) {
        if (args.length < 1 || args.length > 2) {
            String usage = "/" + label + " <multiplier|reset> [player]";
            getLogger().log(Level.WARNING, "Invalid /" + label + " invocation by " + sender.getName());
            sendConfigured(sender, cfg, "messages.invalid-command", "&cUsage: %usage%", Map.of("%usage%", usage));
            return true;
        }

        float maxMultiplier = resolveMaxMultiplier(cfg);
        String rawArg = args[0].trim();
        boolean isReset = "reset".equalsIgnoreCase(rawArg) || "default".equalsIgnoreCase(rawArg);
        float multiplier = 1.0f;
        if (!isReset) {
            Float parsed = parseMultiplier(rawArg, maxMultiplier);
            if (parsed == null) {
                getLogger().log(
                        Level.WARNING,
                        "Bad /" + label + " parameter '" + rawArg + "' from " + sender.getName());
                sendConfigured(
                        sender,
                        cfg,
                        "messages.bad-parameter",
                        "&cInvalid parameter '%arg%' (0.1..%max%).",
                        Map.of("%arg%", rawArg, "%max%", formatFloat(maxMultiplier)));
                return true;
            }
            multiplier = parsed;
        }

        Player target = resolveTarget(sender, cfg, args.length == 2 ? args[1] : null);
        if (target == null) {
            return true;
        }

        final float targetMultiplier = multiplier;
        final boolean resetMode = isReset;
        runOnEntity(
                target,
                () -> {
                    boolean ok =
                            applyFlightMultiplier(
                                    target, targetMultiplier, boostedPlayers, getLogger());
                    if (resetMode) {
                        sendConfigured(
                                sender,
                                cfg,
                                "messages.speed-reset",
                                "&aReset flight speed for %player%.",
                                Map.of("%player%", target.getName()));
                    } else if (ok) {
                        float rawAbilitiesSpeed = VANILLA_ABILITIES_FLY_SPEED * targetMultiplier;
                        sendConfigured(
                                sender,
                                cfg,
                                "messages.speed-set",
                                "&aSet flight speed for %player% to %multiplier%x.",
                                Map.of(
                                        "%player%", target.getName(),
                                        "%multiplier%", formatFloat(targetMultiplier),
                                        "%raw%", formatFloat(rawAbilitiesSpeed)));
                    } else {
                        sendConfigured(
                                sender,
                                cfg,
                                "messages.unclamped-unsupported",
                                "&cUnclamped flight unsupported; clamped to 10.0x.",
                                Map.of("%player%", target.getName()));
                    }
                });
        return true;
    }

    boolean handleFlyCommand(
            CommandSender sender, FileConfiguration cfg, String label, String[] args) {
        if (args.length > 2) {
            String usage = "/" + label + " [on|off|toggle] [player]";
            getLogger().log(Level.WARNING, "Invalid /" + label + " invocation by " + sender.getName());
            sendConfigured(sender, cfg, "messages.invalid-command", "&cUsage: %usage%", Map.of("%usage%", usage));
            return true;
        }

        Boolean explicitState = null;
        String targetArg = null;
        if (args.length >= 1) {
            String first = args[0].trim().toLowerCase(Locale.ROOT);
            switch (first) {
                case "on", "true", "enable" -> explicitState = Boolean.TRUE;
                case "off", "false", "disable" -> explicitState = Boolean.FALSE;
                case "toggle" -> explicitState = null;
                default -> {
                    if (args.length == 1) {
                        targetArg = args[0];
                    } else {
                        getLogger().log(
                                Level.WARNING,
                                "Bad /" + label + " state '" + args[0] + "' from " + sender.getName());
                        sendConfigured(
                                sender,
                                cfg,
                                "messages.invalid-command",
                                "&cUsage: %usage%",
                                Map.of("%usage%", "/" + label + " [on|off|toggle] [player]"));
                        return true;
                    }
                }
            }
        }
        if (args.length == 2) {
            targetArg = args[1];
        }

        Player target = resolveTarget(sender, cfg, targetArg);
        if (target == null) {
            return true;
        }

        final Boolean desired = explicitState;
        runOnEntity(
                target,
                () -> {
                    boolean next = desired != null ? desired : !target.getAllowFlight();
                    target.setAllowFlight(next);
                    if (!next && target.isFlying()) {
                        target.setFlying(false);
                    }
                    sendConfigured(
                            sender,
                            cfg,
                            next ? "messages.fly-enabled" : "messages.fly-disabled",
                            next ? "&aEnabled flight for %player%." : "&eDisabled flight for %player%.",
                            Map.of("%player%", target.getName()));
                });
        return true;
    }

    boolean handleFlyCruiseCommand(
            CommandSender sender, FileConfiguration cfg, String label, String[] args) {
        if (args.length < 1 || args.length > 5) {
            String usage = "/" + label + " <speed_bps|stop|status> [duration_s] [targetY] [player|@a] [stopZ]";
            getLogger().log(Level.WARNING, "Invalid /" + label + " invocation by " + sender.getName());
            sendConfigured(sender, cfg, "messages.invalid-command", "&cUsage: %usage%", Map.of("%usage%", usage));
            return true;
        }

        String rawMode = args[0].trim();
        if ("status".equalsIgnoreCase(rawMode)) {
            sender.sendMessage(ChatColor.AQUA + "Active velocity cruises: " + activeCruises.size());
            return true;
        }
        if ("stop".equalsIgnoreCase(rawMode) || "off".equalsIgnoreCase(rawMode) || "0".equals(rawMode)) {
            String targetSpec = args.length >= 2 ? args[1] : null;
            List<Player> targets = resolveTargets(sender, cfg, targetSpec);
            if (targets == null) {
                return true;
            }
            for (Player target : targets) {
                stopCruise(target);
            }
            sender.sendMessage(ChatColor.GREEN + "Stopped velocity cruise for " + targets.size() + " player(s).");
            return true;
        }

        Double speedBps = parseFiniteBounded(rawMode, 1.0d, MAX_CRUISE_SPEED_BPS);
        if (speedBps == null) {
            String usage = "/" + label + " <speed_bps|stop|status> [duration_s] [targetY] [player|@a] [stopZ]";
            sendConfigured(sender, cfg, "messages.invalid-command", "&cUsage: %usage%", Map.of("%usage%", usage));
            return true;
        }
        double durationS = 45.0d;
        if (args.length >= 2) {
            Double parsedDur = parseFiniteBounded(args[1].trim(), 1.0d, MAX_CRUISE_DURATION_S);
            if (parsedDur == null) {
                sender.sendMessage(ChatColor.RED + "Invalid duration: " + args[1]);
                return true;
            }
            durationS = parsedDur;
        }
        Double targetY = null;
        if (args.length >= 3 && !"-".equals(args[2].trim())) {
            Double parsedY = parseFiniteBounded(args[2].trim(), -64.0d, 1024.0d);
            if (parsedY == null) {
                sender.sendMessage(ChatColor.RED + "Invalid targetY: " + args[2]);
                return true;
            }
            targetY = parsedY;
        }
        String targetSpec = args.length >= 4 ? args[3] : null;
        Double stopZ = null;
        if (args.length >= 5 && !"-".equals(args[4].trim())) {
            Double parsedStopZ = parseFiniteBounded(args[4].trim(), -MAX_WORLD_COORD, MAX_WORLD_COORD);
            if (parsedStopZ == null) {
                sender.sendMessage(ChatColor.RED + "Invalid stopZ: " + args[4]);
                return true;
            }
            stopZ = parsedStopZ;
        }
        List<Player> targets = resolveTargets(sender, cfg, targetSpec);
        if (targets == null) {
            return true;
        }
        long durationNanos = Math.max(1_000_000L, Math.round(durationS * 1_000_000_000.0d));
        for (Player target : targets) {
            startCruise(target, speedBps, durationNanos, targetY, stopZ);
        }
        String stopSuffix = stopZ != null ? String.format(Locale.ROOT, " stopZ=%.1f", stopZ) : "";
        sender.sendMessage(
                ChatColor.GREEN
                        + String.format(
                                Locale.ROOT,
                                "Started velocity cruise at %.1f b/s (%.2f b/tick) for max %.1fs%s on %d player(s).",
                                speedBps,
                                speedBps / 20.0d,
                                durationS,
                                stopSuffix,
                                targets.size()));
        return true;
    }

    private List<Player> resolveTargets(
            CommandSender sender, FileConfiguration cfg, String targetSpec) {
        if ("@a".equalsIgnoreCase(targetSpec) || "*".equals(targetSpec)) {
            if (!sender.hasPermission("flightspeedhelper.others")) {
                sendConfigured(sender, cfg, "messages.no-permission", "&cNo permission.", Map.of());
                return null;
            }
            return new ArrayList<>(Bukkit.getOnlinePlayers());
        }
        Player single = resolveTarget(sender, cfg, targetSpec);
        if (single == null) {
            return null;
        }
        return List.of(single);
    }

    static Double parseFiniteBounded(String raw, double min, double max) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        final double val;
        try {
            val = Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
        if (!Double.isFinite(val) || val < min || val > max) {
            return null;
        }
        return val;
    }

    static Vector computeCruiseVelocity(double speedBps, double currentY, double targetY) {
        return computeCruiseVelocity(speedBps, currentY, targetY, 0.0d, null);
    }

    static Vector computeCruiseVelocity(
            double speedBps, double currentY, double targetY, double currentZ, Double stopZ) {
        double vz = speedBps / 20.0d;
        if (stopZ != null) {
            double remZ = stopZ - currentZ;
            if (remZ <= STOP_Z_ARRIVAL_EPSILON) {
                return null;
            }
            if (remZ < vz * 1.5d) {
                vz = Math.max(0.25d, Math.min(vz, remZ * 0.5d));
            }
        }
        double dy = targetY - currentY;
        double vy = Math.max(-1.5d, Math.min(1.5d, dy * 0.25d));
        return new Vector(0.0d, vy, vz);
    }

    private void startCruise(
            Player target, double speedBps, long durationNanos, Double explicitTargetY, Double stopZ) {
        UUID uuid = target.getUniqueId();
        cancelCruiseTask(uuid);
        boostedPlayers.add(uuid);
        CruiseSession session = new CruiseSession(target);
        activeCruises.put(uuid, session);
        long deadlineNanos = System.nanoTime() + durationNanos;
        double[] targetYRef = new double[] {explicitTargetY != null ? explicitTargetY : Double.NaN};

        Runnable tickStep =
                () -> {
                    if (session.cancelled.get()) {
                        cancelHandle(session.taskHandle, uuid);
                        return;
                    }
                    if (!target.isOnline()) {
                        target.setGravity(true);
                        cancelSession(uuid, session);
                        return;
                    }
                    if (System.nanoTime() >= deadlineNanos) {
                        stopCruiseOnEntityThread(target, session);
                        return;
                    }
                    if (!target.getAllowFlight()) {
                        target.setAllowFlight(true);
                    }
                    if (!target.isFlying()) {
                        target.setFlying(true);
                    }
                    target.setGravity(false);
                    Location loc = target.getLocation();
                    if (Double.isNaN(targetYRef[0])) {
                        targetYRef[0] = loc.getY();
                    }
                    Vector velocity =
                            computeCruiseVelocity(speedBps, loc.getY(), targetYRef[0], loc.getZ(), stopZ);
                    if (velocity == null) {
                        stopCruiseOnEntityThread(target, session);
                        return;
                    }
                    target.setVelocity(velocity);
                };

        Object handle =
                scheduleEntityRepeating(
                        target,
                        tickStep,
                        () -> {
                            target.setGravity(true);
                            session.cancelled.set(true);
                            activeCruises.remove(uuid, session);
                        });
        if (handle != null) {
            session.taskHandle = handle;
            if (session.cancelled.get()) {
                cancelHandle(handle, uuid);
            }
        } else {
            session.cancelled.set(true);
            activeCruises.remove(uuid, session);
        }
    }

    private void stopCruise(Player target) {
        UUID uuid = target.getUniqueId();
        cancelCruiseTask(uuid);
        runOnEntity(target, () -> stopCruiseOnEntityThread(target, null));
    }

    private void stopCruiseOnEntityThread(Player target, CruiseSession expectedSession) {
        UUID uuid = target.getUniqueId();
        if (expectedSession != null) {
            if (!expectedSession.cancelled.compareAndSet(false, true)) {
                return;
            }
            activeCruises.remove(uuid, expectedSession);
            cancelHandle(expectedSession.taskHandle, uuid);
        } else {
            cancelCruiseTask(uuid);
        }
        if (target.isOnline()) {
            target.setVelocity(new Vector(0.0d, 0.0d, 0.0d));
        }
        target.setGravity(true);
    }

    private void cancelCruiseTask(UUID uuid) {
        CruiseSession session = activeCruises.remove(uuid);
        if (session == null) {
            return;
        }
        session.cancelled.set(true);
        cancelHandle(session.taskHandle, uuid);
    }

    private void cancelSession(UUID uuid, CruiseSession session) {
        session.cancelled.set(true);
        activeCruises.remove(uuid, session);
        cancelHandle(session.taskHandle, uuid);
    }

    static Method resolvePublicMethod(Class<?> type, String methodName) {
        for (Class<?> cur = type; cur != null; cur = cur.getSuperclass()) {
            if (Modifier.isPublic(cur.getModifiers())) {
                try {
                    return cur.getMethod(methodName);
                } catch (NoSuchMethodException ignored) {
                    // Continue searching interfaces and superclasses.
                }
            }
            Method fromIface = resolvePublicInterfaceMethod(cur.getInterfaces(), methodName);
            if (fromIface != null) {
                return fromIface;
            }
        }
        return null;
    }

    private static Method resolvePublicInterfaceMethod(Class<?>[] interfaces, String methodName) {
        for (Class<?> iface : interfaces) {
            if (Modifier.isPublic(iface.getModifiers())) {
                try {
                    return iface.getMethod(methodName);
                } catch (NoSuchMethodException ignored) {
                    // Check super-interfaces.
                }
            }
            Method nested = resolvePublicInterfaceMethod(iface.getInterfaces(), methodName);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    private void cancelHandle(Object handle, UUID uuid) {
        if (handle == null) {
            return;
        }
        try {
            Method cancel = resolvePublicMethod(handle.getClass(), "cancel");
            if (cancel == null) {
                cancel = handle.getClass().getMethod("cancel");
                cancel.setAccessible(true);
            }
            cancel.invoke(handle);
        } catch (ReflectiveOperationException e) {
            getLogger().log(Level.WARNING, "Failed to cancel cruise task for " + uuid, e);
        }
    }

    private Object scheduleEntityRepeating(Player target, Runnable tickAction, Runnable retired) {
        Consumer<Object> consumer = ignoredTask -> tickAction.run();
        try {
            Object scheduler = Player.class.getMethod("getScheduler").invoke(target);
            Method runAtFixedRate =
                    scheduler
                            .getClass()
                            .getMethod(
                                    "runAtFixedRate",
                                    org.bukkit.plugin.Plugin.class,
                                    Consumer.class,
                                    Runnable.class,
                                    long.class,
                                    long.class);
            Object scheduled = runAtFixedRate.invoke(scheduler, this, consumer, retired, 1L, 1L);
            if (scheduled == null) {
                getLogger().log(
                        Level.WARNING,
                        "Failed to schedule velocity cruise for retired player " + target.getName());
            }
            return scheduled;
        } catch (ReflectiveOperationException e) {
            getLogger().log(
                    Level.WARNING,
                    "EntityScheduler#runAtFixedRate unavailable; falling back to BukkitScheduler for "
                            + target.getName(),
                    e);
            return Bukkit.getScheduler().runTaskTimer(this, tickAction, 1L, 1L);
        }
    }

    private Player resolveTarget(CommandSender sender, FileConfiguration cfg, String targetName) {
        if (targetName == null || targetName.isBlank()) {
            if (sender instanceof Player player) {
                return player;
            }
            sendConfigured(sender, cfg, "messages.player-only", "&cSpecify a player.", Map.of());
            return null;
        }
        if (!(sender instanceof Player self && self.getName().equalsIgnoreCase(targetName))
                && !sender.hasPermission("flightspeedhelper.others")) {
            sendConfigured(sender, cfg, "messages.no-permission", "&cNo permission.", Map.of());
            return null;
        }
        Player found = Bukkit.getPlayerExact(targetName);
        if (found == null) {
            sendConfigured(
                    sender,
                    cfg,
                    "messages.player-not-found",
                    "&cPlayer not found: %player%",
                    Map.of("%player%", targetName));
            return null;
        }
        return found;
    }

    /**
     * Executes work on the entity's owning thread (`Rule F-001` Folia-compatible).
     */
    private void runOnEntity(Player target, Runnable action) {
        try {
            if (Bukkit.isOwnedByCurrentRegion(target)) {
                action.run();
                return;
            }
        } catch (NoSuchMethodError ignored) {
            if (Bukkit.isPrimaryThread()) {
                action.run();
                return;
            }
        }
        Consumer<Object> taskConsumer = ignoredTask -> action.run();
        try {
            Object scheduler = Player.class.getMethod("getScheduler").invoke(target);
            Method runMethod =
                    scheduler.getClass()
                            .getMethod(
                                    "run",
                                    org.bukkit.plugin.Plugin.class,
                                    Consumer.class,
                                    Runnable.class);
            Object scheduled = runMethod.invoke(scheduler, this, taskConsumer, null);
            if (scheduled == null) {
                getLogger().log(
                        Level.WARNING,
                        "Failed to schedule flight speed update for retired player " + target.getName());
            }
        } catch (ReflectiveOperationException e) {
            getLogger().log(
                    Level.WARNING,
                    "EntityScheduler unavailable; falling back to main-thread scheduler for " + target.getName(),
                    e);
            Bukkit.getScheduler().runTask(this, action);
        }
    }

    static Float parseMultiplier(String rawArg, float maxMultiplier) {
        if (rawArg == null || rawArg.isBlank()) {
            return null;
        }
        String cleaned = rawArg.trim();
        if (cleaned.endsWith("x") || cleaned.endsWith("X")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        final float value;
        try {
            value = Float.parseFloat(cleaned);
        } catch (NumberFormatException e) {
            return null;
        }
        if (!Float.isFinite(value) || value < MIN_MULTIPLIER || value > maxMultiplier) {
            return null;
        }
        return value;
    }

    static float resolveMaxMultiplier(FileConfiguration cfg) {
        if (cfg == null) {
            return DEFAULT_MAX_MULTIPLIER;
        }
        double configured = cfg.getDouble("max-multiplier", DEFAULT_MAX_MULTIPLIER);
        if (!Double.isFinite(configured) || configured < 1.0d) {
            return DEFAULT_MAX_MULTIPLIER;
        }
        return (float) configured;
    }

    /**
     * Applies {@code multiplier} (where {@code 1.0f} equals vanilla creative {@code 0.05f}
     * {@code Abilities.flyingSpeed}). Multipliers up to {@code 10.0f} use standard Bukkit
     * {@link Player#setFlySpeed(float)}; higher multipliers write directly to the underlying
     * NMS {@code Abilities} instance and synchronize abilities packets to the client.
     *
     * @return {@code true} if the requested multiplier was applied, or {@code false} if an
     *     unclamped reflection write failed and fell back to {@code 10.0x}.
     */
    static boolean applyFlightMultiplier(
            Player player, float multiplier, Set<UUID> boostedSet, Logger logger) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(boostedSet, "boostedSet");
        Objects.requireNonNull(logger, "logger");

        if (!player.getAllowFlight()) {
            player.setAllowFlight(true);
        }

        if (multiplier <= BUKKIT_MAX_MULTIPLIER) {
            // CraftPlayer divides the Bukkit flySpeed [-1, 1] by 2 to obtain Abilities.flyingSpeed:
            // multiplier=1.0 -> bukkitSpeed=0.1 -> Abilities.flyingSpeed=0.05.
            float bukkitSpeed = Math.min(1.0f, Math.max(0.0f, multiplier * 0.1f));
            player.setFlySpeed(bukkitSpeed);
            if (multiplier > 1.0f) {
                boostedSet.add(player.getUniqueId());
            } else {
                boostedSet.remove(player.getUniqueId());
            }
            return true;
        }

        float abilitiesSpeed = VANILLA_ABILITIES_FLY_SPEED * multiplier;
        if (applyUnclampedNmsAbilitiesSpeed(player, abilitiesSpeed, logger)) {
            boostedSet.add(player.getUniqueId());
            return true;
        }

        player.setFlySpeed(1.0f);
        boostedSet.add(player.getUniqueId());
        return false;
    }

    static boolean applyUnclampedNmsAbilitiesSpeed(
            Object craftPlayerOrHandle, float abilitiesSpeed, Logger logger) {
        try {
            Object serverPlayer = resolveServerPlayerHandle(craftPlayerOrHandle);
            Object abilities = invokeNoArg(serverPlayer, "getAbilities");
            if (!writeFlyingSpeed(abilities, abilitiesSpeed)) {
                logger.log(
                        Level.WARNING,
                        "Could not locate setFlyingSpeed(float) or flyingSpeed field on "
                                + abilities.getClass().getName());
                return false;
            }
            Method updateMethod = findNoArgMethod(serverPlayer.getClass(), "onUpdateAbilities");
            if (updateMethod == null) {
                logger.log(
                        Level.WARNING,
                        "Could not locate onUpdateAbilities() on " + serverPlayer.getClass().getName());
                return false;
            }
            updateMethod.invoke(serverPlayer);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            logger.log(Level.WARNING, "Failed to apply unclamped NMS flyingSpeed=" + abilitiesSpeed, e);
            return false;
        }
    }

    private static Object resolveServerPlayerHandle(Object candidate)
            throws ReflectiveOperationException {
        Method getHandle = findNoArgMethod(candidate.getClass(), "getHandle");
        if (getHandle != null) {
            return getHandle.invoke(candidate);
        }
        return candidate;
    }

    private static Object invokeNoArg(Object receiver, String methodName)
            throws ReflectiveOperationException {
        Method method = findNoArgMethod(receiver.getClass(), methodName);
        if (method == null) {
            throw new NoSuchMethodException(receiver.getClass().getName() + "#" + methodName + "()");
        }
        return method.invoke(receiver);
    }

    private static boolean writeFlyingSpeed(Object abilities, float abilitiesSpeed)
            throws ReflectiveOperationException {
        Method setter = findSingleFloatMethod(abilities.getClass(), "setFlyingSpeed");
        if (setter != null) {
            setter.invoke(abilities, abilitiesSpeed);
            return true;
        }
        Field field = findFloatField(abilities.getClass(), "flyingSpeed");
        if (field != null) {
            field.setAccessible(true);
            field.setFloat(abilities, abilitiesSpeed);
            return true;
        }
        return false;
    }

    private static Method findNoArgMethod(Class<?> type, String name) {
        try {
            return type.getMethod(name);
        } catch (NoSuchMethodException ignored) {
            // Fall through to declared-method superclass walk for non-public members.
        }
        for (Class<?> cur = type; cur != null; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // Continue walking superclass hierarchy.
            }
        }
        return null;
    }

    private static Method findSingleFloatMethod(Class<?> type, String name) {
        try {
            return type.getMethod(name, float.class);
        } catch (NoSuchMethodException ignored) {
            // Fall through to declared-method superclass walk for non-public members.
        }
        for (Class<?> cur = type; cur != null; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name, float.class);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // Continue walking superclass hierarchy.
            }
        }
        return null;
    }

    private static Field findFloatField(Class<?> type, String name) {
        for (Class<?> cur = type; cur != null; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                if (f.getType() == float.class) {
                    return f;
                }
            } catch (NoSuchFieldException ignored) {
                // Continue walking superclass hierarchy.
            }
        }
        return null;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerFailMove(PlayerFailMoveEvent event) {
        PlayerFailMoveEvent.FailReason reason = event.getFailReason();
        if (reason != PlayerFailMoveEvent.FailReason.MOVED_TOO_QUICKLY
                && reason != PlayerFailMoveEvent.FailReason.MOVED_WRONGLY) {
            return;
        }
        if (!getConfig().getBoolean("suppress-moved-too-quickly", true)) {
            return;
        }
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        boolean cruising = activeCruises.containsKey(uuid);
        if (cruising
                || (reason == PlayerFailMoveEvent.FailReason.MOVED_TOO_QUICKLY
                        && boostedPlayers.contains(uuid)
                        && (player.isFlying() || player.getAllowFlight()))) {
            event.setAllowed(true);
            event.setLogWarning(false);
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        if (activeCruises.containsKey(uuid)) {
            player.setGravity(true);
        }
        cancelCruiseTask(uuid);
        boostedPlayers.remove(uuid);
    }

    @Override
    public List<String> onTabComplete(
            CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("flightspeedhelper.use")) {
            return Collections.emptyList();
        }
        String cmdName = command.getName().toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            List<String> base =
                    "fly".equals(cmdName)
                            ? FLY_SUGGESTIONS
                            : ("flycruise".equals(cmdName) ? CRUISE_SUGGESTIONS : SPEED_SUGGESTIONS);
            return filterPrefix(base, args[0]);
        }
        if (args.length == 2 && sender.hasPermission("flightspeedhelper.others")) {
            List<String> names = new ArrayList<>();
            for (Player online : Bukkit.getOnlinePlayers()) {
                names.add(online.getName());
            }
            return filterPrefix(names, args[1]);
        }
        return Collections.emptyList();
    }

    private static List<String> filterPrefix(List<String> candidates, String prefix) {
        String lower = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        for (String candidate : candidates) {
            if (candidate.toLowerCase(Locale.ROOT).startsWith(lower)) {
                matches.add(candidate);
            }
        }
        return matches;
    }

    static String formatMessage(String template, Map<String, String> placeholders) {
        String resolved = template == null ? "" : template;
        for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            resolved = resolved.replace(entry.getKey(), entry.getValue());
        }
        return ChatColor.translateAlternateColorCodes('&', resolved);
    }

    private static void sendConfigured(
            CommandSender sender,
            FileConfiguration cfg,
            String path,
            String fallback,
            Map<String, String> placeholders) {
        String template = cfg != null ? cfg.getString(path, fallback) : fallback;
        String formatted = formatMessage(template, placeholders);
        if (!formatted.isEmpty()) {
            sender.sendMessage(formatted);
        }
    }

    private static String formatFloat(float value) {
        if (Math.abs(value - Math.round(value)) < 1e-4f) {
            return String.format(Locale.ROOT, "%.1f", value);
        }
        return String.format(Locale.ROOT, "%.2f", value);
    }

    Set<UUID> boostedPlayersForTest() {
        return boostedPlayers;
    }
}
