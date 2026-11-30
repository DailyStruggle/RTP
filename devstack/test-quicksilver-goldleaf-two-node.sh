#!/usr/bin/env bash
set -euo pipefail

# Live two-node GoldLeaf + Quicksilver zero-loading-screen sharding verification.
# Boots 2 GoldLeaf Folia nodes (shard-a, shard-b) + 1 Quicksilver Velocity proxy
# with ZERO plugins installed anywhere, drives a headless MC 26.3 (protocol 777)
# client across a fenced Folia region seam (shard-a -> shard-b -> shard-a), and
# asserts zero StartConfiguration (0x78) packets and clean PLAY liveness.

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GOLDLEAF_JAR="${GOLDLEAF_JAR:-/home/leaf26/GoldLeaf/folia-server/build/libs/folia-bundler-26.3.local-SNAPSHOT.jar}"
QUICKSILVER_JAR="${QUICKSILVER_JAR:-/home/leaf26/Quicksilver/proxy/build/libs/velocity-proxy-4.3.2-SNAPSHOT-all.jar}"
BOT_JS="${REPO_ROOT}/devstack/clients/quicksilver-mc777-bot.js"

if [[ ! -f "${GOLDLEAF_JAR}" ]]; then
  echo "ERROR: GoldLeaf bundler jar not found at ${GOLDLEAF_JAR}" >&2
  exit 1
fi
if [[ ! -f "${QUICKSILVER_JAR}" ]]; then
  echo "ERROR: Quicksilver shadow jar not found at ${QUICKSILVER_JAR}" >&2
  exit 1
fi

WORK_DIR="${WORK_DIR:-${REPO_ROOT}/devstack/.work-two-node.$$}"
mkdir -p "${WORK_DIR}/shard-a/config" "${WORK_DIR}/shard-b/config" "${WORK_DIR}/quicksilver" "${WORK_DIR}/tmp"
echo "[TWO-NODE] Work directory: ${WORK_DIR}"

SECRET="quicksilver-two-node-secret"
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
    quicksilver: 127.0.0.1:35585
  lease-ttl-ms: 60000
  handoff-cooldown-ms: 1500
  enforce-single-owner-containers: true
  arbitrate-cross-seam-combat: true
  forward-cross-seam-ticks: true
  storage:
    enforce-lease-write-fence: true
    cold-store-dir: '${WORK_DIR}/cold-store'
    cold-upload-max-mbps: 240
    overlap-ring-regions: 1
    peer-delta-sync-enabled: true
    inline-player-state-handoff: true
worldgen:
  opencl-gpu-enabled: false
EOF
}

write_shard_config "${WORK_DIR}/shard-a" "shard-a" 35566 35591 "shard-b" 35592
write_shard_config "${WORK_DIR}/shard-b" "shard-b" 35567 35592 "shard-a" 35591

printf "%s" "${SECRET}" > "${WORK_DIR}/quicksilver/forwarding.secret"

cat > "${WORK_DIR}/quicksilver/velocity.toml" <<EOF
config-version = "2.7"
bind = "127.0.0.1:35565"
motd = "Quicksilver Two-Node Test"
show-max-players = 10
online-mode = false
force-key-authentication = false
player-info-forwarding-mode = "modern"
forwarding-secret-file = "forwarding.secret"
compression-threshold = 256
compression-level = -1

[servers]
shard-a = "127.0.0.1:35566"
shard-b = "127.0.0.1:35567"
try = ["shard-a"]

[forced-hosts]

[advanced]
connection-timeout = 5000
read-timeout = 30000
EOF

cat > "${WORK_DIR}/quicksilver/quicksilver.toml" <<EOF
enabled = true
bind-host = "127.0.0.1"
bind-port = 35585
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

echo "[TWO-NODE] Starting shard-a (TCP 35566, LSHD UDP 35591)..."
(cd "${WORK_DIR}/shard-a" && exec java -Djava.io.tmpdir="${WORK_DIR}/tmp" -Xms512M -Xmx1G -jar "${GOLDLEAF_JAR}" --nogui < "${WORK_DIR}/shard-a.in" > "${WORK_DIR}/shard-a.log" 2>&1) &
SHARD_A_PID=$!
exec 3>"${WORK_DIR}/shard-a.in"

echo "[TWO-NODE] Starting shard-b (TCP 35567, LSHD UDP 35592)..."
(cd "${WORK_DIR}/shard-b" && exec java -Djava.io.tmpdir="${WORK_DIR}/tmp" -Xms512M -Xmx1G -jar "${GOLDLEAF_JAR}" --nogui < "${WORK_DIR}/shard-b.in" > "${WORK_DIR}/shard-b.log" 2>&1) &
SHARD_B_PID=$!
exec 4>"${WORK_DIR}/shard-b.in"

echo "[TWO-NODE] Starting Quicksilver proxy (TCP 35565, LSHD UDP 35585)..."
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
      echo "[TWO-NODE] Ready: ${label} (${elapsed}s)"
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
wait_for_log "${WORK_DIR}/shard-a.log" "Native sharding engine enabled" "shard-a LSHD engine" 10
wait_for_log "${WORK_DIR}/shard-b.log" "Done \(" "GoldLeaf shard-b" 90
wait_for_log "${WORK_DIR}/shard-b.log" "Native sharding engine enabled" "shard-b LSHD engine" 10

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

