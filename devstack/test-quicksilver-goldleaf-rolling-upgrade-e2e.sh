#!/usr/bin/env bash
set -euo pipefail

# Live two-node GoldLeaf + Quicksilver zero-loading-screen rolling-upgrade drain E2E test.
# Proves goldleaf-ADR-034 graceful shutdown RPO=0 durability + seamless PLAY swap:
#   1. Boots shard-v1 + Quicksilver proxy with cold-sync-interval-sec=60 (intentionally long so
#      the periodic timer does NOT fire before shutdown) and shared cold-store-dir +
#      shared-playerdata-dir.
#   2. Connects UpgradeBot via Quicksilver onto shard-v1, teleports into non-spawn region
#      r.3.0.lca (section (6,0), blocks x=1536..1791, z=0..255), places 2 marker blocks
#      (netherite_block, beacon), gives netherite_pickaxe + XP level 42, and runs save-all flush.
#   3. Boots shard-v2 (replacement node with empty local NVMe pointing at the same cold-store).
#   4. Transfers lease (6,0) -> shard-v2 at epoch=2 via LSHD 0x13 and executes a seamless
#      0x14 handoff (shard-v1 -> shard-v2) with ZERO loading screen (startConfigCount == 0).
#   5. Gracefully stops shard-v1 (`stop`), proving ShardedColdStorageCoordinator#close()
#      synchronously flushes r.3.0.lca to cold-store (RPO = 0) before exit.
#   6. On shard-v2 (with shard-v1 completely stopped), loads r.3.0.lca from cold-store and
#      verifies both marker blocks, player state (netherite_pickaxe + XpLevel 42), and
#      zero-loading-screen PLAY liveness (startConfigCount == 0, joinGameCount == 1).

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

WORK_DIR="${WORK_DIR:-${REPO_ROOT}/devstack/.work-rolling-upgrade-e2e.$$}"
mkdir -p "${WORK_DIR}/shard-v1/config" "${WORK_DIR}/shard-v2/config" \
         "${WORK_DIR}/quicksilver" "${WORK_DIR}/cold-store" \
         "${WORK_DIR}/shared-playerdata" "${WORK_DIR}/tmp"
echo "[ROLLING-UPGRADE-E2E] Work directory: ${WORK_DIR}"

SECRET="quicksilver-rolling-upgrade-secret"
SHARD_V1_PID=""
SHARD_V2_PID=""
PROXY_PID=""
BOT_PID=""

cleanup() {
  set +e
  if [[ -n "${BOT_PID}" ]] && kill -0 "${BOT_PID}" 2>/dev/null; then
    kill "${BOT_PID}" 2>/dev/null || true
  fi
  if [[ -n "${SHARD_V1_PID}" ]] && kill -0 "${SHARD_V1_PID}" 2>/dev/null; then
    printf "stop\n" >&3 2>/dev/null || true
  fi
  if [[ -n "${SHARD_V2_PID}" ]] && kill -0 "${SHARD_V2_PID}" 2>/dev/null; then
    printf "stop\n" >&4 2>/dev/null || true
  fi
  if [[ -n "${PROXY_PID}" ]] && kill -0 "${PROXY_PID}" 2>/dev/null; then
    printf "end\n" >&5 2>/dev/null || true
  fi
  exec 3>&- 4>&- 5>&- 2>/dev/null || true
  sleep 2
  for pid in "${PROXY_PID}" "${SHARD_V1_PID}" "${SHARD_V2_PID}"; do
    if [[ -n "${pid}" ]] && kill -0 "${pid}" 2>/dev/null; then
      kill "${pid}" 2>/dev/null || true
    fi
  done
  sleep 1
  for pid in "${PROXY_PID}" "${SHARD_V1_PID}" "${SHARD_V2_PID}"; do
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
    quicksilver: 127.0.0.1:35785
  lease-ttl-ms: 60000
  handoff-cooldown-ms: 1500
  storage:
    enforce-lease-write-fence: true
    cold-store-dir: '${WORK_DIR}/cold-store'
    cold-sync-interval-sec: 60
    cold-upload-max-mbps: 240
    overlap-ring-regions: 1
    peer-delta-sync-enabled: true
    inline-player-state-handoff: true
    shared-playerdata-dir: '${WORK_DIR}/shared-playerdata'
worldgen:
  opencl-gpu-enabled: false
EOF
}

