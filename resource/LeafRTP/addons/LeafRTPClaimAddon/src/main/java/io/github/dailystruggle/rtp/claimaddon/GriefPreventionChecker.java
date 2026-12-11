package io.github.dailystruggle.rtp.claimaddon;

import java.util.Collection;
import me.ryanhamshire.GriefPrevention.Claim;
import me.ryanhamshire.GriefPrevention.GriefPrevention;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

/** Checker for GriefPrevention claims */
public class GriefPreventionChecker {
  private GriefPreventionChecker() {}

  private static GriefPrevention getGriefPrevention() {
    Plugin plugin = Bukkit.getServer().getPluginManager().getPlugin("GriefPrevention");
    if (!(plugin instanceof GriefPrevention)) {
      return null;
    }
    return (GriefPrevention) plugin;
  }

  public static Boolean isInClaim(io.github.dailystruggle.rtp.api.world.RTPCoords location) {
    if (location == null) return false;
    Location loc = ClaimLocationResolver.toLocation(location);
    if (loc == null) return false;
    return isInClaim(loc);
  }

  public static Boolean isInClaim(Location location) {
    try {
      if (getGriefPrevention() == null) return false;
      if (location == null) return false;
      World targetWorld = location.getWorld();
      if (targetWorld == null) return false;
      int chunkX = location.getBlockX() >> 4;
      int chunkZ = location.getBlockZ() >> 4;
      // DataStore.getClaims(chunkX, chunkZ) hashes only chunkX/chunkZ across all worlds.
      // Whole-chunk rejection is intentional, but claims must match the candidate's world.
      Collection<Claim> claims = GriefPrevention.instance.dataStore.getClaims(chunkX, chunkZ);
      if (claims == null || claims.isEmpty()) return false;
      for (Claim claim : claims) {
        if (claim == null) continue;
        Location lesser = claim.getLesserBoundaryCorner();
        World claimWorld = lesser != null ? lesser.getWorld() : null;
        if (claimWorld == null) {
          Location greater = claim.getGreaterBoundaryCorner();
          claimWorld = greater != null ? greater.getWorld() : null;
        }
        if (targetWorld.equals(claimWorld)) {
          return true;
        }
      }
      return false;
    } catch (Throwable t) {
      return ClaimCheckFailure.handle("GriefPrevention", t);
    }
  }
}
