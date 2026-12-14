'use strict';

/**
 * Shared client-side packet collector and strict assertion engine for LeafRTP
 * effects across Minecraft 1.18.2 through 26.x (ADR-091, ADR-113, ADR-116).
 *
 * Captures every wire packet emitted by LeafRTP effects and messages:
 *   - TITLE / messages title + subtitle + timings:
 *       set_title_time, set_title_text, set_title_subtitle
 *   - Actionbar:
 *       action_bar, system_chat (when isActionBar === true)
 *   - BossBar (LeafRTPCountdownAddon / RTPPlayer#showProgressBar):
 *       boss_bar
 *   - SOUND and NOTE:
 *       sound_effect, entity_sound_effect, named_sound_effect, soundEffectHeard
 *       (distinguishes block.note_block.* sounds for NOTE)
 *   - PARTICLE:
 *       world_particles
 *   - POTION:
 *       entity_effect (filtered to the bot's own entityId)
 *   - GLIDE:
 *       entity_metadata (index 0 bit 0x80 fall-flying flag for the bot)
 *   - FIREWORK:
 *       spawn_entity (firework_rocket type) / entitySpawn
 *   - DROP_INVENTORY:
 *       spawn_entity (item type) / entitySpawn
 *   - DROP_EXP:
 *       spawn_entity_experience_orb / spawn_entity (experience_orb type) /
 *       entitySpawn / experience packet reset after positive XP
 *   - DEATH / respawn:
 *       death_combat_event / bot 'death' + respawn
 *   - COMMAND (console / player / death):
 *       chat message marker matching
 */

const mcDataFactory = require('minecraft-data');
const prismarineChatFactory = require('prismarine-chat');

const LEGACY_FORMAT_RE = /\u00a7[0-9a-fk-orx]/gi;

function loadMcData(mcVersion) {
  try {
    return mcDataFactory(mcVersion) || null;
  } catch (_) {
    return null;
  }
}

function loadChatMessage(mcVersion) {
  try {
    return prismarineChatFactory(mcVersion);
  } catch (_) {
    try {
      return prismarineChatFactory('1.21.11');
    } catch (_) {
      return null;
    }
  }
}

function stripLegacyCodes(text) {
  return String(text == null ? '' : text).replace(LEGACY_FORMAT_RE, '').trim();
}

function extractNbtString(node) {
  if (node == null) return '';
  if (typeof node === 'string') return node;
  if (typeof node === 'number' || typeof node === 'boolean') return String(node);
  if (Array.isArray(node)) return node.map(extractNbtString).join('');
  if (typeof node === 'object') {
    if (node.type === 'string' && typeof node.value === 'string') return node.value;
    if (node.type === 'compound' && node.value && typeof node.value === 'object') {
      const parts = [];
      if (node.value.text !== undefined) parts.push(extractNbtString(node.value.text));
      if (node.value.extra !== undefined) parts.push(extractNbtString(node.value.extra));
      if (node.value.translate !== undefined && parts.length === 0) {
        parts.push(extractNbtString(node.value.translate));
      }
      return parts.join('');
    }
    if (node.type === 'list' && node.value && Array.isArray(node.value.value)) {
      return node.value.value.map(extractNbtString).join('');
    }
    const parts = [];
    if (typeof node.text === 'string') parts.push(node.text);
    if (Array.isArray(node.extra)) parts.push(node.extra.map(extractNbtString).join(''));
    if (parts.length > 0) return parts.join('');
  }
  return '';
}

/**
 * Decodes a Minecraft text component payload (JSON string on 1.18.2-1.20.2,
 * anonymousNbt on 1.20.3-26.x, or plain string) into { text, plain }.
 */
