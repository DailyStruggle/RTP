package io.github.dailystruggle.rtp.bukkit.bukkitListeners;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.github.dailystruggle.rtp.api.entity.RTPCommandSender;
import io.github.dailystruggle.rtp.api.entity.RTPPlayer;
import io.github.dailystruggle.rtp.api.selection.GenerationContext;
import io.github.dailystruggle.rtp.api.selection.GenerationResult;
import io.github.dailystruggle.rtp.api.selection.ILocationGenerator;
import io.github.dailystruggle.rtp.api.world.ChunkReservation;
import io.github.dailystruggle.rtp.api.world.RTPCoords;
import java.util.Set;
import io.github.dailystruggle.rtp.common.mock.MockRTPPlayer;
import io.github.dailystruggle.rtp.common.mock.MockRTPServerAccessor;
import io.github.dailystruggle.rtp.common.mock.MockRTPWorld;
import io.github.dailystruggle.rtp.common.mock.RTPTestSetup;
import io.github.dailystruggle.rtp.common.playerData.TeleportData;
import io.github.dailystruggle.rtp.common.selection.region.RTPLocation;
import io.github.dailystruggle.rtp.common.selection.region.Region;
import io.github.dailystruggle.rtp.common.selection.region.RegionSettings;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.enums.GenericMemoryShapeParams;
import io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.linear.LinearAdjustor;
import java.io.File;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("REQ-RTP-S-005 / REQ-RTP-S-002 OnEventTeleports async respawn location chain")
class OnEventTeleportsRespawnAsyncTest {
  @TempDir File tempDir;
  private MockRTPServerAccessor accessor;
  private Region region;
  private UUID playerId;

  @BeforeEach
  void setUp() {
    accessor = RTPTestSetup.install(tempDir);
    MockRTPWorld world = new MockRTPWorld("respawn_world");
    accessor.addWorld(world);
    playerId = UUID.randomUUID();
    accessor.addPlayer(
        new MockRTPPlayer(
            playerId,
            "RespawnTester",
            new io.github.dailystruggle.rtp.api.world.RTPLocation(world, 0, 64, 0)));

    Square square = new Square();
    square.set(GenericMemoryShapeParams.radius, 100L);
    square.set(GenericMemoryShapeParams.centerRadius, 0L);
    RegionSettings settings =
        new RegionSettings(
            "respawn_region",
            world,
            square,
            new LinearAdjustor(new ArrayList<>()),
            false,
            false,
            10L,
            1000L,
            0L,
            5,
            0.0,
            1L,
            "",
            false);
    region = new Region("respawn_region", settings);
  }

  @AfterEach
  void tearDown() {
    RTPTestSetup.cleanUp();
  }

  @Test
  @Timeout(value = 5, unit = TimeUnit.SECONDS)
  @DisplayName("REQ-RTP-S-005: returns without blocking when generator future is still pending")
  void attemptRespawnLocation_doesNotBlockCallingThread() {
    CompletableFuture<GenerationResult> pendingGen = new CompletableFuture<>();
    accessor.setLocationGenerator(
        new StubGenerator() {
          @Override
          public CompletableFuture<GenerationResult> getLocation(
              Object r, GenerationContext context) {
            return pendingGen;
          }
        });

    TeleportData data = new TeleportData();
    CompletableFuture<RTPLocation> respawnFuture = new CompletableFuture<>();

    OnEventTeleports.attemptRespawnLocation(region, playerId, data, respawnFuture, 0);
    assertFalse(respawnFuture.isDone(), "caller must return immediately while generator is pending");

    RTPCoords coords = new RTPCoords("respawn_world", 120, 70, -48);
    pendingGen.complete(new GenerationResult(coords, 2L, null));

    assertTrue(respawnFuture.isDone());
    RTPLocation resolved = respawnFuture.join();
    assertNotNull(resolved);
    assertEquals(coords, resolved.coords());
    assertEquals(coords, data.selectedCoords);
    assertEquals(2L, data.attempts);
  }

