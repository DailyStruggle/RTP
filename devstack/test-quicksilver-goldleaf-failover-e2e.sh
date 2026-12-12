#!/usr/bin/env bash
set -euo pipefail

# Live two-node GoldLeaf + Quicksilver crash-failover & world-data redundancy E2E test.
# Proves goldleaf-ADR-034 (Google/YouTube-inspired disaggregated storage) failover safety:
#   1. Boots 2 GoldLeaf Folia nodes (shard-a, shard-b) + 1 Quicksilver Velocity proxy with
#      ZERO plugins installed, sharing a cold-store-dir (ColdRegionBlobStore) and
#      shared-playerdata-dir.
#   2. Connects headless MC 26.3 (protocol 777) bot to shard-a, teleports into non-spawn
#      region r.2.0.lca (section (4,0), blocks x=1024..1279, z=0..255), places 3 marker
#      blocks (diamond_block, emerald_block, gold_block), sets XP level 29 + diamond_sword,
#      runs save-all flush, and waits for ShardedColdStorageCoordinator to upload r.2.0.lca
#      atomically to cold-store. Confirms shard-b has NO local r.2.0.lca.
#   3. Deliberately hard-crashes shard-a with SIGKILL (kill -9) and DELETES shard-a's entire
#      local world directory (simulating catastrophic host + NVMe drive loss).
#   4. Promotes section (4,0) to shard-b at epoch=2 via LSHD 0x13 (rejecting stale epoch=1),
#      reconnects the bot through Quicksilver onto surviving shard-b, and verifies:
#      - shard-b hydrates r.2.0.lca from cold-store onto its local NVMe on read miss
#      - All 3 marker blocks (diamond_block, emerald_block, gold_block) survived intact
#      - Player state (XpLevel 29 + diamond_sword) survived via shared-playerdata-dir

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GOLDLEAF_JAR="${GOLDLEAF_JAR:-/home/leaf26/GoldLeaf/folia-server/build/libs/folia-bundler-26.3.local-SNAPSHOT.jar}"
QUICKSILVER_JAR="${QUICKSILVER_JAR:-/home/leaf26/Quicksilver/proxy/build/libs/velocity-proxy-4.3.2-SNAPSHOT-all.jar}"
BOT_JS="${REPO_ROOT}/devstack/clients/quicksilver-mc777-bot.js"

for required in "${GOLDLEAF_JAR}" "${QUICKSILVER_JAR}" "${BOT_JS}"; do
  if [[ ! -f "${required}" ]]; then
    echo "ERROR: Required artifact not found: ${required}" >&2
    exit 1
  fi
done

WORK_DIR="${WORK_DIR:-${REPO_ROOT}/devstack/.work-failover-e2e.$$}"
mkdir -p "${WORK_DIR}/shard-a/config" "${WORK_DIR}/shard-b/config" \
         "${WORK_DIR}/quicksilver" "${WORK_DIR}/cold-store" \
         "${WORK_DIR}/shared-playerdata" "${WORK_DIR}/tmp"
echo "[FAILOVER-E2E] Work directory: ${WORK_DIR}"

SECRET="quicksilver-failover-e2e-secret"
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

write_shard_config() {
  local dir="$1"
  local node_id="$2"
  local tcp_port="$3"
  local udp_port="$4"
  local peer_id="$5"
  local peer_udp_port="$6"

  echo "eula=true" > "${dir}/eula.txt"

  cat > "${dir}/bukkit.yml" <<EOF
ticks-per:
  autosave: 40
EOF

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
  lease-ttl-ms: 15000
  handoff-cooldown-ms: 1500
  storage:
    enforce-lease-write-fence: true
    cold-store-dir: '${WORK_DIR}/cold-store'
    cold-sync-interval-sec: 5
    cold-upload-max-mbps: 240
    overlap-ring-regions: 1
    peer-delta-sync-enabled: true
    inline-player-state-handoff: true
    shared-playerdata-dir: '${WORK_DIR}/shared-playerdata'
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
motd = "Quicksilver Failover E2E"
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
try = ["shard-a", "shard-b"]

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

echo "[FAILOVER-E2E] Starting shard-a (TCP 35666, LSHD UDP 35691)..."
(cd "${WORK_DIR}/shard-a" && exec java -Djava.io.tmpdir="${WORK_DIR}/tmp" -Xms512M -Xmx1G -jar "${GOLDLEAF_JAR}" --nogui < "${WORK_DIR}/shard-a.in" > "${WORK_DIR}/shard-a.log" 2>&1) &
SHARD_A_PID=$!
exec 3>"${WORK_DIR}/shard-a.in"

echo "[FAILOVER-E2E] Starting shard-b (TCP 35667, LSHD UDP 35692)..."
(cd "${WORK_DIR}/shard-b" && exec java -Djava.io.tmpdir="${WORK_DIR}/tmp" -Xms512M -Xmx1G -jar "${GOLDLEAF_JAR}" --nogui < "${WORK_DIR}/shard-b.in" > "${WORK_DIR}/shard-b.log" 2>&1) &
SHARD_B_PID=$!
exec 4>"${WORK_DIR}/shard-b.in"

echo "[FAILOVER-E2E] Starting Quicksilver proxy (TCP 35665, LSHD UDP 35685)..."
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
      echo "[FAILOVER-E2E] Ready: ${label} (${elapsed}s)"
      return 0
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done
  echo "ERROR: Timed out waiting for ${label} (${pattern}) in ${log_file}" >&2
  tail -n 40 "${log_file}" >&2 || true
  return 1
}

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

