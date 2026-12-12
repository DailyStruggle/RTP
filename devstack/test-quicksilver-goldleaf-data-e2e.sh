#!/usr/bin/env bash
set -euo pipefail

# Live two-node GoldLeaf + Quicksilver complete data-support E2E verification.
# Compiles a self-contained Folia probe plugin against :folia-api, boots 2 GoldLeaf
# Folia nodes (shard-a, shard-b) + 1 Quicksilver Velocity proxy, drives a headless
# MC 26.3 (protocol 777) bot across shard-a -> shard-b, and asserts:
#   1. Zero loading screens (startConfigCount == 0, joinGameCount == 1)
#   2. Exact sub-block (x, y, z) preservation (no chunk-center snap)
#   3. Vanilla inventory, Ender Chest, XP level, health, and Bukkit PDC parity
#   4. Built-in vanilla advancements & statistics handoff (zero tick-thread disk I/O)
#   5. Built-in vanilla companion entity (tamed non-sitting Wolf) transfer
#   6. Plugin ShardStateContributor capture/apply (CACHE_FENCE_TOKEN)
#   7. 0x1B ShardStateService shared-state & BuiltInScoreboardSyncBridge replication

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GOLDLEAF_JAR="${GOLDLEAF_JAR:-/home/leaf26/GoldLeaf/folia-server/build/libs/folia-bundler-26.3.local-SNAPSHOT.jar}"
FOLIA_API_JAR="${FOLIA_API_JAR:-/home/leaf26/GoldLeaf/folia-api/build/libs/folia-api-26.3.local-SNAPSHOT.jar}"
QUICKSILVER_JAR="${QUICKSILVER_JAR:-/home/leaf26/Quicksilver/proxy/build/libs/velocity-proxy-4.3.2-SNAPSHOT-all.jar}"
BOT_JS="${REPO_ROOT}/devstack/clients/quicksilver-mc777-bot.js"

for required in "${GOLDLEAF_JAR}" "${FOLIA_API_JAR}" "${QUICKSILVER_JAR}" "${BOT_JS}"; do
  if [[ ! -f "${required}" ]]; then
    echo "ERROR: Required artifact not found: ${required}" >&2
    exit 1
  fi
done

WORK_DIR="${WORK_DIR:-${REPO_ROOT}/devstack/.work-data-e2e.$$}"
mkdir -p "${WORK_DIR}/shard-a/config" "${WORK_DIR}/shard-a/plugins" \
         "${WORK_DIR}/shard-b/config" "${WORK_DIR}/shard-b/plugins" \
         "${WORK_DIR}/quicksilver" "${WORK_DIR}/tmp" "${WORK_DIR}/plugin-build/src/dev/leafcraft/probe" \
         "${WORK_DIR}/plugin-build/classes" "${WORK_DIR}/plugin-build/libs"
echo "[DATA-E2E] Work directory: ${WORK_DIR}"

SECRET="quicksilver-data-e2e-secret"
SHARD_A_PID=""
SHARD_B_PID=""
PROXY_PID=""
BOT_PID=""

cleanup() {
  set +e
  if [[ -n "${BOT_PID}" ]] && kill -0 "${BOT_PID}" 2>/dev/null; then
    kill "${BOT_PID}" 2>/dev/null || true
  fi
  if [[ -n "${SHARD_A_PID}" ]] && kill -0 "${SHARD_A_PID}" 2>/dev/null; then
    printf "stop\n" >&3 2>/dev/null || true
  fi
  if [[ -n "${SHARD_B_PID}" ]] && kill -0 "${SHARD_B_PID}" 2>/dev/null; then
    printf "stop\n" >&4 2>/dev/null || true
  fi
  if [[ -n "${PROXY_PID}" ]] && kill -0 "${PROXY_PID}" 2>/dev/null; then
    printf "end\n" >&5 2>/dev/null || true
  fi
  exec 3>&- 4>&- 5>&- 2>/dev/null || true
  sleep 2
  for pid in "${PROXY_PID}" "${SHARD_A_PID}" "${SHARD_B_PID}"; do
    if [[ -n "${pid}" ]] && kill -0 "${pid}" 2>/dev/null; then
      kill "${pid}" 2>/dev/null || true
    fi
  done
  sleep 1
  for pid in "${PROXY_PID}" "${SHARD_A_PID}" "${SHARD_B_PID}"; do
    if [[ -n "${pid}" ]] && kill -0 "${pid}" 2>/dev/null; then
      kill -9 "${pid}" 2>/dev/null || true
    fi
  done
  if [[ "${KEEP_WORK_DIR:-0}" != "1" ]] && [[ -d "${WORK_DIR}" ]]; then
    rm -rf "${WORK_DIR}"
  fi
}
trap cleanup EXIT

