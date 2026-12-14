'use strict';

const { describe, it } = require('node:test');
const assert = require('node:assert/strict');
const EventEmitter = require('node:events');
const mcDataFactory = require('minecraft-data');
const {
  DEFAULT_ACCEPTANCE_EFFECTS,
  attachEffectCollector,
  decodeComponentText,
  evaluateEffectAssertions,
  extractSoundName,
  parseRequiredEffects
} = require('./effect-assertions');

function createMockBot(entityId = 42) {
  const bot = new EventEmitter();
  bot._client = new EventEmitter();
  bot.entity = { id: entityId };
  return bot;
}

describe('effect-assertions packet collector and strict assertion engine', () => {
  it('decodes both 1.18.2 JSON strings and 1.21.11/26.1 anonymousNbt text components', () => {
    const jsonTitle = decodeComponentText(
      JSON.stringify({ text: '', extra: [{ text: 'Teleported!', color: 'gold' }] }),
      '1.18.2'
    );
    assert.equal(jsonTitle.plain, 'Teleported!');

    const nbtTitle = decodeComponentText(
      {
        type: 'compound',
        value: {
          text: { type: 'string', value: '\u00a7aArrived!' }
        }
      },
      '1.21.11'
    );
    assert.equal(nbtTitle.plain, 'Arrived!');

    const nbt26 = decodeComponentText(
      {
        type: 'compound',
        value: {
          text: { type: 'string', value: 'have fun!' }
        }
      },
      '26.1'
    );
    assert.equal(nbt26.plain, 'have fun!');
  });

  it('extracts sound and note_block names across 1.18.2 and 1.21.11/26.1 packet shapes', () => {
    const d18 = mcDataFactory('1.18.2');
    const noteEntry18 = Object.values(d18.sounds).find((s) => s.name === 'block.note_block.harp');
    assert.equal(
      extractSoundName({ soundId: noteEntry18.id }, d18),
      'block.note_block.harp'
    );
    assert.equal(
      extractSoundName({ soundName: 'minecraft:entity.enderman.teleport' }, d18),
      'entity.enderman.teleport'
    );

    const d21 = mcDataFactory('1.21.11');
    const noteEntry21 = Object.values(d21.sounds).find((s) => s.name === 'block.note_block.harp');
    assert.equal(
      extractSoundName({ sound: { soundId: noteEntry21.id + 1 } }, d21),
      'block.note_block.harp'
    );
    assert.equal(
      extractSoundName({ sound: { data: { resource: 'minecraft:block.note_block.pling' } } }, d21),
      'block.note_block.pling'
    );
  });

  it('captures every effect packet type and passes strict evaluation when all arrive', () => {
    const version = '1.21.11';
    const mcData = mcDataFactory(version);
    const bot = createMockBot(99);
    const telemetry = attachEffectCollector(bot, { mcVersion: version });

    // Pre-existing positive XP so DROP_EXP reset can also be detected
    bot._client.emit('experience', { level: 5, totalExperience: 55, experienceBar: 0.5 });

    // SOUND + NOTE
    const endermanSound = Object.values(mcData.sounds).find((s) => s.name === 'entity.enderman.teleport');
    const noteSound = Object.values(mcData.sounds).find((s) => s.name === 'block.note_block.harp');
    bot._client.emit('sound_effect', { sound: { soundId: endermanSound.id + 1 }, volume: 1, pitch: 1 });
    bot._client.emit('sound_effect', { sound: { soundId: noteSound.id + 1 }, volume: 3, pitch: 1 });

    // PARTICLE
    bot._client.emit('world_particles', { particleId: 1, particles: 32, x: 100, y: 70, z: 200 });

    // POTION (ignore foreign entityId, accept bot entityId)
    bot._client.emit('entity_effect', { entityId: 777, effectId: 28, amplifier: 1, duration: 60 });
    assert.equal(telemetry.potions.length, 0);
    bot._client.emit('entity_effect', { entityId: 99, effectId: 28, amplifier: 1, duration: 60 });

    // TITLE + SUBTITLE + TIMINGS (set_title_subtitle, NOT nonexistent set_subtitle_text)
    bot._client.emit('set_title_time', { fadeIn: 20, stay: 20, fadeOut: 20 });
    bot._client.emit('set_title_subtitle', {
      text: { type: 'compound', value: { text: { type: 'string', value: 'have fun!' } } }
    });
    bot._client.emit('set_title_text', {
      text: { type: 'compound', value: { text: { type: 'string', value: 'Teleported!' } } }
    });

    // ACTIONBAR
    bot._client.emit('action_bar', {
      text: { type: 'compound', value: { text: { type: 'string', value: 'Sweep Actionbar' } } }
    });

    // BOSSBAR
    bot._client.emit('boss_bar', {
      entityUUID: '00000000-0000-0000-0000-000000000001',
      action: 0,
      title: { type: 'compound', value: { text: { type: 'string', value: 'Teleporting in 2s' } } },
      health: 0.5
    });

    // GLIDE (entity_metadata key 0 bit 0x80)
    bot._client.emit('entity_metadata', { entityId: 99, metadata: [{ key: 0, value: 0x80 }] });

    // FIREWORK + DROP_INVENTORY + DROP_EXP
    bot._client.emit('spawn_entity', { entityId: 501, type: mcData.entitiesByName.firework_rocket.id });
    bot._client.emit('spawn_entity', { entityId: 502, type: mcData.entitiesByName.item.id });
    bot._client.emit('spawn_entity', { entityId: 503, type: mcData.entitiesByName.experience_orb.id });
    bot._client.emit('experience', { level: 0, totalExperience: 0, experienceBar: 0 });

    // COMMAND markers + DEATH
    bot.emit('message', { toString: () => '[Server] sweep-console SweepBot' });
    bot.emit('message', { toString: () => '* SweepBot sweep-player' });
    bot.emit('message', { toString: () => '[Server] sweep-death SweepBot' });
    bot._client.emit('death_combat_event', { playerId: 99 });

    const allKeys = [
      'sound', 'note', 'particle', 'potion',
      'title', 'subtitle', 'title_time', 'actionbar', 'bossbar',
      'glide', 'firework', 'drop_inventory', 'drop_exp',
      'command_console', 'command_player', 'command_death',
      'death', 'respawn'
    ];
    const verdict = evaluateEffectAssertions(telemetry, {
      required: allKeys,
      expectedTitle: 'Teleported!',
      expectedSubtitle: 'have fun!',
      expectedActionbar: 'Sweep Actionbar',
      expectedBossbar: 'Teleporting in',
      respawned: true
    });

    assert.equal(verdict.ok, true, `Expected all assertions to pass, got failures: ${verdict.failures.join('; ')}`);
    assert.deepEqual(verdict.missing, []);
  });

  it('rejects partial delivery (no OR loophole when only sound arrives)', () => {
    const bot = createMockBot(12);
    const telemetry = attachEffectCollector(bot, { mcVersion: '1.21.11' });
    bot._client.emit('sound_effect', { sound: { data: { resource: 'minecraft:entity.enderman.teleport' } } });

    const verdict = evaluateEffectAssertions(telemetry, {
      required: DEFAULT_ACCEPTANCE_EFFECTS
    });
    assert.equal(verdict.ok, false);
    assert.deepEqual(verdict.missing, ['particle', 'potion', 'title', 'subtitle', 'title_time']);
  });

  it('handles 1.18.2 dedicated spawn_entity_experience_orb and legacy chat actionbar (position 2)', () => {
    const bot = createMockBot(7);
    const telemetry = attachEffectCollector(bot, { mcVersion: '1.18.2' });

    bot._client.emit('spawn_entity_experience_orb', { entityId: 801, count: 14 });
    // Regular chat (position 0) and system chat (position 1) must not satisfy actionbar
    bot._client.emit('chat', { message: '{"text":"Regular chat"}', position: 0 });
    bot._client.emit('chat', { message: '{"text":"System line"}', position: 1 });
    assert.equal(telemetry.actionbars.length, 0);

    // Pre-1.19 CraftBukkit actionbar arrives on legacy chat packet with position === 2 (GAME_INFO)
    bot._client.emit('chat', { message: '{"text":"Overlay bar"}', position: 2 });

    const verdict = evaluateEffectAssertions(telemetry, {
      required: ['drop_exp', 'actionbar'],
      expectedActionbar: 'Overlay bar'
    });
    assert.equal(verdict.ok, true, verdict.failures.join('; '));
    assert.equal(telemetry.actionbars.length, 1);
    assert.equal(telemetry.actionbars[0].source, 'chat');
  });

  it('handles 1.19+ system_chat actionbar fallback and ignores non-actionbar system_chat', () => {
    const bot = createMockBot(8);
    const telemetry = attachEffectCollector(bot, { mcVersion: '1.21.11' });

    bot._client.emit('system_chat', { content: '{"text":"Normal system msg"}', isActionBar: false });
    assert.equal(telemetry.actionbars.length, 0);

    bot._client.emit('system_chat', { content: '{"text":"Overlay bar"}', isActionBar: true });
    const verdict = evaluateEffectAssertions(telemetry, {
      required: ['actionbar'],
      expectedActionbar: 'Overlay bar'
    });
    assert.equal(verdict.ok, true, verdict.failures.join('; '));
    assert.equal(telemetry.actionbars.length, 1);
    assert.equal(telemetry.actionbars[0].source, 'system_chat');
  });

  it('parses comma-separated --require-effects lists and rejects unknown keys', () => {
    assert.deepEqual(parseRequiredEffects('Title, Subtitle , SOUND', []), ['title', 'subtitle', 'sound']);
    assert.deepEqual(parseRequiredEffects('', DEFAULT_ACCEPTANCE_EFFECTS), DEFAULT_ACCEPTANCE_EFFECTS);

    const bot = createMockBot(1);
    const telemetry = attachEffectCollector(bot, { mcVersion: '1.21.11' });
    const verdict = evaluateEffectAssertions(telemetry, { required: ['not_a_real_effect'] });
    assert.equal(verdict.ok, false);
    assert.deepEqual(verdict.missing, ['not_a_real_effect']);
  });
});
