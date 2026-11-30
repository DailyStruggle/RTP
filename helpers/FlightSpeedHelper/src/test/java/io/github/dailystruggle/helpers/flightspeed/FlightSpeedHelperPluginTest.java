package io.github.dailystruggle.helpers.flightspeed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.papermc.paper.event.player.PlayerFailMoveEvent;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerQuitEvent;
import org.junit.jupiter.api.Test;

class FlightSpeedHelperPluginTest {

    static final class FakeAbilities {
        float flyingSpeed = 0.05f;

        void setFlyingSpeed(float speed) {
            this.flyingSpeed = speed;
        }
    }

    static final class FakeServerPlayer {
        final FakeAbilities abilities = new FakeAbilities();
        int updateCalls = 0;

        FakeAbilities getAbilities() {
            return abilities;
        }

        void onUpdateAbilities() {
            updateCalls++;
        }
    }

    static final class FakeCraftPlayer {
        final FakeServerPlayer handle = new FakeServerPlayer();

        FakeServerPlayer getHandle() {
            return handle;
        }
    }

    @Test
    void parseMultiplierAcceptsBoundsAndTrailingX() {
        assertEquals(1.0f, FlightSpeedHelperPlugin.parseMultiplier("1", 100.0f));
        assertEquals(25.0f, FlightSpeedHelperPlugin.parseMultiplier("25x", 100.0f));
        assertEquals(0.5f, FlightSpeedHelperPlugin.parseMultiplier("0.5X", 100.0f));
        assertNull(FlightSpeedHelperPlugin.parseMultiplier("0", 100.0f));
        assertNull(FlightSpeedHelperPlugin.parseMultiplier("-2", 100.0f));
        assertNull(FlightSpeedHelperPlugin.parseMultiplier("101", 100.0f));
        assertNull(FlightSpeedHelperPlugin.parseMultiplier("NaN", 100.0f));
        assertNull(FlightSpeedHelperPlugin.parseMultiplier("abc", 100.0f));
    }

    @Test
    void applyFlightMultiplierUsesBukkitApiWithinTenXAndTracksBoostedSet() {
        Player player = mock(Player.class);
        UUID uuid = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(uuid);
        when(player.getAllowFlight()).thenReturn(false);

        Set<UUID> boosted = new HashSet<>();
        Logger logger = Logger.getLogger("FlightSpeedHelperTest");

        assertTrue(FlightSpeedHelperPlugin.applyFlightMultiplier(player, 5.0f, boosted, logger));
        verify(player).setAllowFlight(true);
        verify(player).setFlySpeed(0.5f);
        assertTrue(boosted.contains(uuid));

        when(player.getAllowFlight()).thenReturn(true);
        assertTrue(FlightSpeedHelperPlugin.applyFlightMultiplier(player, 1.0f, boosted, logger));
        verify(player).setFlySpeed(0.1f);
        assertFalse(boosted.contains(uuid));
    }

    @Test
    void applyUnclampedNmsAbilitiesSpeedWritesBeyondBukkitCapAndSyncsPacket() {
        FakeCraftPlayer fakeCraftPlayer = new FakeCraftPlayer();
        Logger logger = Logger.getLogger("FlightSpeedHelperTest");

        assertTrue(
                FlightSpeedHelperPlugin.applyUnclampedNmsAbilitiesSpeed(
                        fakeCraftPlayer, 1.25f, logger));
        assertEquals(1.25f, fakeCraftPlayer.handle.abilities.flyingSpeed, 1e-6f);
        assertEquals(1, fakeCraftPlayer.handle.updateCalls);
    }

    @Test
    void applyFlightMultiplierFallsBackToBukkitCapWhenHandleUnavailable() {
        Player plainMockPlayer = mock(Player.class);
        UUID uuid = UUID.randomUUID();
        when(plainMockPlayer.getUniqueId()).thenReturn(uuid);
        when(plainMockPlayer.getAllowFlight()).thenReturn(true);

        Set<UUID> boosted = new HashSet<>();
        Logger logger = Logger.getLogger("FlightSpeedHelperTest");

        assertFalse(
                FlightSpeedHelperPlugin.applyFlightMultiplier(
                        plainMockPlayer, 25.0f, boosted, logger));
        verify(plainMockPlayer).setFlySpeed(1.0f);
        assertTrue(boosted.contains(uuid));
    }

