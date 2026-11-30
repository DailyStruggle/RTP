#!/usr/bin/env node
'use strict';

/**
 * Headless Minecraft 26.3 (protocol 777) protocol client for live two-node
 * GoldLeaf + Quicksilver zero-loading-screen seam-crossing verification.
 *
 * Verifies:
 *  - Clean HANDSHAKE -> LOGIN -> CONFIG -> PLAY through Quicksilver onto shard-a
 *  - Live KeepAlive liveness in PLAY state across shard hops
 *  - ZERO StartUpdatePacket (0x78, StartConfiguration) during seamless shard swaps
 *  - ZERO unexpected DisconnectPacket (0x20) during seamless shard swaps
 */

const net = require('net');
const zlib = require('zlib');
const crypto = require('crypto');

const args = process.argv.slice(2);
function getArg(name, fallback) {
  const idx = args.indexOf(name);
  return idx >= 0 && idx + 1 < args.length ? args[idx + 1] : fallback;
}

const HOST = getArg('--host', '127.0.0.1');
const PORT = parseInt(getArg('--port', '25565'), 10);
const USERNAME = getArg('--username', 'QuicksilverBot');
const PROTOCOL = parseInt(getArg('--protocol', '777'), 10);
const STAY_SECONDS = parseInt(getArg('--stay-seconds', '25'), 10);
const READY_FILE = getArg('--ready-file', '');

function offlineUuid(username) {
  const hash = crypto.createHash('md5').update('OfflinePlayer:' + username, 'utf8').digest();
  hash[6] = (hash[6] & 0x0f) | 0x30;
  hash[8] = (hash[8] & 0x3f) | 0x80;
  return hash;
}

