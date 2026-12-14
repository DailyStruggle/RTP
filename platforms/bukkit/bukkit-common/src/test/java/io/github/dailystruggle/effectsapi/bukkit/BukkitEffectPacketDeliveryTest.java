package io.github.dailystruggle.effectsapi.bukkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import be.seeseemelk.mockbukkit.MockBukkit;
import be.seeseemelk.mockbukkit.ServerMock;
import be.seeseemelk.mockbukkit.entity.PlayerMock;
import io.github.dailystruggle.effectsapi.EffectsAPI;
import io.github.dailystruggle.effectsapi.common.spi.PlayerHandle;
import io.github.dailystruggle.rtp.bukkitplatform.entity.BukkitRTPPlayer;
import io.github.dailystruggle.rtp.bukkitplatform.entity.PersonalBossBars;
import io.github.dailystruggle.rtp.bukkitplatform.tools.SendMessage;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.md_5.bungee.api.ChatMessageType;
import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.Instrument;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Note;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.boss.BossBar;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Automated packet/delivery assertions for all Bukkit-family effects, titles, subtitles,
 * actionbars, and personal bossbars (ADR-116, effects-api-ADR-008).
 */
class BukkitEffectPacketDeliveryTest {

  private BukkitPotionDispatch.EntityDispatcher savedEntityDispatcher;
  private BukkitHandles.RegionDispatcher savedRegionDispatcher;
  private final Map<Plugin, Object> savedStates = new HashMap<>();

  @BeforeEach
  void setUp() {
    MockBukkit.mock();
    BukkitHandles.register();
    savedEntityDispatcher = BukkitPotionDispatch.entityDispatcher;
    savedRegionDispatcher = BukkitHandles.regionDispatcher;
    savedStates.clear();
    savedStates.putAll(readStates());
    seedSingleState(mock(Plugin.class));

    // Inline dispatchers so handle methods execute deterministically on the test thread.
    BukkitPotionDispatch.entityDispatcher = (plugin, player, task) -> {
      task.run();
      return true;
    };
    BukkitHandles.regionDispatcher = (plugin, location, task) -> {
      task.run();
      return true;
    };
  }