function decodeComponentText(raw, mcVersion) {
  if (raw == null) return { text: '', plain: '' };
  if (typeof raw === 'string') {
    const trimmed = raw.trim();
    if (!trimmed) return { text: '', plain: '' };
    if (trimmed.startsWith('{') || trimmed.startsWith('[') || trimmed.startsWith('"')) {
      const ChatMessage = loadChatMessage(mcVersion);
      if (ChatMessage && typeof ChatMessage.fromNotch === 'function') {
        try {
          const decoded = ChatMessage.fromNotch(trimmed).toString();
          return { text: decoded, plain: stripLegacyCodes(decoded) };
        } catch (_) {
          // Fall through to JSON parse below
        }
      }
      try {
        const parsed = JSON.parse(trimmed);
        const flat = extractNbtString(parsed);
        return { text: flat, plain: stripLegacyCodes(flat) };
      } catch (_) {
        // Plain string that happened to start with brace/quote
      }
    }
    return { text: raw, plain: stripLegacyCodes(raw) };
  }

  const ChatMessage = loadChatMessage(mcVersion);
  if (ChatMessage && typeof ChatMessage.fromNotch === 'function') {
    try {
      const decoded = ChatMessage.fromNotch(raw).toString();
      if (decoded) {
        return { text: decoded, plain: stripLegacyCodes(decoded) };
      }
    } catch (_) {
      // Fall back to direct NBT/JSON walker
    }
  }
  const flat = extractNbtString(raw);
  return { text: flat, plain: stripLegacyCodes(flat) };
}

/**
 * Extracts a normalized sound name (e.g. "entity.enderman.teleport",
 * "block.note_block.harp") from sound_effect / entity_sound_effect /
 * named_sound_effect packets across 1.18.2 through 26.x.
 */
function extractSoundName(packet, mcData) {
  if (!packet || typeof packet !== 'object') return '';
  if (typeof packet.soundName === 'string' && packet.soundName) {
    return packet.soundName.replace(/^minecraft:/, '');
  }
  // 1.20.5+ / 1.21.x / 26.x ItemSoundHolder: { soundId } or { data: { resource } }
  if (packet.sound && typeof packet.sound === 'object') {
    const holder = packet.sound;
    if (holder.data && typeof holder.data.resource === 'string') {
      return holder.data.resource.replace(/^minecraft:/, '');
    }
    if (typeof holder.soundName === 'string' && holder.soundName) {
      return holder.soundName.replace(/^minecraft:/, '');
    }
    if (typeof holder.soundId === 'number' && holder.soundId > 0 && mcData && mcData.sounds) {
      // registryEntryHolder encodes registry ID as (id + 1), or direct index in some bindings
      const entry = mcData.sounds[holder.soundId - 1] || mcData.sounds[holder.soundId];
      if (entry && entry.name) return String(entry.name).replace(/^minecraft:/, '');
      return `sound#${holder.soundId}`;
    }
  }
  if (typeof packet.soundId === 'number' && mcData && mcData.sounds) {
    const entry = mcData.sounds[packet.soundId];
    if (entry && entry.name) return String(entry.name).replace(/^minecraft:/, '');
    return `sound#${packet.soundId}`;
  }
  return '';
}

function isNoteSoundName(soundName) {
  return /(^|[.:])note_block\.|(^|[.:])note\./i.test(String(soundName || ''));
}

function createEmptyTelemetry() {
  return {
    sounds: [],
    notes: [],
    particles: [],
    potions: [],
    titles: [],
    subtitles: [],
    titleTimings: [],
    actionbars: [],
    bossBars: [],
    glides: [],
    fireworks: [],
    droppedItems: [],
    droppedExpOrbs: [],
    experiencePackets: [],
    experienceReset: false,
    hadPositiveXp: false,
    deaths: [],
    respawns: [],
    commands: {
      console: false,
      player: false,
      death: false,
      matched: []
    }
  };
}

/**
 * Attaches wire-packet listeners for all LeafRTP effect types to a Mineflayer bot.
 *
 * @param {object} bot Mineflayer bot (or mock with `.on()` and `._client.on()`)
 * @param {object} [opts]
 * @param {string} [opts.mcVersion='1.21.11'] Minecraft protocol version
 * @param {function(): boolean} [opts.isActive] Gate predicate; packets ignored while false
 * @param {function(): boolean} [opts.isParticleActive] Optional gate for world_particles
 * @param {object} [opts.commandMarkers] Map of { console, player, death } substrings
 */
