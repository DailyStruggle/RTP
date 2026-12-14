package io.github.dailystruggle.rtp.fabric.effects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mojang.authlib.GameProfile;
import io.github.dailystruggle.effectsapi.common.spi.PlayerHandle;
import io.github.dailystruggle.rtp.fabric.player.FabricRTPPlayer;
import io.github.dailystruggle.rtp.fabric.version.FabricVersionAdapterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.RandomSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Automated wire-packet delivery assertions for Fabric (1.20–1.21.11 carrier):
 * titles, subtitles, timings, actionbars, sounds, notes, particles, potions,
 * glide, inventory/XP drops, death, and commands (ADR-116, effects-api-ADR-003/008).
 */
@DisplayName("Fabric effect packet delivery assertions")
class FabricEffectPacketDeliveryTest {

  @BeforeAll
  static void bootstrap() {
    SharedConstants.tryDetectVersion();
    Bootstrap.bootStrap();
  }

  @AfterEach
  void tearDown() {
    FabricVersionAdapterRegistry.clearForTesting();
    FabricHandles.setServer(null);
    FabricEffectRuntime.unbindServer();
  }

  private static MinecraftServer inlineServer() {
    MinecraftServer server = mock(MinecraftServer.class);
    doAnswer(inv -> {
      inv.getArgument(0, Runnable.class).run();
      return null;
    }).when(server).execute(any(Runnable.class));
    return server;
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
    when(player.getGameProfile()).thenReturn(new GameProfile(id, "FabricBot"));
    when(player.getX()).thenReturn(128.5);
    when(player.getY()).thenReturn(70.0);
    when(player.getZ()).thenReturn(-64.5);
    when(player.position()).thenReturn(new Vec3(128.5, 70.0, -64.5));
    return player;
  }

  @Test
  @DisplayName("FabricRTPPlayer#sendTitle and #sendActionbar emit ordered formatted packets")
  void fabricRtpPlayerTitleAndActionbarPackets() {
    List<Packet<?>> sent = new ArrayList<>();
    ServerPlayer player = mockPlayerWithSink(sent);
    FabricRTPPlayer rtpPlayer = new FabricRTPPlayer(player);

    rtpPlayer.sendTitle("&aTeleported!", "&eHave fun!", 10, 40, 15);
    assertEquals(3, sent.size(), "Expected Animation -> Subtitle -> Title packet sequence");

    ClientboundSetTitlesAnimationPacket anim =
        assertInstanceOf(ClientboundSetTitlesAnimationPacket.class, sent.get(0));
    assertEquals(10, anim.getFadeIn());
    assertEquals(40, anim.getStay());
    assertEquals(15, anim.getFadeOut());

    ClientboundSetSubtitleTextPacket sub =
        assertInstanceOf(ClientboundSetSubtitleTextPacket.class, sent.get(1));
    assertEquals("Have fun!", sub.text().getString());
    assertTrue(
        sub.text().getSiblings().stream()
            .anyMatch(c -> c.getStyle().getColor() != null
                && c.getStyle().getColor().getValue() == ChatFormatting.YELLOW.getColor()),
        "Subtitle color &e must be parsed");

    ClientboundSetTitleTextPacket title =
        assertInstanceOf(ClientboundSetTitleTextPacket.class, sent.get(2));
    assertEquals("Teleported!", title.text().getString());
    assertTrue(
        title.text().getSiblings().stream()
            .anyMatch(c -> c.getStyle().getColor() != null
                && c.getStyle().getColor().getValue() == ChatFormatting.GREEN.getColor()),
        "Title color &a must be parsed");

    sent.clear();
    rtpPlayer.sendActionbar("&bAction bar ready");
    assertEquals(1, sent.size(), "Expected single actionbar packet");
    ClientboundSetActionBarTextPacket bar =
        assertInstanceOf(ClientboundSetActionBarTextPacket.class, sent.get(0));
    assertEquals("Action bar ready", bar.text().getString());
  }