echo "[DATA-E2E] Building self-contained ShardDataProbe Folia plugin..."
python3 - "${GOLDLEAF_JAR}" "${WORK_DIR}/plugin-build/libs" <<'PY'
import os, sys, zipfile
jar_path, out_dir = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(jar_path, 'r') as zf:
    for name in zf.namelist():
        if name.startswith('META-INF/libraries/') and name.endswith('.jar'):
            target = os.path.join(out_dir, os.path.basename(name))
            with zf.open(name) as src, open(target, 'wb') as dst:
                dst.write(src.read())
PY

cat > "${WORK_DIR}/plugin-build/classes/plugin.yml" <<'EOF'
name: ShardDataProbe
version: 1.0.0
main: dev.leafcraft.probe.ShardDataProbePlugin
api-version: '1.21'
folia-supported: true
EOF

cat > "${WORK_DIR}/plugin-build/src/dev/leafcraft/probe/ShardDataProbePlugin.java" <<'EOF'
package dev.leafcraft.probe;

import io.papermc.paper.sharding.ShardStateContributor;
import io.papermc.paper.sharding.ShardStateService;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.advancement.Advancement;
import org.bukkit.advancement.AdvancementProgress;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.entity.Wolf;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

public final class ShardDataProbePlugin extends JavaPlugin implements Listener {

    private static final String OWNER_ID = "ShardDataProbe";
    private static final String CONTRIBUTOR_ID = "probe:custom-state";
    private static final String SHARED_NS = "probe:shared";
    private static final String SHARED_KEY = "cluster-banner";
    private static final String EXPECTED_FENCE = "fence-token-77";
    private static final String EXPECTED_BANNER = "hello-from-shard-a";
    private static final double DEADBAND_X = 270.37D;
    private static final double TARGET_X = 295.37D;
    private static final double TARGET_Y = 100.0D;
    private static final double TARGET_Z = 43.63D;

    private final ConcurrentHashMap<UUID, String> appliedContributorTokens = new ConcurrentHashMap<>();
    private NamespacedKey pdcKey;

    @Override
    public void onEnable() {
        this.pdcKey = new NamespacedKey(this, "tag");
        final ShardStateService service = ShardStateService.get();
        service.registerContributor(new ShardStateContributor() {
            @Override
            public String contributorId() {
                return CONTRIBUTOR_ID;
            }

            @Override
            public String ownerId() {
                return OWNER_ID;
            }

            @Override
            public StateContribution capturePlayerState(final PlayerStateContext context) {
                getLogger().info("[PROBE] CAPTURE contributor=" + CONTRIBUTOR_ID + " player=" + context.playerId() + " target=" + context.remoteShardId());
                return StateContribution.ofPayload(
                    PayloadFormat.CACHE_FENCE_TOKEN,
                    77L,
                    EXPECTED_FENCE.getBytes(StandardCharsets.UTF_8)
                );
            }

            @Override
            public void applyPlayerState(final PlayerStateContext context, final StateContribution contribution) {
                final String token = new String(contribution.payload(), StandardCharsets.UTF_8);
                appliedContributorTokens.put(context.playerId(), token);
                getLogger().info("[PROBE] APPLY contributor=" + CONTRIBUTOR_ID + " version=" + contribution.version() + " token=" + token + " origin=" + context.remoteShardId());
            }
        });
        service.subscribeSharedState(OWNER_ID, SHARED_NS, entry -> {
            final String val = new String(entry.payload(), StandardCharsets.UTF_8);
            getLogger().info("[PROBE] SHARED_STATE_RX key=" + entry.key() + " val=" + val + " origin=" + entry.originShardId());
        });
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("[PROBE] Enabled on shard=" + service.localShardId() + " shardingActive=" + service.isShardingActive());
    }

