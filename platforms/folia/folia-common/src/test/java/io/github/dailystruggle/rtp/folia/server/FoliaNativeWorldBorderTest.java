package io.github.dailystruggle.rtp.folia.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.dailystruggle.rtp.common.factory.FactoryNames;
import io.github.dailystruggle.rtp.common.factory.FactoryRegistry;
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

@DisplayName("AbstractFoliaServerAccessor native WorldBorder inscription and cache lifecycle")
class FoliaNativeWorldBorderTest {

  private Server previousServer;
  private Server server;
  private AbstractFoliaServerAccessor accessor;

  @BeforeEach
  void setUp() throws Exception {
    Field serverField = Bukkit.class.getDeclaredField("server");
    serverField.setAccessible(true);
    previousServer = (Server) serverField.get(null);
    server = mock(Server.class);
    serverField.set(null, server);

    Factory<Shape<?>> shapeFactory = new Factory<>();
    shapeFactory.add("SQUARE", new SquareOptimizedDualLayer("SQUARE"));
    FactoryRegistry.map().put(FactoryNames.shape, shapeFactory);

    accessor = new AbstractFoliaServerAccessor() {};
  }

  @AfterEach
  void tearDown() throws Exception {
    if (accessor != null) {
      accessor.stop();
    }
    Field serverField = Bukkit.class.getDeclaredField("server");
    serverField.setAccessible(true);
    serverField.set(null, previousServer);
  }

  private static World mockWorld(UUID uid, String name, double diameter, double cx, double cz) {
    World world = mock(World.class);
    org.bukkit.WorldBorder wb = mock(org.bukkit.WorldBorder.class);
    when(world.getUID()).thenReturn(uid);
    when(world.getName()).thenReturn(name);
    when(world.getWorldBorder()).thenReturn(wb);
    when(wb.getSize()).thenReturn(diameter);
    when(wb.getCenter()).thenReturn(new Location(world, cx, 0.0, cz));
    return world;
  }

  @Test
  @SuppressWarnings("unchecked")
  void nativeBorderInscribesRadiusFloorDividesCenterAndRefreshesOnSameUuidReload() {
    UUID sharedUid = UUID.randomUUID();
    World world1 = mockWorld(sharedUid, "world", 80_000.0, -1.0, -17.0);
    when(server.getWorld("world")).thenReturn(world1);
    when(server.getWorld(sharedUid)).thenReturn(world1);

    WorldBorder border1 = (WorldBorder) accessor.getWorldBorder("world");
    assertNotNull(border1);
    assertSame(border1, accessor.getWorldBorder("world"), "Cache hit should return same wrapper");

    assertEquals(new WorldBorder.BlockBounds(40_000.0, -1.0, -17.0), border1.getBlockBounds());
    Shape<?> shape1 = border1.getShape().get();
    assertInstanceOf(SquareOptimizedDualLayer.class, shape1);
    MemoryShape<GenericMemoryShapeParams> m1 = (MemoryShape<GenericMemoryShapeParams>) shape1;
    assertEquals(2499L, m1.getNumber(GenericMemoryShapeParams.radius, -1L).longValue());
    assertEquals(-1L, m1.getNumber(GenericMemoryShapeParams.centerX, 0L).longValue());
    assertEquals(-2L, m1.getNumber(GenericMemoryShapeParams.centerZ, 0L).longValue());

    // Replace World instance with the SAME UUID: Folia's worldMap must refresh and rebuild border
    World world2 = mockWorld(sharedUid, "world", 40_000.0, 32.0, -32.0);
    when(server.getWorld("world")).thenReturn(world2);
    when(server.getWorld(sharedUid)).thenReturn(world2);

    WorldBorder border2 = (WorldBorder) accessor.getWorldBorder("world");
    assertNotNull(border2);
    assertNotSame(border1, border2, "Replaced World with same UUID must invalidate Folia border cache");
    assertEquals(new WorldBorder.BlockBounds(20_000.0, 32.0, -32.0), border2.getBlockBounds());

    // Explicit invalidateWorldCache + stop()
    accessor.invalidateWorldCache("world");
    when(server.getWorld("world")).thenReturn(null);
    when(server.getWorld(sharedUid)).thenReturn(null);
    assertNull(accessor.getWorldBorder("world"));
  }
}