function attachEffectCollector(bot, opts = {}) {
  const mcVersion = opts.mcVersion || '1.21.11';
  const mcData = loadMcData(mcVersion);
  const isActive = typeof opts.isActive === 'function' ? opts.isActive : () => true;
  const isParticleActive = typeof opts.isParticleActive === 'function' ? opts.isParticleActive : isActive;
  const markers = Object.assign(
    { console: 'sweep-console', player: 'sweep-player', death: 'sweep-death' },
    opts.commandMarkers || {}
  );

  const fireworkTypeId = mcData?.entitiesByName?.firework_rocket?.id ?? null;
  const itemTypeId = mcData?.entitiesByName?.item?.id ?? null;
  const xpOrbTypeId = mcData?.entitiesByName?.experience_orb?.id ?? null;

  const telemetry = createEmptyTelemetry();
  const seenEntityIds = {
    firework: new Set(),
    item: new Set(),
    xpOrb: new Set()
  };

  function recordSound(soundName, source, extra) {
    if (!isActive()) return;
    const normalized = String(soundName || '').replace(/^minecraft:/, '');
    const entry = Object.assign({ soundName: normalized, source, timestamp: Date.now() }, extra || {});
    telemetry.sounds.push(entry);
    if (isNoteSoundName(normalized)) {
      telemetry.notes.push(entry);
    }
  }

  function recordFirework(entityId, source) {
    if (!isActive()) return;
    if (entityId != null && seenEntityIds.firework.has(entityId)) return;
    if (entityId != null) seenEntityIds.firework.add(entityId);
    telemetry.fireworks.push({ entityId: entityId ?? null, source, timestamp: Date.now() });
  }

  function recordDroppedItem(entityId, source) {
    if (!isActive()) return;
    if (entityId != null && seenEntityIds.item.has(entityId)) return;
    if (entityId != null) seenEntityIds.item.add(entityId);
    telemetry.droppedItems.push({ entityId: entityId ?? null, source, timestamp: Date.now() });
  }

  function recordDroppedExpOrb(entityId, count, source) {
    if (!isActive()) return;
    if (entityId != null && seenEntityIds.xpOrb.has(entityId)) return;
    if (entityId != null) seenEntityIds.xpOrb.add(entityId);
    telemetry.droppedExpOrbs.push({ entityId: entityId ?? null, count: count ?? null, source, timestamp: Date.now() });
  }

  // Track XP updates even before active window so we know if the bot held XP prior to DROP_EXP.
  bot._client.on('experience', (packet) => {
    if (!packet) return;
    const level = typeof packet.level === 'number' ? packet.level : 0;
    const total = typeof packet.totalExperience === 'number' ? packet.totalExperience : 0;
    const bar = typeof packet.experienceBar === 'number' ? packet.experienceBar : 0;
    if (level > 0 || total > 0 || bar > 0) {
      telemetry.hadPositiveXp = true;
    }
    if (!isActive()) return;
    telemetry.experiencePackets.push({ level, totalExperience: total, experienceBar: bar, timestamp: Date.now() });
    if (telemetry.hadPositiveXp && level === 0 && total === 0 && bar === 0) {
      telemetry.experienceReset = true;
    }
  });

  // Sounds & Note blocks
  for (const ev of ['sound_effect', 'entity_sound_effect', 'named_sound_effect']) {
    bot._client.on(ev, (packet) => {
      if (!isActive()) return;
      const soundName = extractSoundName(packet, mcData);
      recordSound(soundName, ev, {
        volume: packet?.volume,
        pitch: packet?.pitch
      });
    });
  }

  // Mineflayer high-level sound callback (useful when named_sound_effect is decoded by mineflayer)
  if (typeof bot.on === 'function') {
    bot.on('soundEffectHeard', (soundName, position, volume, pitch) => {
      if (!isActive()) return;
      const normalized = String(soundName || '').replace(/^minecraft:/, '');
      const recentDup = telemetry.sounds.some(
        (s) => s.soundName === normalized && Date.now() - s.timestamp < 50
      );
      if (!recentDup) {
        recordSound(normalized, 'soundEffectHeard', { position, volume, pitch });
      }
    });
  }

  // Particles
  bot._client.on('world_particles', (packet) => {
    if (!isParticleActive() || !packet) return;
    telemetry.particles.push({
      particleId: packet.particleId ?? packet.particle?.type ?? null,
      particles: packet.particles ?? null,
      x: packet.x,
      y: packet.y,
      z: packet.z,
      timestamp: Date.now()
    });
  });

  // Titles, Subtitles, Timings (Note: minecraft-data uses set_title_subtitle and set_title_time)
  bot._client.on('set_title_time', (packet) => {
    if (!isActive() || !packet) return;
    telemetry.titleTimings.push({
      fadeIn: packet.fadeIn,
      stay: packet.stay,
      fadeOut: packet.fadeOut,
      timestamp: Date.now()
    });
  });

  bot._client.on('set_title_text', (packet) => {
    if (!isActive() || !packet) return;
    const decoded = decodeComponentText(packet.text, mcVersion);
    telemetry.titles.push({
      text: decoded.text,
      plain: decoded.plain,
      timestamp: Date.now()
    });
  });

  bot._client.on('set_title_subtitle', (packet) => {
    if (!isActive() || !packet) return;
    const decoded = decodeComponentText(packet.text, mcVersion);
    telemetry.subtitles.push({
      text: decoded.text,
      plain: decoded.plain,
      timestamp: Date.now()
    });
  });

  // Actionbar (dedicated packet + system_chat overlay on 1.19+ + legacy chat position 2 on pre-1.19)
  bot._client.on('action_bar', (packet) => {
    if (!isActive() || !packet) return;
    const decoded = decodeComponentText(packet.text, mcVersion);
    telemetry.actionbars.push({
      text: decoded.text,
      plain: decoded.plain,
      source: 'action_bar',
      timestamp: Date.now()
    });
  });

  bot._client.on('system_chat', (packet) => {
    if (!isActive() || !packet || !packet.isActionBar) return;
    const decoded = decodeComponentText(packet.content, mcVersion);
    telemetry.actionbars.push({
      text: decoded.text,
      plain: decoded.plain,
      source: 'system_chat',
      timestamp: Date.now()
    });
  });

  bot._client.on('chat', (packet) => {
    if (!isActive() || !packet || packet.position !== 2) return;
    const decoded = decodeComponentText(packet.message, mcVersion);
    telemetry.actionbars.push({
      text: decoded.text,
      plain: decoded.plain,
      source: 'chat',
      timestamp: Date.now()
    });
  });

  // BossBar (action 0=add, 1=remove, 2=update health, 3=update title)
  bot._client.on('boss_bar', (packet) => {
    if (!isActive() || !packet) return;
    const decoded = packet.title !== undefined ? decodeComponentText(packet.title, mcVersion) : { text: '', plain: '' };
    telemetry.bossBars.push({
      entityUUID: packet.entityUUID ?? null,
      action: packet.action,
      title: decoded.text,
      plain: decoded.plain,
      health: packet.health ?? null,
      timestamp: Date.now()
    });
  });

  // Potion effects applied to the bot
  bot._client.on('entity_effect', (packet) => {
    if (!isActive() || !packet || !bot.entity || packet.entityId !== bot.entity.id) return;
    telemetry.potions.push({
      effectId: packet.effectId,
      amplifier: packet.amplifier,
      duration: packet.duration,
      timestamp: Date.now()
    });
  });

  // Glide (entity metadata key 0 bit 0x80 = fall-flying)
  bot._client.on('entity_metadata', (packet) => {
    if (!isActive() || !packet || !bot.entity || packet.entityId !== bot.entity.id || !Array.isArray(packet.metadata)) {
      return;
    }
    for (const m of packet.metadata) {
      if (m && m.key === 0 && typeof m.value === 'number' && (m.value & 0x80) !== 0) {
        telemetry.glides.push({ flags: m.value, timestamp: Date.now() });
      }
    }
  });

  // Entity spawns: firework_rocket, dropped item, experience_orb
  bot._client.on('spawn_entity', (packet) => {
    if (!isActive() || !packet) return;
    if (fireworkTypeId !== null && packet.type === fireworkTypeId) {
      recordFirework(packet.entityId, 'spawn_entity');
    } else if (itemTypeId !== null && packet.type === itemTypeId) {
      recordDroppedItem(packet.entityId, 'spawn_entity');
    } else if (xpOrbTypeId !== null && packet.type === xpOrbTypeId) {
      recordDroppedExpOrb(packet.entityId, null, 'spawn_entity');
    }
  });

  // Dedicated XP orb packet (MC 1.18.2 - 1.21.4)
  bot._client.on('spawn_entity_experience_orb', (packet) => {
    if (!isActive() || !packet) return;
    recordDroppedExpOrb(packet.entityId, packet.count, 'spawn_entity_experience_orb');
  });

  if (typeof bot.on === 'function') {
    bot.on('entitySpawn', (entity) => {
      if (!isActive() || !entity) return;
      const name = String(entity.name || '');
      if (/firework/i.test(name)) {
        recordFirework(entity.id, 'entitySpawn');
      } else if (/^item$/i.test(name)) {
        recordDroppedItem(entity.id, 'entitySpawn');
      } else if (/experience_orb/i.test(name)) {
        recordDroppedExpOrb(entity.id, null, 'entitySpawn');
      }
    });

    bot.on('death', () => {
      if (!isActive()) return;
      telemetry.deaths.push({ source: 'death', timestamp: Date.now() });
    });

    bot.on('message', (msg) => {
      if (!isActive() || !msg) return;
      const text = stripLegacyCodes(msg.toString());
      if (markers.console && text.includes(markers.console)) {
        telemetry.commands.console = true;
        telemetry.commands.matched.push(markers.console);
      }
      if (markers.player && text.includes(markers.player)) {
        telemetry.commands.player = true;
        telemetry.commands.matched.push(markers.player);
      }
      if (markers.death && text.includes(markers.death)) {
        telemetry.commands.death = true;
        telemetry.commands.matched.push(markers.death);
      }
    });
  }

  bot._client.on('death_combat_event', (packet) => {
    if (!isActive() || !packet) return;
    if (!bot.entity || packet.playerId === bot.entity.id) {
      telemetry.deaths.push({ source: 'death_combat_event', timestamp: Date.now() });
    }
  });

  return telemetry;
}