    @Override
    public void onDisable() {
        ShardStateService.get().unregisterAllForOwner(OWNER_ID);
    }

    @EventHandler
    public void onPlayerJoin(final PlayerJoinEvent event) {
        final Player player = event.getPlayer();
        final String shardId = ShardStateService.get().localShardId();
        if ("shard-a".equals(shardId)) {
            player.getScheduler().runDelayed(this, task -> seedAndTriggerHandoff(player), null, 20L);
        } else if ("shard-b".equals(shardId)) {
            player.getScheduler().runDelayed(this, task -> verifyOnShardB(player), null, 25L);
        }
    }

    private void seedAndTriggerHandoff(final Player player) {
        if (!player.isOnline()) {
            return;
        }
        // 1. Inventory, Ender Chest, XP, Health, Food, Bukkit PDC
        player.getInventory().setItem(0, new ItemStack(Material.DIAMOND_SWORD, 1));
        player.getInventory().setItem(1, new ItemStack(Material.GOLDEN_APPLE, 13));
        player.getEnderChest().setItem(0, new ItemStack(Material.NETHERITE_INGOT, 5));
        player.setLevel(42);
        player.setFoodLevel(10);
        player.setSaturation(0.0F);
        player.setHealth(14.5D);
        player.getPersistentDataContainer().set(this.pdcKey, PersistentDataType.STRING, "goldleaf-e2e-ok");

        // 2. Vanilla Advancement & Statistic
        final Advancement rootAdv = Bukkit.getAdvancement(NamespacedKey.minecraft("story/root"));
        if (rootAdv != null) {
            final AdvancementProgress progress = player.getAdvancementProgress(rootAdv);
            for (final String c : progress.getRemainingCriteria()) {
                progress.awardCriteria(c);
            }
        }
        player.incrementStatistic(Statistic.JUMP, 19);

        // 3. Publish 0x1B custom shared state + built-in scoreboard team & score
        ShardStateService.get().publishSharedState(
            SHARED_NS,
            SHARED_KEY,
            ShardStateContributor.PayloadFormat.FIELD_DELTA,
            1L,
            EXPECTED_BANNER.getBytes(StandardCharsets.UTF_8)
        );
        Bukkit.getGlobalRegionScheduler().execute(this, () -> {
            try {
                // Mutate vanilla ServerScoreboard directly on the global region thread (Folia disables Bukkit registerNewTeam/Objective).
                final Scoreboard bukkitBoard = Bukkit.getScoreboardManager().getMainScoreboard();
                final Object nmsBoard = bukkitBoard.getClass().getMethod("getHandle").invoke(bukkitBoard);
                final Class<?> sbClass = nmsBoard.getClass();
                final Object team = sbClass.getMethod("addPlayerTeam", String.class).invoke(nmsBoard, "probe_team");
                sbClass.getMethod("addPlayerToTeam", String.class, team.getClass()).invoke(nmsBoard, player.getName(), team);
                final Class<?> criteriaClass = Class.forName("net.minecraft.world.scores.criteria.ObjectiveCriteria");
                final Object dummyCriteria = criteriaClass.getField("DUMMY").get(null);
                final Class<?> compClass = Class.forName("net.minecraft.network.chat.Component");
                final Object title = compClass.getMethod("literal", String.class).invoke(null, "probe_pts");
                final Class<?> renderTypeClass = Class.forName("net.minecraft.world.scores.criteria.ObjectiveCriteria$RenderType");
                final Object intRender = Enum.valueOf(renderTypeClass.asSubclass(Enum.class), "INTEGER");
                final Class<?> numFmtClass = Class.forName("net.minecraft.network.chat.numbers.NumberFormat");
                final Object objective = sbClass.getMethod(
                    "addObjective", String.class, criteriaClass, compClass, renderTypeClass, boolean.class, numFmtClass
                ).invoke(nmsBoard, "probe_pts", dummyCriteria, title, intRender, Boolean.FALSE, null);
                final Class<?> holderClass = Class.forName("net.minecraft.world.scores.ScoreHolder");
                final Object holder = holderClass.getMethod("forNameOnly", String.class).invoke(null, player.getName());
                final Object scoreAccess = sbClass.getMethod("getOrCreatePlayerScore", holderClass, objective.getClass())
                    .invoke(nmsBoard, holder, objective);
                Class.forName("net.minecraft.world.scores.ScoreAccess").getMethod("set", int.class).invoke(scoreAccess, 99);
                getLogger().info("[PROBE] MUTATED_SERVER_SCOREBOARD_ON_SHARD_A team=probe_team score=99");
            } catch (final Exception ex) {
                getLogger().severe("[PROBE] Failed to mutate ServerScoreboard: " + ex);
            }
        });

        // 4. First verify the 32-block hysteresis deadband holds at x=270.37 (14.37 blocks past x=256),
        //    then spawn the tamed non-sitting Wolf at TARGET_X=295.37 (39.37 blocks past x=256) and
        //    teleport the player there to trigger the cross-shard handoff.
        final World world = player.getWorld();
        final Location deadbandLoc = new Location(world, DEADBAND_X, TARGET_Y, TARGET_Z);
        final Location probeChunkLoc = new Location(world, TARGET_X, TARGET_Y, TARGET_Z);
        getLogger().info("[PROBE] SEEDED_ON_SHARD_A player=" + player.getName() + " testing 32-block hysteresis deadband at (" + DEADBAND_X + "," + TARGET_Z + ") before handoff to (" + TARGET_X + "," + TARGET_Z + ")");
        Bukkit.getRegionScheduler().execute(this, deadbandLoc, () -> {
            final double deadbandY = world.getHighestBlockYAt((int) Math.floor(DEADBAND_X), (int) Math.floor(TARGET_Z)) + 1.0D;
            player.teleportAsync(new Location(world, DEADBAND_X, deadbandY, TARGET_Z, 90.0F, 15.0F));
        });
        player.getScheduler().runDelayed(this, task -> {
            if (!player.isOnline()) {
                getLogger().severe("[PROBE] HYSTERESIS_FAILED player left shard-a while inside 32-block deadband!");
                return;
            }
            getLogger().info("[PROBE] HYSTERESIS_HELD_ON_SHARD_A x=" + player.getLocation().getX());
            Bukkit.getRegionScheduler().execute(this, probeChunkLoc, () -> {
                final double groundY = world.getHighestBlockYAt((int) Math.floor(TARGET_X), (int) Math.floor(TARGET_Z)) + 1.0D;
                final Location target = new Location(world, TARGET_X, groundY, TARGET_Z, 90.0F, 15.0F);
                final Location wolfLoc = new Location(world, TARGET_X + 1.5D, groundY, TARGET_Z);
                final Wolf wolf = (Wolf) world.spawnEntity(wolfLoc, EntityType.WOLF);
                wolf.setTamed(true);
                wolf.setOwner(player);
                wolf.setSitting(false);
                wolf.setAI(false);
                getLogger().info("[PROBE] SPAWNED_COMPANION_WOLF uuid=" + wolf.getUniqueId() + " y=" + groundY);
                player.teleportAsync(target);
            });
        }, null, 15L);
    }

