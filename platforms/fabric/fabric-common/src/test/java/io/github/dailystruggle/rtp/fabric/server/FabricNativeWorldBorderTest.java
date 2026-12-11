package io.github.dailystruggle.rtp.fabric.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.dailystruggle.rtp.api.world.RTPWorld;
import io.github.dailystruggle.rtp.common.factory.FactoryNames;
import io.github.dailystruggle.rtp.common.factory.FactoryRegistry;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.MemoryShape;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.SquareOptimizedDualLayer;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.enums.GenericMemoryShapeParams;
import io.github.dailystruggle.rtp.common.selection.region.selectors.shapes.Shape;
import io.github.dailystruggle.rtp.common.selection.worldborder.WorldBorder;
import io.github.dailystruggle.rtp.fabric.version.FabricVersionAdapter;
import io.github.dailystruggle.rtp.fabric.version.FabricVersionAdapterRegistry;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.UUID;
import net.leaf.yaml.factory.Factory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("FabricServerAccessor native WorldBorder inscription and cache lifecycle")
class FabricNativeWorldBorderTest {

  private FabricVersionAdapter previousAdapter;
  private FabricServerAccessor accessor;

  record FakeDimLoc(String id) {
    @Override
    public String toString() {
      return id;
    }
  }

  record FakeDimKey(FakeDimLoc location) {}

  record FakeLevel(FakeDimKey dimension, double diameter, double centerX, double centerZ) {}

  @BeforeEach
  void setUp() {
    previousAdapter = FabricVersionAdapterRegistry.peek();
    FabricVersionAdapterRegistry.clearForTesting();

    Factory<Shape<?>> shapeFactory = new Factory<>();
    shapeFactory.add("SQUARE", new SquareOptimizedDualLayer("SQUARE"));
    FactoryRegistry.map().put(FactoryNames.shape, shapeFactory);

    FabricVersionAdapter adapter = mock(FabricVersionAdapter.class);
    when(adapter.mcVersion()).thenReturn("test-26.x");
    when(adapter.createNativeWorldBorder(org.mockito.ArgumentMatchers.any()))
        .thenAnswer(
            inv -> {
              Object payload = inv.getArgument(0);
              if (!(payload instanceof FakeLevel fl)) return null;
              return WorldBorder.fromBlockBounds(
                  () -> new WorldBorder.BlockBounds(fl.diameter() / 2.0, fl.centerX(), fl.centerZ()),
                  loc -> true);
            });
    FabricVersionAdapterRegistry.install(adapter);

    accessor = new FabricServerAccessor();
  }

  @AfterEach
  void tearDown() {
    FabricVersionAdapterRegistry.clearForTesting();
    if (previousAdapter != null) {
      FabricVersionAdapterRegistry.install(previousAdapter);
    }
  }

  @SuppressWarnings("unchecked")
  private void putWorld(String name, FakeLevel payload) throws Exception {
    Field byNameField = FabricServerAccessor.class.getDeclaredField("worldsByName");
    byNameField.setAccessible(true);
    Map<String, RTPWorld<?>> byName = (Map<String, RTPWorld<?>>) byNameField.get(accessor);

    Field byIdField = FabricServerAccessor.class.getDeclaredField("worldsById");
    byIdField.setAccessible(true);
    Map<UUID, RTPWorld<?>> byId = (Map<UUID, RTPWorld<?>>) byIdField.get(accessor);

    RTPWorld<Object> world = mock(RTPWorld.class);
    UUID uid = UUID.randomUUID();
    when(world.name()).thenReturn(name);
    when(world.id()).thenReturn(uid);
    when(world.world()).thenReturn(payload);
    byName.put(name, world);
    byId.put(uid, world);
  }

  @Test
  @SuppressWarnings("unchecked")
  void nativeBorderInscribesFloorDividesAndEvictsAliasesOnUnloadAndReload() throws Exception {
    FakeLevel level1 = new FakeLevel(new FakeDimKey(new FakeDimLoc("minecraft:overworld")), 80_000.0, -1.0, -17.0);
    putWorld("minecraft:overworld", level1);

    WorldBorder canonical1 = (WorldBorder) accessor.getWorldBorder("minecraft:overworld");
    WorldBorder alias1 = (WorldBorder) accessor.getWorldBorder("overworld");
    assertNotNull(canonical1);
    assertNotNull(alias1);
    assertSame(canonical1, accessor.getWorldBorder("minecraft:overworld"));
    assertSame(alias1, accessor.getWorldBorder("overworld"));

    assertEquals(new WorldBorder.BlockBounds(40_000.0, -1.0, -17.0), canonical1.getBlockBounds());
    Shape<?> shape1 = canonical1.getShape().get();
    assertInstanceOf(SquareOptimizedDualLayer.class, shape1);
    MemoryShape<GenericMemoryShapeParams> m1 = (MemoryShape<GenericMemoryShapeParams>) shape1;
    assertEquals(2499L, m1.getNumber(GenericMemoryShapeParams.radius, -1L).longValue());
    assertEquals(-1L, m1.getNumber(GenericMemoryShapeParams.centerX, 0L).longValue());
    assertEquals(-2L, m1.getNumber(GenericMemoryShapeParams.centerZ, 0L).longValue());

    // Unregistering minecraft:overworld must evict both canonical and bare "overworld" cache keys
    accessor.unregisterWorldObject(level1);
    assertNull(accessor.getWorldBorder("minecraft:overworld"));
    assertNull(accessor.getWorldBorder("overworld"));

    // Re-registering under same name yields fresh WorldBorder wrappers bound to level2
    FakeLevel level2 = new FakeLevel(new FakeDimKey(new FakeDimLoc("minecraft:overworld")), 40_000.0, 32.0, -32.0);
    putWorld("minecraft:overworld", level2);
    WorldBorder canonical2 = (WorldBorder) accessor.getWorldBorder("minecraft:overworld");
    WorldBorder alias2 = (WorldBorder) accessor.getWorldBorder("overworld");
    assertNotNull(canonical2);
    assertNotNull(alias2);
    assertNotSame(canonical1, canonical2);
    assertNotSame(alias1, alias2);
    assertEquals(new WorldBorder.BlockBounds(20_000.0, 32.0, -32.0), alias2.getBlockBounds());

    // Explicit invalidateWorldCache evicts both canonical and alias entries for the same world
    accessor.invalidateWorldCache("minecraft:overworld");
    WorldBorder canonical3 = (WorldBorder) accessor.getWorldBorder("minecraft:overworld");
    assertNotSame(canonical2, canonical3);

    // unbindServer clears all worlds and cached borders
    accessor.unbindServer();
    assertNull(accessor.getWorldBorder("minecraft:overworld"));
    assertNull(accessor.getWorldBorder("overworld"));
  }
}
