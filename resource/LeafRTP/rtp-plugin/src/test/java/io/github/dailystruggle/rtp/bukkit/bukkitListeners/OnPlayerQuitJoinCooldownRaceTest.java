package io.github.dailystruggle.rtp.bukkit.bukkitListeners;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import io.github.dailystruggle.rtp.api.scheduling.RTPScheduler;
import io.github.dailystruggle.rtp.api.scheduling.TrackedRTPTask;
import io.github.dailystruggle.rtp.api.server.RTPServerAccessor;
import io.github.dailystruggle.rtp.common.RTP;
import io.github.dailystruggle.rtp.common.mock.RTPTestSetup;
import io.github.dailystruggle.rtp.common.playerData.FileBinStore;
import io.github.dailystruggle.rtp.common.playerData.PureDataRTPCommandSender;
import io.github.dailystruggle.rtp.common.playerData.TeleportData;
import io.github.dailystruggle.rtp.common.playerData.TeleportSessions;
import io.github.dailystruggle.rtp.common.runtime.RTPRuntime;
import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Queue;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression tests for async quit-save / join-load cooldown races in {@link OnPlayerQuit} and
 * {@link OnPlayerJoin}.
 */
@DisplayName("OnPlayerQuit / OnPlayerJoin async FileBinStore cooldown race safety")
class OnPlayerQuitJoinCooldownRaceTest {

  @TempDir File tempDir;

  private Queue<Runnable> asyncQueue;
  private RTPScheduler queuedScheduler;
  private FileBinStore binStore;
  private OnPlayerQuit quitListener;
  private OnPlayerJoin joinListener;
  private TeleportSessions previousSessions;
  private RTPServerAccessor previousServerAccessor;
  private RTPScheduler previousScheduler;
  private RTP previousRtpInstance;
  private FileBinStore previousBinStore;

  @BeforeEach
  void setUp() {
    previousRtpInstance = RTP.getInstance();
    previousBinStore = previousRtpInstance != null ? previousRtpInstance.fileBinStore : null;
    previousSessions = TeleportSessions.current();
    previousServerAccessor = RTPRuntime.serverAccessor();
    previousScheduler = RTPRuntime.scheduler();

    RTPTestSetup.install(tempDir);
    asyncQueue = new ArrayDeque<>();
    RTPScheduler delegate = RTPRuntime.scheduler();
    queuedScheduler = spy(delegate);
    doAnswer(
            inv -> {
              Runnable r = inv.getArgument(0);
              asyncQueue.add(r);
              return mock(TrackedRTPTask.class);
            })
        .when(queuedScheduler)
        .runTaskAsynchronously(any(Runnable.class));
    RTPRuntime.setScheduler(queuedScheduler);

    binStore = new FileBinStore(new File(tempDir, "bins"), 60_000L, 120_000L);
    RTP.getInstance().fileBinStore = binStore;
    quitListener = new OnPlayerQuit();
    joinListener = new OnPlayerJoin();
  }

  @AfterEach
  void tearDown() throws Exception {
    if (RTP.getInstance() != null) {
      RTP.getInstance().fileBinStore = previousBinStore;
    }
    RTPTestSetup.cleanUp();
    if (previousRtpInstance == null) {
      Field instanceField = RTP.class.getDeclaredField("instance");
      instanceField.setAccessible(true);
      instanceField.set(null, null);
      TeleportSessions.install(previousSessions);
    }
    RTPRuntime.setServerAccessor(previousServerAccessor);
    RTPRuntime.setScheduler(previousScheduler);
  }

  private static TeleportData completedTeleport(UUID uuid, String regionName, long timeMs) {
    TeleportData data = new TeleportData();
    data.sender = new PureDataRTPCommandSender(uuid, "RacePlayer", 60_000L, 0L, Collections.emptySet());
    data.targetRegionName = regionName;
    data.time = timeMs;
    data.completed = true;
    return data;
  }