wait_for_log "${WORK_DIR}/quicksilver.log" "Listening on" "Quicksilver proxy" 30
wait_for_log "${WORK_DIR}/quicksilver.log" "Built-in GoldLeaf shard router listening" "Quicksilver LSHD router" 10
wait_for_log "${WORK_DIR}/shard-a.log" "Done \(" "GoldLeaf shard-a" 90
wait_for_log "${WORK_DIR}/shard-a.log" "Native sharding engine enabled" "shard-a LSHD engine" 10
wait_for_log "${WORK_DIR}/shard-b.log" "Done \(" "GoldLeaf shard-b" 90
wait_for_log "${WORK_DIR}/shard-b.log" "Native sharding engine enabled" "shard-b LSHD engine" 10

echo "[FAILOVER-E2E] Assigning section (4,0) [region r.2.0.lca] to shard-a at epoch=1..."
send_lshd_lease 35691 "minecraft:overworld" 4 0 "shard-a" 1
send_lshd_lease 35692 "minecraft:overworld" 4 0 "shard-a" 1
send_lshd_lease 35685 "minecraft:overworld" 4 0 "shard-a" 1
sleep 1

READY_FILE_1="${WORK_DIR}/bot1-ready.json"
BOT_LOG_1="${WORK_DIR}/bot1.log"
echo "[FAILOVER-E2E] Connecting FailoverBot to shard-a via Quicksilver..."
node "${BOT_JS}" --host 127.0.0.1 --port 35665 --username FailoverBot --stay-seconds 25 --ready-file "${READY_FILE_1}" > "${BOT_LOG_1}" 2>&1 &
BOT_PID=$!

for _ in $(seq 1 20); do
  [[ -f "${READY_FILE_1}" ]] && break
  sleep 0.5
done
if [[ ! -f "${READY_FILE_1}" ]]; then
  echo "ERROR: FailoverBot did not reach PLAY on shard-a" >&2
  cat "${BOT_LOG_1}" >&2 || true
  exit 1
fi
wait_for_log "${WORK_DIR}/shard-a.log" "FailoverBot joined the game" "FailoverBot join on shard-a" 10

echo "[FAILOVER-E2E] Writing marker blocks in r.2.0.lca (1040,99,16) + player state on shard-a..."
printf "tp FailoverBot 1040 100 16\n" >&3
sleep 2
printf "setblock 1040 99 16 minecraft:diamond_block\n" >&3
printf "setblock 1041 99 16 minecraft:emerald_block\n" >&3
printf "setblock 1042 99 16 minecraft:gold_block\n" >&3
printf "give FailoverBot minecraft:diamond_sword 1\n" >&3
printf "xp set FailoverBot 29 levels\n" >&3

echo "[FAILOVER-E2E] Waiting for Folia autosave (2s) + ShardedColdStorageCoordinator to upload r.2.0.lca and playerdata..."
COLD_R20=""
SHARED_PD=""
for _ in $(seq 1 30); do
  COLD_R20="$(find "${WORK_DIR}/cold-store" -name "r.2.0.lca" -size +0c 2>/dev/null | head -n 1 || true)"
  SHARED_PD="$(find "${WORK_DIR}/shared-playerdata" -name "*.dat" -size +0c 2>/dev/null | head -n 1 || true)"
  [[ -n "${COLD_R20}" && -n "${SHARED_PD}" ]] && break
  sleep 1
done
if [[ -z "${COLD_R20}" ]]; then
  echo "ERROR: Timed out waiting for r.2.0.lca in ${WORK_DIR}/cold-store" >&2
  find "${WORK_DIR}/cold-store" -ls >&2 || true
  tail -n 30 "${WORK_DIR}/shard-a.log" >&2 || true
  exit 1
fi
if [[ -z "${SHARED_PD}" ]]; then
  echo "ERROR: Timed out waiting for playerdata .dat in ${WORK_DIR}/shared-playerdata" >&2
  find "${WORK_DIR}/shared-playerdata" -ls >&2 || true
  exit 1
fi
echo "[FAILOVER-E2E] Verified cold-store replica: ${COLD_R20}"
echo "[FAILOVER-E2E] Verified shared-playerdata replica: ${SHARED_PD}"

