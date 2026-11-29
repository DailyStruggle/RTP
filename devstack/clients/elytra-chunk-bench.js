#!/usr/bin/env node
/**
 * Live Multi-Bot Elytra Chunk Generation & Loading Benchmark Client (MC 26.3).
 *
 * Connects N offline-mode Mineflayer bots at realistic view-distance (default 10),
 * strips heavy JS prismarine-chunk block decoding while preserving server-paced
 * `chunk_batch_received` ACKs, and tracks every `map_chunk` / `unload_chunk` packet.
 *
 * Protocol with orchestrator (`scripts/bench_goldleaf_bot_chunks.py`):
 *   1. Connects all N bots and prints `READY_ALL_SPAWNED` once online.
 *   2. Waits for `GO\n` on stdin (after orchestrator sets creative + teleports bots
 *      to disjoint flight lanes and lets initial spawn chunks settle).
 *   3. Flies every bot smoothly along +Z at `--speed` blocks/s (default 32 blocks/s,
 *      rocket-elytra pace) for `--duration-s` seconds, sending `position_look` +
 *      `tick_end` at 20 Hz (50 ms).
 *   4. On every 50 ms tick, checks each bot's client-side `loadedChunks` set to measure:
 *        - Client-delivered chunks/sec (`map_chunk` packets) & wire MB/s
 *        - Forward lookahead distance (consecutive loaded chunks ahead along +Z, 0..VD)
 *        - Elytra wall rate (% of ticks with an unloaded chunk within 1..3 chunks ahead)
 *        - Inside-void rate (% of ticks where the bot's own chunk is unloaded)
 *        - Server rubberbands (unexpected server `position` corrections during flight)
 *   5. Disconnects cleanly and writes JSON summary to `--out-json`.
 */
'use strict';

const fs = require('fs');
const readline = require('readline');
const mineflayer = require('mineflayer');
const minecraftData = require('minecraft-data');

const argv = process.argv.slice(2);
function getArg(flag, defVal) {
  const idx = argv.indexOf(flag);
  return idx !== -1 && idx + 1 < argv.length ? argv[idx + 1] : defVal;
}

const host = getArg('--host', '127.0.0.1');
const port = parseInt(getArg('--port', '25565'), 10);
const count = parseInt(getArg('--count', '8'), 10);
const prefix = getArg('--prefix', 'ely_');
const mcVersion = getArg('--version', '26.3');
const viewDistance = parseInt(getArg('--view-distance', '10'), 10);
const speedBps = parseFloat(getArg('--speed', '32.0'));
const durationS = parseFloat(getArg('--duration-s', '30.0'));
const joinDelayMs = parseInt(getArg('--join-delay-ms', '150'), 10);
const outJson = getArg('--out-json', '');

const TICK_MS = 50;
const STEP_Z = speedBps * (TICK_MS / 1000.0);

const WORLD_PACKETS_TO_STRIP = [
  'map_chunk',
  'map_chunk_bulk',
  'update_light',
  'multi_block_change',
  'block_change',
  'tile_entity_data',
  'update_sign'
];

const hasTickEnd = !!(minecraftData(mcVersion)?.protocol?.play?.toServer?.types?.packet_tick_end);

const bots = [];
let flightActive = false;
let flightStartMs = 0;
let flightEndMs = 0;
let shuttingDown = false;

function chunkKey(cx, cz) {
  return `${cx},${cz}`;
}

function createBotState(idx) {
  const username = `${prefix}${String(idx).padStart(3, '0')}`;
  const state = {
    idx,
    username,
    bot: null,
    online: false,
    spawned: false,
    kicked: false,
    kickReason: null,
    x: 0,
    y: 160,
    z: 0,
    loadedChunks: new Set(),
    // Pre-flight (spawn/settle) counters
    spawnChunksReceived: 0,
    // Flight-window counters
    flightChunksReceived: 0,
    flightUniqueChunks: new Set(),
    flightStartBytesRx: 0,
    flightEndBytesRx: 0,
    flightTicks: 0,
    lookaheadSum: 0,
    lookaheadSamples: [],
    elytraWallTicks: 0, // any chunk in cz+1..cz+3 missing
    insideVoidTicks: 0, // current chunk (cx, cz) missing
    rubberbands: 0,
    flightStartZ: 0,
    flightEndZ: 0,
    chunkBatches: 0
  };
  return state;
}

