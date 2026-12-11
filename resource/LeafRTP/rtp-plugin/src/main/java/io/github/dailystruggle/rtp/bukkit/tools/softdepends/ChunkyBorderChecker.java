package io.github.dailystruggle.rtp.bukkit.tools.softdepends;

import io.github.dailystruggle.rtp.api.world.RTPLocation;
import io.github.dailystruggle.rtp.api.world.RTPWorld;
import io.github.dailystruggle.rtp.common.RTP;
import net.leaf.yaml.factory.Factory;
import io.github.dailystruggle.rtp.common.factory.FactoryNames;
import io.github.dailystruggle.rtp.common.factory.FactoryRegistry;
import net.leaf.yaml.factory.FactoryValue;
import io.github.dailystruggle.rtp.common.runtime.RTPRuntime;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.Mode;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.MemoryShape;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.enums.GenericMemoryShapeParams;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.enums.RectangleParams;
import io.github.dailystruggle.rtp.common.selection.region.selectors.shapes.ChunkyRTPShape;
import io.github.dailystruggle.rtp.common.selection.region.selectors.shapes.Shape;
import io.github.dailystruggle.rtp.common.selection.region.util.WorldBorderAuditor;
import io.github.dailystruggle.rtp.common.selection.worldborder.WorldBorder;
import java.util.Optional;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.jetbrains.annotations.Nullable;
import org.popcraft.chunkyborder.BorderData;
import org.popcraft.chunkyborder.ChunkyBorder;
import org.popcraft.chunkyborder.ChunkyBorderProvider;

/** Utility class for interacting with the ChunkyBorder plugin */
public class ChunkyBorderChecker {
  // stored object reference to skip plugin getting sometimes
  private static ChunkyBorder chunkyBorder = null;

  /** Default constructor for ChunkyBorderChecker */
  private ChunkyBorderChecker() {}

  /** getPAPI - function to if PAPI exists and scan the above object reference accordingly */
  private static void getChunky() {
    try {
      chunkyBorder = ChunkyBorderProvider.get();
    } catch (Throwable t) {
      chunkyBorder = null;
    }
  }

  /** Load ChunkyBorder integration and register its world border function */
  public static void loadChunky() {
    // if I don't have a correct object reference, try to get one.
    getChunky();

    // chunkyborder initialization
    if (chunkyBorder != null) {
      RTPRuntime.serverAccessor().setWorldBorderFunction(ChunkyBorderChecker::resolveWorldBorder);
    }
  }

