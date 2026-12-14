package io.github.dailystruggle.rtp.neoforge.effects.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mojang.authlib.GameProfile;
import io.github.dailystruggle.effectsapi.common.EffectFactory;
import io.github.dailystruggle.effectsapi.common.spi.PlayerHandle;
import io.github.dailystruggle.rtp.neoforge.player.NeoForgeRTPPlayer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.SharedConstants;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Automated wire-packet delivery assertions for NeoForge (1.21–26.4):
 * titles, subtitles, timings, actionbars, sounds, notes, particles, potions,
 * glide, inventory/XP drops, death, and commands (ADR-116, effects-api-ADR-003/007).
 */
@DisplayName("NeoForge effect packet delivery assertions")
class NeoForgeEffectPacketDeliveryTest {

  @BeforeAll
  static void bootstrap() throws Exception {
    SharedConstants.tryDetectVersion();
    // NeoForge's full Bootstrap.bootStrap() invokes FeatureFlagLoader which requires
    // ModLauncher's LoadingModList; marking Bootstrap.isBootstrapped satisfies registry
    // initialization checks for ServerPlayer, packets, SoundEvents, ParticleTypes, and MobEffects.
    java.lang.reflect.Field f = Bootstrap.class.getDeclaredField("isBootstrapped");
    f.setAccessible(true);
    f.setBoolean(null, true);
  }

  @AfterEach
  void tearDown() {
    NeoForgeHandles.setServer(null);
    EffectFactory.clearUnsupportedPrimitives();
  }

  private static ServerPlayer mockPlayerWithSink(List<Packet<?>> sentPackets) {
    ServerPlayer player = mock(ServerPlayer.class);
    ServerGamePacketListenerImpl connection = mock(ServerGamePacketListenerImpl.class);
    doAnswer(inv -> {
      sentPackets.add(inv.getArgument(0, Packet.class));
      return null;
    }).when(connection).send(any(Packet.class));
    player.connection = connection;
    UUID id = UUID.randomUUID();
    when(player.getUUID()).thenReturn(id);
    when(player.getGameProfile()).thenReturn(new GameProfile(id, "NeoBot"));
    when(player.getScoreboardName()).thenReturn("NeoBot");
    when(player.getX()).thenReturn(64.0);
    when(player.getY()).thenReturn(70.0);
    when(player.getZ()).thenReturn(-32.0);
    return player;
  }

  @Test
  @DisplayName("NeoForgeRTPPlayer#sendTitle and #sendActionbar emit ordered formatted packets")
  void neoForgeRtpPlayerTitleAndActionbarPackets() {
    List<Packet<?>> sent = new ArrayList<>();
    ServerPlayer player = mockPlayerWithSink(sent);
    NeoForgeRTPPlayer rtpPlayer = new NeoForgeRTPPlayer(player);

    rtpPlayer.sendTitle("&aArrived!", "&eWelcome!", 10, 50, 20);
    assertEquals(3, sent.size());

    ClientboundSetTitlesAnimationPacket anim =
        assertInstanceOf(ClientboundSetTitlesAnimationPacket.class, sent.get(0));
    assertEquals(10, anim.getFadeIn());
    assertEquals(50, anim.getStay());
    assertEquals(20, anim.getFadeOut());

    ClientboundSetSubtitleTextPacket sub =
        assertInstanceOf(ClientboundSetSubtitleTextPacket.class, sent.get(1));
    assertEquals("Welcome!", sub.text().getString());
    assertTrue(
        sub.text().getSiblings().stream()
            .anyMatch(c -> c.getStyle().getColor() != null
                && c.getStyle().getColor().getValue() == ChatFormatting.YELLOW.getColor()));

    ClientboundSetTitleTextPacket title =
        assertInstanceOf(ClientboundSetTitleTextPacket.class, sent.get(2));
    assertEquals("Arrived!", title.text().getString());
    assertTrue(
        title.text().getSiblings().stream()
            .anyMatch(c -> c.getStyle().getColor() != null
                && c.getStyle().getColor().getValue() == ChatFormatting.GREEN.getColor()));

    sent.clear();
    rtpPlayer.sendActionbar("&bNeoForge Bar");
    assertEquals(1, sent.size());
    ClientboundSetActionBarTextPacket bar =
        assertInstanceOf(ClientboundSetActionBarTextPacket.class, sent.get(0));
    assertEquals("NeoForge Bar", bar.text().getString());
  }