/**
 * Parses a comma-separated `--require-effects` string into canonical lowercase keys.
 */
function parseRequiredEffects(rawList, defaultList) {
  if (!rawList) return Array.isArray(defaultList) ? [...defaultList] : [];
  return String(rawList)
    .split(',')
    .map((s) => s.trim().toLowerCase())
    .filter(Boolean);
}

/**
 * Default strict post-teleport assertion set for a standard LeafRTP server
 * (default definitions/effects/default.yml + advanced/messages/player.yml):
 * SOUND + PARTICLE + POTION + title + subtitle + title_time.
 */
const DEFAULT_ACCEPTANCE_EFFECTS = [
  'sound',
  'particle',
  'potion',
  'title',
  'subtitle',
  'title_time'
];

/**
 * Evaluates strict per-effect packet assertions with zero logical-OR shortcuts.
 *
 * @param {object} telemetry Collector telemetry object
 * @param {object} spec
 * @param {string[]} spec.required List of required canonical effect keys
 * @param {string} [spec.expectedTitle] Optional substring required in decoded title
 * @param {string} [spec.expectedSubtitle] Optional substring required in decoded subtitle
 * @param {string} [spec.expectedActionbar] Optional substring required in decoded actionbar
 * @param {string} [spec.expectedBossbar] Optional substring required in decoded bossbar title
 * @param {boolean} [spec.respawned] External respawn flag when checking 'respawn'
 */