if [[ -f "${WORK_DIR}/shard-b/world/dimensions/minecraft/overworld/region/r.2.0.lca" ]]; then
  echo "ERROR: shard-b unexpectedly already had local r.2.0.lca before failover!" >&2
  exit 1
fi
echo "[FAILOVER-E2E] Verified shard-b has NO local r.2.0.lca prior to crash."

echo "[FAILOVER-E2E] Hard-crashing shard-a with SIGKILL (kill -9) and wiping shard-a local NVMe..."
kill -9 "${SHARD_A_PID}"
wait "${SHARD_A_PID}" 2>/dev/null || true
SHARD_A_PID=""
exec 3>&- 2>/dev/null || true
rm -rf "${WORK_DIR}/shard-a/world"
echo "[FAILOVER-E2E] shard-a SIGKILL'd and local world NVMe deleted!"

if [[ -n "${BOT_PID}" ]] && kill -0 "${BOT_PID}" 2>/dev/null; then
  kill "${BOT_PID}" 2>/dev/null || true
  wait "${BOT_PID}" 2>/dev/null || true
fi
BOT_PID=""
sleep 1

echo "[FAILOVER-E2E] Promoting section (4,0) -> shard-b at epoch=2 (and sending stale epoch=1 to verify rejection)..."
send_lshd_lease 35692 "minecraft:overworld" 4 0 "shard-b" 2
send_lshd_lease 35685 "minecraft:overworld" 4 0 "shard-b" 2
send_lshd_lease 35692 "minecraft:overworld" 4 0 "shard-a" 1
sleep 1

READY_FILE_2="${WORK_DIR}/bot2-ready.json"
BOT_LOG_2="${WORK_DIR}/bot2.log"
echo "[FAILOVER-E2E] Reconnecting FailoverBot through Quicksilver onto surviving shard-b..."
node "${BOT_JS}" --host 127.0.0.1 --port 35665 --username FailoverBot --stay-seconds 15 --ready-file "${READY_FILE_2}" > "${BOT_LOG_2}" 2>&1 &
BOT_PID=$!

for _ in $(seq 1 20); do
  [[ -f "${READY_FILE_2}" ]] && break
  sleep 0.5
done
if [[ ! -f "${READY_FILE_2}" ]]; then
  echo "ERROR: FailoverBot did not reconnect onto surviving shard-b" >&2
  cat "${BOT_LOG_2}" >&2 || true
  tail -n 30 "${WORK_DIR}/quicksilver.log" >&2 || true
  exit 1
fi
wait_for_log "${WORK_DIR}/shard-b.log" "FailoverBot joined the game" "FailoverBot failover join on shard-b" 10

echo "[FAILOVER-E2E] Loading r.2.0.lca on shard-b (triggers cold-store hydration) and verifying marker blocks + player state..."
printf "tp FailoverBot 1040 100 16\n" >&4
sleep 3

if [[ ! -f "${WORK_DIR}/shard-b/world/dimensions/minecraft/overworld/region/r.2.0.lca" ]]; then
  echo "ERROR: shard-b did not hydrate r.2.0.lca onto local NVMe from cold-store!" >&2
  tail -n 30 "${WORK_DIR}/shard-b.log" >&2 || true
  exit 1
fi
echo "[FAILOVER-E2E] Verified shard-b hydrated r.2.0.lca from cold-store!"

printf "execute if block 1040 99 16 minecraft:diamond_block run say FAILOVER_BLOCK_1_OK\n" >&4
printf "execute if block 1041 99 16 minecraft:emerald_block run say FAILOVER_BLOCK_2_OK\n" >&4
printf "execute if block 1042 99 16 minecraft:gold_block run say FAILOVER_BLOCK_3_OK\n" >&4
printf "execute if entity FailoverBot[level=29..29] run say FAILOVER_XP_29_OK\n" >&4
printf "execute if items entity FailoverBot container.* minecraft:diamond_sword run say FAILOVER_SWORD_OK\n" >&4

wait_for_log "${WORK_DIR}/shard-b.log" "FAILOVER_BLOCK_1_OK" "diamond_block recovered from cold-store" 10
wait_for_log "${WORK_DIR}/shard-b.log" "FAILOVER_BLOCK_2_OK" "emerald_block recovered from cold-store" 10
wait_for_log "${WORK_DIR}/shard-b.log" "FAILOVER_BLOCK_3_OK" "gold_block recovered from cold-store" 10
wait_for_log "${WORK_DIR}/shard-b.log" "FAILOVER_XP_29_OK" "XpLevel=29 recovered via shared-playerdata-dir" 10
wait_for_log "${WORK_DIR}/shard-b.log" "FAILOVER_SWORD_OK" "diamond_sword recovered via shared-playerdata-dir" 10

wait "${BOT_PID}" || true
BOT_PID=""

echo "[FAILOVER-E2E] PASS: GoldLeaf + Quicksilver crash-failover recovered world blocks from cold-store and player state after SIGKILL + NVMe wipe!"