  private static PlayerQuitEvent quitEvent(UUID uuid) {
    Player player = mock(Player.class);
    when(player.getUniqueId()).thenReturn(uuid);
    PlayerQuitEvent event = mock(PlayerQuitEvent.class);
    when(event.getPlayer()).thenReturn(player);
    return event;
  }

  private static PlayerJoinEvent joinEvent(UUID uuid) {
    Player player = mock(Player.class);
    when(player.getUniqueId()).thenReturn(uuid);
    when(player.hasPermission("rtp.personalqueue")).thenReturn(false);
    PlayerJoinEvent event = mock(PlayerJoinEvent.class);
    when(event.getPlayer()).thenReturn(player);
    return event;
  }

  @Test
  @DisplayName("reconnecting before async quit save lands preserves cooldown and late save does not evict live state")
  void relogBeforeAsyncSaveLands_preservesCooldown() {
    UUID uuid = UUID.randomUUID();
    long t1 = System.currentTimeMillis();
    TeleportData data = completedTeleport(uuid, "default", t1);
    TeleportSessions.current().latestTeleportData.put(uuid, data);
    RTP.setLastRegionTeleportTime(uuid, "default", t1);

    // 1. Player quits; async FileBinStore.save is queued but has not run yet.
    quitListener.onPlayerQuit(quitEvent(uuid));
    assertEquals(1, asyncQueue.size(), "quit should schedule an async FileBinStore save");
    Runnable pendingQuitSave = asyncQueue.poll();

    // 2. Player immediately reconnects before pendingQuitSave executes.
    joinListener.onPlayerJoin(joinEvent(uuid));
    while (!asyncQueue.isEmpty()) {
      asyncQueue.poll().run();
    }

    TeleportData restored = TeleportSessions.current().latestTeleportData.get(uuid);
    assertNotNull(restored, "reconnecting before async save lands must not drop latestTeleportData");
    assertEquals(t1, restored.time);
    assertEquals(
        t1,
        RTP.getLastRegionTeleportTime(uuid, "default"),
        "reconnecting before async save lands must not reset region cooldown");

    // 3. Deferred quit save finally runs while the player is back online.
    pendingQuitSave.run();

    assertNotNull(
        TeleportSessions.current().latestTeleportData.get(uuid),
        "late quit save completion must not evict the reconnected player's live TeleportData");
    assertEquals(
        t1,
        RTP.getLastRegionTeleportTime(uuid, "default"),
        "late quit save completion must not wipe the reconnected player's region cooldown");
  }

  @Test
  @DisplayName("async join load losing putIfAbsent to a newer teleport must not overwrite region cooldown")
  void joinLoadLosingPutIfAbsent_doesNotOverwriteNewerRegionTimestamp() {
    UUID uuid = UUID.randomUUID();
    long staleTime = System.currentTimeMillis() - 10_000L;
    long freshTime = System.currentTimeMillis();

    TeleportData staleOnDisk = completedTeleport(uuid, "default", staleTime);
    TeleportData freshInFlight = completedTeleport(uuid, "default", freshTime);

    FileBinStore racingStore =
        new FileBinStore(new File(tempDir, "bins-race"), 60_000L, 120_000L) {
          @Override
          public TeleportData load(UUID id) {
            TeleportData fromDisk = super.load(id);
            // Simulate player completing a new teleport while disk load is in flight.
            TeleportSessions.current().latestTeleportData.put(id, freshInFlight);
            RTP.setLastRegionTeleportTime(id, "default", freshTime);
            return fromDisk;
          }
        };
    racingStore.save(staleOnDisk);
    RTP.getInstance().fileBinStore = racingStore;

    joinListener.onPlayerJoin(joinEvent(uuid));
    assertEquals(1, asyncQueue.size(), "join should schedule async load when cache is cold");
    asyncQueue.poll().run();

    assertSame(
        freshInFlight,
        TeleportSessions.current().latestTeleportData.get(uuid),
        "newer TeleportData must win putIfAbsent");
    assertEquals(
        freshTime,
        RTP.getLastRegionTeleportTime(uuid, "default"),
        "stale disk record that lost putIfAbsent must not overwrite fresh region cooldown");
  }