write_shard_config "${WORK_DIR}/shard-v1" "shard-v1" 35766 35791 "shard-v2" 35792
write_shard_config "${WORK_DIR}/shard-v2" "shard-v2" 35767 35792 "shard-v1" 35791

printf "%s" "${SECRET}" > "${WORK_DIR}/quicksilver/forwarding.secret"

cat > "${WORK_DIR}/quicksilver/velocity.toml" <<EOF
config-version = "2.7"
bind = "127.0.0.1:35765"
motd = "Quicksilver Rolling Upgrade E2E"
show-max-players = 10
online-mode = false
force-key-authentication = false
player-info-forwarding-mode = "modern"
forwarding-secret-file = "forwarding.secret"
compression-threshold = 256
compression-level = -1

[servers]
shard-v1 = "127.0.0.1:35766"
shard-v2 = "127.0.0.1:35767"
try = ["shard-v1", "shard-v2"]

[forced-hosts]

[advanced]
connection-timeout = 5000
read-timeout = 30000
EOF

cat > "${WORK_DIR}/quicksilver/quicksilver.toml" <<EOF
enabled = true
bind-host = "127.0.0.1"
bind-port = 35785
handoff-cooldown-ms = 1500
gate-timeout-ms = 10000
fallback-to-standard-on-mismatch = false
default-shard = "shard-v1"
chunk-fanout-dedup-enabled = true

[shard-to-server]
shard-v1 = "shard-v1"
shard-v2 = "shard-v2"
EOF

mkfifo "${WORK_DIR}/shard-v1.in" "${WORK_DIR}/shard-v2.in" "${WORK_DIR}/quicksilver.in"