  @Test
  @Timeout(value = 5, unit = TimeUnit.SECONDS)
  @DisplayName("REQ-RTP-S-004: retries asynchronously on null or failed results and bounds retries")
  void attemptRespawnLocation_retriesAsyncAndCompletesNullOnExhaustion() {
    AtomicInteger calls = new AtomicInteger();
    RTPCoords successCoords = new RTPCoords("respawn_world", 32, 68, 64);
    accessor.setLocationGenerator(
        new StubGenerator() {
          @Override
          public CompletableFuture<GenerationResult> getLocation(
              Object r, GenerationContext context) {
            int n = calls.incrementAndGet();
            if (n == 1) return CompletableFuture.completedFuture(null);
            if (n == 2) return CompletableFuture.failedFuture(new RuntimeException("transient failure"));
            return CompletableFuture.completedFuture(new GenerationResult(successCoords, 3L, null));
          }
        });

    TeleportData data = new TeleportData();
    CompletableFuture<RTPLocation> respawnFuture = new CompletableFuture<>();
    OnEventTeleports.attemptRespawnLocation(region, playerId, data, respawnFuture, 0);

    assertTrue(respawnFuture.isDone());
    assertEquals(3, calls.get());
    assertEquals(successCoords, respawnFuture.join().coords());

    // Exhaustion completes with null and logs WARNING.
    calls.set(0);
    accessor.logMessages.clear();
    accessor.setLocationGenerator(
        new StubGenerator() {
          @Override
          public CompletableFuture<GenerationResult> getLocation(
              Object r, GenerationContext context) {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(null);
          }
        });
    CompletableFuture<RTPLocation> exhausted = new CompletableFuture<>();
    OnEventTeleports.attemptRespawnLocation(region, playerId, new TeleportData(), exhausted, 0);

    assertTrue(exhausted.isDone());
    assertNull(exhausted.join());
    assertEquals(OnEventTeleports.MAX_RESPAWN_GENERATION_ATTEMPTS, calls.get());
    assertTrue(
        accessor.logMessages.stream().anyMatch(m -> m.contains("failed to generate respawn location")),
        "expected exhaustion warning log: " + accessor.logMessages);
  }

  @Test
  @Timeout(value = 5, unit = TimeUnit.SECONDS)
  @DisplayName("REQ-RTP-S-002: closes reservation if respawn future already completed or coords null")
  void attemptRespawnLocation_closesUnconsumedReservation() {
    CompletableFuture<GenerationResult> pendingGen = new CompletableFuture<>();
    accessor.setLocationGenerator(
        new StubGenerator() {
          @Override
          public CompletableFuture<GenerationResult> getLocation(
              Object r, GenerationContext context) {
            return pendingGen;
          }
        });

    CompletableFuture<RTPLocation> cancelled = new CompletableFuture<>();
    OnEventTeleports.attemptRespawnLocation(region, playerId, new TeleportData(), cancelled, 0);
    cancelled.cancel(false);

    ChunkReservation reservation = mock(ChunkReservation.class);
    pendingGen.complete(
        new GenerationResult(new RTPCoords("respawn_world", 10, 64, 10), 1L, null, reservation));
    verify(reservation).close();

    // Null coords also closes the attached reservation and completes null.
    ChunkReservation nullCoordsReservation = mock(ChunkReservation.class);
    accessor.setLocationGenerator(
        new StubGenerator() {
          @Override
          public CompletableFuture<GenerationResult> getLocation(
              Object r, GenerationContext context) {
            return CompletableFuture.completedFuture(
                new GenerationResult(null, 1L, null, nullCoordsReservation));
          }
        });
    CompletableFuture<RTPLocation> nullCoordsFuture = new CompletableFuture<>();
    OnEventTeleports.attemptRespawnLocation(region, playerId, new TeleportData(), nullCoordsFuture, 0);
    assertTrue(nullCoordsFuture.isDone());
    assertNull(nullCoordsFuture.join());
    verify(nullCoordsReservation).close();
  }

  private abstract static class StubGenerator implements ILocationGenerator {
    @Override
    public CompletableFuture<GenerationResult> generateLocation(
        Object region, GenerationContext context) {
      return getLocation(region, context);
    }

    @Override
    public CompletableFuture<GenerationResult> getLocation(
        Object region, RTPCommandSender sender, RTPPlayer player, Set<String> biomeNames) {
      return getLocation(region, new GenerationContext(sender, player, biomeNames));
    }

    @Override
    public CompletableFuture<GenerationResult> getLocation(
        Object region, Set<String> biomeNames) {
      return getLocation(region, new GenerationContext(null, null, biomeNames));
    }
  }
}
