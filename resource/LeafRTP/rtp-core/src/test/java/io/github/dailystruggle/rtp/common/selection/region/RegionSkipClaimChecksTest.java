package io.github.dailystruggle.rtp.common.selection.region;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.github.dailystruggle.rtp.api.group.GroupPlacementRequest;
import io.github.dailystruggle.rtp.api.group.GroupPlacementResult;
import io.github.dailystruggle.rtp.api.group.GroupProfileSpec;
import io.github.dailystruggle.rtp.api.selection.GenerationResult;
import io.github.dailystruggle.rtp.api.world.ChunkReservation;
import io.github.dailystruggle.rtp.api.world.ChunkSet;
import io.github.dailystruggle.rtp.api.world.RTPCoords;
import io.github.dailystruggle.rtp.api.world.RTPWorld;
import io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys;
import io.github.dailystruggle.rtp.common.mock.MockRTPChunk;
import io.github.dailystruggle.rtp.common.mock.MockRTPPlayer;
import io.github.dailystruggle.rtp.common.mock.MockRTPServerAccessor;
import io.github.dailystruggle.rtp.common.mock.MockRTPWorld;
import io.github.dailystruggle.rtp.common.mock.RTPTestSetup;
import io.github.dailystruggle.rtp.common.selection.ActiveSelection;
import io.github.dailystruggle.rtp.common.selection.model.FailTypes;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Circle;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.enums.GenericMemoryShapeParams;
import io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.VerticalAdjustor;
import io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.linear.LinearAdjustor;
import io.github.dailystruggle.rtp.common.tasks.scan.ScanTask;
import java.io.File;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.leaf.yaml.configuration.ConfigParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for per-region {@code skipClaimChecks} configuration and pipeline behavior
 * (REQ-RTP-S-001, REQ-RTP-S-003, REQ-RTP-F-004).
 */
@DisplayName("Per-region skipClaimChecks option")
class RegionSkipClaimChecksTest {

  @TempDir File tempDir;

  private MockRTPServerAccessor accessor;
  private MockRTPWorld world;

  @BeforeEach
  void setUp() {
    accessor = RTPTestSetup.install(tempDir);
    accessor.setLocationGenerator(new LocationGenerator());
    world = new MockRTPWorld("skip_claims_world");
    accessor.addWorld(world);
    GlobalRegionVerifiers.clearGlobalRegionVerifiers();
  }

  @AfterEach
  void tearDown() {
    GlobalRegionVerifiers.clearGlobalRegionVerifiers();
  }

  @SuppressWarnings("unchecked")
  private ConfigParser<RegionKeys> mockRegionParser(Object skipClaimChecksValue) {
    ConfigParser<RegionKeys> parser = mock(ConfigParser.class);
    parser.name = "test_region.yml";
    doReturn(world).when(parser).getConfigValue(eq(RegionKeys.world), any());
    doReturn(new Circle()).when(parser).getConfigValue(eq(RegionKeys.shape), any());
    doReturn(new LinearAdjustor(new ArrayList<>())).when(parser).getConfigValue(eq(RegionKeys.vert), any());
    doReturn(false).when(parser).getConfigValue(eq(RegionKeys.worldBorderOverride), any());
    doReturn(false).when(parser).getConfigValue(eq(RegionKeys.requirePermission), any());
    doReturn(10L).when(parser).getConfigValue(eq(RegionKeys.cacheCap), any());
    doReturn(0L).when(parser).getConfigValue(eq(RegionKeys.backlogCacheCap), any());
    doReturn(0L).when(parser).getConfigValue(eq(RegionKeys.networkReserveSize), any());
    doReturn(3).when(parser).getConfigValue(eq(RegionKeys.activeChunkCap), any());
    doReturn(0.0).when(parser).getConfigValue(eq(RegionKeys.price), any());
    doReturn("auto").when(parser).getConfigValue(eq(RegionKeys.spatialResolution), any());
    doReturn("default").when(parser).getConfigValue(eq(RegionKeys.override), any());
    doReturn(null).when(parser).getConfigValue(eq(RegionKeys.cooldown), any());
    doReturn(null).when(parser).getConfigValue(eq(RegionKeys.delay), any());
    doReturn(skipClaimChecksValue).when(parser).getConfigValue(eq(RegionKeys.skipClaimChecks), any());
    return parser;
  }

  private Region createRegion(String name, RTPWorld<?> targetWorld, VerticalAdjustor<?> vert, boolean skipClaimChecks) {
    Square shape = new Square();
    shape.set(GenericMemoryShapeParams.radius, 100L);
    shape.set(GenericMemoryShapeParams.centerRadius, 0L);
    VerticalAdjustor<?> v = (vert != null) ? vert : new LinearAdjustor(new ArrayList<>());
    RegionSettings settings = new RegionSettings(
        name,
        targetWorld,
        shape,
        v,
        false,
        false,
        10L,
        10L,
        0L,
        5,
        0.0,
        1L,
        "default",
        false,
        null,
        null,
        skipClaimChecks);
    return new Region(name, settings);
  }