function socketBytesRx(bot) {
  try {
    return bot?._client?.socket?.bytesRead || 0;
  } catch (_) {
    return 0;
  }
}

function connectBot(state) {
  const bot = mineflayer.createBot({
    host,
    port,
    username: state.username,
    auth: 'offline',
    version: mcVersion,
    viewDistance,
    physicsEnabled: false,
    respawn: true,
    hideErrors: true,
    checkTimeoutInterval: 60 * 1000
  });
  state.bot = bot;

  // Strip heavy JS chunk decoding while preserving chunk_batch_start / chunk_batch_finished ACKs.
  bot.once('login', () => {
    for (const p of WORLD_PACKETS_TO_STRIP) {
      bot._client.removeAllListeners(p);
    }

    bot._client.on('map_chunk', (packet) => {
      const cx = packet.x;
      const cz = packet.z;
      const key = chunkKey(cx, cz);
      state.loadedChunks.add(key);
      if (flightActive) {
        state.flightChunksReceived++;
        state.flightUniqueChunks.add(key);
      } else {
        state.spawnChunksReceived++;
      }
    });

    bot._client.on('unload_chunk', (packet) => {
      const cx = packet.chunkX !== undefined ? packet.chunkX : packet.x;
      const cz = packet.chunkZ !== undefined ? packet.chunkZ : packet.z;
      if (cx !== undefined && cz !== undefined) {
        state.loadedChunks.delete(chunkKey(cx, cz));
      }
    });

    bot._client.on('chunk_batch_finished', () => {
      if (flightActive) state.chunkBatches++;
    });
  });

  bot.on('forcedMove', () => {
    if (bot.entity && bot.entity.position) {
      const nx = bot.entity.position.x;
      const ny = bot.entity.position.y;
      const nz = bot.entity.position.z;
      if (flightActive) {
        const dz = Math.abs(nz - state.z);
        const dx = Math.abs(nx - state.x);
        if (dz > 2.0 || dx > 2.0) {
          state.rubberbands++;
        }
      }
      state.x = nx;
      state.y = ny;
      state.z = nz;
    }
  });

  bot.once('spawn', () => {
    state.online = true;
    state.spawned = true;
    if (bot.entity && bot.entity.position) {
      state.x = bot.entity.position.x;
      state.y = bot.entity.position.y;
      state.z = bot.entity.position.z;
    }
    const online = bots.filter((b) => b.spawned).length;
    console.log(`[elytra-bench] ${state.username} spawned (${online}/${count})`);
    if (online === count) {
      console.log('READY_ALL_SPAWNED');
    }
  });

  bot.on('kicked', (reason) => {
    state.kicked = true;
    state.online = false;
    state.kickReason = typeof reason === 'string' ? reason : JSON.stringify(reason);
    console.error(`[elytra-bench] ${state.username} kicked: ${state.kickReason}`);
  });

  bot.on('end', () => {
    state.online = false;
  });

  bot.on('error', (err) => {
    console.error(`[elytra-bench] ${state.username} error: ${err.message}`);
  });
}