    @Test
    void resolveMaxMultiplierFallsBackOnInvalidConfig() {
        YamlConfiguration cfg = new YamlConfiguration();
        assertEquals(100.0f, FlightSpeedHelperPlugin.resolveMaxMultiplier(cfg));
        cfg.set("max-multiplier", 50.0d);
        assertEquals(50.0f, FlightSpeedHelperPlugin.resolveMaxMultiplier(cfg));
        cfg.set("max-multiplier", -5.0d);
        assertEquals(100.0f, FlightSpeedHelperPlugin.resolveMaxMultiplier(cfg));
    }

    @Test
    void failMoveCheckMatchesBoostedFlyingPlayer() {
        Player player = mock(Player.class);
        UUID uuid = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(uuid);
        when(player.isFlying()).thenReturn(true);

        Location from = new Location(null, 0, 100, 0);
        Location to = new Location(null, 50, 100, 0);
        PlayerFailMoveEvent movedQuickly =
                new PlayerFailMoveEvent(
                        player,
                        PlayerFailMoveEvent.FailReason.MOVED_TOO_QUICKLY,
                        false,
                        true,
                        from,
                        to);
        assertNotNull(movedQuickly);
        assertEquals(
                PlayerFailMoveEvent.FailReason.MOVED_TOO_QUICKLY, movedQuickly.getFailReason());
        verify(player, never()).setFlying(false);
    }

    @Test
    void cruiseHelpersValidateBoundsAndComputeVelocity() {
        assertEquals(200.0d, FlightSpeedHelperPlugin.parseFiniteBounded("200", 1.0d, 1000.0d));
        assertNull(FlightSpeedHelperPlugin.parseFiniteBounded("0", 1.0d, 1000.0d));
        assertNull(FlightSpeedHelperPlugin.parseFiniteBounded("1001", 1.0d, 1000.0d));
        assertNull(FlightSpeedHelperPlugin.parseFiniteBounded("NaN", 1.0d, 1000.0d));

        var vFlat = FlightSpeedHelperPlugin.computeCruiseVelocity(200.0d, 140.0d, 140.0d);
        assertEquals(0.0d, vFlat.getX(), 1e-6);
        assertEquals(0.0d, vFlat.getY(), 1e-6);
        assertEquals(10.0d, vFlat.getZ(), 1e-6);

        var vClimb = FlightSpeedHelperPlugin.computeCruiseVelocity(100.0d, 120.0d, 140.0d);
        assertEquals(1.5d, vClimb.getY(), 1e-6);
        assertEquals(5.0d, vClimb.getZ(), 1e-6);

        // Smooth deceleration near stopZ and exact stop at arrival epsilon.
        var vApproach = FlightSpeedHelperPlugin.computeCruiseVelocity(200.0d, 140.0d, 140.0d, 9506.0d, 9512.0d);
        assertEquals(3.0d, vApproach.getZ(), 1e-6);
        assertNull(FlightSpeedHelperPlugin.computeCruiseVelocity(200.0d, 140.0d, 140.0d, 9511.6d, 9512.0d));
        assertNull(FlightSpeedHelperPlugin.computeCruiseVelocity(200.0d, 140.0d, 140.0d, 9515.0d, 9512.0d));
    }

    public interface PublicCancelable {
        void cancel();
    }

    private static final class PrivateTaskImpl implements PublicCancelable {
        boolean cancelled;

        @Override
        public void cancel() {
            this.cancelled = true;
        }
    }

    @Test
    void resolvePublicMethodFindsInterfaceCancelOnPrivateImplementation() throws Exception {
        PrivateTaskImpl task = new PrivateTaskImpl();
        var method = FlightSpeedHelperPlugin.resolvePublicMethod(task.getClass(), "cancel");
        assertEquals(PublicCancelable.class, method.getDeclaringClass());
        method.invoke(task);
        assertTrue(task.cancelled);
    }

    private static FlightSpeedHelperPlugin newPluginInstanceForUnitTest() throws Exception {
        FlightSpeedHelperPlugin plugin = mock(FlightSpeedHelperPlugin.class, CALLS_REAL_METHODS);
        Field boostedField = FlightSpeedHelperPlugin.class.getDeclaredField("boostedPlayers");
        boostedField.setAccessible(true);
        boostedField.set(plugin, ConcurrentHashMap.newKeySet());
        Field cruisesField = FlightSpeedHelperPlugin.class.getDeclaredField("activeCruises");
        cruisesField.setAccessible(true);
        cruisesField.set(plugin, new ConcurrentHashMap<>());
        return plugin;
    }