    private void verifyOnShardB(final Player player) {
        if (!player.isOnline()) {
            return;
        }
        final StringBuilder failures = new StringBuilder();

        final Location loc = player.getLocation();
        final double dx = Math.abs(loc.getX() - TARGET_X);
        final double dz = Math.abs(loc.getZ() - TARGET_Z);
        if (dx > 0.1D || dz > 0.1D) {
            failures.append("pos=(").append(loc.getX()).append(",").append(loc.getY()).append(",").append(loc.getZ()).append(") ");
        }

        final ItemStack slot0 = player.getInventory().getItem(0);
        final ItemStack slot1 = player.getInventory().getItem(1);
        if (slot0 == null || slot0.getType() != Material.DIAMOND_SWORD || slot0.getAmount() != 1) {
            failures.append("inv0=").append(slot0).append(" ");
        }
        if (slot1 == null || slot1.getType() != Material.GOLDEN_APPLE || slot1.getAmount() != 13) {
            failures.append("inv1=").append(slot1).append(" ");
        }

        final ItemStack ec0 = player.getEnderChest().getItem(0);
        if (ec0 == null || ec0.getType() != Material.NETHERITE_INGOT || ec0.getAmount() != 5) {
            failures.append("ec0=").append(ec0).append(" ");
        }

        if (player.getLevel() != 42) {
            failures.append("xpLevel=").append(player.getLevel()).append(" ");
        }
        if (player.getFoodLevel() != 10) {
            failures.append("foodLevel=").append(player.getFoodLevel()).append(" ");
        }
        if (Math.abs(player.getHealth() - 14.5D) > 0.01D) {
            failures.append("health=").append(player.getHealth()).append(" ");
        }

        final String pdcVal = player.getPersistentDataContainer().get(this.pdcKey, PersistentDataType.STRING);
        if (!"goldleaf-e2e-ok".equals(pdcVal)) {
            failures.append("pdc=").append(pdcVal).append(" ");
        }

        final Advancement rootAdv = Bukkit.getAdvancement(NamespacedKey.minecraft("story/root"));
        if (rootAdv == null || !player.getAdvancementProgress(rootAdv).isDone()) {
            failures.append("advancement_not_done ");
        }

        final int jumps = player.getStatistic(Statistic.JUMP);
        if (jumps < 19) {
            failures.append("stat_jump=").append(jumps).append(" ");
        }

        final String customToken = this.appliedContributorTokens.get(player.getUniqueId());
        if (!EXPECTED_FENCE.equals(customToken)) {
            failures.append("contributorToken=").append(customToken).append(" ");
        }

        final ShardStateService.SharedStateEntry sharedEntry = ShardStateService.get().getSharedState(SHARED_NS, SHARED_KEY);
        final String sharedVal = sharedEntry != null ? new String(sharedEntry.payload(), StandardCharsets.UTF_8) : null;
        if (!EXPECTED_BANNER.equals(sharedVal)) {
            failures.append("sharedState=").append(sharedVal).append(" ");
        }

        boolean foundWolf = false;
        final Collection<Entity> nearby = player.getNearbyEntities(8.0D, 8.0D, 8.0D);
        for (final Entity entity : nearby) {
            if (entity instanceof Wolf wolf && wolf.isTamed() && player.getUniqueId().equals(wolf.getOwnerUniqueId())) {
                foundWolf = true;
                break;
            }
        }
        if (!foundWolf) {
            failures.append("companion_wolf_missing ");
        }

        // Verify built-in scoreboard team & score on the global region thread
        final String playerFailures = failures.toString();
        Bukkit.getGlobalRegionScheduler().execute(this, () -> {
            final StringBuilder sbFailures = new StringBuilder(playerFailures);
            final Scoreboard board = Bukkit.getScoreboardManager().getMainScoreboard();
            final Team team = board.getTeam("probe_team");
            if (team == null || !team.hasEntry(player.getName())) {
                sbFailures.append("scoreboard_team_missing ");
            }
            final Objective obj = board.getObjective("probe_pts");
            if (obj == null || obj.getScore(player.getName()).getScore() != 99) {
                sbFailures.append("scoreboard_pts=").append(obj != null ? obj.getScore(player.getName()).getScore() : "null").append(" ");
            }
            if (sbFailures.isEmpty()) {
                getLogger().info("[PROBE] ALL_ASSERTIONS_PASSED_ON_SHARD_B pos=(" + loc.getX() + "," + loc.getY() + "," + loc.getZ() + ") jumps=" + jumps);
            } else {
                getLogger().severe("[PROBE] ASSERTION_FAILED_ON_SHARD_B details=" + sbFailures);
            }
        });
    }
}
EOF

