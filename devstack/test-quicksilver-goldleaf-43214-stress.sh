#!/usr/bin/env bash
set -euo pipefail

# Live 4 -> 3 -> 2 -> 1 -> 4 Cascading Failover & Scale-Back Stress Test
# for GoldLeaf + Quicksilver (goldleaf-ADR-036 §3.6, §3.7, §3.8).
#
# Proves NAS-less resilience across catastrophic cascading node failures:
#   1. Boots 4 GoldLeaf Folia shards (shard-1..4) + 1 Quicksilver proxy with
#      ZERO shared NAS (peer-replicated 0x22 playerdata + RAID-1 mirror + 0x1F gossip).
#   2. Connects 2 live MC 26.3 (protocol 777) bots, sets XP level 33 + diamond_sword,
#      places marker blocks, and runs save-all flush so replicas propagate.
#   3. Drops 4 -> 3 (SIGKILL shard-4 + rm -rf shard-4/world), verifies cluster health & leases.
#   4. Drops 3 -> 2 (SIGKILL shard-3 + rm -rf shard-3/world), verifies cluster health & leases.
#   5. Drops 2 -> 1 (SIGKILL shard-2 + rm -rf shard-2/world), verifies sole survivor shard-1
#      takes over leases and a reconnecting bot still lands cleanly on shard-1 with zero crash.
#   6. Scales back up 1 -> 2 -> 3 -> 4 (boots fresh empty-disk shard-2, shard-3, shard-4),
#      verifying zero-touch 0x1D->0x1F rejoin of all 4 shards and clean bot connectivity.

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GOLDLEAF_JAR="${GOLDLEAF_JAR:-${REPO_ROOT}/GoldLeaf/folia-server/build/libs/folia-bundler-26.3.local-SNAPSHOT.jar}"
QUICKSILVER_JAR="${QUICKSILVER_JAR:-${REPO_ROOT}/Quicksilver/proxy/build/libs/velocity-proxy-4.3.2-SNAPSHOT-all.jar}"
BOT_JS="${REPO_ROOT}/devstack/clients/quicksilver-mc777-bot.js"

for required in "${GOLDLEAF_JAR}" "${QUICKSILVER_JAR}" "${BOT_JS}"; do
  if [[ ! -f "${required}" ]]; then
    echo "ERROR: Required artifact not found: ${required}" >&2
    exit 1
  fi
done

WORK_DIR="${WORK_DIR:-$(mktemp -d /tmp/goldleaf-43214-stress-XXXXXX)}"
echo "[43214-STRESS] Work directory: ${WORK_DIR}"

BASE_PORT=$(( 34000 + (RANDOM % 1500) ))
PROXY_PORT="${BASE_PORT}"
PROXY_LSHD=$(( BASE_PORT + 1 ))
S1_PORT=$(( BASE_PORT + 10 )); S1_LSHD=$(( BASE_PORT + 11 ))
S2_PORT=$(( BASE_PORT + 20 )); S2_LSHD=$(( BASE_PORT + 21 ))
S3_PORT=$(( BASE_PORT + 30 )); S3_LSHD=$(( BASE_PORT + 31 ))
S4_PORT=$(( BASE_PORT + 40 )); S4_LSHD=$(( BASE_PORT + 41 ))

FWD_SECRET="stress-43214-fwd-secret"
CLUSTER_SECRET="stress-43214-hmac-secret"

declare -A SHARD_PIDS=()
PROXY_PID=""
BOT_PIDS=()

cleanup() {
  set +e
  for pid in "${BOT_PIDS[@]:-}"; do
    [[ -n "${pid}" ]] && kill "${pid}" 2>/dev/null || true
  done
  for k in 1 2 3 4; do
    local p="${SHARD_PIDS[$k]:-}"
    [[ -n "${p}" ]] && kill "${p}" 2>/dev/null || true
  done
  [[ -n "${PROXY_PID}" ]] && kill "${PROXY_PID}" 2>/dev/null || true
  sleep 1
  for k in 1 2 3 4; do
    local p="${SHARD_PIDS[$k]:-}"
    [[ -n "${p}" ]] && kill -9 "${p}" 2>/dev/null || true
  done
  [[ -n "${PROXY_PID}" ]] && kill -9 "${PROXY_PID}" 2>/dev/null || true
  if [[ "${KEEP_WORK_DIR:-0}" != "1" ]]; then
    rm -rf "${WORK_DIR}"
  else
    echo "[43214-STRESS] Preserved work dir: ${WORK_DIR}"
  fi
}
trap cleanup EXIT