  @Test
  @DisplayName("NeoForgeTitleEffect#sendToPlayer parses colors, orders Animation -> Subtitle -> Title, and renders subtitle-only")
  void neoForgeTitleEffectSendToPlayerParity() {
    List<Packet<?>> sent = new ArrayList<>();
    ServerPlayer player = mockPlayerWithSink(sent);

    assertTrue(NeoForgeTitleEffect.sendToPlayer(player, "&aSweepTitle", "&eSweepSub", 10, 40, 10));
    assertEquals(3, sent.size());

    ClientboundSetTitlesAnimationPacket anim =
        assertInstanceOf(ClientboundSetTitlesAnimationPacket.class, sent.get(0));
    assertEquals(10, anim.getFadeIn());
    assertEquals(40, anim.getStay());
    assertEquals(10, anim.getFadeOut());

    ClientboundSetSubtitleTextPacket sub =
        assertInstanceOf(ClientboundSetSubtitleTextPacket.class, sent.get(1));
    assertEquals("SweepSub", sub.text().getString());
    assertTrue(
        sub.text().getSiblings().stream()
            .anyMatch(c -> c.getStyle().getColor() != null
                && c.getStyle().getColor().getValue() == ChatFormatting.YELLOW.getColor()));

    ClientboundSetTitleTextPacket title =
        assertInstanceOf(ClientboundSetTitleTextPacket.class, sent.get(2));
    assertEquals("SweepTitle", title.text().getString());
    assertTrue(
        title.text().getSiblings().stream()
            .anyMatch(c -> c.getStyle().getColor() != null
                && c.getStyle().getColor().getValue() == ChatFormatting.GREEN.getColor()));

    // Subtitle-only emits empty ClientboundSetTitleTextPacket so vanilla renders it.
    sent.clear();
    assertTrue(NeoForgeTitleEffect.sendToPlayer(player, "", "&bOnlySub", 5, 20, 5));
    assertEquals(3, sent.size());
    assertInstanceOf(ClientboundSetTitlesAnimationPacket.class, sent.get(0));
    assertEquals("OnlySub",
        assertInstanceOf(ClientboundSetSubtitleTextPacket.class, sent.get(1)).text().getString());
    assertEquals("",
        assertInstanceOf(ClientboundSetTitleTextPacket.class, sent.get(2)).text().getString());

    // Empty pair emits no packets and does not report failure.
    sent.clear();
    assertTrue(NeoForgeTitleEffect.sendToPlayer(player, "", "", 1, 2, 3));
    assertTrue(sent.isEmpty());
  }

  @Test
  @DisplayName("NeoForgeHandles delivers SOUND, NOTE, PARTICLE, POTION, TITLE, GLIDE, DROP_INVENTORY, DROP_EXP, and DEATH")
  void neoForgeHandlesDeliversAllEffects() {
    List<Packet<?>> sent = new ArrayList<>();
    ServerLevel level = mock(ServerLevel.class);
    RandomSource rng = RandomSource.create(42L);
    when(level.getRandom()).thenReturn(rng);
    try {
      java.lang.reflect.Field rf = net.minecraft.world.level.Level.class.getDeclaredField("random");
      rf.setAccessible(true);
      rf.set(level, rng);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
    when(level.addFreshEntity(any())).thenReturn(true);

    ServerPlayer player = mockPlayerWithSink(sent);
    when(player.level()).thenReturn(level);
    Inventory inv = mock(Inventory.class);
    when(player.getInventory()).thenReturn(inv);

    PlayerHandle handle = NeoForgeHandles.wrap(player);

    // SOUND
    handle.playSound(SoundEvents.ENDERMAN_TELEPORT, 1.0f, 1.0f, 0.0, 0.0, 0.0);
    verify(player).playNotifySound(eq(SoundEvents.ENDERMAN_TELEPORT), eq(SoundSource.MASTER), eq(1.0f), eq(1.0f));

    // NOTE
    handle.playNote("PIANO", 12);
    verify(player, atLeastOnce()).playNotifySound(any(SoundEvent.class), eq(SoundSource.MASTER), eq(3.0f), anyFloat());

    // PARTICLE
    handle.spawnParticle(ParticleTypes.PORTAL, 32, 0.0, 0.0, 0.0, 0.2);
    verify(level).sendParticles(
        eq(player), eq(ParticleTypes.PORTAL), anyBoolean(),
        eq(64.0), eq(71.0), eq(-32.0), eq(32),
        anyDouble(), anyDouble(), anyDouble(), eq(0.2));

    // POTION
    MobEffect slowFalling = mock(MobEffect.class);
    handle.applyPotionEffect(slowFalling, 60, 1, false, false, false);
    ArgumentCaptor<MobEffectInstance> fxCap = ArgumentCaptor.forClass(MobEffectInstance.class);
    verify(player).addEffect(fxCap.capture());
    assertEquals(60, fxCap.getValue().getDuration());
    assertEquals(1, fxCap.getValue().getAmplifier());

    // TITLE via handle
    handle.sendTitle("&6HandleTitle", "&bHandleSub", 2, 20, 4);
    assertEquals(3, sent.size());
    assertInstanceOf(ClientboundSetTitlesAnimationPacket.class, sent.get(0));
    assertEquals("HandleSub",
        assertInstanceOf(ClientboundSetSubtitleTextPacket.class, sent.get(1)).text().getString());
    assertEquals("HandleTitle",
        assertInstanceOf(ClientboundSetTitleTextPacket.class, sent.get(2)).text().getString());

    // GLIDE
    handle.setGliding(true);
    handle.setGliding(false);
    verify(player).startFallFlying();
    verify(player).stopFallFlying();

    // DROP_INVENTORY
    handle.dropInventory(null);
    verify(inv).dropAll();

    // DROP_EXP: level > 0 enters ExperienceOrb.award (probing level entities), and zero-level clears progress/total.
    player.experienceLevel = 5;
    player.experienceProgress = 0.5f;
    player.totalExperience = 55;
    handle.dropExperience(null);
    verify(level, atLeastOnce()).getEntities(
        any(net.minecraft.world.level.entity.EntityTypeTest.class), any(AABB.class), any());

    player.experienceLevel = 0;
    player.experienceProgress = 0.5f;
    player.totalExperience = 12;
    handle.dropExperience(null);
    assertEquals(0, player.experienceLevel);
    assertEquals(0.0f, player.experienceProgress, 1e-6f);
    assertEquals(0, player.totalExperience);

    // DEATH
    handle.kill(false, null);
    verify(player).kill();
    assertFalse(EffectFactory.unsupportedPrimitives().contains("NEOFORGE:PARTICLE"));
  }
}