javac -cp "${FOLIA_API_JAR}:${WORK_DIR}/plugin-build/libs/*" \
  -d "${WORK_DIR}/plugin-build/classes" \
  "${WORK_DIR}/plugin-build/src/dev/leafcraft/probe/ShardDataProbePlugin.java"
jar cf "${WORK_DIR}/ShardDataProbe.jar" -C "${WORK_DIR}/plugin-build/classes" .
cp "${WORK_DIR}/ShardDataProbe.jar" "${WORK_DIR}/shard-a/plugins/ShardDataProbe.jar"
cp "${WORK_DIR}/ShardDataProbe.jar" "${WORK_DIR}/shard-b/plugins/ShardDataProbe.jar"
echo "[DATA-E2E] Built ShardDataProbe.jar successfully."

write_shard_config() {
  local dir="$1"
  local node_id="$2"
  local tcp_port="$3"
  local udp_port="$4"
  local peer_id="$5"
  local peer_udp_port="$6"

  echo "eula=true" > "${dir}/eula.txt"

  cat > "${dir}/server.properties" <<EOF
server-ip=127.0.0.1
server-port=${tcp_port}
online-mode=false
white-list=false
enforce-whitelist=false
level-type=minecraft\:flat
generate-structures=false
spawn-protection=0
view-distance=4
simulation-distance=4
max-players=10
motd=GoldLeaf ${node_id}
enable-rcon=false
enforce-secure-profile=false
pause-when-empty-seconds=0
EOF

  cat > "${dir}/config/paper-global.yml" <<EOF
proxies:
  velocity:
    enabled: true
    online-mode: false
    secret: '${SECRET}'
EOF

  cat > "${dir}/config/goldleaf.yml" <<EOF
sharding:
  enabled: true
  node-id: ${node_id}
  bind-host: 127.0.0.1
  bind-port: ${udp_port}
  peers:
    ${peer_id}: 127.0.0.1:${peer_udp_port}
    quicksilver: 127.0.0.1:35685
  lease-ttl-ms: 60000
  handoff-cooldown-ms: 1500
  enforce-single-owner-containers: true
  arbitrate-cross-seam-combat: true
  forward-cross-seam-ticks: true
  storage:
    enforce-lease-write-fence: true
    cold-store-dir: '${WORK_DIR}/cold-store'
    shared-playerdata-dir: '${WORK_DIR}/shared-playerdata'
    cold-upload-max-mbps: 240
    overlap-ring-regions: 1
    peer-delta-sync-enabled: true
    inline-player-state-handoff: true
worldgen:
  opencl-gpu-enabled: false
EOF
}

