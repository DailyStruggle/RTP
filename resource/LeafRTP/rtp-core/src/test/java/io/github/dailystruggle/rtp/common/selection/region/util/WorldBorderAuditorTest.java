package io.github.dailystruggle.rtp.common.selection.region.util;

import io.github.dailystruggle.rtp.api.world.RTPWorld;
import io.github.dailystruggle.rtp.common.mock.MockRTPServerAccessor;
import io.github.dailystruggle.rtp.common.runtime.RTPRuntime;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.enums.GenericMemoryShapeParams;
import io.github.dailystruggle.rtp.common.selection.worldborder.WorldBorder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("WorldBorderAuditor Tests")
class WorldBorderAuditorTest {

  @BeforeAll
  static void setupServer() {
    MockRTPServerAccessor accessor =
        new MockRTPServerAccessor(new java.io.File("target/test-data"));
    RTPRuntime.setServerAccessor(accessor);
    io.github.dailystruggle.rtp.api.RTPAPI.serverAccessor = accessor;
  }

  @Test
  void testInscribeBlockRadiusToChunks() {
    // 1000 blocks radius: (1000 - 15) / 16 = 985 / 16 = 61.5625 -> 61 chunks
    long chunks = WorldBorderAuditor.inscribeBlockRadiusToChunks(1000.0);
    assertEquals(61L, chunks);
    // At chunk 61: max block is 61 * 16 + 15 = 976 + 15 = 991 <= 1000.
    // If it were chunk 62: max block would be 62 * 16 + 15 = 1007 > 1000.

    // 4096 blocks radius: (4096 - 15) / 16 = 4081 / 16 = 255 chunks
    assertEquals(255L, WorldBorderAuditor.inscribeBlockRadiusToChunks(4096.0));

    // Under 16 blocks:
    assertEquals(0L, WorldBorderAuditor.inscribeBlockRadiusToChunks(15.0));
  }

  @Test
  void testWorldBorderCheckPassesWhenInside() {
    MockRTPServerAccessor accessor =
        new MockRTPServerAccessor(new java.io.File("target/test-data"));
    RTPRuntime.setServerAccessor(accessor);
    io.github.dailystruggle.rtp.api.RTPAPI.serverAccessor = accessor;

    Square regionSquare = new Square();
    regionSquare.set(GenericMemoryShapeParams.radius, 100L); // 100 chunks
    regionSquare.set(GenericMemoryShapeParams.centerX, 0L);
    regionSquare.set(GenericMemoryShapeParams.centerZ, 0L);

    Square borderSquare = new Square();
    borderSquare.set(GenericMemoryShapeParams.radius, 200L); // 200 chunks
    borderSquare.set(GenericMemoryShapeParams.centerX, 0L);
    borderSquare.set(GenericMemoryShapeParams.centerZ, 0L);

    WorldBorder border = new WorldBorder(() -> borderSquare, loc -> true);

    RTPWorld<?> mockWorld = mock(RTPWorld.class);
    when(mockWorld.name()).thenReturn("world");
    accessor.setWorldBorderFunction(s -> border);

    boolean result = WorldBorderAuditor.checkRegionWorldBorder("testRegion", mockWorld, regionSquare, false);
    assertTrue(result);
  }

  @Test
  void testWorldBorderCheckFailsWhenExceedingBorder() {
    MockRTPServerAccessor accessor =
        new MockRTPServerAccessor(new java.io.File("target/test-data"));
    RTPRuntime.setServerAccessor(accessor);
    io.github.dailystruggle.rtp.api.RTPAPI.serverAccessor = accessor;

    Square regionSquare = new Square();
    regionSquare.set(GenericMemoryShapeParams.radius, 300L); // 300 chunks
    regionSquare.set(GenericMemoryShapeParams.centerX, 0L);
    regionSquare.set(GenericMemoryShapeParams.centerZ, 0L);

    Square borderSquare = new Square();
    borderSquare.set(GenericMemoryShapeParams.radius, 200L); // 200 chunks
    borderSquare.set(GenericMemoryShapeParams.centerX, 0L);
    borderSquare.set(GenericMemoryShapeParams.centerZ, 0L);

    WorldBorder border = new WorldBorder(() -> borderSquare, loc -> true);

    RTPWorld<?> mockWorld = mock(RTPWorld.class);
    when(mockWorld.name()).thenReturn("world");
    accessor.setWorldBorderFunction(s -> border);

    boolean result = WorldBorderAuditor.checkRegionWorldBorder("testRegion", mockWorld, regionSquare, false);
    assertFalse(result);
  }

