#!/usr/bin/env node
/**
 * Live Soak Test Bot Client for Direct LCA Visual Streaming (goldleaf-ADR-040).
 *
 * Supports two modes:
 *   --mode validator : Single full-decoding Mineflayer/prismarine-chunk bot (26.1 via ViaBackwards)
 *                      with hideErrors=false and full map_chunk/block/light/NBT decoding.
 *                      Accepts stdin commands:
 *                        WAIT_CHUNK <cx> <cz> <timeoutMs>
 *                        CHECK_BLOCK <x> <y> <z> <expectedName>
 *                        STATS
 *                        QUIT
 *
 *   --mode fleet     : N lightweight bots (high-VD flight, teleport storm, disconnect/reconnect churn)
 *                      tracking map_chunk, unload_chunk, loadedChunks bounds, lookahead, walls,
 *                      kicks, and protocol errors. Accepts stdin commands:
 *                        FLY <speedBps> <durationS>
 *                        STOP_FLY
 *                        CHURN <count> <cycles> <pauseMs>
 *                        STATS
 *                        QUIT
 */
'use strict';

const fs = require('fs');
const readline = require('readline');
const mineflayer = require('mineflayer');
const minecraftData = require('minecraft-data');
const { Vec3 } = require('vec3');

const argv = process.argv.slice(2);
function getArg(flag, defVal) {
  const idx = argv.indexOf(flag);
  return idx !== -1 && idx + 1 < argv.length ? argv[idx + 1] : defVal;
}

const mode = getArg('--mode', 'fleet');
const host = getArg('--host', '127.0.0.1');
const port = parseInt(getArg('--port', '25565'), 10);
const count = parseInt(getArg('--count', mode === 'validator' ? '1' : '12'), 10);
const prefix = getArg('--prefix', mode === 'validator' ? 'val_' : 'soak_');
const mcVersion = getArg('--version', '26.1');
const viewDistance = parseInt(getArg('--view-distance', mode === 'validator' ? '16' : '24'), 10);
const joinDelayMs = parseInt(getArg('--join-delay-ms', '150'), 10);
const outJson = getArg('--out-json', '');

const TICK_MS = 50;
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

