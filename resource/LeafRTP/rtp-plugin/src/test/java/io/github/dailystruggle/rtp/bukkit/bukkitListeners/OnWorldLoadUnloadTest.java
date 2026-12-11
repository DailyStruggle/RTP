package io.github.dailystruggle.rtp.bukkit.bukkitListeners;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.dailystruggle.rtp.api.server.RTPServerAccessor;
import io.github.dailystruggle.rtp.common.configuration.ActiveConfigs;
import io.github.dailystruggle.rtp.common.configuration.Configs;
import io.github.dailystruggle.rtp.common.runtime.RTPRuntime;
import io.github.dailystruggle.rtp.common.selection.ActiveSelection;
import io.github.dailystruggle.rtp.common.selection.SelectionAPI;
import java.io.File;
import org.bukkit.World;
import org.bukkit.event.world.WorldUnloadEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("OnWorldLoadUnload world-cache eviction tests")
class OnWorldLoadUnloadTest {

  @TempDir File tempDir;

  private RTPServerAccessor previousAccessor;
  private Configs previousConfigs;
  private SelectionAPI previousSelection;
  private RTPServerAccessor accessor;

  @BeforeEach
  void setUp() {
    previousAccessor = RTPRuntime.serverAccessor();
    previousConfigs = ActiveConfigs.get();
    previousSelection = ActiveSelection.get();

    accessor = mock(RTPServerAccessor.class);
    when(accessor.getPluginDirectory()).thenReturn(tempDir);
    RTPRuntime.setServerAccessor(accessor);
    ActiveConfigs.set(new Configs(tempDir));
    ActiveSelection.set(new SelectionAPI());
  }

  @AfterEach
  void tearDown() {
    RTPRuntime.setServerAccessor(previousAccessor);
    ActiveConfigs.set(previousConfigs);
    ActiveSelection.set(previousSelection);
  }

  @Test
  void uncancelledWorldUnloadEvictsWorldCache() {
    World world = mock(World.class);
    when(world.getName()).thenReturn("temp_world");
    WorldUnloadEvent event = new WorldUnloadEvent(world);

    new OnWorldLoadUnload().onWorldUnload(event);

    verify(accessor).invalidateWorldCache("temp_world");
  }

  @Test
  void cancelledWorldUnloadDoesNotEvictWorldCache() {
    World world = mock(World.class);
    when(world.getName()).thenReturn("temp_world");
    WorldUnloadEvent event = new WorldUnloadEvent(world);
    event.setCancelled(true);

    new OnWorldLoadUnload().onWorldUnload(event);

    verify(accessor, never()).invalidateWorldCache("temp_world");
  }
}
