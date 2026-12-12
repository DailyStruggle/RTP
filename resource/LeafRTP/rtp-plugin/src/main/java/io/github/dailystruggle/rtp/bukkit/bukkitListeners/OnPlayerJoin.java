package io.github.dailystruggle.rtp.bukkit.bukkitListeners;

import io.github.dailystruggle.rtp.common.RTP;
import io.github.dailystruggle.rtp.common.playerData.FileBinStore;
import io.github.dailystruggle.rtp.common.playerData.TeleportData;
import io.github.dailystruggle.rtp.common.playerData.TeleportSessions;
import io.github.dailystruggle.rtp.common.runtime.RTPRuntime;
import io.github.dailystruggle.rtp.common.selection.ActiveSelection;
import io.github.dailystruggle.rtp.common.selection.region.Region;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

public final class OnPlayerJoin implements Listener {
  @EventHandler(priority = EventPriority.HIGH)
  public void onPlayerJoin(PlayerJoinEvent event) {
    Player player = event.getPlayer();
    UUID uuid = player.getUniqueId();

    FileBinStore store = RTP.getInstance().fileBinStore;
    TeleportSessions sessions = TeleportSessions.current();
    if (store != null && sessions != null && !sessions.latestTeleportData.containsKey(uuid)) {
      TeleportData pending = store.getPendingSave(uuid);
      if (pending != null) {
        restoreTeleportData(uuid, pending, sessions);
      } else {
        RTPRuntime.scheduler().runTaskAsynchronously(() -> {
          if (sessions.latestTeleportData.containsKey(uuid)) {
            return;
          }
          TeleportData restored = store.load(uuid);
          if (restored != null) {
            restoreTeleportData(uuid, restored, sessions);
          }
        });
      }
    }

    if (player.hasPermission("rtp.personalqueue")) {
      Region region =
          ActiveSelection.get().getRegion(RTPRuntime.serverAccessor().getPlayer(player.getUniqueId()));
      if (region == null) return;
      // ADR-043: bucket-only opt-in. Open the personal coordinate bucket
      // and schedule the push-on-open pregen fill. Does NOT enroll the
      // player on the teleport waitlist - they will only ever be enrolled
      // when they actually invoke /rtp via QueueTask.fallback.
      region.openPersonalQueue(player.getUniqueId());
    }
  }

  private static void restoreTeleportData(UUID uuid, TeleportData restored, TeleportSessions sessions) {
    if (sessions.latestTeleportData.putIfAbsent(uuid, restored) == null) {
      String regionName = restored.targetRegionName != null
          ? restored.targetRegionName
          : (restored.targetRegion != null ? restored.targetRegion.name : null);
      if (regionName != null) {
        RTP.setLastRegionTeleportTime(uuid, regionName, restored.time);
      }
    }
  }
}