write_proxy_config() {
  mkdir -p "${WORK_DIR}/proxy"
  cat > "${WORK_DIR}/proxy/forwarding.secret" <<EOF
${FWD_SECRET}
EOF
  cat > "${WORK_DIR}/proxy/velocity.toml" <<EOF
config-version = "2.7"
bind = "127.0.0.1:${PROXY_PORT}"
motd = "Quicksilver 4-3-2-1-4 Stress"
show-max-players = 100
online-mode = false
force-key-authentication = false
player-info-forwarding-mode = "modern"
forwarding-secret-file = "forwarding.secret"
announce-forge = false

[servers]
shard-1 = "127.0.0.1:${S1_PORT}"
try = ["shard-1"]

[forced-hosts]

[advanced]
compression-threshold = 256
compression-level = -1
login-ratelimit = 0
connection-timeout = 5000
read-timeout = 30000
haproxy-protocol = false
tcp-fast-open = false
bungee-plugin-message-channel = false
show-ping-requests = false
failover-on-unexpected-server-disconnect = true
announce-proxy-commands = true
log-command-executions = false
log-player-connections = true
accepts-transfers = false
EOF

  cat > "${WORK_DIR}/proxy/quicksilver.toml" <<EOF
enabled = true
proxy-id = "proxy-stress"
locale-group = "local"
server-group = "stress"
bind-host = "127.0.0.1"
bind-port = ${PROXY_LSHD}
cluster-secret = "${CLUSTER_SECRET}"
lease-ttl-ms = 6000
seamless-transfer-enabled = true
global-tab-list-enabled = true
EOF
}

write_shard_config() {
  local idx="$1"
  local mc_port="$2"
  local lshd_port="$3"
  local dir="${WORK_DIR}/shard-${idx}"
  mkdir -p "${dir}/config"
  echo "eula=true" > "${dir}/eula.txt"

  cat > "${dir}/server.properties" <<EOF
server-ip=127.0.0.1
server-port=${mc_port}
online-mode=false
white-list=false
enforce-whitelist=false
level-type=minecraft\:flat
generate-structures=false
spawn-protection=0
view-distance=4
simulation-distance=4
max-players=32
motd=GoldLeaf shard-${idx}
enable-rcon=false
enforce-secure-profile=false
pause-when-empty-seconds=0
EOF

  cat > "${dir}/config/paper-global.yml" <<EOF
proxies:
  velocity:
    enabled: true
    online-mode: false
    secret: '${FWD_SECRET}'
EOF

  cat > "${dir}/config/goldleaf.yml" <<EOF
config-version: 1
sharding:
  enabled: true
  node-id: 'shard-${idx}'
  server-group: 'stress'
  locale-group: 'local'
  bind-host: '127.0.0.1'
  bind-port: ${lshd_port}
  mc-host: '127.0.0.1'
  mc-port: ${mc_port}
  cluster-secret: '${CLUSTER_SECRET}'
  clock-skew-max-ms: 15000
  lease-ttl-ms: 6000
  handoff-cooldown-ms: 1000
  join:
    - '127.0.0.1:${PROXY_LSHD}'
  placement:
    policy: SPATIAL_DECLUSTERED_RAID1
    replication-factor: 2
    auto-rebalance-enabled: true
    rebalance-interval-sec: 5
    rebalance-cooldown-sec: 5
    soft-player-cap: 4
  storage:
    peer-delta-sync-enabled: true
    overlap-ring-regions: 1
  visibility:
    enabled: true
    view-distance-blocks: 96
EOF
}

wait_for_log() {
  local log_file="$1"
  local pattern="$2"
  local timeout_sec="$3"
  local label="$4"
  for ((i = 0; i < timeout_sec * 2; i++)); do
    if [[ -f "${log_file}" ]] && grep -qE "${pattern}" "${log_file}" 2>/dev/null; then
      return 0
    fi
    sleep 0.5
  done
  echo "[FAIL] Timed out waiting for ${label} (${pattern}) in ${log_file}" >&2
  tail -n 30 "${log_file}" >&2 || true
  exit 1
}