  @Test
  @DisplayName("normal offline cycle: quit save completes, then later rejoin restores cooldown from disk")
  void quitSaveThenRejoin_restoresFromDisk() {
    UUID uuid = UUID.randomUUID();
    long t1 = System.currentTimeMillis();
    TeleportData data = completedTeleport(uuid, "nether_region", t1);
    TeleportSessions.current().latestTeleportData.put(uuid, data);
    RTP.setLastRegionTeleportTime(uuid, "nether_region", t1);

    quitListener.onPlayerQuit(quitEvent(uuid));
    while (!asyncQueue.isEmpty()) {
      asyncQueue.poll().run();
    }

    joinListener.onPlayerJoin(joinEvent(uuid));
    while (!asyncQueue.isEmpty()) {
      asyncQueue.poll().run();
    }

    TeleportData restored = TeleportSessions.current().latestTeleportData.get(uuid);
    assertNotNull(restored);
    assertEquals(t1, restored.time);
    assertEquals(t1, RTP.getLastRegionTeleportTime(uuid, "nether_region"));
  }

  @Test
  @DisplayName("rapid relog with newer teleport and out-of-order async saves preserves newest cooldown")
  void rapidRelogOutOfOrderAsyncSaves_preservesNewestCooldown() {
    UUID uuid = UUID.randomUUID();
    long t1 = System.currentTimeMillis() - 5_000L;
    long t2 = System.currentTimeMillis();

    // Session 1: teleport at t1, quit (save1 queued)
    TeleportData data1 = completedTeleport(uuid, "default", t1);
    TeleportSessions.current().latestTeleportData.put(uuid, data1);
    RTP.setLastRegionTeleportTime(uuid, "default", t1);
    quitListener.onPlayerQuit(quitEvent(uuid));
    Runnable save1 = asyncQueue.poll();
    assertNotNull(save1);

    // Session 2: rejoin before save1 runs, teleport at t2, quit (save2 queued)
    joinListener.onPlayerJoin(joinEvent(uuid));
    while (!asyncQueue.isEmpty()) {
      asyncQueue.poll().run();
    }
    TeleportData data2 = completedTeleport(uuid, "default", t2);
    TeleportSessions.current().latestTeleportData.put(uuid, data2);
    RTP.setLastRegionTeleportTime(uuid, "default", t2);
    quitListener.onPlayerQuit(quitEvent(uuid));
    Runnable save2 = asyncQueue.poll();
    assertNotNull(save2);

    // Out-of-order async completion: newer save2 flushes BEFORE older save1!
    save2.run();
    save1.run();

    // Session 3: rejoin from disk must see t2, not stale t1
    joinListener.onPlayerJoin(joinEvent(uuid));
    while (!asyncQueue.isEmpty()) {
      asyncQueue.poll().run();
    }

    TeleportData restored = TeleportSessions.current().latestTeleportData.get(uuid);
    assertNotNull(restored);
    assertEquals(t2, restored.time, "newer timestamp must win over out-of-order stale save");
    assertEquals(t2, RTP.getLastRegionTeleportTime(uuid, "default"));
  }

  @Test
  @DisplayName("async scheduling failure during quit clears pending save and does not throw")
  void asyncSchedulingFailure_clearsPendingSaveWithoutThrowing() {
    UUID uuid = UUID.randomUUID();
    long t1 = System.currentTimeMillis();
    TeleportData data = completedTeleport(uuid, "default", t1);
    TeleportSessions.current().latestTeleportData.put(uuid, data);
    RTP.setLastRegionTeleportTime(uuid, "default", t1);

    doThrow(new IllegalStateException("scheduler shutting down"))
        .when(queuedScheduler)
        .runTaskAsynchronously(any(Runnable.class));

    quitListener.onPlayerQuit(quitEvent(uuid));

    assertNull(
        binStore.getPendingSave(uuid),
        "failed async scheduling must clear staged pending save to avoid leaking heap");
  }
}
