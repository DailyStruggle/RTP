#!/usr/bin/env node
// Player-side probe for run-version-sweep.sh: join one server, run /rtp, and
// report what the client saw as one `RESULT {...}` JSON line.
//
//   node version-probe.js <host> <port> <version> <username> <phase>
//
// phase=effects  expects a landing teleport plus all post-teleport / pre-teleport
//                visual & audio effect packets: SOUND, NOTE, PARTICLE, POTION,
//                TITLE (set_title_time, set_title_text, set_title_subtitle),
//                actionbar (action_bar / system_chat / pre-1.19 chat pos 2),
//                GLIDE (entity_metadata 0x80), FIREWORK (spawn_entity), plus
//                preteleport console and postteleport player COMMAND chat.
// phase=death    enables keepInventory so vanilla DEATH cannot satisfy
//                drop_inventory or drop_exp, grants the op bot an item and XP
//                levels before /rtp, then expects the landing teleport,
//                DROP_INVENTORY, DROP_EXP, DEATH, respawn, and the preteleport
//                + death-stage console COMMAND chat.
//                Optional EXPECT_BOSSBAR=1 (or --bossbar) also asserts boss_bar.
//
// A "busy" reply (e.g. a reload still running) is retried a few times.
//
// Exit 0 = every required observation seen, 1 = missing observation or
// timeout, 2 = kicked / connection error.
const mineflayer = require('mineflayer');
const {
  attachEffectCollector,
  evaluateEffectAssertions
} = require('./effect-assertions');

const argv = process.argv.slice(2);
const expectBossbar = argv.includes('--bossbar') || process.env.EXPECT_BOSSBAR === '1';
const positional = argv.filter((a) => !a.startsWith('--'));
const [host, portArg, version, username, phase] = positional;
const port = parseInt(portArg || '25598', 10);
const LAND_MIN_BLOCKS = 100;
const SETTLE_MS = 8000;
const TIMEOUT_MS = 90000;
const BUSY_RETRIES = 5;
const BUSY_RETRY_MS = 5000;

const seen = {
  landed: false, landedMs: null, at: null,
  respawnAt: null, respawnToLandBlocks: null,
  chat: []
};
let start = 0;
let origin = null;
let landedPos = null;
let finished = false;
let busyRetries = 0;

const bot = mineflayer.createBot({ host, port, username, version, auth: 'offline' });
// Minecraft 26.3+ ServerGamePacketListenerImpl.handleMovePlayer enforces
// at most one position-bearing move packet per client tick, resetting
// receivedPositionThisTick only on ServerboundClientTickEndPacket (tick_end).
// Mineflayer 4.39.0 does not emit tick_end, so send one after each move packet.
const origWrite = bot._client.write.bind(bot._client);
const hasTickEnd = !!(require('minecraft-data')(version)?.protocol?.play?.toServer?.types?.packet_tick_end);
bot._client.write = function (name, params) {
  const res = origWrite(name, params);
  if (hasTickEnd && bot._client.state === 'play' && (name === 'position' || name === 'position_look' || name === 'look' || name === 'flying')) {
    origWrite('tick_end', {});
  }
  return res;
};

const telemetry = attachEffectCollector(bot, {
  mcVersion: version,
  isActive: () => Boolean(start),
  isParticleActive: () => seen.landed
});