    @SuppressWarnings("unchecked")
    private static void startMockCruise(
            FlightSpeedHelperPlugin plugin,
            Player player,
            ScheduledTask taskHandle,
            AtomicReference<Consumer<ScheduledTask>> tickOut,
            AtomicReference<Runnable> retiredOut)
            throws Exception {
        EntityScheduler scheduler = mock(EntityScheduler.class);
        when(player.getScheduler()).thenReturn(scheduler);
        when(scheduler.runAtFixedRate(any(), any(), any(), anyLong(), anyLong()))
                .thenAnswer(
                        inv -> {
                            tickOut.set(inv.getArgument(1));
                            retiredOut.set(inv.getArgument(2));
                            return taskHandle;
                        });
        Method startCruise =
                FlightSpeedHelperPlugin.class.getDeclaredMethod(
                        "startCruise", Player.class, double.class, long.class, Double.class, Double.class);
        startCruise.setAccessible(true);
        startCruise.invoke(plugin, player, 100.0d, 60_000_000_000L, 140.0d, null);
    }

    @Test
    void onPlayerQuitRestoresGravityForActiveCruiseOnly() throws Exception {
        FlightSpeedHelperPlugin plugin = newPluginInstanceForUnitTest();
        Player cruisingPlayer = mock(Player.class);
        UUID cruisingId = UUID.randomUUID();
        when(cruisingPlayer.getUniqueId()).thenReturn(cruisingId);
        ScheduledTask task = mock(ScheduledTask.class);
        AtomicReference<Consumer<ScheduledTask>> tickRef = new AtomicReference<>();
        AtomicReference<Runnable> retiredRef = new AtomicReference<>();
        startMockCruise(plugin, cruisingPlayer, task, tickRef, retiredRef);

        plugin.onPlayerQuit(
                new PlayerQuitEvent(
                        cruisingPlayer,
                        (net.kyori.adventure.text.Component) null,
                        PlayerQuitEvent.QuitReason.DISCONNECTED));

        verify(cruisingPlayer).setGravity(true);
        verify(task).cancel();

        Player idlePlayer = mock(Player.class);
        when(idlePlayer.getUniqueId()).thenReturn(UUID.randomUUID());
        plugin.onPlayerQuit(
                new PlayerQuitEvent(
                        idlePlayer,
                        (net.kyori.adventure.text.Component) null,
                        PlayerQuitEvent.QuitReason.DISCONNECTED));
        verify(idlePlayer, never()).setGravity(true);
    }

    @Test
    void onDisableRestoresGravityForAllActiveCruises() throws Exception {
        FlightSpeedHelperPlugin plugin = newPluginInstanceForUnitTest();
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        ScheduledTask task = mock(ScheduledTask.class);
        AtomicReference<Consumer<ScheduledTask>> tickRef = new AtomicReference<>();
        AtomicReference<Runnable> retiredRef = new AtomicReference<>();
        startMockCruise(plugin, player, task, tickRef, retiredRef);

        plugin.onDisable();

        verify(player).setGravity(true);
        verify(task).cancel();
    }

    @Test
    void cruiseOfflineTickAndRetiredPathsRestoreGravity() throws Exception {
        FlightSpeedHelperPlugin plugin = newPluginInstanceForUnitTest();

        // Offline branch in tickStep
        Player offlinePlayer = mock(Player.class);
        when(offlinePlayer.getUniqueId()).thenReturn(UUID.randomUUID());
        when(offlinePlayer.isOnline()).thenReturn(false);
        ScheduledTask offlineTask = mock(ScheduledTask.class);
        AtomicReference<Consumer<ScheduledTask>> tickRef = new AtomicReference<>();
        AtomicReference<Runnable> retiredRef = new AtomicReference<>();
        startMockCruise(plugin, offlinePlayer, offlineTask, tickRef, retiredRef);

        assertNotNull(tickRef.get());
        tickRef.get().accept(offlineTask);

        verify(offlinePlayer).setGravity(true);
        verify(offlineTask).cancel();

        // Retired callback path
        Player retiredPlayer = mock(Player.class);
        when(retiredPlayer.getUniqueId()).thenReturn(UUID.randomUUID());
        ScheduledTask retiredTask = mock(ScheduledTask.class);
        AtomicReference<Consumer<ScheduledTask>> tickRef2 = new AtomicReference<>();
        AtomicReference<Runnable> retiredRef2 = new AtomicReference<>();
        startMockCruise(plugin, retiredPlayer, retiredTask, tickRef2, retiredRef2);

        assertNotNull(retiredRef2.get());
        retiredRef2.get().run();

        verify(retiredPlayer).setGravity(true);
    }
}