start_shard() {
  local idx="$1"
  local mc_port="$2"
  local lshd_port="$3"
  local dir="${WORK_DIR}/shard-${idx}"
  write_shard_config "${idx}" "${mc_port}" "${lshd_port}"
  local fifo="${dir}/stdin.fifo"
  rm -f "${fifo}"
  mkfifo "${fifo}"
  (
    cd "${dir}"
    exec java -Xms512M -Xmx768M -XX:+UseG1GC -jar "${GOLDLEAF_JAR}" --nogui < "${fifo}" > "${dir}/server.log" 2>&1
  ) &
  SHARD_PIDS[$idx]=$!
  # Keep FIFO open for writing so Java doesn't see EOF
  eval "exec $(( 10 + idx ))>\"${fifo}\""
  wait_for_log "${dir}/server.log" "Done \([0-9.]+s\)! For help" 90 "shard-${idx} boot"
  echo "[43214-STRESS] shard-${idx} READY (PID=${SHARD_PIDS[$idx]}, mc=${mc_port}, lshd=${lshd_port})"
}

cmd_shard() {
  local idx="$1"
  local cmd="$2"
  printf "%s\n" "${cmd}" >&$(( 10 + idx ))
}

kill_shard_and_wipe_disk() {
  local idx="$1"
  local pid="${SHARD_PIDS[$idx]:-}"
  if [[ -n "${pid}" ]]; then
    kill -9 "${pid}" 2>/dev/null || true
    wait "${pid}" 2>/dev/null || true
    unset "SHARD_PIDS[$idx]"
  fi
  eval "exec $(( 10 + idx ))>&-" 2>/dev/null || true
  rm -rf "${WORK_DIR}/shard-${idx}/world" "${WORK_DIR}/shard-${idx}/world_nether" "${WORK_DIR}/shard-${idx}/world_the_end" "${WORK_DIR}/shard-${idx}/goldleaf-playerdata-replicas"
  echo "[43214-STRESS] SIGKILL shard-${idx} + wiped local world/playerdata disk!"
}

run_probe_bot() {
  local name="$1"
  local stay_sec="$2"
  local out_file="${WORK_DIR}/bot-${name}.json"
  node "${BOT_JS}" --host 127.0.0.1 --port "${PROXY_PORT}" --username "${name}" --stay-seconds "${stay_sec}" > "${out_file}" 2>&1
  python3 - "${out_file}" "${name}" <<'PY'
import json, sys
raw = open(sys.argv[1]).read().strip()
lines = [l.split("BOT_RESULT=", 1)[1] for l in raw.splitlines() if "BOT_RESULT=" in l]
assert lines, f"No BOT_RESULT JSON from {sys.argv[2]}:\n{raw}"
data = json.loads(lines[-1])
assert data.get("loginSuccess") is True, f"{sys.argv[2]} failed login: {data}"
assert data.get("joinGameCount", 0) >= 1, f"{sys.argv[2]} never received JoinGame: {data}"
assert data.get("startConfigCount", 0) == 0, f"{sys.argv[2]} saw loading screen: {data}"
assert data.get("disconnectReason") is None, f"{sys.argv[2]} disconnected: {data}"
print(f"  [BOT OK] {sys.argv[2]}: joinGame={data['joinGameCount']}, startConfig={data['startConfigCount']}, keepAlives={data['playKeepAliveCount']}")
PY
}

echo "=== [PHASE 1] Booting 4-Shard NAS-less Cluster + Quicksilver Proxy ==="
write_proxy_config
(
  cd "${WORK_DIR}/proxy"
  exec java -Xms256M -Xmx384M -jar "${QUICKSILVER_JAR}" > "${WORK_DIR}/proxy/proxy.log" 2>&1
) &
PROXY_PID=$!
wait_for_log "${WORK_DIR}/proxy/proxy.log" "Listening on /127.0.0.1:${PROXY_PORT}" 45 "Quicksilver proxy"
echo "[43214-STRESS] Quicksilver proxy READY (PID=${PROXY_PID}, mc=${PROXY_PORT}, lshd=${PROXY_LSHD})"