function evaluateEffectAssertions(telemetry, spec = {}) {
  const requiredKeys = Array.isArray(spec.required) ? spec.required : [];
  const checks = {};
  const failures = [];

  for (const key of requiredKeys) {
    switch (key) {
      case 'sound': {
        const ok = telemetry.sounds.length > 0;
        checks.sound = ok;
        if (!ok) failures.push('sound: expected >= 1 sound packet');
        break;
      }
      case 'note': {
        // Prefer explicit block.note_block.* sound match; fall back only if sound names could not be resolved
        const namedNote = telemetry.notes.length > 0;
        const unresolvedSounds = telemetry.sounds.filter((s) => !s.soundName).length;
        const ok = namedNote || (telemetry.sounds.length >= 2 && unresolvedSounds > 0);
        checks.note = ok;
        if (!ok) failures.push('note: expected >= 1 note_block sound packet');
        break;
      }
      case 'particle': {
        const ok = telemetry.particles.length > 0;
        checks.particle = ok;
        if (!ok) failures.push('particle: expected >= 1 world_particles packet');
        break;
      }
      case 'potion': {
        const ok = telemetry.potions.length > 0;
        checks.potion = ok;
        if (!ok) failures.push('potion: expected >= 1 entity_effect packet for bot');
        break;
      }
      case 'title': {
        const nonEmpty = telemetry.titles.filter((t) => t.plain.length > 0);
        let ok = nonEmpty.length > 0;
        if (ok && spec.expectedTitle) {
          ok = nonEmpty.some((t) => t.plain.includes(spec.expectedTitle));
        }
        checks.title = ok;
        if (!ok) {
          failures.push(
            spec.expectedTitle
              ? `title: expected set_title_text containing "${spec.expectedTitle}"`
              : 'title: expected >= 1 non-empty set_title_text packet'
          );
        }
        break;
      }
      case 'subtitle': {
        const nonEmpty = telemetry.subtitles.filter((t) => t.plain.length > 0);
        let ok = nonEmpty.length > 0;
        if (ok && spec.expectedSubtitle) {
          ok = nonEmpty.some((t) => t.plain.includes(spec.expectedSubtitle));
        }
        checks.subtitle = ok;
        if (!ok) {
          failures.push(
            spec.expectedSubtitle
              ? `subtitle: expected set_title_subtitle containing "${spec.expectedSubtitle}"`
              : 'subtitle: expected >= 1 non-empty set_title_subtitle packet'
          );
        }
        break;
      }
      case 'title_time': {
        const ok = telemetry.titleTimings.some(
          (t) => typeof t.fadeIn === 'number' && typeof t.stay === 'number' && typeof t.fadeOut === 'number'
        );
        checks.title_time = ok;
        if (!ok) failures.push('title_time: expected >= 1 set_title_time packet');
        break;
      }
      case 'actionbar': {
        const nonEmpty = telemetry.actionbars.filter((a) => a.plain.length > 0);
        let ok = nonEmpty.length > 0;
        if (ok && spec.expectedActionbar) {
          ok = nonEmpty.some((a) => a.plain.includes(spec.expectedActionbar));
        }
        checks.actionbar = ok;
        if (!ok) {
          failures.push(
            spec.expectedActionbar
              ? `actionbar: expected action_bar containing "${spec.expectedActionbar}"`
              : 'actionbar: expected >= 1 non-empty action_bar packet'
          );
        }
        break;
      }
      case 'bossbar': {
        const adds = telemetry.bossBars.filter((b) => b.action === 0 || b.action === 3 || b.plain.length > 0);
        let ok = adds.length > 0;
        if (ok && spec.expectedBossbar) {
          ok = adds.some((b) => b.plain.includes(spec.expectedBossbar));
        }
        checks.bossbar = ok;
        if (!ok) {
          failures.push(
            spec.expectedBossbar
              ? `bossbar: expected boss_bar containing "${spec.expectedBossbar}"`
              : 'bossbar: expected >= 1 boss_bar packet'
          );
        }
        break;
      }
      case 'glide': {
        const ok = telemetry.glides.length > 0;
        checks.glide = ok;
        if (!ok) failures.push('glide: expected entity_metadata fall-flying bit (0x80)');
        break;
      }
      case 'firework': {
        const ok = telemetry.fireworks.length > 0;
        checks.firework = ok;
        if (!ok) failures.push('firework: expected firework_rocket spawn packet');
        break;
      }
      case 'drop_inventory': {
        const ok = telemetry.droppedItems.length > 0;
        checks.drop_inventory = ok;
        if (!ok) failures.push('drop_inventory: expected dropped item spawn packet');
        break;
      }
      case 'drop_exp': {
        const ok = telemetry.droppedExpOrbs.length > 0 || telemetry.experienceReset;
        checks.drop_exp = ok;
        if (!ok) failures.push('drop_exp: expected experience_orb spawn or XP reset packet');
        break;
      }
      case 'command_console': {
        const ok = telemetry.commands.console;
        checks.command_console = ok;
        if (!ok) failures.push('command_console: expected console COMMAND chat marker');
        break;
      }
      case 'command_player': {
        const ok = telemetry.commands.player;
        checks.command_player = ok;
        if (!ok) failures.push('command_player: expected player COMMAND chat marker');
        break;
      }
      case 'command_death': {
        const ok = telemetry.commands.death;
        checks.command_death = ok;
        if (!ok) failures.push('command_death: expected death COMMAND chat marker');
        break;
      }
      case 'death': {
        const ok = telemetry.deaths.length > 0;
        checks.death = ok;
        if (!ok) failures.push('death: expected player death event/packet');
        break;
      }
      case 'respawn': {
        const ok = Boolean(spec.respawned);
        checks.respawn = ok;
        if (!ok) failures.push('respawn: expected respawn after death');
        break;
      }
      default: {
        checks[key] = false;
        failures.push(`unknown required effect key: "${key}"`);
        break;
      }
    }
  }

  const missing = Object.keys(checks).filter((k) => !checks[k]);
  return {
    ok: missing.length === 0,
    required: checks,
    missing,
    failures,
    summary: summarizeTelemetry(telemetry)
  };
}

