package io.github.dailystruggle.rtp.common.selection.worldborder;

import io.github.dailystruggle.rtp.api.world.RTPLocation;
import io.github.dailystruggle.rtp.common.factory.FactoryNames;
import io.github.dailystruggle.rtp.common.factory.FactoryRegistry;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.MemoryShape;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square;
import io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.enums.GenericMemoryShapeParams;
import io.github.dailystruggle.rtp.common.selection.region.selectors.shapes.Shape;
import io.github.dailystruggle.rtp.common.selection.region.util.WorldBorderAuditor;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import net.leaf.yaml.factory.Factory;
import org.jetbrains.annotations.Nullable;

/**
 * Represents a world's border, providing a way to get its shape and check if a
 * location is inside it. This class is a simple container for the functions that
 * define the border's behavior, allowing for different border implementations.
 *
 * @governedBy ADR-001
 * @governedBy ADR-115
 */
public final class WorldBorder {

  /**
   * Exact block-space bounds of a square world border.
   *
   * @param radiusBlocks  half the border's full diameter in blocks
   * @param centerXBlocks border center X coordinate in blocks
   * @param centerZBlocks border center Z coordinate in blocks
   */
  public record BlockBounds(double radiusBlocks, double centerXBlocks, double centerZBlocks) {}

  private final Supplier<Shape<?>> getShape;
  private final Function<RTPLocation, Boolean> isInside;
  private final @Nullable Supplier<BlockBounds> blockBounds;

  /**
   * Constructs a new WorldBorder.
   *
   * @param getShape A supplier that provides the {@link Shape} of the world border.
   * @param isInside A function that checks if a given {@link RTPLocation} is inside the border.
   */
  public WorldBorder(Supplier<Shape<?>> getShape, Function<RTPLocation, Boolean> isInside) {
    this(getShape, isInside, null);
  }

  /**
   * Constructs a new WorldBorder with an optional live exact {@link BlockBounds} supplier.
   *
   * @param getShape    A supplier that provides the {@link Shape} of the world border.
   * @param isInside    A function that checks if a given {@link RTPLocation} is inside the border.
   * @param blockBounds Optional supplier providing live exact block-space bounds for auditing.
   */
  public WorldBorder(
      Supplier<Shape<?>> getShape,
      Function<RTPLocation, Boolean> isInside,
      @Nullable Supplier<BlockBounds> blockBounds) {
    this.getShape = getShape;
    this.isInside = isInside;
    this.blockBounds = blockBounds;
  }

  /**
   * Builds a {@link WorldBorder} backed by a live {@link BlockBounds} supplier whose chunk-space
   * {@link Shape} is strictly inscribed inside the native border while {@link #getBlockBounds()}
   * exposes exact block-space bounds for auditing.
   *
   * @param blockBounds supplier returning the current border's block-space radius and center
   * @param isInside    predicate checking whether an {@link RTPLocation} lies within the border
   * @return a {@link WorldBorder} instance
   */
  public static WorldBorder fromBlockBounds(
      Supplier<BlockBounds> blockBounds, Function<RTPLocation, Boolean> isInside) {
    Objects.requireNonNull(blockBounds, "blockBounds");
    Objects.requireNonNull(isInside, "isInside");
    Supplier<Shape<?>> shapeSupplier =
        () -> {
          BlockBounds bounds = blockBounds.get();
          if (bounds == null) {
            return createNativeSquareShape(0.0, 0.0, 0.0);
          }
          return createNativeSquareShape(
              bounds.radiusBlocks() * 2.0, bounds.centerXBlocks(), bounds.centerZBlocks());
        };
    return new WorldBorder(shapeSupplier, isInside, blockBounds);
  }

  /**
   * Creates a native square border {@link Shape} strictly inscribed in chunk space using
   * {@link WorldBorderAuditor#inscribeBlockRadiusToChunks(double)} and floor division for centers.
   *
   * @param diameterBlocks full native world-border diameter in blocks
   * @param centerXBlocks  border center X coordinate in blocks
   * @param centerZBlocks  border center Z coordinate in blocks
   * @return configured square border shape
   */
  @SuppressWarnings("unchecked")
  public static Shape<?> createNativeSquareShape(
      double diameterBlocks, double centerXBlocks, double centerZBlocks) {
    Shape<?> shape = null;
    Factory<?> factory = FactoryRegistry.get(FactoryNames.shape);
    if (factory != null) {
      Object raw = factory.get("SQUARE");
      if (raw instanceof Shape<?> s) {
        shape = s;
      }
    }
    if (shape == null) {
      shape = new Square();
    }
    if (shape instanceof MemoryShape<?> ms && ms.myClass == GenericMemoryShapeParams.class) {
      MemoryShape<GenericMemoryShapeParams> memShape = (MemoryShape<GenericMemoryShapeParams>) ms;
      long radiusChunks = WorldBorderAuditor.inscribeBlockRadiusToChunks(diameterBlocks / 2.0);
      long centerXChunks = (long) Math.floor(centerXBlocks / 16.0);
      long centerZChunks = (long) Math.floor(centerZBlocks / 16.0);
      memShape.set(GenericMemoryShapeParams.radius, radiusChunks);
      memShape.set(GenericMemoryShapeParams.centerX, centerXChunks);
      memShape.set(GenericMemoryShapeParams.centerZ, centerZChunks);
    }
    return shape;
  }

  /**
   * Gets the supplier for the world border's shape.
   *
   * @return The shape supplier.
   */
  public Supplier<Shape<?>> getShape() {
    return getShape;
  }

  /**
   * Gets the function used to check if a location is inside the world border.
   *
   * @return The checking function.
   */
  public Function<RTPLocation, Boolean> isInside() {
    return isInside;
  }

  /**
   * Returns live exact block-space bounds if supplied by the backing platform border, or
   * {@code null} for legacy/custom borders that expose only a chunk-space {@link Shape}.
   *
   * @return exact block bounds, or {@code null}
   */
  public @Nullable BlockBounds getBlockBounds() {
    return blockBounds != null ? blockBounds.get() : null;
  }

  @Override
  public boolean equals(Object obj) {
    if (obj == this) return true;
    if (obj == null || obj.getClass() != this.getClass()) return false;
    WorldBorder that = (WorldBorder) obj;
    return Objects.equals(this.getShape, that.getShape)
        && Objects.equals(this.isInside, that.isInside)
        && Objects.equals(this.blockBounds, that.blockBounds);
  }

  @Override
  public int hashCode() {
    return Objects.hash(getShape, isInside, blockBounds);
  }

  @Override
  public String toString() {
    return "WorldBorder["
        + "getShape="
        + getShape
        + ", "
        + "isInside="
        + isInside
        + (blockBounds != null ? ", blockBounds=" + blockBounds : "")
        + ']';
  }
}