  @Test
  void testAutoInterpretShapeReinterpretsBlockInputPastBorder() {
    MockRTPServerAccessor accessor =
        new MockRTPServerAccessor(new java.io.File("target/test-data"));
    RTPRuntime.setServerAccessor(accessor);
    io.github.dailystruggle.rtp.api.RTPAPI.serverAccessor = accessor;

    // Suppose world border is 10,000 blocks radius (625 chunks)
    Square borderSquare = new Square();
    borderSquare.set(GenericMemoryShapeParams.radius, 625L);
    borderSquare.set(GenericMemoryShapeParams.centerX, 0L);
    borderSquare.set(GenericMemoryShapeParams.centerZ, 0L);

    WorldBorder border = new WorldBorder(() -> borderSquare, loc -> true);

    RTPWorld<?> mockWorld = mock(RTPWorld.class);
    when(mockWorld.name()).thenReturn("world");
    accessor.setWorldBorderFunction(s -> border);

    // Operator wrote radius: 5000 in config.
    // If interpreted as chunks: 5000 * 16 = 80,000 blocks (> 10,000 border radius)!
    // But 5000 blocks <= 10,000 border radius.
    // So autoInterpretShape reinterprets 5000 as blocks -> 312.5 chunks (312 or 312.5 chunks).
    Square regionSquare = new Square();
    regionSquare.set(GenericMemoryShapeParams.radius, 5000L);
    regionSquare.set(GenericMemoryShapeParams.centerRadius, 1000L);

    WorldBorderAuditor.autoInterpretShape("testRegion", mockWorld, regionSquare);

    // In chunks: 5000 blocks / 16 = 312.5 chunks.
    Number newRad = regionSquare.getNumber(GenericMemoryShapeParams.radius, 0);
    assertEquals(312.5, newRad.doubleValue(), 0.001);

    // 1000 blocks / 16 = 62.5 chunks
    Number newCenterRad = regionSquare.getNumber(GenericMemoryShapeParams.centerRadius, 0);
    assertEquals(62.5, newCenterRad.doubleValue(), 0.001);
  }

  @Test
  void testExactBlockBoundsAuditingAndAutoInterpretOn80kBorder() {
    MockRTPServerAccessor accessor =
        new MockRTPServerAccessor(new java.io.File("target/test-data"));
    RTPRuntime.setServerAccessor(accessor);
    io.github.dailystruggle.rtp.api.RTPAPI.serverAccessor = accessor;

    WorldBorder border =
        WorldBorder.fromBlockBounds(
            () -> new WorldBorder.BlockBounds(40_000.0, 0.0, 0.0), loc -> true);

    RTPWorld<?> mockWorld = mock(RTPWorld.class);
    when(mockWorld.name()).thenReturn("world");
    accessor.setWorldBorderFunction(s -> border);

    // 39999b and 40000b pass without false 1-chunk warning even though inscribed shape radius is 2499
    Square r39999 = new Square();
    r39999.set(GenericMemoryShapeParams.radius, "39999b");
    r39999.set(GenericMemoryShapeParams.centerX, 0L);
    r39999.set(GenericMemoryShapeParams.centerZ, 0L);
    assertTrue(WorldBorderAuditor.checkRegionWorldBorder("r39999", mockWorld, r39999, false));

    Square r40000 = new Square();
    r40000.set(GenericMemoryShapeParams.radius, "40000b");
    r40000.set(GenericMemoryShapeParams.centerX, 0L);
    r40000.set(GenericMemoryShapeParams.centerZ, 0L);
    assertTrue(WorldBorderAuditor.checkRegionWorldBorder("r40000", mockWorld, r40000, false));

    // 40016b exceeds 40000 blocks and warns
    Square r40016 = new Square();
    r40016.set(GenericMemoryShapeParams.radius, "40016b");
    r40016.set(GenericMemoryShapeParams.centerX, 0L);
    r40016.set(GenericMemoryShapeParams.centerZ, 0L);
    assertFalse(WorldBorderAuditor.checkRegionWorldBorder("r40016", mockWorld, r40016, false));

    // Dimensionless 40000 auto-interprets to 40000b (2500 chunks) against exact 40,000-block radius
    Square dimensionless40k = new Square();
    dimensionless40k.set(GenericMemoryShapeParams.radius, 40_000L);
    WorldBorderAuditor.autoInterpretShape("r40kDim", mockWorld, dimensionless40k);
    assertEquals(2500.0, dimensionless40k.getNumber(GenericMemoryShapeParams.radius, 0).doubleValue(), 0.001);
  }

  @Test
  void testAutoInterpretSkipsExplicitUnitEvenAfterGetNumberCachesDouble() {
    MockRTPServerAccessor accessor =
        new MockRTPServerAccessor(new java.io.File("target/test-data"));
    RTPRuntime.setServerAccessor(accessor);
    io.github.dailystruggle.rtp.api.RTPAPI.serverAccessor = accessor;

    // 4000-block border would shrink dimensionless 2499.9375 chunks -> 2499.9375 blocks (156.246 chunks)
    WorldBorder border =
        WorldBorder.fromBlockBounds(
            () -> new WorldBorder.BlockBounds(4_000.0, 0.0, 0.0), loc -> true);

    RTPWorld<?> mockWorld = mock(RTPWorld.class);
    when(mockWorld.name()).thenReturn("world");
    accessor.setWorldBorderFunction(s -> border);

    Square regionSquare = new Square();
    regionSquare.set(GenericMemoryShapeParams.radius, "39999b");
    // Premature getNumber() caches Double(2499.9375) into data map
    double before = regionSquare.getNumber(GenericMemoryShapeParams.radius, 0).doubleValue();
    assertEquals(39999.0 / 16.0, before, 1e-6);
    assertTrue(regionSquare.hasExplicitUnit(GenericMemoryShapeParams.radius));

    WorldBorderAuditor.autoInterpretShape("explicitRegion", mockWorld, regionSquare);
    assertEquals(before, regionSquare.getNumber(GenericMemoryShapeParams.radius, 0).doubleValue(), 1e-6);
  }
}
