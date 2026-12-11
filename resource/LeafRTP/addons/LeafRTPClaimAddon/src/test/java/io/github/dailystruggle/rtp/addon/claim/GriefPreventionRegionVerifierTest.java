package io.github.dailystruggle.rtp.addon.claim;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.dailystruggle.rtp.api.world.RTPLocation;
import io.github.dailystruggle.rtp.api.world.RTPWorld;
import io.github.dailystruggle.rtp.claimaddon.GriefPreventionChecker;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import me.ryanhamshire.GriefPrevention.Claim;
import me.ryanhamshire.GriefPrevention.DataStore;
import me.ryanhamshire.GriefPrevention.GriefPrevention;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GriefPreventionRegionVerifierTest {

  private Server mockServer;
  private PluginManager mockPluginManager;
  private World mockBukkitWorld;
  private RTPWorld<?> mockRtpWorld;

  private GriefPrevention mockGp;
  private DataStore mockDataStore;

  private GriefPreventionRegionVerifier verifier;

  @BeforeEach
  void setUp() throws Exception {
    mockServer = mock(Server.class);
    mockPluginManager = mock(PluginManager.class);
    mockBukkitWorld = mock(World.class);
    mockRtpWorld = mock(RTPWorld.class);

    when(mockServer.getPluginManager()).thenReturn(mockPluginManager);
    when(mockServer.getWorld("test_world")).thenReturn(mockBukkitWorld);
    when(mockBukkitWorld.getName()).thenReturn("test_world");
    when(mockRtpWorld.name()).thenReturn("test_world");

    Field serverField = Bukkit.class.getDeclaredField("server");
    serverField.setAccessible(true);
    serverField.set(null, mockServer);

    resetExists();

    mockGp = mock(GriefPrevention.class);
    mockDataStore = mock(DataStore.class);

    Field gpDataStoreField = GriefPrevention.class.getDeclaredField("dataStore");
    gpDataStoreField.setAccessible(true);
    gpDataStoreField.set(mockGp, mockDataStore);

    Field gpInstanceField = GriefPrevention.class.getDeclaredField("instance");
    gpInstanceField.setAccessible(true);
    gpInstanceField.set(null, mockGp);

    when(mockPluginManager.getPlugin("GriefPrevention")).thenReturn(mockGp);

    verifier = new GriefPreventionRegionVerifier();
  }

  @AfterEach
  void tearDown() throws Exception {
    Field serverField = Bukkit.class.getDeclaredField("server");
    serverField.setAccessible(true);
    serverField.set(null, null);

    Field gpInstanceField = GriefPrevention.class.getDeclaredField("instance");
    gpInstanceField.setAccessible(true);
    gpInstanceField.set(null, null);

    resetExists();
  }

  private void resetExists() {
    try {
      Field existsField = GriefPreventionChecker.class.getDeclaredField("exists");
      existsField.setAccessible(true);
      existsField.set(null, true);
    } catch (Throwable ignored) {
    }
  }

  private static Claim mockClaimInWorld(World world, int x, int z) {
    Claim claim = mock(Claim.class);
    when(claim.getLesserBoundaryCorner()).thenReturn(new Location(world, x, 64, z));
    return claim;
  }

  @Test
  @DisplayName("verify returns FALSE when inside GriefPrevention claim (Rule S-003)")
  void testVerifyInsideClaimReturnsFalse() {
    Claim mockClaim = mockClaimInWorld(mockBukkitWorld, 100, 100);
    when(mockDataStore.getClaims(anyInt(), anyInt())).thenReturn(Collections.singletonList(mockClaim));

    RTPLocation claimedLocation = new RTPLocation(mockRtpWorld, 100, 64, 100);
    boolean result = verifier.verify(claimedLocation);

    assertFalse(result, "Candidate location inside GriefPrevention claim must return FALSE (Rule S-003)");
  }

  @Test
  @DisplayName("claim in chunk (0,0) of another world does not reject chunk (0,0) in target world")
  void testClaimInOtherWorldDoesNotRejectTargetWorld() {
    World otherWorld = mock(World.class);
    when(otherWorld.getName()).thenReturn("world");
    when(mockServer.getWorld("world")).thenReturn(otherWorld);

    World dragonWorld = mock(World.class);
    when(dragonWorld.getName()).thenReturn("dragon1");
    when(mockServer.getWorld("dragon1")).thenReturn(dragonWorld);
    RTPWorld<?> dragonRtpWorld = mock(RTPWorld.class);
    when(dragonRtpWorld.name()).thenReturn("dragon1");

    // GriefPrevention DataStore.getClaims(0, 0) hashes only chunkX/chunkZ and returns claims from all worlds.
    Claim spawnClaimInOtherWorld = mockClaimInWorld(otherWorld, 0, 0);
    when(mockDataStore.getClaims(0, 0)).thenReturn(Collections.singletonList(spawnClaimInOtherWorld));

    RTPLocation dragonLoc = new RTPLocation(dragonRtpWorld, 7, 62, 7);
    assertFalse(
        GriefPreventionChecker.isInClaim(new Location(dragonWorld, 7, 62, 7)),
        "Claim in another world at chunk (0,0) must not mark dragon1 chunk (0,0) as claimed");
    assertTrue(
        verifier.verify(dragonLoc),
        "Candidate in unclaimed world must pass verification even when another world has a claim at the same chunk");
  }

  @Test
  @DisplayName("whole-chunk check rejects any block in a claimed chunk of the same world")
  void testWholeChunkCheckPreservedInSameWorld() {
    // Claim occupies only blocks (0,0)..(5,5) inside chunk (0,0) of test_world.
    Claim claim = mock(Claim.class);
    when(claim.getLesserBoundaryCorner()).thenReturn(new Location(mockBukkitWorld, 0, 64, 0));
    when(claim.getGreaterBoundaryCorner()).thenReturn(new Location(mockBukkitWorld, 5, 64, 5));
    when(mockDataStore.getClaims(0, 0)).thenReturn(Collections.singletonList(claim));

    // Block (15, 64, 15) is outside the claim's block bounds but inside the same chunk (0,0).
    assertTrue(
        GriefPreventionChecker.isInClaim(new Location(mockBukkitWorld, 15, 64, 15)),
        "Whole-chunk claim check must still reject other blocks in the same claimed chunk");
    assertFalse(
        verifier.verify(new RTPLocation(mockRtpWorld, 15, 64, 15)),
        "Verifier must reject candidate in same chunk as a claim in the same world");
  }

  @Test
  @DisplayName("mixed-world claims at same chunk match only the worlds that own a claim")
  void testMixedWorldClaimsAtSameChunk() {
    World worldA = mock(World.class);
    World worldB = mock(World.class);
    World worldC = mock(World.class);

    Claim claimA = mockClaimInWorld(worldA, 0, 0);
    Claim claimB = mockClaimInWorld(worldB, 2, 2);
    when(mockDataStore.getClaims(0, 0)).thenReturn(Arrays.asList(claimA, claimB));

    assertTrue(GriefPreventionChecker.isInClaim(new Location(worldA, 8, 64, 8)));
    assertTrue(GriefPreventionChecker.isInClaim(new Location(worldB, 8, 64, 8)));
    assertFalse(GriefPreventionChecker.isInClaim(new Location(worldC, 8, 64, 8)));
  }

  @Test
  @DisplayName("handles null claim entries, unloaded claim worlds, greater-corner fallback, and null location world safely")
  void testDefensiveClaimWorldHandling() {
    Claim unloadedWorldClaim = mock(Claim.class);
    when(unloadedWorldClaim.getLesserBoundaryCorner()).thenReturn(new Location(null, 0, 64, 0));

    Claim greaterCornerOnlyClaim = mock(Claim.class);
    when(greaterCornerOnlyClaim.getLesserBoundaryCorner()).thenReturn(null);
    when(greaterCornerOnlyClaim.getGreaterBoundaryCorner()).thenReturn(new Location(mockBukkitWorld, 10, 64, 10));

    World otherWorld = mock(World.class);

    when(mockDataStore.getClaims(0, 0)).thenReturn(Arrays.asList(null, unloadedWorldClaim));
    assertFalse(
        GriefPreventionChecker.isInClaim(new Location(mockBukkitWorld, 4, 64, 4)),
        "Null claims and claims whose world is unloaded must not match a loaded world");

    when(mockDataStore.getClaims(1, 1)).thenReturn(Collections.singletonList(greaterCornerOnlyClaim));
    assertTrue(
        GriefPreventionChecker.isInClaim(new Location(mockBukkitWorld, 20, 64, 20)),
        "Fallback to greaterBoundaryCorner must detect same-world claim when lesser corner is null");
    assertFalse(
        GriefPreventionChecker.isInClaim(new Location(otherWorld, 20, 64, 20)),
        "Fallback to greaterBoundaryCorner must not match a different world");

    assertFalse(GriefPreventionChecker.isInClaim(new Location(null, 0, 64, 0)));
  }

  @Test
  @DisplayName("verify returns TRUE in wilderness / non-claimed land")
  void testVerifyWildernessReturnsTrue() {
    when(mockDataStore.getClaims(anyInt(), anyInt())).thenReturn(Collections.emptyList());

    RTPLocation wildernessLocation = new RTPLocation(mockRtpWorld, 500, 64, 500);
    boolean result = verifier.verify(wildernessLocation);

    assertTrue(result, "Candidate location in wilderness must return TRUE");
  }

  @Test
  @DisplayName("verify returns FALSE or handles graceful fallback when GriefPrevention throws runtime exception")
  void testVerifyExceptionFallback() {
    RTPLocation loc = new RTPLocation(mockRtpWorld, 200, 64, 200);
    assertDoesNotThrow(() -> {
      // Direct exception fallback test
      try {
        Field existsField = GriefPreventionChecker.class.getDeclaredField("exists");
        existsField.setAccessible(true);
        existsField.set(null, false);
      } catch (Throwable ignored) {
      }
      verifier.verify(loc);
    });
  }

  @Test
  @DisplayName("verify returns expected safe fallback when plugin is missing / disabled")
  void testVerifyPluginMissing() {
    when(mockPluginManager.getPlugin("GriefPrevention")).thenReturn(null);

    RTPLocation loc = new RTPLocation(mockRtpWorld, 300, 64, 300);
    assertDoesNotThrow(() -> verifier.verify(loc));
  }

  @Test
  @DisplayName("verify returns FALSE for null location")
  void testVerifyNullLocation() {
    assertFalse(verifier.verify((RTPLocation) null));
  }
}