function finish(code, why) {
  if (finished) return;
  finished = true;

  const requiredKeys = phase === 'death'
    ? ['drop_inventory', 'drop_exp', 'death', 'respawn', 'command_console', 'command_death']
    : [
        'sound', 'note', 'particle', 'potion',
        'title', 'subtitle', 'title_time', 'actionbar',
        'glide', 'firework',
        'command_console', 'command_player'
      ];
  if (expectBossbar) {
    requiredKeys.push('bossbar');
  }

  const verdict = evaluateEffectAssertions(telemetry, {
    required: requiredKeys,
    expectedTitle: phase === 'effects' ? (process.env.EXPECT_TITLE || 'SweepTitle') : undefined,
    expectedSubtitle: phase === 'effects' ? (process.env.EXPECT_SUBTITLE || 'SweepSub') : undefined,
    expectedActionbar: phase === 'effects' ? (process.env.EXPECT_ACTIONBAR || 'SweepActionbar') : undefined,
    respawned: seen.respawnAt !== null
  });

  const missing = [];
  if (!seen.landed) missing.push('landed');
  for (const k of verdict.missing) missing.push(k);
  if (code === 0 && missing.length) code = 1;

  seen.chat = seen.chat.slice(-12);
  const summary = verdict.summary;
  console.log('RESULT ' + JSON.stringify({
    phase,
    version,
    code,
    why: why || (missing.length ? 'missing ' + missing.join(',') : 'ok'),
    missing,
    failures: verdict.failures,
    ...seen,
    sounds: summary.soundCount,
    notes: summary.noteCount,
    particles: summary.particleCount,
    potions: summary.potionCount,
    titles: summary.titleCount,
    subtitles: summary.subtitleCount,
    titleTimings: summary.titleTimeCount,
    actionbars: summary.actionbarCount,
    bossBars: summary.bossBarCount,
    glide: summary.glideCount > 0,
    fireworkEntity: summary.fireworkCount > 0,
    droppedItems: summary.droppedItemCount,
    droppedExpOrbs: summary.droppedExpOrbCount,
    experienceReset: summary.experienceReset,
    consoleCmd: summary.commands.console,
    playerCmd: summary.commands.player,
    deathCmd: summary.commands.death,
    died: summary.deathCount > 0,
    effects: summary
  }));
  try { bot.quit(); } catch (_) { /* already closed */ }
  setTimeout(() => process.exit(code), 500);
}

function onLanding() {
  landedPos = bot.entity.position.clone();
  seen.landed = true;
  seen.landedMs = Date.now() - start;
  seen.at = [Math.round(landedPos.x), Math.round(landedPos.y), Math.round(landedPos.z)];
  if (phase !== 'death') setTimeout(() => finish(0), SETTLE_MS);
}

bot.once('spawn', () => {
  if (phase === 'death') {
    // Enable keepInventory (both camelCase for <=1.21.10 and snake_case for
    // 1.21.11+/26.x) so vanilla DEATH drops neither items nor XP and does not
    // reset XP on respawn; DROP_INVENTORY and DROP_EXP must emit those packets
    // themselves.
    setTimeout(() => {
      if (finished) return;
      bot.chat('/gamerule keepInventory true');
      bot.chat('/gamerule keep_inventory true');
    }, 1000);
    // Seed an item and XP levels before /rtp so DROP_INVENTORY and DROP_EXP emit
    // observable item/XP-orb spawn and experience reset packets on landing.
    setTimeout(() => {
      if (finished) return;
      bot.chat('/give @s minecraft:stone 1');
      bot.chat('/xp add @s 5 levels');
    }, 1500);
  }
  setTimeout(() => {
    if (finished) return;
    origin = bot.entity.position.clone();
    start = Date.now();
    // Bare /rtp opens the bundled GUI addon's region picker instead.
    bot.chat('/rtp region=default');
  }, 3000);
});

bot.on('forcedMove', () => {
  if (!start || seen.landed || !origin) return;
  if (bot.entity.position.distanceTo(origin) < LAND_MIN_BLOCKS) return;
  onLanding();
});

let respawnSeen = false;
bot.on('spawn', () => {
  if (telemetry.deaths.length === 0 || respawnSeen) return;
  respawnSeen = true;
  // 'spawn' can fire before the respawn position packet; read it a bit later.
  setTimeout(() => {
    const p = bot.entity.position;
    seen.respawnAt = [Math.round(p.x), Math.round(p.y), Math.round(p.z)];
    if (landedPos) seen.respawnToLandBlocks = Math.round(p.distanceTo(landedPos));
    setTimeout(() => finish(0), 2000);
  }, 2000);
});

bot.on('message', (m) => {
  const s = m.toString();
  if (!start) return;
  seen.chat.push(s);
  if (!seen.landed && /\bbusy\b|could not find a safe location/i.test(s) && busyRetries < BUSY_RETRIES) {
    busyRetries++;
    setTimeout(() => { if (!seen.landed && !finished) bot.chat('/rtp region=default'); }, BUSY_RETRY_MS);
  }
});

bot.on('kicked', (r) => { seen.chat.push('kicked: ' + JSON.stringify(r)); finish(2, 'kicked'); });
bot.on('error', (e) => { seen.chat.push('error: ' + e.message); finish(2, 'error ' + e.message); });
bot.on('end', (r) => finish(2, 'connection ended: ' + r));
setTimeout(() => finish(1, 'timeout'), TIMEOUT_MS);