wait_for_log() {
  local log_file="$1"
  local pattern="$2"
  local label="$3"
  local timeout_sec="$4"
  local elapsed=0
  while (( elapsed < timeout_sec )); do
    if [[ -f "${log_file}" ]] && grep -qE "${pattern}" "${log_file}"; then
      echo "[ROLLING-UPGRADE-E2E] Ready: ${label} (${elapsed}s)"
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

echo "[ROLLING-UPGRADE-E2E] Starting shard-v1 (TCP 35766, LSHD UDP 35791)..."
(cd "${WORK_DIR}/shard-v1" && exec java -Djava.io.tmpdir="${WORK_DIR}/tmp" -Xms512M -Xmx1G -jar "${GOLDLEAF_JAR}" --nogui < "${WORK_DIR}/shard-v1.in" > "${WORK_DIR}/shard-v1.log" 2>&1) &
SHARD_V1_PID=$!
exec 3>"${WORK_DIR}/shard-v1.in"

echo "[ROLLING-UPGRADE-E2E] Starting Quicksilver proxy (TCP 35765, LSHD UDP 35785)..."
(cd "${WORK_DIR}/quicksilver" && exec java -Djava.io.tmpdir="${WORK_DIR}/tmp" -Xms256M -Xmx512M -jar "${QUICKSILVER_JAR}" < "${WORK_DIR}/quicksilver.in" > "${WORK_DIR}/quicksilver.log" 2>&1) &
PROXY_PID=$!
exec 5>"${WORK_DIR}/quicksilver.in"

wait_for_log "${WORK_DIR}/quicksilver.log" "Listening on" "Quicksilver proxy" 30
wait_for_log "${WORK_DIR}/quicksilver.log" "Built-in GoldLeaf shard router listening" "Quicksilver LSHD router" 10
wait_for_log "${WORK_DIR}/shard-v1.log" "Done \(" "GoldLeaf shard-v1" 90
wait_for_log "${WORK_DIR}/shard-v1.log" "Native sharding engine enabled" "shard-v1 LSHD engine" 10

send_lshd_lease 35791 "minecraft:overworld" 6 0 "shard-v1" 1
send_lshd_lease 35785 "minecraft:overworld" 6 0 "shard-v1" 1
sleep 1

READY_FILE="${WORK_DIR}/bot-ready.json"
BOT_LOG="${WORK_DIR}/bot.log"
echo "[ROLLING-UPGRADE-E2E] Connecting UpgradeBot to shard-v1 via Quicksilver..."
node "${BOT_JS}" --host 127.0.0.1 --port 35765 --username UpgradeBot --stay-seconds 55 --ready-file "${READY_FILE}" > "${BOT_LOG}" 2>&1 &
BOT_PID=$!

for _ in $(seq 1 20); do
  [[ -f "${READY_FILE}" ]] && break
  sleep 0.5
done
if [[ ! -f "${READY_FILE}" ]]; then
  echo "ERROR: UpgradeBot did not reach PLAY on shard-v1" >&2
  cat "${BOT_LOG}" >&2 || true
  exit 1
fi
wait_for_log "${WORK_DIR}/shard-v1.log" "UpgradeBot joined the game" "UpgradeBot join on shard-v1" 10

echo "[ROLLING-UPGRADE-E2E] Writing marker blocks in r.3.0.lca (1552,99,16) + player state on shard-v1..."
printf "tp UpgradeBot 1552 100 16\n" >&3
sleep 2
printf "setblock 1552 99 16 minecraft:netherite_block\n" >&3
printf "setblock 1553 99 16 minecraft:beacon\n" >&3
printf "give UpgradeBot minecraft:netherite_pickaxe 1\n" >&3
printf "xp set UpgradeBot 42 levels\n" >&3
echo "[ROLLING-UPGRADE-E2E] Waiting for Folia autosave (2s) to write local r.3.0.lca on shard-v1..."
for _ in $(seq 1 20); do
  [[ -s "${WORK_DIR}/shard-v1/world/dimensions/minecraft/overworld/region/r.3.0.lca" ]] && break
  sleep 1
done
if [[ ! -s "${WORK_DIR}/shard-v1/world/dimensions/minecraft/overworld/region/r.3.0.lca" ]]; then
  echo "ERROR: shard-v1 did not autosave local r.3.0.lca within 20s" >&2
  tail -n 30 "${WORK_DIR}/shard-v1.log" >&2 || true
  exit 1
fi
echo "[ROLLING-UPGRADE-E2E] Local r.3.0.lca written on shard-v1."

echo "[ROLLING-UPGRADE-E2E] Booting replacement node shard-v2 (TCP 35767, LSHD UDP 35792)..."
(cd "${WORK_DIR}/shard-v2" && exec java -Djava.io.tmpdir="${WORK_DIR}/tmp" -Xms512M -Xmx1G -jar "${GOLDLEAF_JAR}" --nogui < "${WORK_DIR}/shard-v2.in" > "${WORK_DIR}/shard-v2.log" 2>&1) &
SHARD_V2_PID=$!
exec 4>"${WORK_DIR}/shard-v2.in"

wait_for_log "${WORK_DIR}/shard-v2.log" "Done \(" "GoldLeaf shard-v2" 90
wait_for_log "${WORK_DIR}/shard-v2.log" "Native sharding engine enabled" "shard-v2 LSHD engine" 10

if [[ -f "${WORK_DIR}/shard-v2/world/dimensions/minecraft/overworld/region/r.3.0.lca" ]]; then
  echo "ERROR: shard-v2 unexpectedly already had local r.3.0.lca before drain!" >&2
  exit 1
fi

echo "[ROLLING-UPGRADE-E2E] Draining UpgradeBot seamlessly from shard-v1 -> shard-v2 (lease epoch=2 + 0x14 handoff)..."
send_lshd_lease 35791 "minecraft:overworld" 6 0 "shard-v2" 2
send_lshd_lease 35792 "minecraft:overworld" 6 0 "shard-v2" 2
send_lshd_lease 35785 "minecraft:overworld" 6 0 "shard-v2" 2
sleep 1

python3 - "${READY_FILE}" <<'PY'
import json, socket, struct, sys, uuid
u = uuid.UUID(json.load(open(sys.argv[1]))["uuid"])
w = b"minecraft:overworld"
s = b"shard-v1"
t = b"shard-v2"
frame = (
    struct.pack('>IBB', 0x4C534844, 1, 0x14)
    + struct.pack('>H', len(w)) + w
    + u.bytes
    + struct.pack('>H', len(s)) + s
    + struct.pack('>H', len(t)) + t
    + struct.pack('>ii', 0, 0)
)
sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
sock.sendto(frame, ('127.0.0.1', 35785))
sock.close()
PY

wait_for_log "${WORK_DIR}/shard-v2.log" "UpgradeBot joined the game" "seamless handoff shard-v1 -> shard-v2" 12

echo "[ROLLING-UPGRADE-E2E] Gracefully stopping shard-v1 (triggers ShardedColdStorageCoordinator#close() final flush)..."
printf "stop\n" >&3
exec 3>&- 2>/dev/null || true
for _ in $(seq 1 30); do
  if ! kill -0 "${SHARD_V1_PID}" 2>/dev/null; then
    break
  fi
  sleep 1
done
if kill -0 "${SHARD_V1_PID}" 2>/dev/null; then
  echo "ERROR: shard-v1 did not stop cleanly within 30s" >&2
  exit 1
fi
SHARD_V1_PID=""
echo "[ROLLING-UPGRADE-E2E] shard-v1 stopped cleanly."

COLD_R30="$(find "${WORK_DIR}/cold-store" -name "r.3.0.lca" -size +0c 2>/dev/null | head -n 1 || true)"
if [[ -z "${COLD_R30}" ]]; then
  echo "ERROR: r.3.0.lca was not flushed to cold-store on shard-v1 graceful shutdown!" >&2
  find "${WORK_DIR}/cold-store" -ls >&2 || true
  tail -n 30 "${WORK_DIR}/shard-v1.log" >&2 || true
  exit 1
fi
echo "[ROLLING-UPGRADE-E2E] Verified graceful shutdown flushed r.3.0.lca to cold-store: ${COLD_R30}"

echo "[ROLLING-UPGRADE-E2E] Verifying r.3.0.lca hydration + marker blocks + player state on shard-v2 while shard-v1 is offline..."
printf "tp UpgradeBot 1552 100 16\n" >&4
sleep 3

if [[ ! -f "${WORK_DIR}/shard-v2/world/dimensions/minecraft/overworld/region/r.3.0.lca" ]]; then
  echo "ERROR: shard-v2 did not hydrate r.3.0.lca from cold-store!" >&2
  tail -n 30 "${WORK_DIR}/shard-v2.log" >&2 || true
  exit 1
fi

printf "execute if block 1552 99 16 minecraft:netherite_block run say UPGRADE_BLOCK_1_OK\n" >&4
printf "execute if block 1553 99 16 minecraft:beacon run say UPGRADE_BLOCK_2_OK\n" >&4
printf "execute if entity UpgradeBot[level=42..42] run say UPGRADE_XP_42_OK\n" >&4
printf "execute if items entity UpgradeBot container.* minecraft:netherite_pickaxe run say UPGRADE_PICKAXE_OK\n" >&4

wait_for_log "${WORK_DIR}/shard-v2.log" "UPGRADE_BLOCK_1_OK" "netherite_block hydrated on shard-v2" 10
wait_for_log "${WORK_DIR}/shard-v2.log" "UPGRADE_BLOCK_2_OK" "beacon hydrated on shard-v2" 10
wait_for_log "${WORK_DIR}/shard-v2.log" "UPGRADE_XP_42_OK" "XpLevel=42 preserved on shard-v2" 10
wait_for_log "${WORK_DIR}/shard-v2.log" "UPGRADE_PICKAXE_OK" "netherite_pickaxe preserved on shard-v2" 10

wait "${BOT_PID}" || true
BOT_PID=""
cat "${BOT_LOG}"

RESULT_LINE="$(grep '^BOT_RESULT=' "${BOT_LOG}" | tail -n 1 | sed 's/^BOT_RESULT=//')"
if [[ -z "${RESULT_LINE}" ]]; then
  echo "ERROR: Missing BOT_RESULT in ${BOT_LOG}" >&2
  exit 1
fi

python3 - "${RESULT_LINE}" <<'PY'
import json, sys
r = json.loads(sys.argv[1])
assert r["loginSuccess"] is True, r
assert r["joinGameCount"] == 1, f"Expected 1 JoinGame, got {r}"
assert r["startConfigCount"] == 0, f"Expected ZERO loading screens (StartConfiguration), got {r}"
assert r["disconnectReason"] is None, f"Unexpected disconnect: {r}"
assert r["playKeepAliveCount"] >= 1, f"Expected live PLAY KeepAlives, got {r}"
print("[ROLLING-UPGRADE-E2E] Bot protocol assertions PASSED:", r)
PY

echo "[ROLLING-UPGRADE-E2E] PASS: Zero-loading-screen rolling upgrade drained UpgradeBot and preserved world + player state with shard-v1 offline!"