function formatUuid(buf) {
  const hex = buf.toString('hex');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

function writeVarInt(value) {
  const out = [];
  let v = value >>> 0;
  while (true) {
    if ((v & ~0x7f) === 0) {
      out.push(v);
      break;
    }
    out.push((v & 0x7f) | 0x80);
    v >>>= 7;
  }
  return Buffer.from(out);
}

function readVarInt(buf, offset) {
  let numRead = 0;
  let result = 0;
  while (true) {
    if (offset + numRead >= buf.length) return null;
    const byte = buf[offset + numRead];
    result |= (byte & 0x7f) << (7 * numRead);
    numRead++;
    if (numRead > 5) throw new Error('VarInt too big');
    if ((byte & 0x80) === 0) {
      return { value: result | 0, size: numRead };
    }
  }
}

function writeString(str) {
  const data = Buffer.from(str, 'utf8');
  return Buffer.concat([writeVarInt(data.length), data]);
}

const uuidBytes = offlineUuid(USERNAME);
const uuidStr = formatUuid(uuidBytes);

let state = 'LOGIN';
let compressionThreshold = -1;
let recvBuf = Buffer.alloc(0);

const stats = {
  username: USERNAME,
  uuid: uuidStr,
  protocol: PROTOCOL,
  loginSuccess: false,
  configFinishedCount: 0,
  joinGameCount: 0,
  initialEntityId: null,
  respawnCount: 0,
  startConfigCount: 0,
  playKeepAliveCount: 0,
  playPacketsReceived: 0,
  addEntityCount: 0,
  addEntityUuids: [],
  disconnectReason: null,
  error: null
};

const socket = net.createConnection({ host: HOST, port: PORT });

function sendPacket(packetId, payload = Buffer.alloc(0)) {
  const body = Buffer.concat([writeVarInt(packetId), payload]);
  let framed;
  if (compressionThreshold >= 0) {
    if (body.length >= compressionThreshold) {
      const compressed = zlib.deflateSync(body);
      const dataLen = writeVarInt(body.length);
      const inner = Buffer.concat([dataLen, compressed]);
      framed = Buffer.concat([writeVarInt(inner.length), inner]);
    } else {
      const inner = Buffer.concat([writeVarInt(0), body]);
      framed = Buffer.concat([writeVarInt(inner.length), inner]);
    }
  } else {
    framed = Buffer.concat([writeVarInt(body.length), body]);
  }
  socket.write(framed);
}

function handlePacket(packetId, data) {
  if (state === 'LOGIN') {
    if (packetId === 0x00) {
      stats.disconnectReason = data.toString('utf8');
      console.error(`[BOT] LOGIN disconnect: ${stats.disconnectReason}`);
      socket.end();
      return;
    }
    if (packetId === 0x03) {
      const thr = readVarInt(data, 0);
      compressionThreshold = thr ? thr.value : -1;
      console.log(`[BOT] Compression threshold set to ${compressionThreshold}`);
      return;
    }
    if (packetId === 0x02) {
      stats.loginSuccess = true;
      console.log(`[BOT] LOGIN success (uuid=${uuidStr}), sending LoginAcknowledged -> CONFIG`);
      sendPacket(0x03);
      state = 'CONFIG';
      return;
    }
    return;
  }

  if (state === 'CONFIG') {
    if (packetId === 0x02) {
      stats.disconnectReason = data.toString('utf8');
      console.error(`[BOT] CONFIG disconnect: ${stats.disconnectReason}`);
      socket.end();
      return;
    }
    if (packetId === 0x04) {
      // KeepAlive in CONFIG
      sendPacket(0x04, data);
      return;
    }
    if (packetId === 0x0F) {
      // KnownPacks (MC 26.3 clientbound 0x0F) -> reply serverbound 0x07 with empty list
      console.log('[BOT] CONFIG KnownPacks received -> replying empty KnownPacks');
      sendPacket(0x07, writeVarInt(0));
      return;
    }
    if (packetId === 0x03) {
      // FinishedUpdate -> reply serverbound 0x03 -> PLAY
      stats.configFinishedCount++;
      console.log(`[BOT] CONFIG FinishedUpdate (#${stats.configFinishedCount}) -> entering PLAY`);
      sendPacket(0x03);
      state = 'PLAY';
      return;
    }
    return;
  }

  if (state === 'PLAY') {
    stats.playPacketsReceived++;
    if (packetId === 0x01) {
      // ClientboundAddEntityPacket (MC 26.3: VarInt entityId, 16-byte UUID, ...)
      const eidRes = readVarInt(data, 0);
      if (eidRes && data.length >= eidRes.size + 16) {
        const entityUuid = formatUuid(data.subarray(eidRes.size, eidRes.size + 16));
        stats.addEntityCount++;
        if (!stats.addEntityUuids.includes(entityUuid)) {
          stats.addEntityUuids.push(entityUuid);
        }
      }
      return;
    }
    if (packetId === 0x0B) {
      // ClientboundChunkBatchFinishedPacket (MC 26.3) -> ServerboundChunkBatchReceivedPacket (0x0A, float chunksPerTick)
      const ack = Buffer.alloc(4);
      ack.writeFloatBE(20.0, 0);
      sendPacket(0x0A, ack);
      return;
    }
    if (packetId === 0x32) {
      // JoinGamePacket (MC 26.3)
      stats.joinGameCount++;
      if (data.length >= 4 && stats.initialEntityId === null) {
        stats.initialEntityId = data.readInt32BE(0);
      }
      console.log(`[BOT] PLAY JoinGame (#${stats.joinGameCount}, entityId=${stats.initialEntityId})`);
      if (READY_FILE && stats.joinGameCount === 1) {
        require('fs').writeFileSync(READY_FILE, JSON.stringify({ uuid: uuidStr, entityId: stats.initialEntityId }));
      }
      return;
    }
    if (packetId === 0x2D) {
      // KeepAlivePacket (MC 26.3 clientbound 0x2D -> serverbound 0x1C)
      stats.playKeepAliveCount++;
      sendPacket(0x1C, data);
      return;
    }
    if (packetId === 0x54) {
      stats.respawnCount++;
      console.log(`[BOT] PLAY Respawn (#${stats.respawnCount})`);
      return;
    }
    if (packetId === 0x78) {
      // StartUpdatePacket (StartConfiguration) - MUST BE ZERO during seamless transfer!
      stats.startConfigCount++;
      console.log(`[BOT] PLAY StartConfiguration (#${stats.startConfigCount}) received!`);
      // Still reply so connection stays alive if fallback happens
      sendPacket(0x10);
      state = 'CONFIG';
      return;
    }
    if (packetId === 0x20) {
      stats.disconnectReason = data.toString('utf8');
      console.error(`[BOT] PLAY disconnect: ${stats.disconnectReason}`);
      socket.end();
      return;
    }
  }
}

socket.on('connect', () => {
  console.log(`[BOT] Connected to ${HOST}:${PORT} as ${USERNAME} (protocol ${PROTOCOL})`);
  // Handshake (0x00)
  const portBuf = Buffer.alloc(2);
  portBuf.writeUInt16BE(PORT, 0);
  const hsPayload = Buffer.concat([
    writeVarInt(PROTOCOL),
    writeString(HOST),
    portBuf,
    writeVarInt(2) // LOGIN
  ]);
  sendPacket(0x00, hsPayload);

  // ServerLogin (0x00): username + uuid
  sendPacket(0x00, Buffer.concat([writeString(USERNAME), uuidBytes]));
});

socket.on('data', (chunk) => {
  recvBuf = Buffer.concat([recvBuf, chunk]);
  while (recvBuf.length > 0) {
    const lenRes = readVarInt(recvBuf, 0);
    if (!lenRes) break;
    const totalLen = lenRes.size + lenRes.value;
    if (recvBuf.length < totalLen) break;
    const rawFrame = recvBuf.subarray(lenRes.size, totalLen);
    recvBuf = recvBuf.subarray(totalLen);

    let payload = rawFrame;
    if (compressionThreshold >= 0) {
      const dataLenRes = readVarInt(rawFrame, 0);
      if (!dataLenRes) continue;
      const bodySlice = rawFrame.subarray(dataLenRes.size);
      if (dataLenRes.value > 0) {
        payload = zlib.inflateSync(bodySlice);
      } else {
        payload = bodySlice;
      }
    }
    const idRes = readVarInt(payload, 0);
    if (!idRes) continue;
    const packetData = payload.subarray(idRes.size);
    try {
      handlePacket(idRes.value, packetData);
    } catch (err) {
      stats.error = String(err);
      console.error('[BOT] Packet error:', err);
    }
  }
});

socket.on('error', (err) => {
  stats.error = String(err);
  console.error('[BOT] Socket error:', err.message);
});

socket.on('close', () => {
  console.log('BOT_RESULT=' + JSON.stringify(stats));
  process.exit(stats.error || stats.disconnectReason ? 1 : 0);
});

setTimeout(() => {
  console.log(`[BOT] Stay window (${STAY_SECONDS}s) complete, closing cleanly.`);
  socket.end();
}, STAY_SECONDS * 1000);