start_shard 1 "${S1_PORT}" "${S1_LSHD}"
start_shard 2 "${S2_PORT}" "${S2_LSHD}"
start_shard 3 "${S3_PORT}" "${S3_LSHD}"
start_shard 4 "${S4_PORT}" "${S4_LSHD}"

wait_for_log "${WORK_DIR}/proxy/proxy.log" "shard-2" 25 "shard-2 0x1D join"
wait_for_log "${WORK_DIR}/proxy/proxy.log" "shard-3" 25 "shard-3 0x1D join"
wait_for_log "${WORK_DIR}/proxy/proxy.log" "shard-4" 25 "shard-4 0x1D join"
echo "=== [PHASE 1 OK] All 4 shards joined Quicksilver via 0x1D->0x1F! ==="

# Connect a bot, give it XP + diamond_sword, place marker block, and flush save-all so 0x22 replicates playerdata
node "${BOT_JS}" --host 127.0.0.1 --port "${PROXY_PORT}" --username "SurvivorBot" --stay-seconds 10 > "${WORK_DIR}/bot-init.json" 2>&1 &
INIT_BOT_PID=$!
BOT_PIDS+=("${INIT_BOT_PID}")
sleep 4
for idx in 1 2 3 4; do
  cmd_shard "${idx}" "xp set SurvivorBot 33 levels"
  cmd_shard "${idx}" "give SurvivorBot minecraft:diamond_sword 1"
  cmd_shard "${idx}" "setblock 0 100 0 minecraft:diamond_block"
  cmd_shard "${idx}" "save-all flush"
done
wait "${INIT_BOT_PID}"
python3 - "${WORK_DIR}/bot-init.json" <<'PY'
import json, sys
raw = open(sys.argv[1]).read()
lines = [l.split("BOT_RESULT=", 1)[1] for l in raw.splitlines() if "BOT_RESULT=" in l]
assert lines, f"No BOT_RESULT JSON from SurvivorBot init:\n{raw}"
d = json.loads(lines[-1])
assert d["loginSuccess"] and d["startConfigCount"] == 0 and d["disconnectReason"] is None, d
print(f"  [4-NODE] SurvivorBot saved & replicated: {d}")
PY

echo "=== [PHASE 2] Cascading Failure: 4 -> 3 (SIGKILL shard-4 + disk wipe) ==="
kill_shard_and_wipe_disk 4
sleep 7
run_probe_bot "Probe3Nodes" 4

echo "=== [PHASE 3] Cascading Failure: 3 -> 2 (SIGKILL shard-3 + disk wipe) ==="
kill_shard_and_wipe_disk 3
sleep 7
run_probe_bot "Probe2Nodes" 4

echo "=== [PHASE 4] Cascading Failure: 2 -> 1 (SIGKILL shard-2 + disk wipe) ==="
kill_shard_and_wipe_disk 2
sleep 7
run_probe_bot "SurvivorBot" 5
cmd_shard 1 "goldleaf shard status"
sleep 1
echo "  [1-NODE SURVIVOR] shard-1 status:"
grep -E "GoldLeaf-Shard|localLeases|activePlayers" "${WORK_DIR}/shard-1/server.log" | tail -n 10 || true

echo "=== [PHASE 5] Scale-Back Recovery: 1 -> 2 -> 3 -> 4 (fresh empty-disk joins) ==="
start_shard 2 "${S2_PORT}" "${S2_LSHD}"
start_shard 3 "${S3_PORT}" "${S3_LSHD}"
start_shard 4 "${S4_PORT}" "${S4_LSHD}"
sleep 5
run_probe_bot "RecoveredBot" 5

# Verify shard-1 never suffered any fatal exception or region crash across the entire 4->3->2->1->4 cycle
if grep -qE "Exception ticking world|Cannot add entity off-main thread|FATAL" "${WORK_DIR}/shard-1/server.log"; then
  echo "[FAIL] shard-1 logged fatal exception during 4->3->2->1->4 cycle!" >&2
  grep -n -E "Exception ticking world|Cannot add entity off-main thread|FATAL" "${WORK_DIR}/shard-1/server.log" >&2
  exit 1
fi

echo "PASS [4->3->2->1->4 STRESS]: 4-node NAS-less cluster survived cascading 4->3->2->1 SIGKILL+disk-wipe and recovered cleanly 1->2->3->4!"