  static @Nullable WorldBorder resolveWorldBorder(String worldName) {
    if (worldName == null || RTPRuntime.serverAccessor() == null) return null;
    RTPWorld<?> rtpWorld = RTPRuntime.serverAccessor().getRTPWorld(worldName);
    if (rtpWorld == null) return null;

    WorldBorder vanillaBorder = null;
    WorldBorder chunkyWorldBorder = null;
    long radiusVanilla = Long.MAX_VALUE;
    World world = Bukkit.getWorld(rtpWorld.id());
    if (world != null) {
      org.bukkit.WorldBorder worldBorder = world.getWorldBorder();
      radiusVanilla =
          WorldBorderAuditor.inscribeBlockRadiusToChunks((worldBorder.getSize() / 2.0) * 0.9d);
      vanillaBorder =
          new WorldBorder(
              () -> {
                org.bukkit.WorldBorder liveBorder = world.getWorldBorder();
                Location center = liveBorder.getCenter();
                Shape<?> shape =
                    WorldBorder.createNativeSquareShape(
                        liveBorder.getSize() * 0.9d, center.getX(), center.getZ());
                if (shape instanceof MemoryShape<?> ms
                    && ms.myClass == GenericMemoryShapeParams.class) {
                  @SuppressWarnings("unchecked")
                  MemoryShape<GenericMemoryShapeParams> memShape =
                      (MemoryShape<GenericMemoryShapeParams>) ms;
                  memShape.set(GenericMemoryShapeParams.centerRadius, 0L);
                  memShape.set(GenericMemoryShapeParams.expand, false);
                  memShape.set(GenericMemoryShapeParams.weight, 1);
                  memShape.set(GenericMemoryShapeParams.mode, Mode.NEAREST);
                  memShape.set(GenericMemoryShapeParams.uniquePlacements, false);
                }
                return shape;
              },
              rtpLocation -> {
                org.bukkit.WorldBorder liveBorder = world.getWorldBorder();
                if (RTPRuntime.serverAccessor().getServerIntVersion() > 10)
                  return liveBorder.isInside(
                      new Location(
                          world, rtpLocation.x(), rtpLocation.y(), rtpLocation.z()));
                Location center = liveBorder.getCenter();
                double radius = liveBorder.getSize() / 2.0;
                RTPLocation c =
                    new RTPLocation(
                        rtpWorld,
                        center.getBlockX(),
                        center.getBlockY(),
                        center.getBlockZ());
                return c.distanceSquaredXZ(rtpLocation) < Math.pow(radius, 2);
              },
              () -> {
                org.bukkit.WorldBorder liveBorder = world.getWorldBorder();
                Location center = liveBorder.getCenter();
                return new WorldBorder.BlockBounds(
                    liveBorder.getSize() / 2.0, center.getX(), center.getZ());
              });
    }

    try {
      Optional<BorderData> borderDataOptional =
          ChunkyBorderProvider.get().getBorder(worldName);
      if (borderDataOptional.isPresent()) {
        BorderData borderData = borderDataOptional.get();

        Factory<?> factory = FactoryRegistry.get(FactoryNames.shape);
        org.popcraft.chunky.shape.Shape border = borderData.getBorder();
        FactoryValue<?> value = factory.get("chunky_" + border.name());
        if (!(value instanceof Shape<?>))
          throw new IllegalStateException("Shape factory is not using shape class");
        if (!value.myClass.equals(RectangleParams.class))
          throw new IllegalStateException(
              "chunky shape ` "
                  + "chunky_"
                  + border.name()
                  + " ` not using rectangle as its superclass");
        @SuppressWarnings("unchecked")
        Shape<RectangleParams> shape = (Shape<RectangleParams>) value;
        if (!(shape instanceof ChunkyRTPShape)) {
          shape = new ChunkyRTPShape("chunky_" + border.name());
          RTP.addShape(shape);
        }
        long radiusX = (long) ((borderData.getRadiusX() * 0.9d) / 16);
        long radiusZ = (long) ((borderData.getRadiusZ() * 0.9d) / 16);

        radiusX = Math.min(radiusX, radiusVanilla);
        radiusZ = Math.min(radiusZ, radiusVanilla);

        shape.set(RectangleParams.width, radiusX);
        shape.set(RectangleParams.height, radiusZ);
        shape.set(RectangleParams.centerX, (long) Math.floor(borderData.getCenterX() / 16.0));
        shape.set(RectangleParams.centerZ, (long) Math.floor(borderData.getCenterZ() / 16.0));
        shape.set(RectangleParams.mode, Mode.NEAREST);
        shape.set(RectangleParams.rotation, 0);
        shape.set(RectangleParams.uniquePlacements, false);
        Shape<RectangleParams> finalShape = shape;
        chunkyWorldBorder =
            new WorldBorder(
                () -> finalShape,
                rtpLocation ->
                    border.isBounding(rtpLocation.x() / 16.0, rtpLocation.z() / 16.0));
      }
    } catch (Throwable t) {
      RTP.log(
          Level.WARNING,
          "[RTP] Failed to resolve ChunkyBorder for world " + worldName + ": " + t.getMessage(),
          t);
    }

    if (chunkyWorldBorder != null) return chunkyWorldBorder;
    return vanillaBorder;
  }
}
