'use strict';

const { describe, it } = require('node:test');
const assert = require('node:assert/strict');
const { LandingTracker } = require('./landing-tracker');

describe('LandingTracker cross-server rebase and displacement rules', () => {
  it('rebases on destination world spawn instead of false-positiving distant lobby spawns', () => {
    const tracker = new LandingTracker();
    // Reproduces V3 nightly run 50467456845: lobby-a spawn vs backend-a spawn 743 blocks apart.
    tracker.arm({ x: 539.5, y: 64.0, z: -507.5 });
    tracker.onTransferStart();

    // First position packet on backend-a is world spawn (before JoinTriggerSource runs RTP).
    const first = tracker.evaluatePosition({ x: -2.5, y: 76.0, z: 1.5 });
    assert.equal(first.action, 'rebased');

    // Duplicate spawn event at the same world spawn must be ignored.
    const dupSpawn = tracker.evaluatePosition({ x: -2.5, y: 76.0, z: 1.5 });
    assert.equal(dupSpawn.action, 'ignore');

    // Subsequent RTP forcedMove to destination coordinates registers landing.
    const rtpLanding = tracker.evaluatePosition({ x: 112.5, y: 71.0, z: -84.5 });
    assert.equal(rtpLanding.action, 'landed');
    assert.ok(rtpLanding.distSq > 100 * 100);
  });

  it('accepts valid post-transfer landings within default centerRadius (64..99 blocks)', () => {
    const tracker = new LandingTracker();
    tracker.arm({ x: 21.5, y: 68.0, z: 97.5 });
    tracker.onTransferStart();

    assert.equal(tracker.evaluatePosition({ x: 5.5, y: 80.0, z: 4.5 }).action, 'rebased');

    // Landing 66 blocks away from backend spawn (valid under default.yml centerRadius=64).
    const landed = tracker.evaluatePosition({ x: 70.5, y: 64.0, z: 12.5 });
    assert.equal(landed.action, 'landed');
  });

  it('ignores minor post-transfer spawn settle jitter and accepts short RTP jumps when spawn lies in ring', () => {
    const tracker = new LandingTracker();
    tracker.arm({ x: 0.5, y: 64.0, z: 0.5 });
    tracker.onTransferStart();

    assert.equal(tracker.evaluatePosition({ x: 120.5, y: 70.0, z: 0.5 }).action, 'rebased');
    assert.equal(tracker.evaluatePosition({ x: 121.5, y: 70.0, z: 0.5 }).action, 'ignore');
    assert.equal(tracker.evaluatePosition({ x: 132.5, y: 70.0, z: 0.5 }).action, 'landed');
  });

  it('uses same-server displacement threshold when no server transfer occurred', () => {
    const tracker = new LandingTracker();
    tracker.arm({ x: 0.5, y: 64.0, z: 0.5 });

    assert.equal(tracker.evaluatePosition({ x: 10.5, y: 64.0, z: 0.5 }).action, 'ignore');
    assert.equal(tracker.evaluatePosition({ x: 64.5, y: 68.0, z: 0.5 }).action, 'landed');
  });

  it('rejects landings below y=0', () => {
    const tracker = new LandingTracker();
    tracker.arm({ x: 0.5, y: 64.0, z: 0.5 });
    tracker.onTransferStart();

    assert.equal(tracker.evaluatePosition({ x: 0.5, y: 70.0, z: 0.5 }).action, 'rebased');
    assert.equal(tracker.evaluatePosition({ x: 150.5, y: -10.0, z: 150.5 }).action, 'ignore');
  });
});
