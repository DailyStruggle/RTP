package io.github.dailystruggle.rtp.common.configuration.enums;

/**
 * Configuration keys for per-region YAML files under {@code definitions/regions/*.yml}.
 *
 * @governedBy ADR-058
 * @governedBy ADR-073
 * @governedBy ADR-115
 * @trace REQ-RTP-F-004
 * @trace REQ-RTP-S-003
 */
public enum RegionKeys {
  displayName,
  world,
  worldBorderOverride,
  skipClaimChecks,
  shape,
  vert,
  requirePermission,
  cacheCap,
  backlogCacheCap,
  networkReserveSize,
  activeChunkCap,
  price,
  spatialResolution,
  override,
  cooldown,
  delay,
  version
}