function sendPositionTick(state) {
  if (!state.online || !state.bot?._client || state.bot._client.state !== 'play') return;

  state.z += STEP_Z;
  if (state.bot.entity && state.bot.entity.position) {
    state.bot.entity.position.set(state.x, state.y, state.z);
  }

  try {
    state.bot._client.write('position_look', {
      x: state.x,
      y: state.y,
      z: state.z,
      yaw: 0, // facing +Z (south)
      pitch: 0,
      onGround: false,
      flags: { onGround: false, hasHorizontalCollision: false }
    });
    if (hasTickEnd) {
      state.bot._client.write('tick_end', {});
    }
  } catch (_) {
    // ignore closing socket
  }

  // Evaluate client-perceived chunk readiness directly ahead along +Z
  const cx = Math.floor(state.x / 16);
  const cz = Math.floor(state.z / 16);
  state.flightTicks++;

  if (!state.loadedChunks.has(chunkKey(cx, cz))) {
    state.insideVoidTicks++;
  }

  let lookahead = 0;
  for (let d = 1; d <= viewDistance; d++) {
    if (state.loadedChunks.has(chunkKey(cx, cz + d))) {
      lookahead = d;
    } else {
      break;
    }
  }
  state.lookaheadSum += lookahead;
  state.lookaheadSamples.push(lookahead);

  // Elytra wall: any of the next 3 chunks directly ahead (16..48 blocks) is unloaded
  let wallHit = false;
  for (let d = 1; d <= Math.min(3, viewDistance); d++) {
    if (!state.loadedChunks.has(chunkKey(cx, cz + d))) {
      wallHit = true;
      break;
    }
  }
  if (wallHit) {
    state.elytraWallTicks++;
  }
}

function percentile(sorted, p) {
  if (!sorted.length) return 0;
  const idx = Math.min(sorted.length - 1, Math.max(0, Math.floor((p / 100.0) * sorted.length)));
  return sorted[idx];
}

function startFlight() {
  if (flightActive || shuttingDown) return;
  flightActive = true;
  flightStartMs = Date.now();
  for (const s of bots) {
    s.flightChunksReceived = 0;
    s.flightUniqueChunks.clear();
    s.flightStartBytesRx = socketBytesRx(s.bot);
    s.flightTicks = 0;
    s.lookaheadSum = 0;
    s.lookaheadSamples = [];
    s.elytraWallTicks = 0;
    s.insideVoidTicks = 0;
    s.rubberbands = 0;
    s.chunkBatches = 0;
    s.flightStartZ = s.z;
  }
  console.log(`[elytra-bench] FLIGHT_START count=${count} speed=${speedBps}bps vd=${viewDistance} duration=${durationS}s`);

  const tickInterval = setInterval(() => {
    if (!flightActive) return;
    for (const s of bots) {
      sendPositionTick(s);
    }
    if (Date.now() - flightStartMs >= durationS * 1000) {
      clearInterval(tickInterval);
      finishFlight();
    }
  }, TICK_MS);
}

