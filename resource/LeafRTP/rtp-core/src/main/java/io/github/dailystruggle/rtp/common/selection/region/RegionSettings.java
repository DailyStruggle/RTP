package io.github.dailystruggle.rtp.common.selection.region;

import io.github.dailystruggle.rtp.api.world.RTPWorld;
import io.github.dailystruggle.rtp.common.selection.region.selectors.shapes.Shape;
import io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.VerticalAdjustor;

/**
 * Immutable configuration settings defining a teleportation region's behavior.
 * Holds world, shape, vertical adjustor, cache limits, pricing, timing, claim-check bypass, and
 * override parameters.
 *
 * @governedBy ADR-058
 * @governedBy ADR-073
 * @governedBy ADR-115
 * @trace REQ-RTP-F-004
 * @trace REQ-RTP-S-003
 */
public record RegionSettings(
    String name,
    RTPWorld<?> world,
    Shape<?> shape,
    VerticalAdjustor<?> vert,
    boolean worldBorderOverride,
    boolean requirePermission,
    long cacheCap,
    long backlogCacheCap,
    long networkReserveSize,
    int activeChunkCap,
    double price,
    long spatialResolution,
    String override,
    boolean detailedRegionInit,
    Long cooldownMillis,
    Long delayMillis,
    boolean skipClaimChecks
) {
  public RegionSettings(
      String name,
      RTPWorld<?> world,
      Shape<?> shape,
      VerticalAdjustor<?> vert,
      boolean worldBorderOverride,
      boolean requirePermission,
      long cacheCap,
      long backlogCacheCap,
      long networkReserveSize,
      int activeChunkCap,
      double price,
      long spatialResolution,
      String override,
      boolean detailedRegionInit) {
    this(name, world, shape, vert, worldBorderOverride, requirePermission, cacheCap, backlogCacheCap,
        networkReserveSize, activeChunkCap, price, spatialResolution, override, detailedRegionInit,
        null, null, false);
  }

  public RegionSettings(
      String name,
      RTPWorld<?> world,
      Shape<?> shape,
      VerticalAdjustor<?> vert,
      boolean worldBorderOverride,
      boolean requirePermission,
      long cacheCap,
      long backlogCacheCap,
      long networkReserveSize,
      int activeChunkCap,
      double price,
      long spatialResolution,
      String override,
      boolean detailedRegionInit,
      Long cooldownMillis,
      Long delayMillis) {
    this(name, world, shape, vert, worldBorderOverride, requirePermission, cacheCap, backlogCacheCap,
        networkReserveSize, activeChunkCap, price, spatialResolution, override, detailedRegionInit,
        cooldownMillis, delayMillis, false);
  }
}