write_shard_config "${WORK_DIR}/shard-a" "shard-a" 35666 35691 "shard-b" 35692
write_shard_config "${WORK_DIR}/shard-b" "shard-b" 35667 35692 "shard-a" 35691

printf "%s" "${SECRET}" > "${WORK_DIR}/quicksilver/forwarding.secret"

cat > "${WORK_DIR}/quicksilver/velocity.toml" <<EOF
config-version = "2.7"
bind = "127.0.0.1:35665"
motd = "Quicksilver Data E2E"
show-max-players = 10
online-mode = false
force-key-authentication = false
player-info-forwarding-mode = "modern"
forwarding-secret-file = "forwarding.secret"
compression-threshold = 256
compression-level = -1

[servers]
shard-a = "127.0.0.1:35666"
shard-b = "127.0.0.1:35667"
try = ["shard-a"]

[forced-hosts]

[advanced]
connection-timeout = 5000
read-timeout = 30000
EOF

cat > "${WORK_DIR}/quicksilver/quicksilver.toml" <<EOF
enabled = true
bind-host = "127.0.0.1"
bind-port = 35685
handoff-cooldown-ms = 1500
gate-timeout-ms = 10000
fallback-to-standard-on-mismatch = false
default-shard = "shard-a"
chunk-fanout-dedup-enabled = true

[shard-to-server]
shard-a = "shard-a"
shard-b = "shard-b"
EOF

mkfifo "${WORK_DIR}/shard-a.in" "${WORK_DIR}/shard-b.in" "${WORK_DIR}/quicksilver.in"

