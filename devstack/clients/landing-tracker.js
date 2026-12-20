'use strict';

/**
 * Tracks player origin and destination-server rebase state during single-server
 * and cross-server RTP acceptance runs (ADR-091).
 *
 * On cross-server transfers (Velocity `start_configuration` or `transfer`),
 * the destination backend first spawns the player at its own world spawn before
 * `JoinTriggerSource` dispatches `/rtp`. Comparing that world spawn directly
 * against the lobby's coordinates false-positives whenever the two worlds'
 * spawns are far apart. Rebase on the first post-transfer position update and
 * evaluate the subsequent server-initiated RTP teleport against that origin.
 */
class LandingTracker {
  constructor({ sameServerMinDisplacement = 32, postTransferMinDisplacement = 4 } = {}) {
    this.initialPosition = null;
    this.awaitingDestinationSpawn = false;
    this.postTransferRebased = false;
    this.sameServerMinDisplacement = sameServerMinDisplacement;
    this.postTransferMinDisplacement = postTransferMinDisplacement;
  }

  arm(pos) {
    this.initialPosition = pos ? { x: pos.x, y: pos.y, z: pos.z } : null;
    this.awaitingDestinationSpawn = false;
    this.postTransferRebased = false;
  }

  onTransferStart() {
    this.awaitingDestinationSpawn = true;
    this.postTransferRebased = false;
  }

  evaluatePosition(pos) {
    if (!pos) {
      return { action: 'ignore', distSq: 0 };
    }
    if (this.awaitingDestinationSpawn) {
      this.initialPosition = { x: pos.x, y: pos.y, z: pos.z };
      this.awaitingDestinationSpawn = false;
      this.postTransferRebased = true;
      return { action: 'rebased', distSq: 0 };
    }
    if (!this.initialPosition) {
      this.initialPosition = { x: pos.x, y: pos.y, z: pos.z };
      return { action: 'ignore', distSq: 0 };
    }
    const dx = pos.x - this.initialPosition.x;
    const dz = pos.z - this.initialPosition.z;
    const distSq = dx * dx + dz * dz;
    const minDist = this.postTransferRebased
      ? this.postTransferMinDisplacement
      : this.sameServerMinDisplacement;
    if (distSq > minDist * minDist && pos.y >= 0) {
      return { action: 'landed', distSq };
    }
    return { action: 'ignore', distSq };
  }
}

module.exports = { LandingTracker };
