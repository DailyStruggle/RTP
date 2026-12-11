package io.github.dailystruggle.rtp.bukkit.tools.softdepends;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.dailystruggle.rtp.api.server.RTPServerAccessor;
import io.github.dailystruggle.rtp.api.world.RTPWorld;
import io.github.dailystruggle.rtp.common.factory.FactoryNames;
import io.github.dailystruggle.rtp.common.factory.FactoryRegistry;
import io.github.dailystruggle.rtp.common.runtime.RTPRuntime;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.MemoryShape;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.SquareOptimizedDualLayer;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.enums.GenericMemoryShapeParams;
import io.github.dailystruggle.rtp.common.selection.region.selectors.shapes.Shape;
import io.github.dailystruggle.rtp.common.selection.worldborder.WorldBorder;
import java.lang.reflect.Field;
import java.util.UUID;
import net.leaf.yaml.factory.Factory;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ChunkyBorderChecker vanilla-fallback safety and math tests")
class ChunkyBorderCheckerTest {

  private Server previousServer;
  private Server server;
  private RTPServerAccessor previousAccessor;
  private RTPServerAccessor accessor;

  @BeforeEach
  void setUp() throws Exception {
    Field serverField = Bukkit.class.getDeclaredField("server");
    serverField.setAccessible(true);
    previousServer = (Server) serverField.get(null);
    server = mock(Server.class);
    serverField.set(null, server);

    previousAccessor = RTPRuntime.serverAccessor();
    accessor = mock(RTPServerAccessor.class);
    when(accessor.getServerIntVersion()).thenReturn(20);
    RTPRuntime.setServerAccessor(accessor);

    Factory<Shape<?>> shapeFactory = new Factory<>();
    shapeFactory.add("SQUARE", new SquareOptimizedDualLayer("SQUARE"));
    FactoryRegistry.map().put(FactoryNames.shape, shapeFactory);
  }

  @AfterEach
  void tearDown() throws Exception {
    RTPRuntime.setServerAccessor(previousAccessor);
    Field serverField = Bukkit.class.getDeclaredField("server");
    serverField.setAccessible(true);
    serverField.set(null, previousServer);
  }

  @Test
  void resolveWorldBorderReturnsNullWhenWorldIsUnloaded() {
    when(accessor.getRTPWorld("missing_world")).thenReturn(null);
    assertNull(ChunkyBorderChecker.resolveWorldBorder("missing_world"));
    assertNull(ChunkyBorderChecker.resolveWorldBorder(null));
  }

  @Test
  @SuppressWarnings("unchecked")
  void vanillaFallbackWorksWithSquareOptimizedDualLayerHalvesDiameterAndFloorDividesCenter() {
    UUID uid = UUID.randomUUID();
    RTPWorld<?> rtpWorld = mock(RTPWorld.class);
    when(rtpWorld.id()).thenReturn(uid);
    when(rtpWorld.name()).thenReturn("world");
    when(accessor.getRTPWorld("world")).thenReturn((RTPWorld) rtpWorld);

    World bukkitWorld = mock(World.class);
    org.bukkit.WorldBorder nativeBorder = mock(org.bukkit.WorldBorder.class);
    when(server.getWorld(uid)).thenReturn(bukkitWorld);
    when(bukkitWorld.getWorldBorder()).thenReturn(nativeBorder);
    when(nativeBorder.getSize()).thenReturn(80_000.0);
    when(nativeBorder.getCenter()).thenReturn(new Location(bukkitWorld, -32.0, 0.0, -16.0));

    WorldBorder border = ChunkyBorderChecker.resolveWorldBorder("world");
    assertNotNull(border);
    assertEquals(new WorldBorder.BlockBounds(40_000.0, -32.0, -16.0), border.getBlockBounds());

    Shape<?> shape = border.getShape().get();
    assertInstanceOf(SquareOptimizedDualLayer.class, shape);
    MemoryShape<GenericMemoryShapeParams> memShape = (MemoryShape<GenericMemoryShapeParams>) shape;
    // inscribeBlockRadiusToChunks((80000 / 2.0) * 0.9) = floor((36000 - 15) / 16) = 2249 (not 4500)
    assertEquals(2249L, memShape.getNumber(GenericMemoryShapeParams.radius, -1L).longValue());
    assertEquals(-2L, memShape.getNumber(GenericMemoryShapeParams.centerX, 0L).longValue());
    assertEquals(-1L, memShape.getNumber(GenericMemoryShapeParams.centerZ, 0L).longValue());
    assertEquals(0L, memShape.getNumber(GenericMemoryShapeParams.centerRadius, -1L).longValue());

    // Negative non-chunk-aligned center (-1, -17) floor-divides to (-1, -2), not (0, -1)
    when(nativeBorder.getCenter()).thenReturn(new Location(bukkitWorld, -1.0, 0.0, -17.0));
    MemoryShape<GenericMemoryShapeParams> shifted =
        (MemoryShape<GenericMemoryShapeParams>) border.getShape().get();
    assertEquals(-1L, shifted.getNumber(GenericMemoryShapeParams.centerX, 0L).longValue());
    assertEquals(-2L, shifted.getNumber(GenericMemoryShapeParams.centerZ, 0L).longValue());
  }
}