echo "[TWO-NODE] Installing live LSHD 0x13 leases: (1,0)->shard-b on shard-a, (2,0)->shard-a on shard-b..."
send_lshd_lease 35591 "minecraft:overworld" 1 0 "shard-b" 1
send_lshd_lease 35585 "minecraft:overworld" 1 0 "shard-b" 1
send_lshd_lease 35592 "minecraft:overworld" 2 0 "shard-a" 1
send_lshd_lease 35585 "minecraft:overworld" 2 0 "shard-a" 1
sleep 1

READY_FILE="${WORK_DIR}/bot-ready.json"
BOT_LOG="${WORK_DIR}/bot.log"
echo "[TWO-NODE] Connecting headless MC 26.3 (protocol 777) bot to Quicksilver..."
node "${BOT_JS}" --host 127.0.0.1 --port 35565 --username QuicksilverBot --stay-seconds 28 --ready-file "${READY_FILE}" > "${BOT_LOG}" 2>&1 &
BOT_PID=$!

for _ in $(seq 1 20); do
  [[ -f "${READY_FILE}" ]] && break
  sleep 0.5
done
if [[ ! -f "${READY_FILE}" ]]; then
  echo "ERROR: Bot did not reach PLAY JoinGame on shard-a" >&2
  cat "${BOT_LOG}" >&2 || true
  tail -n 30 "${WORK_DIR}/quicksilver.log" >&2 || true
  exit 1
fi
wait_for_log "${WORK_DIR}/shard-a.log" "QuicksilverBot joined the game" "bot initial join on shard-a" 10

echo "[TWO-NODE] Hop 1: Sending LSHD 0x14 handoff shard-a -> shard-b..."
python3 - "${READY_FILE}" <<'PY'
import json, socket, struct, sys, uuid
u = uuid.UUID(json.load(open(sys.argv[1]))["uuid"])
w = b"minecraft:overworld"
s = b"shard-a"
t = b"shard-b"
frame = (
    struct.pack('>IBB', 0x4C534844, 1, 0x14)
    + struct.pack('>H', len(w)) + w
    + u.bytes
    + struct.pack('>H', len(s)) + s
    + struct.pack('>H', len(t)) + t
    + struct.pack('>ii', 17, 0)
)
sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
sock.sendto(frame, ('127.0.0.1', 35585))
sock.close()
PY

wait_for_log "${WORK_DIR}/shard-b.log" "QuicksilverBot joined the game" "seamless handoff shard-a -> shard-b" 12 || {
  echo "=== QUICKSILVER LOG ===" >&2
  tail -n 30 "${WORK_DIR}/quicksilver.log" >&2 || true
  exit 1
}
echo "[TWO-NODE] Hop 1 succeeded! Waiting 3s (past handoff cooldown) before organic return hop..."
sleep 3

echo "[TWO-NODE] Hop 2: Teleporting QuicksilverBot into section (2,0) on shard-b (owned by shard-a, past 32-block hysteresis deadband)..."
printf "tp QuicksilverBot 560 100 48\n" >&4

# Expect a second join on shard-a
elapsed=0
while (( elapsed < 12 )); do
  joins="$(grep -c "QuicksilverBot joined the game" "${WORK_DIR}/shard-a.log" || true)"
  if (( joins >= 2 )); then
    echo "[TWO-NODE] Ready: seamless return handoff shard-b -> shard-a (${elapsed}s, joins=${joins})"
    break
  fi
  sleep 1
  elapsed=$((elapsed + 1))
done
joins="$(grep -c "QuicksilverBot joined the game" "${WORK_DIR}/shard-a.log" || true)"
if (( joins < 2 )); then
  echo "ERROR: Timed out waiting for return handoff shard-b -> shard-a (shard-a joins=${joins})" >&2
  echo "=== QUICKSILVER LOG ===" >&2
  tail -n 25 "${WORK_DIR}/quicksilver.log" >&2 || true
  echo "=== SHARD-A ERRORS/EVENTS ===" >&2
  grep -E 'QuicksilverBot|ERROR|Exception|Caused by|Teleported' "${WORK_DIR}/shard-a.log" | tail -n 30 >&2 || true
  exit 1
fi

echo "[TWO-NODE] Waiting for bot stay window to complete cleanly..."
wait "${BOT_PID}" || true
cat "${BOT_LOG}"

RESULT_LINE="$(grep '^BOT_RESULT=' "${BOT_LOG}" | tail -n 1 | sed 's/^BOT_RESULT=//')"
if [[ -z "${RESULT_LINE}" ]]; then
  echo "ERROR: Missing BOT_RESULT in ${BOT_LOG}" >&2
  exit 1
fi

python3 - "${RESULT_LINE}" <<'PY'
import json, sys
r = json.loads(sys.argv[1])
print("[TWO-NODE] Bot telemetry:", json.dumps(r, indent=2))
assert r["loginSuccess"] is True, f"loginSuccess was {r['loginSuccess']}"
assert r["configFinishedCount"] == 1, f"Expected exactly 1 CONFIG phase (initial login only), got {r['configFinishedCount']}"
assert r["startConfigCount"] == 0, f"Expected 0 StartConfiguration packets (zero loading screens), got {r['startConfigCount']}"
assert r["joinGameCount"] == 1, f"Expected exactly 1 JoinGame packet (initial login only), got {r['joinGameCount']}"
assert r["disconnectReason"] is None, f"Unexpected disconnect: {r['disconnectReason']}"
assert r["error"] is None, f"Unexpected bot error: {r['error']}"
assert r["playPacketsReceived"] > 10, f"Too few PLAY packets received: {r['playPacketsReceived']}"
print("[TWO-NODE] PASS: Round-trip shard-a -> shard-b -> shard-a completed with ZERO loading screens!")
PY