  @Test
  @DisplayName("FabricHandles#sendTitle parses colors, orders Animation -> Subtitle -> Title, and renders subtitle-only")
  void fabricHandlesSendTitleParity() {
    List<Packet<?>> sent = new ArrayList<>();
    ServerPlayer player = mockPlayerWithSink(sent);
    PlayerHandle handle = FabricHandles.wrap(player);

    handle.sendTitle("&6SweepTitle", "&bSweepSub", 5, 30, 10);
    assertEquals(3, sent.size());
    ClientboundSetTitlesAnimationPacket anim =
        assertInstanceOf(ClientboundSetTitlesAnimationPacket.class, sent.get(0));
    assertEquals(5, anim.getFadeIn());
    assertEquals(30, anim.getStay());
    assertEquals(10, anim.getFadeOut());

    ClientboundSetSubtitleTextPacket sub =
        assertInstanceOf(ClientboundSetSubtitleTextPacket.class, sent.get(1));
    assertEquals("SweepSub", sub.text().getString());

    ClientboundSetTitleTextPacket title =
        assertInstanceOf(ClientboundSetTitleTextPacket.class, sent.get(2));
    assertEquals("SweepTitle", title.text().getString());

    // Subtitle-only must also emit an empty ClientboundSetTitleTextPacket so vanilla displays it.
    sent.clear();
    handle.sendTitle("", "&eOnlySubtitle", 1, 20, 1);
    assertEquals(3, sent.size());
    assertInstanceOf(ClientboundSetTitlesAnimationPacket.class, sent.get(0));
    assertEquals("OnlySubtitle",
        assertInstanceOf(ClientboundSetSubtitleTextPacket.class, sent.get(1)).text().getString());
    assertEquals("",
        assertInstanceOf(ClientboundSetTitleTextPacket.class, sent.get(2)).text().getString());

    // Empty title + empty subtitle must emit zero packets.
    sent.clear();
    handle.sendTitle("", "", 1, 20, 1);
    assertTrue(sent.isEmpty());
  }

  @Test
  @DisplayName("FabricHandles delivers SOUND, NOTE, PARTICLE, POTION, GLIDE, DROP_INVENTORY, DROP_EXP, DEATH, COMMAND")
  void fabricHandlesDeliversAllEffects() {
    List<Packet<?>> sent = new ArrayList<>();
    ServerPlayer player = mockPlayerWithSink(sent);
    ServerLevel level = mock(ServerLevel.class);
    when(level.getRandom()).thenReturn(RandomSource.create(42L));
    when(level.addFreshEntity(any())).thenReturn(true);
    when(player.serverLevel()).thenReturn(level);

    MinecraftServer server = inlineServer();
    Commands commands = mock(Commands.class);
    CommandSourceStack src = mock(CommandSourceStack.class);
    when(server.getCommands()).thenReturn(commands);
    when(player.createCommandSourceStack()).thenReturn(src);
    FabricHandles.setServer(server);

    Inventory inv = mock(Inventory.class);
    when(player.getInventory()).thenReturn(inv);

    PlayerHandle handle = FabricHandles.wrap(player);

    // SOUND
    handle.playSound(SoundEvents.ENDERMAN_TELEPORT, 1.0f, 1.0f, 1.0, 0.0, -1.0);
    assertEquals(1, sent.size());
    ClientboundSoundPacket soundPkt = assertInstanceOf(ClientboundSoundPacket.class, sent.get(0));
    assertEquals(SoundEvents.ENDERMAN_TELEPORT, soundPkt.getSound().value());
    assertEquals(129.5, soundPkt.getX(), 0.2);

    // NOTE
    sent.clear();
    handle.playNote("PIANO", 12);
    assertEquals(1, sent.size());
    ClientboundSoundPacket notePkt = assertInstanceOf(ClientboundSoundPacket.class, sent.get(0));
    assertNotNull(notePkt.getSound().value());
    assertEquals(3.0f, notePkt.getVolume(), 1e-5f);
    assertEquals(1.0f, notePkt.getPitch(), 1e-5f);

    // PARTICLE
    handle.spawnParticle(ParticleTypes.PORTAL, 32, 0.0, 1.0, 0.0, 0.1);
    verify(level).sendParticles(
        eq(player), eq(ParticleTypes.PORTAL), anyBoolean(),
        eq(128.5), eq(71.0), eq(-64.5), eq(32),
        anyDouble(), anyDouble(), anyDouble(), eq(0.1));

    // POTION
    handle.applyPotionEffect(MobEffects.SLOW_FALLING.value(), 60, 1, false, false, false);
    ArgumentCaptor<MobEffectInstance> fxCap = ArgumentCaptor.forClass(MobEffectInstance.class);
    verify(player).addEffect(fxCap.capture());
    assertEquals(60, fxCap.getValue().getDuration());
    assertEquals(1, fxCap.getValue().getAmplifier());

    // GLIDE
    handle.setGliding(true);
    handle.setGliding(false);
    verify(player).startFallFlying();
    verify(player).stopFallFlying();

    // DROP_INVENTORY
    handle.dropInventory(null);
    verify(inv).dropAll();

    // DROP_EXP (spawns ExperienceOrb and clears level/progress/totalExperience)
    player.experienceLevel = 5;
    player.experienceProgress = 0.5f;
    player.totalExperience = 55;
    handle.dropExperience(null);
    verify(level, atLeastOnce()).addFreshEntity(any(ExperienceOrb.class));
    assertEquals(0, player.experienceLevel);
    assertEquals(0.0f, player.experienceProgress, 1e-6f);
    assertEquals(0, player.totalExperience);

    // DEATH
    handle.kill(false, null);
    verify(player).kill();

    // COMMAND
    handle.performCommand("me sweep-player");
    verify(commands).performPrefixedCommand(eq(src), eq("me sweep-player"));
  }
}
