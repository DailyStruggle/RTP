package io.github.dailystruggle.rtp.fabric.v26_4_R1;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.mockito.MockMakers;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Automated wire-packet delivery assertions for the MC 26.4 Fabric unobfuscated carrier
 * (covers versions where Mineflayer has no protocol client; ADR-113, rtp-fabric-ADR-017).
 */
@DisplayName("Fabric 26.4 unobf packet delivery assertions")
class V26_4_R1FabricEffectPacketDeliveryTest {

  @BeforeAll
  static void bootstrap() {
    SharedConstants.tryDetectVersion();
    Bootstrap.bootStrap();
  }

  private static <T> T subMock(Class<T> type) {
    return mock(type, withSettings().mockMaker(MockMakers.SUBCLASS));
  }

  private static ServerPlayer mockPlayerWithSink(List<Packet<?>> sentPackets) {
    ServerPlayer player = subMock(ServerPlayer.class);
    ServerGamePacketListenerImpl connection = subMock(ServerGamePacketListenerImpl.class);
    doAnswer(inv -> {
      sentPackets.add(inv.getArgument(0, Packet.class));
      return null;
    }).when(connection).send(any(Packet.class));
    player.connection = connection;
    when(player.getUUID()).thenReturn(UUID.randomUUID());
    when(player.getName()).thenReturn(net.minecraft.network.chat.Component.literal("Bot26_4"));
    when(player.getScoreboardName()).thenReturn("Bot26_4");
    return player;
  }

  @Test
  @DisplayName("V26_4_R1FabricRTPPlayer#sendTitle emits ordered Animation -> Subtitle -> Title packets with parsed colors")
  void sendTitleEmitsOrderedFormattedPacketsOn26_4() {
    List<Packet<?>> sent = new ArrayList<>();
    ServerPlayer player = mockPlayerWithSink(sent);
    V26_4_R1FabricRTPPlayer rtpPlayer = new V26_4_R1FabricRTPPlayer(player);

    rtpPlayer.sendTitle("&aArrived 26.4", "&eSafe landing!", 10, 40, 20);
    assertEquals(3, sent.size());

    ClientboundSetTitlesAnimationPacket anim =
        assertInstanceOf(ClientboundSetTitlesAnimationPacket.class, sent.get(0));
    assertEquals(10, anim.getFadeIn());
    assertEquals(40, anim.getStay());
    assertEquals(20, anim.getFadeOut());

    ClientboundSetSubtitleTextPacket sub =
        assertInstanceOf(ClientboundSetSubtitleTextPacket.class, sent.get(1));
    assertEquals("Safe landing!", sub.text().getString());
    assertTrue(
        sub.text().getSiblings().stream()
            .anyMatch(c -> c.getStyle().getColor() != null
                && c.getStyle().getColor().getValue() == 0xFFFF55));

    ClientboundSetTitleTextPacket title =
        assertInstanceOf(ClientboundSetTitleTextPacket.class, sent.get(2));
    assertEquals("Arrived 26.4", title.text().getString());
    assertTrue(
        title.text().getSiblings().stream()
            .anyMatch(c -> c.getStyle().getColor() != null
                && c.getStyle().getColor().getValue() == 0x55FF55));
  }

  @Test
  @DisplayName("V26_4_R1FabricRTPPlayer#sendActionbar emits ClientboundSetActionBarTextPacket and skips empty text")
  void sendActionbarEmitsPacketOn26_4() {
    List<Packet<?>> sent = new ArrayList<>();
    ServerPlayer player = mockPlayerWithSink(sent);
    V26_4_R1FabricRTPPlayer rtpPlayer = new V26_4_R1FabricRTPPlayer(player);

    rtpPlayer.sendActionbar("&bOverlay 26.4");
    assertEquals(1, sent.size());
    ClientboundSetActionBarTextPacket bar =
        assertInstanceOf(ClientboundSetActionBarTextPacket.class, sent.get(0));
    assertEquals("Overlay 26.4", bar.text().getString());

    sent.clear();
    rtpPlayer.sendActionbar("");
    rtpPlayer.sendTitle("", "", 1, 2, 3);
    assertTrue(sent.isEmpty());
  }
}