function finishFlight() {
  if (shuttingDown) return;
  shuttingDown = true;
  flightActive = false;
  flightEndMs = Date.now();
  const elapsedS = Math.max(0.001, (flightEndMs - flightStartMs) / 1000.0);

  let totalSpawnChunks = 0;
  let totalFlightChunks = 0;
  let totalUniqueFlightChunks = 0;
  let totalRxBytes = 0;
  let totalTicks = 0;
  let totalWallTicks = 0;
  let totalVoidTicks = 0;
  let totalRubberbands = 0;
  let totalKicks = 0;
  let totalBatches = 0;
  const allLookahead = [];
  const perBot = [];

  for (const s of bots) {
    s.flightEndBytesRx = socketBytesRx(s.bot);
    s.flightEndZ = s.z;
    const rxBytes = Math.max(0, s.flightEndBytesRx - s.flightStartBytesRx);
    totalSpawnChunks += s.spawnChunksReceived;
    totalFlightChunks += s.flightChunksReceived;
    totalUniqueFlightChunks += s.flightUniqueChunks.size;
    totalRxBytes += rxBytes;
    totalTicks += s.flightTicks;
    totalWallTicks += s.elytraWallTicks;
    totalVoidTicks += s.insideVoidTicks;
    totalRubberbands += s.rubberbands;
    if (s.kicked) totalKicks++;
    totalBatches += s.chunkBatches;
    for (const v of s.lookaheadSamples) allLookahead.push(v);

    perBot.push({
      username: s.username,
      onlineAtEnd: s.online,
      kicked: s.kicked,
      kickReason: s.kickReason,
      spawnChunksReceived: s.spawnChunksReceived,
      flightChunksReceived: s.flightChunksReceived,
      flightUniqueChunks: s.flightUniqueChunks.size,
      flightChunksPerSec: +(s.flightChunksReceived / elapsedS).toFixed(2),
      distanceBlocks: +(s.flightEndZ - s.flightStartZ).toFixed(1),
      meanLookahead: s.flightTicks ? +(s.lookaheadSum / s.flightTicks).toFixed(2) : 0,
      elytraWallPct: s.flightTicks ? +((100.0 * s.elytraWallTicks) / s.flightTicks).toFixed(2) : 0,
      insideVoidPct: s.flightTicks ? +((100.0 * s.insideVoidTicks) / s.flightTicks).toFixed(2) : 0,
      rubberbands: s.rubberbands,
      rxMB: +(rxBytes / (1024 * 1024)).toFixed(2)
    });
  }

  allLookahead.sort((a, b) => a - b);
  const meanLookahead = allLookahead.length
    ? allLookahead.reduce((a, b) => a + b, 0) / allLookahead.length
    : 0;

  const summary = {
    botCount: count,
    viewDistance,
    speedBps,
    elapsedS: +elapsedS.toFixed(3),
    onlineAtEnd: bots.filter((b) => b.online).length,
    totalKicks,
    totalRubberbands,
    totalSpawnChunks,
    totalFlightChunks,
    totalUniqueFlightChunks,
    clientChunksPerSec: +(totalFlightChunks / elapsedS).toFixed(2),
    perBotChunksPerSec: +(totalFlightChunks / elapsedS / Math.max(1, count)).toFixed(2),
    wireRxMB: +(totalRxBytes / (1024 * 1024)).toFixed(2),
    wireRxMBPerSec: +(totalRxBytes / (1024 * 1024) / elapsedS).toFixed(2),
    meanLookaheadChunks: +meanLookahead.toFixed(2),
    p10LookaheadChunks: percentile(allLookahead, 10),
    p50LookaheadChunks: percentile(allLookahead, 50),
    minLookaheadChunks: allLookahead.length ? allLookahead[0] : 0,
    elytraWallPct: totalTicks ? +((100.0 * totalWallTicks) / totalTicks).toFixed(2) : 0,
    insideVoidPct: totalTicks ? +((100.0 * totalVoidTicks) / totalTicks).toFixed(2) : 0,
    totalChunkBatches: totalBatches,
    perBot
  };

  if (outJson) {
    fs.writeFileSync(outJson, JSON.stringify(summary, null, 2), 'utf8');
  }
  console.log(`FLIGHT_DONE ${JSON.stringify({
    clientChunksPerSec: summary.clientChunksPerSec,
    meanLookaheadChunks: summary.meanLookaheadChunks,
    elytraWallPct: summary.elytraWallPct,
    insideVoidPct: summary.insideVoidPct,
    wireRxMBPerSec: summary.wireRxMBPerSec,
    rubberbands: summary.totalRubberbands,
    kicks: summary.totalKicks
  })}`);

  for (const s of bots) {
    try { s.bot?.quit(); } catch (_) {}
  }
  setTimeout(() => process.exit(0), 500);
}

// Launch bots with small join spacing
for (let i = 0; i < count; i++) {
  const s = createBotState(i);
  bots.push(s);
  setTimeout(() => connectBot(s), i * joinDelayMs);
}

// Read GO command from stdin
const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  const cmd = line.trim().toUpperCase();
  if (cmd === 'GO') {
    startFlight();
  } else if (cmd === 'STOP') {
    finishFlight();
  }
});
rl.on('close', () => {
  if (!shuttingDown) {
    for (const s of bots) {
      try { s.bot?.quit(); } catch (_) {}
    }
    process.exit(0);
  }
});