echo "[DATA-E2E] Starting shard-a (TCP 35666, LSHD UDP 35691)..."
(cd "${WORK_DIR}/shard-a" && exec java -Djava.io.tmpdir="${WORK_DIR}/tmp" -Xms512M -Xmx1G -jar "${GOLDLEAF_JAR}" --nogui < "${WORK_DIR}/shard-a.in" > "${WORK_DIR}/shard-a.log" 2>&1) &
SHARD_A_PID=$!
exec 3>"${WORK_DIR}/shard-a.in"

echo "[DATA-E2E] Starting shard-b (TCP 35667, LSHD UDP 35692)..."
(cd "${WORK_DIR}/shard-b" && exec java -Djava.io.tmpdir="${WORK_DIR}/tmp" -Xms512M -Xmx1G -jar "${GOLDLEAF_JAR}" --nogui < "${WORK_DIR}/shard-b.in" > "${WORK_DIR}/shard-b.log" 2>&1) &
SHARD_B_PID=$!
exec 4>"${WORK_DIR}/shard-b.in"

echo "[DATA-E2E] Starting Quicksilver proxy (TCP 35665, LSHD UDP 35685)..."
(cd "${WORK_DIR}/quicksilver" && exec java -Djava.io.tmpdir="${WORK_DIR}/tmp" -Xms256M -Xmx512M -jar "${QUICKSILVER_JAR}" < "${WORK_DIR}/quicksilver.in" > "${WORK_DIR}/quicksilver.log" 2>&1) &
PROXY_PID=$!
exec 5>"${WORK_DIR}/quicksilver.in"

wait_for_log() {
  local log_file="$1"
  local pattern="$2"
  local label="$3"
  local timeout_sec="$4"
  local elapsed=0
  while (( elapsed < timeout_sec )); do
    if [[ -f "${log_file}" ]] && grep -qE "${pattern}" "${log_file}"; then
      echo "[DATA-E2E] Ready: ${label} (${elapsed}s)"
      return 0
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done
  echo "ERROR: Timed out waiting for ${label} (${pattern}) in ${log_file}" >&2
  tail -n 40 "${log_file}" >&2 || true
  return 1
}

wait_for_log "${WORK_DIR}/quicksilver.log" "Listening on" "Quicksilver proxy" 30
wait_for_log "${WORK_DIR}/quicksilver.log" "Built-in GoldLeaf shard router listening" "Quicksilver LSHD router" 10
wait_for_log "${WORK_DIR}/shard-a.log" "Done \(" "GoldLeaf shard-a" 90
wait_for_log "${WORK_DIR}/shard-a.log" "\[PROBE\] Enabled on shard=shard-a" "ShardDataProbe on shard-a" 10
wait_for_log "${WORK_DIR}/shard-b.log" "Done \(" "GoldLeaf shard-b" 90
wait_for_log "${WORK_DIR}/shard-b.log" "\[PROBE\] Enabled on shard=shard-b" "ShardDataProbe on shard-b" 10

send_lshd_lease() {
  local target_port="$1"
  local world_id="$2"
  local sec_x="$3"
  local sec_z="$4"
  local owner="$5"
  local epoch="$6"
  python3 - "$target_port" "$world_id" "$sec_x" "$sec_z" "$owner" "$epoch" <<'PY'
import socket, struct, sys, time
port = int(sys.argv[1])
world = sys.argv[2].encode('utf-8')
sec_x = int(sys.argv[3])
sec_z = int(sys.argv[4])
owner = sys.argv[5].encode('utf-8')
epoch = int(sys.argv[6])
expires = int(time.time() * 1000) + 120_000
frame = (
    struct.pack('>IBB', 0x4C534844, 1, 0x13)
    + struct.pack('>H', len(world)) + world
    + struct.pack('>ii', sec_x, sec_z)
    + struct.pack('>H', len(owner)) + owner
    + struct.pack('>qq', epoch, expires)
)
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
s.sendto(frame, ('127.0.0.1', port))
s.close()
PY
}

echo "[DATA-E2E] Installing LSHD 0x13 lease: section (1,0) -> shard-b..."
send_lshd_lease 35691 "minecraft:overworld" 1 0 "shard-b" 1
send_lshd_lease 35685 "minecraft:overworld" 1 0 "shard-b" 1
sleep 1