  @AfterEach
  void tearDown() {
    BukkitPotionDispatch.entityDispatcher = savedEntityDispatcher;
    BukkitHandles.regionDispatcher = savedRegionDispatcher;
    restoreStates(savedStates);
    if (MockBukkit.isMocked()) {
      MockBukkit.unmock();
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<Plugin, Object> statesMap() {
    try {
      Field f = EffectsAPI.class.getDeclaredField("STATES");
      f.setAccessible(true);
      return (Map<Plugin, Object>) f.get(null);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  private static Map<Plugin, Object> readStates() {
    return new HashMap<>(statesMap());
  }

  private static void seedSingleState(Plugin plugin) {
    try {
      Map<Plugin, Object> states = statesMap();
      states.clear();
      Class<?> stateClass =
          Class.forName("io.github.dailystruggle.effectsapi.EffectsAPI$PluginState");
      Constructor<?> ctor = stateClass.getDeclaredConstructors()[0];
      ctor.setAccessible(true);
      states.put(plugin, ctor.newInstance(null, null));
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  private static void restoreStates(Map<Plugin, Object> saved) {
    Map<Plugin, Object> states = statesMap();
    states.clear();
    states.putAll(saved);
  }

  private static Player validOnlinePlayer(World world) {
    Player player = mock(Player.class);
    when(player.getUniqueId()).thenReturn(UUID.randomUUID());
    when(player.getName()).thenReturn("PacketBot");
    when(player.isOnline()).thenReturn(true);
    when(player.isValid()).thenReturn(true);
    when(player.isDead()).thenReturn(false);
    when(player.getWorld()).thenReturn(world);
    when(player.getLocation()).thenAnswer(inv -> new Location(world, 100.0, 64.0, -50.0));
    return player;
  }

  @Test
  @DisplayName("SendMessage.title delivers formatted title, subtitle, and timings, and skips empty pairs")
  void sendMessageTitleDeliversFormattedTextAndTimings() {
    World world = mock(World.class);
    Player player = validOnlinePlayer(world);

    SendMessage.title(player, "&aArrived!", "&eHave fun!", 10, 40, 15);
    ArgumentCaptor<String> titleCap = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<String> subCap = ArgumentCaptor.forClass(String.class);
    verify(player).sendTitle(titleCap.capture(), subCap.capture(), eq(10), eq(40), eq(15));
    assertTrue(titleCap.getValue().contains("Arrived!"), "Title text must survive formatting");
    assertTrue(titleCap.getValue().contains("\u00a7a"), "Legacy color code must be translated");
    assertTrue(subCap.getValue().contains("Have fun!"), "Subtitle text must survive formatting");
    assertTrue(subCap.getValue().contains("\u00a7e"), "Subtitle color code must be translated");

    // Empty pair must not emit a title packet.
    Player quiet = validOnlinePlayer(world);
    SendMessage.title(quiet, "", "", 10, 20, 10);
    verify(quiet, never()).sendTitle(any(), any(), anyInt(), anyInt(), anyInt());

    // Subtitle-only still delegates to Player#sendTitle("", subtitle, ...)
    Player subOnly = validOnlinePlayer(world);
    SendMessage.title(subOnly, "", "&bOnlySub", 5, 25, 5);
    verify(subOnly).sendTitle(eq(""), subCap.capture(), eq(5), eq(25), eq(5));
    assertTrue(subCap.getValue().contains("OnlySub"));
  }

  @Test
  @DisplayName("SendMessage.actionbar sends ChatMessageType.ACTION_BAR components and guards empty input")
  void sendMessageActionbarDeliversOverlayComponents() {
    World world = mock(World.class);
    Player player = validOnlinePlayer(world);
    Player.Spigot spigot = mock(Player.Spigot.class);
    when(player.spigot()).thenReturn(spigot);

    SendMessage.actionbar(player, "&bTeleport complete");
    ArgumentCaptor<BaseComponent[]> compCap = ArgumentCaptor.forClass(BaseComponent[].class);
    verify(spigot).sendMessage(eq(ChatMessageType.ACTION_BAR), compCap.capture());
    String plain = TextComponent.toPlainText(compCap.getValue());
    assertTrue(plain.contains("Teleport complete"), "Actionbar text must reach Spigot ACTION_BAR sink");

    SendMessage.actionbar(player, "");
    verify(spigot).sendMessage(eq(ChatMessageType.ACTION_BAR), any(BaseComponent[].class));
  }

  @Test
  @DisplayName("BukkitRTPPlayer showProgressBar and clearProgressBar manage personal BossBar delivery")
  @SuppressWarnings("unchecked")
  void bukkitRtpPlayerBossBarDeliveryLifecycle() throws Exception {
    ServerMock server = MockBukkit.getMock();
    PlayerMock player = server.addPlayer("BossBarBot");
    BukkitRTPPlayer rtpPlayer = new BukkitRTPPlayer(player);

    Field barsField = PersonalBossBars.class.getDeclaredField("BARS");
    barsField.setAccessible(true);
    Map<String, BossBar> bars = (Map<String, BossBar>) barsField.get(null);
    String key = player.getUniqueId() + ":countdown";

    rtpPlayer.showProgressBar("countdown", "&eTeleporting in 2s", 0.5);
    BossBar created = bars.get(key);
    assertNotNull(created, "PersonalBossBars must create BossBar for player");
    assertTrue(created.getPlayers().contains(player), "BossBar must include player as viewer");
    assertTrue(created.getTitle().contains("Teleporting in 2s"));
    assertEquals(0.5, created.getProgress(), 1e-6);

    rtpPlayer.showProgressBar("countdown", "&aTeleporting in 1s", 1.5);
    assertEquals(created, bars.get(key), "Updating BossBar must reuse existing instance");
    assertTrue(created.getTitle().contains("Teleporting in 1s"));
    assertEquals(1.0, created.getProgress(), 1e-6, "Progress must clamp to [0, 1]");

    rtpPlayer.clearProgressBar("countdown");
    assertFalse(bars.containsKey(key), "Clearing BossBar must remove tracked bar");
    assertTrue(created.getPlayers().isEmpty(), "Clearing BossBar must detach viewers");
  }

  @Test
  @DisplayName("BukkitHandles delivers SOUND, PARTICLE, POTION, TITLE, NOTE, GLIDE, and COMMAND")
  void bukkitHandlesDeliversCoreVisualAndAudioEffects() {
    World world = mock(World.class);
    Player player = validOnlinePlayer(world);
    PlayerHandle handle = BukkitHandles.wrap(player);

    // SOUND
    handle.playSound(Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 1.2f, 1.0, 2.0, -1.0);
    ArgumentCaptor<Location> soundLoc = ArgumentCaptor.forClass(Location.class);
    verify(player).playSound(soundLoc.capture(), eq(Sound.ENTITY_ENDERMAN_TELEPORT), eq(1.0f), eq(1.2f));
    assertEquals(101.0, soundLoc.getValue().getX(), 1e-6);
    assertEquals(66.0, soundLoc.getValue().getY(), 1e-6);
    assertEquals(-51.0, soundLoc.getValue().getZ(), 1e-6);

    // PARTICLE (including >256 clamp guard)
    handle.spawnParticle(Particle.PORTAL, 500, 0.0, 1.0, 0.0, 0.5);
    verify(player).spawnParticle(
        eq(Particle.PORTAL), any(Location.class), eq(256), eq(0.0), eq(0.0), eq(0.0), eq(0.5));

    // POTION
    handle.applyPotionEffect(PotionEffectType.SLOW_FALLING, 60, 1, false, true, true);
    ArgumentCaptor<PotionEffect> potionCap = ArgumentCaptor.forClass(PotionEffect.class);
    verify(player).addPotionEffect(potionCap.capture());
    assertEquals(PotionEffectType.SLOW_FALLING, potionCap.getValue().getType());
    assertEquals(60, potionCap.getValue().getDuration());
    assertEquals(1, potionCap.getValue().getAmplifier());

    // TITLE
    handle.sendTitle("TitleText", "SubText", 10, 70, 20);
    verify(player).sendTitle("TitleText", "SubText", 10, 70, 20);

    // NOTE
    handle.playNote(Instrument.PIANO, 12);
    verify(player).playNote(any(Location.class), eq(Instrument.PIANO), eq(new Note(12)));

    // GLIDE
    handle.setGliding(true);
    handle.setGliding(false);
    verify(player).setGliding(true);
    verify(player).setGliding(false);

    // COMMAND
    handle.performCommand("me sweep-player");
    verify(player).performCommand("me sweep-player");
  }

  @Test
  @DisplayName("BukkitHandles delivers DROP_INVENTORY, DROP_EXP (vanilla cap 100), and DEATH")
  void bukkitHandlesDeliversDropsAndDeath() {
    World world = mock(World.class);
    Player player = validOnlinePlayer(world);
    PlayerInventory inv = mock(PlayerInventory.class);
    ItemStack stone = mock(ItemStack.class);
    when(stone.getType()).thenReturn(Material.STONE);
    ItemStack air = mock(ItemStack.class);
    when(air.getType()).thenReturn(Material.AIR);
    when(inv.getContents()).thenReturn(new ItemStack[] {stone, null, air});
    when(player.getInventory()).thenReturn(inv);
    when(player.getLevel()).thenReturn(20);

    ExperienceOrb orb = mock(ExperienceOrb.class);
    when(world.spawn(any(Location.class), eq(ExperienceOrb.class))).thenReturn(orb);

    PlayerHandle handle = BukkitHandles.wrap(player);

    // DROP_INVENTORY
    handle.dropInventory(null);
    verify(world).dropItemNaturally(any(Location.class), eq(stone));
    verify(world, never()).dropItemNaturally(any(Location.class), eq(air));
    verify(inv).clear();

    // DROP_EXP (level 20 * 7 = 140 -> capped at 100)
    handle.dropExperience(null);
    verify(world).spawn(any(Location.class), eq(ExperienceOrb.class));
    verify(orb).setExperience(100);
    verify(player).setTotalExperience(0);
    verify(player).setLevel(0);
    verify(player).setExp(0);

    // DEATH
    handle.kill(false, null);
    verify(player).setHealth(0);
  }

  @Test
  @DisplayName("BukkitHandles skips delivery when player is offline or dead")
  void bukkitHandlesGuardsOfflineAndDeadPlayers() {
    World world = mock(World.class);
    Player offline = mock(Player.class);
    when(offline.isOnline()).thenReturn(false);
    when(offline.isValid()).thenReturn(false);
    when(offline.isDead()).thenReturn(true);
    when(offline.getLocation()).thenReturn(new Location(world, 0, 64, 0));

    PlayerHandle handle = BukkitHandles.wrap(offline);
    assertNotNull(handle);
    handle.sendTitle("T", "S", 1, 2, 3);
    handle.playSound(Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1f, 0, 0, 0);
    handle.spawnParticle(Particle.PORTAL, 8, 0, 0, 0, 0);
    handle.setGliding(true);

    verify(offline, never()).sendTitle(any(), any(), anyInt(), anyInt(), anyInt());
    verify(offline, never()).playSound(any(Location.class), any(Sound.class), anyFloat(), anyFloat());
    verify(offline, never()).spawnParticle(
        any(Particle.class), any(Location.class), anyInt(), anyDouble(), anyDouble(), anyDouble(), anyDouble());
    verify(offline, never()).setGliding(true);
    assertFalse(offline.isOnline());
  }
}