function chunkKey(cx, cz) {
  return `${cx},${cz}`;
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

// ============================================================================
// Mode 1: Strict Full-Decoding Validator Bot
// ============================================================================
if (mode === 'validator') {
  const username = `${prefix}000`;
  const decodedChunks = new Set();
  const blockEntitiesSeen = [];
  let totalMapChunks = 0;
  let totalUnloads = 0;
  let totalBlockChanges = 0;
  let parseErrors = 0;
  const errorMessages = [];
  let kicked = false;
  let kickReason = null;
  let shuttingDown = false;

  const bot = mineflayer.createBot({
    host,
    port,
    username,
    auth: 'offline',
    version: mcVersion,
    viewDistance,
    physicsEnabled: false,
    respawn: true,
    hideErrors: false,
    checkTimeoutInterval: 60 * 1000
  });
  const origValWrite = bot._client.write.bind(bot._client);
  bot._client.write = function (name, params) {
    if (bot._client.state === 'play' && (name === 'position' || name === 'position_look' || name === 'look' || name === 'flying')) {
      if (params && (Number.isNaN(params.x) || Number.isNaN(params.y) || Number.isNaN(params.z))) {
        return;
      }
      const res = origValWrite(name, params);
      if (hasTickEnd) {
        origValWrite('tick_end', {});
      }
      return res;
    }
    return origValWrite(name, params);
  };

  bot.once('login', () => {
    bot._client.on('map_chunk', (packet) => {
      totalMapChunks++;
      const key = chunkKey(packet.x, packet.z);
      decodedChunks.add(key);
      if (Array.isArray(packet.blockEntities) && packet.blockEntities.length > 0) {
        blockEntitiesSeen.push({ cx: packet.x, cz: packet.z, count: packet.blockEntities.length });
      }
    });
    bot._client.on('unload_chunk', (packet) => {
      totalUnloads++;
      const cx = packet.chunkX !== undefined ? packet.chunkX : packet.x;
      const cz = packet.chunkZ !== undefined ? packet.chunkZ : packet.z;
      if (cx !== undefined && cz !== undefined) {
        decodedChunks.delete(chunkKey(cx, cz));
      }
    });
    bot._client.on('block_change', () => { totalBlockChanges++; });
    bot._client.on('multi_block_change', () => { totalBlockChanges++; });
    bot._client.on('error', (err) => {
      parseErrors++;
      errorMessages.push(`client_error: ${err && err.message ? err.message : String(err)}`);
    });
  });

  bot.on('error', (err) => {
    parseErrors++;
    errorMessages.push(`bot_error: ${err && err.message ? err.message : String(err)}`);
  });

  bot.on('kicked', (reason) => {
    kicked = true;
    kickReason = typeof reason === 'string' ? reason : JSON.stringify(reason);
    console.log(`VALIDATOR_KICKED ${kickReason}`);
  });

  bot.once('spawn', () => {
    console.log(`READY_ALL_SPAWNED ${username}`);
  });

  function buildStats() {
    return {
      mode: 'validator',
      username,
      kicked,
      kickReason,
      totalMapChunks,
      totalUnloads,
      totalBlockChanges,
      currentlyLoadedChunks: decodedChunks.size,
      blockEntityChunksSeen: blockEntitiesSeen.length,
      parseErrors,
      errorMessages: errorMessages.slice(0, 20)
    };
  }

  function finishValidator() {
    if (shuttingDown) return;
    shuttingDown = true;
    const summary = buildStats();
    if (outJson) {
      fs.writeFileSync(outJson, JSON.stringify(summary, null, 2));
    }
    console.log(`FINAL_SUMMARY ${JSON.stringify(summary)}`);
    try { bot.quit(); } catch (_) {}
    setTimeout(() => process.exit(0), 400);
  }

  const rl = readline.createInterface({ input: process.stdin });
  rl.on('line', async (line) => {
    const parts = line.trim().split(/\s+/);
    const cmd = parts[0];
    if (cmd === 'WAIT_CHUNK') {
      const cx = parseInt(parts[1], 10);
      const cz = parseInt(parts[2], 10);
      const timeoutMs = parseInt(parts[3] || '15000', 10);
      const key = chunkKey(cx, cz);
      const deadline = Date.now() + timeoutMs;
      while (Date.now() < deadline) {
        if (decodedChunks.has(key) && bot.world && bot.world.getColumn(cx, cz)) {
          console.log(`CHUNK_READY ${cx} ${cz} true`);
          return;
        }
        await sleep(100);
      }
      console.log(`CHUNK_READY ${cx} ${cz} false loadedPacket=${decodedChunks.has(key)} hasCol=${!!(bot.world && bot.world.getColumn(cx, cz))}`);
    } else if (cmd === 'CHECK_BLOCK') {
      const bx = parseInt(parts[1], 10);
      const by = parseInt(parts[2], 10);
      const bz = parseInt(parts[3], 10);
      const expected = parts[4] || '';
      const blk = bot.blockAt(new Vec3(bx, by, bz));
      const actual = blk ? blk.name : 'null';
      const skyLight = blk ? blk.skyLight : -1;
      const blockLight = blk ? blk.light : -1;
      const biomeId = blk && blk.biome ? blk.biome.id : -1;
      const cx = Math.floor(bx / 16);
      const cz = Math.floor(bz / 16);
      const colLoaded = !!(bot.world && bot.world.getColumn(cx, cz));
      const match = expected ? (actual === expected) : (actual !== 'null');
      console.log(`BLOCK_RESULT ${JSON.stringify({ x: bx, y: by, z: bz, expected, actual, match, colLoaded, skyLight, blockLight, biomeId })}`);
    } else if (cmd === 'STATS') {
      console.log(`VALIDATOR_STATS ${JSON.stringify(buildStats())}`);
    } else if (cmd === 'QUIT') {
      finishValidator();
    }
  });

  process.on('SIGINT', finishValidator);
  process.on('SIGTERM', finishValidator);
  return;
}

// ============================================================================
// Mode 2: High-VD Fleet Stress + Flight + Teleport + Churn Bots
// ============================================================================
const bots = [];
let flightTimer = null;
let flightActive = false;
let flightSpeedBps = 0;
let shuttingDown = false;
let churnReconnectsCompleted = 0;
let churnDisconnectsCompleted = 0;

function createBotState(idx) {
  return {
    idx,
    username: `${prefix}${String(idx).padStart(3, '0')}`,
    bot: null,
    online: false,
    spawned: false,
    initialSpawnReported: false,
    kicked: false,
    kickReasons: [],
    errors: [],
    x: 0,
    y: 160,
    z: 0,
    loadedChunks: new Set(),
    peakLoadedChunks: 0,
    totalChunksReceived: 0,
    totalChunksUnloaded: 0,
    flightTicks: 0,
    elytraWallTicks: 0,
    insideVoidTicks: 0,
    lookaheadSum: 0,
    rubberbands: 0,
    intentionalDisconnect: false
  };
}

function attachBot(state) {
  state.intentionalDisconnect = false;
  state.loadedChunks.clear();
  const bot = mineflayer.createBot({
    host,
    port,
    username: state.username,
    auth: 'offline',
    version: mcVersion,
    viewDistance,
    physicsEnabled: false,
    respawn: true,
    hideErrors: false,
    checkTimeoutInterval: 60 * 1000
  });
  state.bot = bot;

  bot.once('login', () => {
    for (const p of WORLD_PACKETS_TO_STRIP) {
      bot._client.removeAllListeners(p);
    }
    bot._client.on('map_chunk', (packet) => {
      state.totalChunksReceived++;
      state.loadedChunks.add(chunkKey(packet.x, packet.z));
      if (state.loadedChunks.size > state.peakLoadedChunks) {
        state.peakLoadedChunks = state.loadedChunks.size;
      }
    });
    bot._client.on('unload_chunk', (packet) => {
      state.totalChunksUnloaded++;
      const cx = packet.chunkX !== undefined ? packet.chunkX : packet.x;
      const cz = packet.chunkZ !== undefined ? packet.chunkZ : packet.z;
      if (cx !== undefined && cz !== undefined) {
        state.loadedChunks.delete(chunkKey(cx, cz));
      }
    });
    bot._client.on('error', (err) => {
      if (!state.intentionalDisconnect && !shuttingDown) {
        state.errors.push(`client: ${err && err.message ? err.message : String(err)}`);
      }
    });
  });

  bot.on('forcedMove', () => {
    if (bot.entity && bot.entity.position) {
      const nx = bot.entity.position.x;
      const ny = bot.entity.position.y;
      const nz = bot.entity.position.z;
      if (flightActive && (Math.abs(nz - state.z) > 3.0 || Math.abs(nx - state.x) > 3.0)) {
        state.rubberbands++;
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
    if (!state.initialSpawnReported) {
      state.initialSpawnReported = true;
      const online = bots.filter((b) => b.initialSpawnReported).length;
      console.log(`[soak-fleet] ${state.username} spawned (${online}/${count})`);
      if (online === count) {
        console.log('READY_ALL_SPAWNED');
      }
    }
  });

  bot.on('kicked', (reason) => {
    state.online = false;
    if (!state.intentionalDisconnect && !shuttingDown) {
      state.kicked = true;
      const msg = typeof reason === 'string' ? reason : JSON.stringify(reason);
      state.kickReasons.push(msg);
      console.error(`[soak-fleet] ${state.username} kicked: ${msg}`);
    }
  });

  bot.on('end', () => {
    state.online = false;
  });

  bot.on('error', (err) => {
    if (!state.intentionalDisconnect && !shuttingDown) {
      state.errors.push(`bot: ${err && err.message ? err.message : String(err)}`);
    }
  });
}

function sendFlightTick(state, stepZ) {
  if (!state.online || !state.bot?._client || state.bot._client.state !== 'play') return;
  state.z += stepZ;
  if (state.bot.entity && state.bot.entity.position) {
    state.bot.entity.position.set(state.x, state.y, state.z);
  }
  try {
    state.bot._client.write('position_look', {
      x: state.x,
      y: state.y,
      z: state.z,
      yaw: 0,
      pitch: 0,
      onGround: false,
      flags: { onGround: false, hasHorizontalCollision: false }
    });
    if (hasTickEnd) {
      state.bot._client.write('tick_end', {});
    }
  } catch (_) {
    return;
  }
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
  let wall = false;
  for (let d = 1; d <= Math.min(3, viewDistance); d++) {
    if (!state.loadedChunks.has(chunkKey(cx, cz + d))) {
      wall = true;
      break;
    }
  }
  if (wall) state.elytraWallTicks++;
}

function buildFleetStats() {
  let onlineCount = 0;
  let totalKicks = 0;
  let totalErrors = 0;
  let totalRx = 0;
  let totalUnloaded = 0;
  let maxLoaded = 0;
  let minLoaded = Number.MAX_SAFE_INTEGER;
  let sumLoaded = 0;
  let totalTicks = 0;
  let totalWalls = 0;
  let totalVoid = 0;
  let totalLookahead = 0;
  let totalRubberbands = 0;
  const perBot = [];

  for (const s of bots) {
    if (s.online) onlineCount++;
    if (s.kicked) totalKicks++;
    totalErrors += s.errors.length;
    totalRx += s.totalChunksReceived;
    totalUnloaded += s.totalChunksUnloaded;
    const cur = s.loadedChunks.size;
    if (cur > maxLoaded) maxLoaded = cur;
    if (cur < minLoaded) minLoaded = cur;
    sumLoaded += cur;
    totalTicks += s.flightTicks;
    totalWalls += s.elytraWallTicks;
    totalVoid += s.insideVoidTicks;
    totalLookahead += s.lookaheadSum;
    totalRubberbands += s.rubberbands;
    perBot.push({
      username: s.username,
      online: s.online,
      kicked: s.kicked,
      kickReasons: s.kickReasons.slice(0, 3),
      errors: s.errors.slice(0, 3),
      loadedChunks: cur,
      peakLoadedChunks: s.peakLoadedChunks,
      totalChunksReceived: s.totalChunksReceived,
      totalChunksUnloaded: s.totalChunksUnloaded,
      flightTicks: s.flightTicks,
      elytraWallPct: s.flightTicks ? +((100.0 * s.elytraWallTicks) / s.flightTicks).toFixed(2) : 0,
      insideVoidPct: s.flightTicks ? +((100.0 * s.insideVoidTicks) / s.flightTicks).toFixed(2) : 0,
      meanLookahead: s.flightTicks ? +(s.lookaheadSum / s.flightTicks).toFixed(2) : 0,
      rubberbands: s.rubberbands
    });
  }

  return {
    mode: 'fleet',
    count,
    viewDistance,
    onlineCount,
    totalKicks,
    totalErrors,
    totalChunksReceived: totalRx,
    totalChunksUnloaded: totalUnloaded,
    meanLoadedChunks: bots.length ? +(sumLoaded / bots.length).toFixed(1) : 0,
    minLoadedChunks: bots.length ? minLoaded : 0,
    maxLoadedChunks: maxLoaded,
    flightTicks: totalTicks,
    elytraWallPct: totalTicks ? +((100.0 * totalWalls) / totalTicks).toFixed(2) : 0,
    insideVoidPct: totalTicks ? +((100.0 * totalVoid) / totalTicks).toFixed(2) : 0,
    meanLookahead: totalTicks ? +(totalLookahead / totalTicks).toFixed(2) : 0,
    totalRubberbands,
    churnDisconnectsCompleted,
    churnReconnectsCompleted,
    perBot
  };
}

function stopFlight() {
  flightActive = false;
  if (flightTimer) {
    clearInterval(flightTimer);
    flightTimer = null;
  }
}

function finishFleet() {
  if (shuttingDown) return;
  shuttingDown = true;
  stopFlight();
  const summary = buildFleetStats();
  if (outJson) {
    fs.writeFileSync(outJson, JSON.stringify(summary, null, 2));
  }
  console.log(`FINAL_SUMMARY ${JSON.stringify(summary)}`);
  for (const s of bots) {
    s.intentionalDisconnect = true;
    try { if (s.bot) s.bot.quit(); } catch (_) {}
  }
  setTimeout(() => process.exit(0), 500);
}

const rl = readline.createInterface({ input: process.stdin });
rl.on('line', async (line) => {
  const parts = line.trim().split(/\s+/);
  const cmd = parts[0];
  if (cmd === 'FLY') {
    stopFlight();
    flightSpeedBps = parseFloat(parts[1] || '24.0');
    const durationS = parseFloat(parts[2] || '60.0');
    const stepZ = flightSpeedBps * (TICK_MS / 1000.0);
    flightActive = true;
    const startMs = Date.now();
    console.log(`FLIGHT_STARTED speed=${flightSpeedBps} duration=${durationS}`);
    flightTimer = setInterval(() => {
      if (!flightActive) return;
      for (const s of bots) {
        sendFlightTick(s, stepZ);
      }
      if (Date.now() - startMs >= durationS * 1000) {
        stopFlight();
        console.log(`FLIGHT_FINISHED ${JSON.stringify(buildFleetStats())}`);
      }
    }, TICK_MS);
  } else if (cmd === 'STOP_FLY') {
    stopFlight();
    console.log('FLIGHT_STOPPED');
  } else if (cmd === 'CHURN') {
    const churnCount = Math.min(bots.length, parseInt(parts[1] || '4', 10));
    const cycles = parseInt(parts[2] || '3', 10);
    const pauseMs = parseInt(parts[3] || '1500', 10);
    for (let c = 0; c < cycles; c++) {
      for (let i = 0; i < churnCount; i++) {
        const s = bots[i];
        s.intentionalDisconnect = true;
        try { if (s.bot) s.bot.quit(); } catch (_) {}
        churnDisconnectsCompleted++;
      }
      await sleep(pauseMs);
      for (let i = 0; i < churnCount; i++) {
        attachBot(bots[i]);
        churnReconnectsCompleted++;
        await sleep(150);
      }
      await sleep(pauseMs);
    }
    console.log(`CHURN_DONE disconnects=${churnDisconnectsCompleted} reconnects=${churnReconnectsCompleted}`);
  } else if (cmd === 'STATS') {
    const st = buildFleetStats();
    console.log(`FLEET_STATS ${JSON.stringify({
      onlineCount: st.onlineCount,
      totalKicks: st.totalKicks,
      totalErrors: st.totalErrors,
      totalChunksReceived: st.totalChunksReceived,
      totalChunksUnloaded: st.totalChunksUnloaded,
      meanLoadedChunks: st.meanLoadedChunks,
      minLoadedChunks: st.minLoadedChunks,
      maxLoadedChunks: st.maxLoadedChunks,
      elytraWallPct: st.elytraWallPct,
      insideVoidPct: st.insideVoidPct,
      meanLookahead: st.meanLookahead
    })}`);
  } else if (cmd === 'QUIT') {
    finishFleet();
  }
});

(async () => {
  for (let i = 0; i < count; i++) {
    const s = createBotState(i);
    bots.push(s);
    attachBot(s);
    await sleep(joinDelayMs);
  }
})();

process.on('SIGINT', finishFleet);
process.on('SIGTERM', finishFleet);