  @Test
  @DisplayName("RegionConfigLoader defaults skipClaimChecks to false (fail-closed) and parses true values")
  void testConfigLoaderDefaultsAndParsing() {
    assertFalse(RegionConfigLoader.load(mockRegionParser(null)).skipClaimChecks(),
        "Omitted/null skipClaimChecks must fail closed to false (S-003)");
    assertFalse(RegionConfigLoader.load(mockRegionParser("not-a-bool")).skipClaimChecks(),
        "Malformed skipClaimChecks must fail closed to false (S-003)");
    assertFalse(RegionConfigLoader.load(mockRegionParser(false)).skipClaimChecks());
    assertFalse(RegionConfigLoader.load(mockRegionParser("0")).skipClaimChecks());

    assertTrue(RegionConfigLoader.load(mockRegionParser(true)).skipClaimChecks());
    assertTrue(RegionConfigLoader.load(mockRegionParser("true")).skipClaimChecks());
    assertTrue(RegionConfigLoader.load(mockRegionParser(1)).skipClaimChecks());
  }

  @Test
  @DisplayName("RegionCacheKey preserves existing hash when false and invalidates when true")
  void testRegionCacheKeyInvalidation() {
    Circle shape = new Circle();
    LinearAdjustor vert = new LinearAdjustor(new ArrayList<>());

    assertEquals(
        RegionCacheKey.cacheKey(world, shape, vert),
        RegionCacheKey.cacheKey(world, shape, vert, false),
        "Default skipClaimChecks=false must preserve legacy cacheKey");
    assertEquals(
        RegionCacheKey.cacheKeyLong(world, shape, vert),
        RegionCacheKey.cacheKeyLong(world, shape, vert, false),
        "Default skipClaimChecks=false must preserve legacy cacheKeyLong");

    assertNotEquals(
        RegionCacheKey.cacheKey(world, shape, vert, false),
        RegionCacheKey.cacheKey(world, shape, vert, true),
        "Toggling skipClaimChecks must invalidate persisted MemoryShape cacheKey");
    assertNotEquals(
        RegionCacheKey.cacheKeyLong(world, shape, vert, false),
        RegionCacheKey.cacheKeyLong(world, shape, vert, true),
        "Toggling skipClaimChecks must invalidate DB cacheKeyLong");
  }

  @Test
  @DisplayName("Region and SelectionAPI preserve skipClaimChecks across rebuilds and derived regions")
  void testRegionAndSelectionApiPropagation() {
    Region skipRegion = createRegion("anarchy", world, null, true);
    Region checkedRegion = createRegion("survival", world, null, false);

    assertTrue(skipRegion.skipClaimChecks());
    assertFalse(checkedRegion.skipClaimChecks());
    assertNotEquals(skipRegion, checkedRegion);

    // Region.set(RegionKeys.shape, ...) preserves skipClaimChecks
    skipRegion.set(RegionKeys.shape, new Circle());
    assertTrue(skipRegion.skipClaimChecks(), "Shape update must preserve skipClaimChecks");

    // SelectionAPI.tempRegion and worldRegion propagate skipClaimChecks
    ActiveSelection.get().permRegionLookup.put("anarchy", skipRegion);
    MockRTPWorld otherWorld = new MockRTPWorld("anarchy_alt");
    accessor.addWorld(otherWorld);
    try {
      Region tempInherited = ActiveSelection.get().tempRegion(Collections.emptyMap(), "anarchy");
      assertNotNull(tempInherited);
      assertTrue(tempInherited.skipClaimChecks());

      Region tempOverridden = ActiveSelection.get().tempRegion(
          Map.of(RegionKeys.skipClaimChecks.name(), false), "anarchy");
      assertNotNull(tempOverridden);
      assertFalse(tempOverridden.skipClaimChecks());

      Region worldDerived = ActiveSelection.get().worldRegion("anarchy", otherWorld.name());
      assertNotNull(worldDerived);
      assertTrue(worldDerived.skipClaimChecks());
    } finally {
      ActiveSelection.get().permRegionLookup.remove("anarchy");
    }
  }