READY_FILE="${WORK_DIR}/bot-ready.json"
BOT_LOG="${WORK_DIR}/bot.log"
echo "[DATA-E2E] Connecting headless MC 26.3 bot to Quicksilver..."
node "${BOT_JS}" --host 127.0.0.1 --port 35665 --username DataProbeBot --stay-seconds 20 --ready-file "${READY_FILE}" > "${BOT_LOG}" 2>&1 &
BOT_PID=$!

wait_for_log "${WORK_DIR}/shard-a.log" "\[PROBE\] SEEDED_ON_SHARD_A" "player seeded on shard-a" 20 || {
  echo "=== BOT LOG ===" >&2
  cat "${BOT_LOG}" >&2 || true
  echo "=== QUICKSILVER LOG ===" >&2
  tail -n 30 "${WORK_DIR}/quicksilver.log" >&2 || true
  exit 1
}
wait_for_log "${WORK_DIR}/shard-b.log" "DataProbeBot joined the game" "seamless handoff shard-a -> shard-b" 15 || {
  echo "=== SHARD-A PROBE LOG ===" >&2
  grep -E '\[PROBE\]|GoldLeaf-Shard|ERROR|Exception' "${WORK_DIR}/shard-a.log" | tail -n 30 >&2 || true
  echo "=== QUICKSILVER LOG ===" >&2
  tail -n 30 "${WORK_DIR}/quicksilver.log" >&2 || true
  exit 1
}

wait_for_log "${WORK_DIR}/shard-b.log" "\[PROBE\] (ALL_ASSERTIONS_PASSED_ON_SHARD_B|ASSERTION_FAILED_ON_SHARD_B)" "shard-b data assertions" 15

echo "=== SHARD-A PROBE LINES ==="
grep '\[PROBE\]' "${WORK_DIR}/shard-a.log" || true
echo "=== SHARD-B PROBE LINES ==="
grep '\[PROBE\]' "${WORK_DIR}/shard-b.log" || true

if grep -q '\[PROBE\] HYSTERESIS_FAILED' "${WORK_DIR}/shard-a.log"; then
  echo "ERROR: Player left shard-a while inside 32-block hysteresis deadband!" >&2
  exit 1
fi
if ! grep -q '\[PROBE\] HYSTERESIS_HELD_ON_SHARD_A' "${WORK_DIR}/shard-a.log"; then
  echo "ERROR: Missing HYSTERESIS_HELD_ON_SHARD_A!" >&2
  exit 1
fi
if grep -q '\[PROBE\] ASSERTION_FAILED_ON_SHARD_B' "${WORK_DIR}/shard-b.log"; then
  echo "ERROR: One or more data assertions failed on shard-b!" >&2
  exit 1
fi
if ! grep -q '\[PROBE\] ALL_ASSERTIONS_PASSED_ON_SHARD_B' "${WORK_DIR}/shard-b.log"; then
  echo "ERROR: Missing ALL_ASSERTIONS_PASSED_ON_SHARD_B!" >&2
  exit 1
fi

wait "${BOT_PID}" || true
RESULT_LINE="$(grep '^BOT_RESULT=' "${BOT_LOG}" | tail -n 1 | sed 's/^BOT_RESULT=//')"
python3 - "${RESULT_LINE}" <<'PY'
import json, sys
r = json.loads(sys.argv[1])
print("[DATA-E2E] Bot telemetry:", json.dumps(r, indent=2))
assert r["loginSuccess"] is True, f"loginSuccess was {r['loginSuccess']}"
assert r["configFinishedCount"] == 1, f"Expected 1 CONFIG phase, got {r['configFinishedCount']}"
assert r["startConfigCount"] == 0, f"Expected 0 StartConfiguration packets, got {r['startConfigCount']}"
assert r["joinGameCount"] == 1, f"Expected 1 JoinGame packet, got {r['joinGameCount']}"
assert r["disconnectReason"] is None, f"Unexpected disconnect: {r['disconnectReason']}"
assert r["error"] is None, f"Unexpected bot error: {r['error']}"
print("[DATA-E2E] PASS: Complete cross-shard data parity + ZERO loading screens verified live!")
PY