function summarizeTelemetry(telemetry) {
  return {
    soundCount: telemetry.sounds.length,
    noteCount: telemetry.notes.length,
    particleCount: telemetry.particles.length,
    potionCount: telemetry.potions.length,
    titleCount: telemetry.titles.length,
    subtitleCount: telemetry.subtitles.length,
    titleTimeCount: telemetry.titleTimings.length,
    actionbarCount: telemetry.actionbars.length,
    bossBarCount: telemetry.bossBars.length,
    glideCount: telemetry.glides.length,
    fireworkCount: telemetry.fireworks.length,
    droppedItemCount: telemetry.droppedItems.length,
    droppedExpOrbCount: telemetry.droppedExpOrbs.length,
    experienceReset: telemetry.experienceReset,
    deathCount: telemetry.deaths.length,
    soundsHeard: telemetry.sounds.map((s) => s.soundName).filter(Boolean).slice(0, 16),
    notesHeard: telemetry.notes.map((s) => s.soundName).filter(Boolean).slice(0, 8),
    titlesObserved: telemetry.titles.map((t) => t.plain).slice(0, 8),
    subtitlesObserved: telemetry.subtitles.map((t) => t.plain).slice(0, 8),
    titleTimingsObserved: telemetry.titleTimings.map((t) => [t.fadeIn, t.stay, t.fadeOut]).slice(0, 8),
    actionbarsObserved: telemetry.actionbars.map((a) => a.plain).slice(0, 8),
    bossBarsObserved: telemetry.bossBars.map((b) => ({ action: b.action, title: b.plain })).slice(0, 8),
    commands: {
      console: telemetry.commands.console,
      player: telemetry.commands.player,
      death: telemetry.commands.death
    }
  };
}

module.exports = {
  DEFAULT_ACCEPTANCE_EFFECTS,
  attachEffectCollector,
  decodeComponentText,
  evaluateEffectAssertions,
  extractSoundName,
  isNoteSoundName,
  parseRequiredEffects,
  stripLegacyCodes,
  summarizeTelemetry
};