  @Test
  @DisplayName("Region.promotionChecks bypasses claim verifiers when skipClaimChecks=true while keeping block safety (S-001)")
  void testPromotionChecksSkipClaimsPreservesBlockSafety() throws Exception {
    AtomicInteger verifierCalls = new AtomicInteger();
    GlobalRegionVerifiers.addGlobalRegionVerifier(coords -> {
      verifierCalls.incrementAndGet();
      return false;
    });

    MockRTPChunk safeChunk = new MockRTPChunk(0, 0, world) {
      @Override public String getBiome(int x, int y, int z) { return "PLAINS"; }
      @Override public boolean isSafe(int x, int y, int z, Set<String> unsafe) { return true; }
    };
    MockRTPChunk unsafeChunk = new MockRTPChunk(0, 0, world) {
      @Override public String getBiome(int x, int y, int z) { return "PLAINS"; }
      @Override public boolean isSafe(int x, int y, int z, Set<String> unsafe) { return false; }
    };
    RTPCoords landing = new RTPCoords(world.name(), 8, 64, 8);

    Region checked = createRegion("promo_checked", world, null, false);
    assertEquals(FailTypes.safetyExternal, checked.promotionChecks(landing, safeChunk).get(5, TimeUnit.SECONDS));
    assertEquals(1, verifierCalls.get());

    verifierCalls.set(0);
    Region skipped = createRegion("promo_skipped", world, null, true);
    assertNull(skipped.promotionChecks(landing, safeChunk).get(5, TimeUnit.SECONDS),
        "skipClaimChecks=true must bypass claim verifier rejection");
    assertEquals(0, verifierCalls.get(), "GlobalRegionVerifiers must not be invoked when skipClaimChecks=true");
    assertEquals(FailTypes.safety, skipped.promotionChecks(landing, unsafeChunk).get(5, TimeUnit.SECONDS),
        "Block safety (S-001) must remain enforced even when skipClaimChecks=true");
  }

  @Test
  @DisplayName("PregenTask skips global claim verifiers when region skipClaimChecks=true")
  void testPregenTaskSkipsClaimsWhenConfigured() throws Exception {
    MockRTPWorld spyWorld = spy(world);
    MockRTPChunk chunk = new MockRTPChunk(0, 0, spyWorld) {
      @Override public boolean isSelfContained() { return true; }
      @Override public boolean isSafe(int x, int y, int z, Set<String> unsafeBlocks) { return true; }
      @Override public boolean isSafe(int x, int y, int z, net.leaf.tags.safety.CompiledUnsafeSet unsafeBlocks) { return true; }
    };
    doReturn(CompletableFuture.completedFuture(chunk)).when(spyWorld).getOrLoadChunk(anyInt(), anyInt(), any());

    VerticalAdjustor<?> mockVert = mock(VerticalAdjustor.class);
    String worldName = world.name();
    when(mockVert.minY()).thenReturn(0);
    when(mockVert.maxY()).thenReturn(256);
    when(mockVert.adjust(any())).thenReturn(new RTPCoords(worldName, 5, 64, 5));

    AtomicInteger verifierCalls = new AtomicInteger();
    GlobalRegionVerifiers.addGlobalRegionVerifier(coords -> {
      verifierCalls.incrementAndGet();
      return false;
    });

    // Control: skipClaimChecks=false rejects
    Region checkedRegion = createRegion("pregen_checked", spyWorld, mockVert, false);
    PregenState checkedState = PregenState.build(checkedRegion, Collections.emptySet());
    checkedState.maxAttempts = 1L;
    CompletableFuture<GenerationResult> checkedResult = new CompletableFuture<>();
    new PregenTask(checkedState, checkedResult, 1L).run();
    assertNull(checkedResult.get(5, TimeUnit.SECONDS).coords());
    assertTrue(verifierCalls.get() > 0);

    // Target: skipClaimChecks=true succeeds without invoking verifier
    verifierCalls.set(0);
    Region skipRegion = createRegion("pregen_skipped", spyWorld, mockVert, true);
    PregenState skipState = PregenState.build(skipRegion, Collections.emptySet());
    skipState.maxAttempts = 1L;
    CompletableFuture<GenerationResult> skipResult = new CompletableFuture<>();
    new PregenTask(skipState, skipResult, 1L).run();
    GenerationResult gen = skipResult.get(5, TimeUnit.SECONDS);
    assertNotNull(gen.coords(), "PregenTask must accept candidate when skipClaimChecks=true");
    assertEquals(0, verifierCalls.get(), "PregenTask must not invoke claim verifiers when skipClaimChecks=true");
  }

  @Test
  @DisplayName("QueueTask skips global claim verifiers when region skipClaimChecks=true")
  void testQueueTaskSkipsClaimsWhenConfigured() throws Exception {
    MockRTPPlayer player = new MockRTPPlayer(
        UUID.randomUUID(), "skip_tester",
        new io.github.dailystruggle.rtp.api.world.RTPLocation(world, 0, 64, 0));
    accessor.addPlayer(player);

    AtomicInteger verifierCalls = new AtomicInteger();
    GlobalRegionVerifiers.addGlobalRegionVerifier(coords -> {
      verifierCalls.incrementAndGet();
      return false;
    });

    Region skipRegion = createRegion("queue_skipped", world, null, true);
    RTPCoords coords = new RTPCoords(world.name(), 48, 64, 48);
    ChunkSet chunkSet = new ChunkSet(
        world, 3, 3, Collections.emptyList(), CompletableFuture.completedFuture(true));
    ChunkReservation reservation = new ChunkReservation(chunkSet, world);
    skipRegion.queueManager.keptLocations.offer(new RTPLocation(coords, 1L, reservation));

    CompletableFuture<GenerationResult> result = new CompletableFuture<>();
    QueueTask task = new QueueTask(skipRegion, player, player, null, result);
    task.start();

    GenerationResult gen = result.get(5, TimeUnit.SECONDS);
    assertNotNull(gen);
    assertEquals(coords, gen.coords(), "QueueTask must accept queued candidate when skipClaimChecks=true");
    assertEquals(0, verifierCalls.get(), "QueueTask must not invoke claim verifiers when skipClaimChecks=true");
    if (gen.reservation() != null) gen.reservation().close();
  }

  @Test
  @DisplayName("ScanTask skips global claim verifiers when region skipClaimChecks=true")
  void testScanTaskSkipsClaimsWhenConfigured() throws Exception {
    AtomicInteger verifierCalls = new AtomicInteger();
    GlobalRegionVerifiers.addGlobalRegionVerifier(coords -> {
      verifierCalls.incrementAndGet();
      return false;
    });

    Region skipRegion = createRegion("scan_skipped", world, null, true);
    Square shape = (Square) skipRegion.getShape();
    long pos = shape.xzToLocation(16, 16);
    assertTrue(pos >= 0);

    ScanTask task = new ScanTask(skipRegion, 0L);
    CompletableFuture<Boolean> fut = task.testPos(
        skipRegion, pos, 16, 16, 0,
        Collections.emptySet(), Collections.singleton("PLAINS"), false, null);

    assertNotNull(fut);
    assertTrue(fut.get(5, TimeUnit.SECONDS), "ScanTask must accept candidate when skipClaimChecks=true");
    assertEquals(0, verifierCalls.get(), "ScanTask must not invoke claim verifiers when skipClaimChecks=true");
  }

  @Test
  @DisplayName("GroupPlacementDispatcher skips per-slot claim verifiers when region skipClaimChecks=true")
  void testGroupPlacementDispatcherSkipsClaimsWhenConfigured() throws Exception {
    GroupPlacementDispatcher dispatcher = new GroupPlacementDispatcher();
    Region mockRegion = mock(Region.class);
    ChunkReservation ticket = mock(ChunkReservation.class);
    GenerationResult genResult = new GenerationResult(
        new RTPCoords(world.name(), 100, 64, 100),
        1,
        null,
        ticket);
    doReturn(world).when(mockRegion).getWorld();
    when(mockRegion.skipClaimChecks()).thenReturn(true);
    when(mockRegion.getLocation(anySet())).thenReturn(CompletableFuture.completedFuture(genResult));
    when(mockRegion.candidateValidator())
        .thenReturn((x, z) -> new RTPLocation(new RTPCoords(world.name(), x, 64, z), 1L));
    ActiveSelection.get().permRegionLookup.put("group_skip_region", mockRegion);

    AtomicInteger verifierCalls = new AtomicInteger();
    GlobalRegionVerifiers.addGlobalRegionVerifier(coords -> {
      verifierCalls.incrementAndGet();
      return false;
    });

    try {
      MockRTPPlayer participant = new MockRTPPlayer(
          UUID.randomUUID(), "group_skip_player",
          new io.github.dailystruggle.rtp.api.world.RTPLocation(world, 0, 64, 0));
      accessor.addPlayer(participant);

      GroupProfileSpec spec = GroupProfileSpec.of("square", 32, 2, 5, 4);
      GroupPlacementRequest request = GroupPlacementRequest.of(
          "group_skip_region",
          spec,
          new ArrayList<>(List.of(participant.uuid())));

      GroupPlacementResult result = dispatcher.place(request).get(5, TimeUnit.SECONDS);
      assertNotNull(result);
      assertTrue(result.isSuccess(), "GroupPlacementDispatcher must succeed when region.skipClaimChecks()=true");
      assertEquals(0, verifierCalls.get(),
          "GroupPlacementDispatcher must not invoke claim verifiers when skipClaimChecks=true");
    } finally {
      ActiveSelection.get().permRegionLookup.remove("group_skip_region");
    }
  }
}
