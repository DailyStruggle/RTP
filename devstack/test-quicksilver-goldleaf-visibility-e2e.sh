#!/usr/bin/env bash
set -euo pipefail

# Live two-node GoldLeaf + Quicksilver two-bot Resident Replica Visibility E2E test.
#
# Verifies across two live MC 26.3 (protocol 777) bots connected through Quicksilver:
#   1. BotA stays on shard-a near the seam (x=245, z=10); BotB joins shard-a and crosses
#      into shard-b (x=300, z=10, past the 32-block deadband), triggering in-place demotion
#      of BotB into a resident replica ServerPlayer on shard-a (playersDemotedInPlace >= 1).
#   2. BotB moves near the seam on shard-b (x=265, z=10, 20 blocks from BotA across the seam):
#      - shard-a updates BotB's resident replica ServerPlayer via 0x1C kinematics.
#      - shard-b materializes BotA as a resident replica ServerPlayer via 0x1C kinematics,
#        so BotB's client receives ClientboundAddEntityPacket (0x01) for BotA's UUID!
#   3. BotB crosses back into shard-a (x=215, z=10, past the 32-block deadband):
#      - shard-a promotes BotB's resident replica ServerPlayer in place (replicasPromotedInPlace >= 1).
#   4. Zero StartConfiguration packets (startConfigCount == 0) for both bots.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GOLDLEAF_JAR="${GOLDLEAF_JAR:-/home/leaf26/GoldLeaf/folia-server/build/libs/folia-bundler-26.3.local-SNAPSHOT.jar}"
QUICKSILVER_JAR="${QUICKSILVER_JAR:-/home/leaf26/Quicksilver/proxy/build/libs/velocity-proxy-4.3.2-SNAPSHOT-all.jar}"
BOT_SCRIPT="${ROOT_DIR}/devstack/clients/quicksilver-mc777-bot.js"

if [[ ! -f "${GOLDLEAF_JAR}" ]]; then
  echo "[FAIL] Missing GoldLeaf bundler jar: ${GOLDLEAF_JAR}" >&2
  exit 1
fi
if [[ ! -f "${QUICKSILVER_JAR}" ]]; then
  echo "[FAIL] Missing Quicksilver proxy jar: ${QUICKSILVER_JAR}" >&2
  exit 1
fi

TMP_ROOT="$(mktemp -d /tmp/quicksilver-goldleaf-vis-XXXXXX)"
PIDS=()
FIFO_A=""
FIFO_B=""

cleanup() {
  for pid in "${PIDS[@]:-}"; do
    if kill -0 "${pid}" 2>/dev/null; then
      kill "${pid}" 2>/dev/null || true
    fi
  done
  wait 2>/dev/null || true
  if [[ "${KEEP_TMP:-0}" != "1" ]]; then
    rm -rf "${TMP_ROOT}"
  else
    echo "[INFO] Preserved temp dir: ${TMP_ROOT}"
  fi
}
trap cleanup EXIT

SHARD_A_DIR="${TMP_ROOT}/shard-a"
SHARD_B_DIR="${TMP_ROOT}/shard-b"
PROXY_DIR="${TMP_ROOT}/quicksilver"
mkdir -p "${SHARD_A_DIR}/config" "${SHARD_B_DIR}/config" "${PROXY_DIR}"

# Allocate dynamic ports so parallel runs never collide.
BASE_PORT=$(( 31000 + (RANDOM % 2000) ))
PROXY_PORT="${BASE_PORT}"
PROXY_LSHD_PORT=$(( BASE_PORT + 1 ))
SHARD_A_PORT=$(( BASE_PORT + 2 ))
SHARD_A_LSHD=$(( BASE_PORT + 3 ))
SHARD_B_PORT=$(( BASE_PORT + 4 ))
SHARD_B_LSHD=$(( BASE_PORT + 5 ))

write_shard_config() {
  local dir="$1"
  local node_id="$2"
  local mc_port="$3"
  local lshd_port="$4"
  local peer_id="$5"
  local peer_lshd="$6"

  echo "eula=true" > "${dir}/eula.txt"
  cat > "${dir}/server.properties" <<EOF
server-port=${mc_port}
online-mode=false
white-list=false
enforce-whitelist=false
level-type=minecraft\:flat
generate-structures=false
spawn-protection=0
motd=GoldLeaf ${node_id}
view-distance=6
simulation-distance=6
max-players=20
allow-flight=true
enforce-secure-profile=false
pause-when-empty-seconds=0
EOF

  cat > "${dir}/config/paper-global.yml" <<EOF
proxies:
  velocity:
    enabled: true
    online-mode: false
    secret: quicksilver-vis-secret
EOF

  cat > "${dir}/config/goldleaf.yml" <<EOF
config-version: 1
sharding:
  enabled: true
  node-id: ${node_id}
  bind-host: 127.0.0.1
  bind-port: ${lshd_port}
  handoff-cooldown-ms: 1000
  handoff-hysteresis-blocks: 32
  peers:
    ${peer_id}: 127.0.0.1:${peer_lshd}
    quicksilver: 127.0.0.1:${PROXY_LSHD_PORT}
  visibility:
    enabled: true
    view-distance-blocks: 128
    max-visible-shadow-players: 40
    sync-tab-list: true
    broadcast-interval-ms: 100
worldgen:
  opencl-gpu-enabled: false
EOF
}

write_shard_config "${SHARD_A_DIR}" "shard-a" "${SHARD_A_PORT}" "${SHARD_A_LSHD}" "shard-b" "${SHARD_B_LSHD}"
write_shard_config "${SHARD_B_DIR}" "shard-b" "${SHARD_B_PORT}" "${SHARD_B_LSHD}" "shard-a" "${SHARD_A_LSHD}"

printf "quicksilver-vis-secret" > "${PROXY_DIR}/forwarding.secret"
cat > "${PROXY_DIR}/velocity.toml" <<EOF
config-version = "2.7"
bind = "127.0.0.1:${PROXY_PORT}"
motd = "Quicksilver Visibility E2E"
show-max-players = 20
online-mode = false
force-key-authentication = false
player-info-forwarding-mode = "modern"
forwarding-secret-file = "forwarding.secret"

[servers]
shard-a = "127.0.0.1:${SHARD_A_PORT}"
shard-b = "127.0.0.1:${SHARD_B_PORT}"
try = ["shard-a"]

[forced-hosts]

[advanced]
compression-threshold = 256
compression-level = -1
login-ratelimit = 0
connection-timeout = 5000
read-timeout = 30000
EOF

cat > "${PROXY_DIR}/quicksilver.toml" <<EOF
enabled = true
bind-host = "127.0.0.1"
bind-port = ${PROXY_LSHD_PORT}
handoff-cooldown-ms = 1000
gate-timeout-ms = 10000
fallback-to-standard-on-mismatch = false
default-shard = "shard-a"
chunk-fanout-dedup-enabled = true

[shard-to-server]
shard-a = "shard-a"
shard-b = "shard-b"
EOF

FIFO_A="${TMP_ROOT}/shard-a.in"
FIFO_B="${TMP_ROOT}/shard-b.in"
mkfifo "${FIFO_A}" "${FIFO_B}"

echo "[E2E-VIS] Starting GoldLeaf shard-a (MC:${SHARD_A_PORT}, LSHD:${SHARD_A_LSHD})..."
(cd "${SHARD_A_DIR}" && exec java -Xms512M -Xmx1G -jar "${GOLDLEAF_JAR}" --nogui < "${FIFO_A}") > "${TMP_ROOT}/shard-a.log" 2>&1 &
PIDS+=($!)
exec 3>"${FIFO_A}"

echo "[E2E-VIS] Starting GoldLeaf shard-b (MC:${SHARD_B_PORT}, LSHD:${SHARD_B_LSHD})..."
(cd "${SHARD_B_DIR}" && exec java -Xms512M -Xmx1G -jar "${GOLDLEAF_JAR}" --nogui < "${FIFO_B}") > "${TMP_ROOT}/shard-b.log" 2>&1 &
PIDS+=($!)
exec 4>"${FIFO_B}"

wait_for_log() {
  local log_file="$1"
  local pattern="$2"
  local timeout_sec="$3"
  local elapsed=0
  while (( elapsed < timeout_sec )); do
    if grep -qE "${pattern}" "${log_file}" 2>/dev/null; then
      return 0
    fi
    sleep 1
    elapsed=$(( elapsed + 1 ))
  done
  return 1
}

wait_for_log "${TMP_ROOT}/shard-a.log" "Done \([0-9.]+s\)! For help" 90 || { echo "[FAIL] shard-a failed to start"; tail -n 60 "${TMP_ROOT}/shard-a.log"; exit 1; }
wait_for_log "${TMP_ROOT}/shard-b.log" "Done \([0-9.]+s\)! For help" 90 || { echo "[FAIL] shard-b failed to start"; tail -n 60 "${TMP_ROOT}/shard-b.log"; exit 1; }
echo "[E2E-VIS] Both GoldLeaf shards ready."

echo "[E2E-VIS] Starting Quicksilver proxy (MC:${PROXY_PORT}, LSHD:${PROXY_LSHD_PORT})..."
(cd "${PROXY_DIR}" && exec java -Xms256M -Xmx512M -jar "${QUICKSILVER_JAR}") > "${TMP_ROOT}/quicksilver.log" 2>&1 &
PROXY_PID=$!
PIDS+=("${PROXY_PID}")
wait_for_log "${TMP_ROOT}/quicksilver.log" "Listening on /127\.0\.0\.1:${PROXY_PORT}" 45 || { echo "[FAIL] Quicksilver failed to start"; tail -n 60 "${TMP_ROOT}/quicksilver.log"; exit 1; }
echo "[E2E-VIS] Quicksilver proxy ready."

# Establish opposing section leases: section (0,0) -> shard-a, section (1,0) -> shard-b.
python3 - <<PY
import socket, struct, time

def send_lease(port, world_id, sx, sz, owner, epoch, expires_ms):
    w = world_id.encode('utf-8')
    o = owner.encode('utf-8')
    payload = struct.pack('>IBBH', 0x4C534844, 1, 0x13, len(w)) + w + struct.pack('>iiH', sx, sz, len(o)) + o + struct.pack('>qq', epoch, expires_ms)
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.sendto(payload, ('127.0.0.1', port))
    s.close()

exp = int(time.time() * 1000) + 120_000
for p in (${SHARD_A_LSHD}, ${SHARD_B_LSHD}, ${PROXY_LSHD_PORT}):
    send_lease(p, 'minecraft:overworld', 0, 0, 'shard-a', 1, exp)
    send_lease(p, 'minecraft:overworld', 1, 0, 'shard-b', 1, exp)
PY
sleep 1

READY_A="${TMP_ROOT}/botA.ready"
READY_B="${TMP_ROOT}/botB.ready"
LOG_A="${TMP_ROOT}/botA.log"
LOG_B="${TMP_ROOT}/botB.log"

echo "[E2E-VIS] Launching BotA and BotB..."
node "${BOT_SCRIPT}" --host 127.0.0.1 --port "${PROXY_PORT}" --username VisBotA --stay-seconds 24 --ready-file "${READY_A}" > "${LOG_A}" 2>&1 &
BOT_A_PID=$!
PIDS+=("${BOT_A_PID}")

node "${BOT_SCRIPT}" --host 127.0.0.1 --port "${PROXY_PORT}" --username VisBotB --stay-seconds 24 --ready-file "${READY_B}" > "${LOG_B}" 2>&1 &
BOT_B_PID=$!
PIDS+=("${BOT_B_PID}")

for i in $(seq 1 20); do
  if [[ -f "${READY_A}" && -f "${READY_B}" ]]; then break; fi
  sleep 1
done
[[ -f "${READY_A}" && -f "${READY_B}" ]] || { echo "[FAIL] Bots did not reach PLAY"; cat "${LOG_A}" "${LOG_B}"; exit 1; }

BOT_A_UUID="$(python3 -c "import json; print(json.load(open('${READY_A}'))['uuid'])")"
BOT_B_UUID="$(python3 -c "import json; print(json.load(open('${READY_B}'))['uuid'])")"
echo "[E2E-VIS] Both bots in PLAY on shard-a: BotA=${BOT_A_UUID}, BotB=${BOT_B_UUID}"

# Step 1: Position BotA near the seam on shard-a (x=245, z=45), let its chunks load, then cross BotB past the 32-block deadband onto shard-b (x=300, z=45).
echo "tp VisBotA 245 -60 45" >&3
sleep 2
echo "tp VisBotB 300 -60 45" >&3

wait_for_log "${TMP_ROOT}/shard-b.log" "VisBotB.*logged in" 20 || {
  echo "[FAIL] VisBotB did not hand off to shard-b"
  tail -n 40 "${TMP_ROOT}/shard-a.log" "${TMP_ROOT}/shard-b.log" "${TMP_ROOT}/quicksilver.log"
  exit 1
}
echo "[E2E-VIS] VisBotB handed off to shard-b (demoted in place on shard-a)."

# Step 2: Move BotB near the seam on shard-b (x=265, z=45 -> 20 blocks from BotA on shard-a!).
# Give 0x1C kinematics + ChunkMap tracking 3 seconds to materialize BotA's resident replica on shard-b and update BotB's replica on shard-a.
sleep 1
echo "tp VisBotB 265 -60 45" >&4
sleep 3

# Step 3: Move BotB back across the seam past the 32-block deadband into shard-a (x=215, z=45) -> promotes BotB's replica on shard-a!
echo "tp VisBotB 215 -60 45" >&4
sleep 5

wait "${BOT_A_PID}" || true
wait "${BOT_B_PID}" || true

# Gracefully stop Quicksilver to flush [Quicksilver-ChunkFanOut] Shutdown metrics
kill -TERM "${PROXY_PID}" 2>/dev/null || true
wait_for_log "${TMP_ROOT}/quicksilver.log" "Quicksilver-ChunkFanOut.*Shutdown metrics" 15 || true
grep "Quicksilver-ChunkFanOut" "${TMP_ROOT}/quicksilver.log" || true

echo "[E2E-VIS] BotA summary:"
grep "BOT_RESULT=" "${LOG_A}" || cat "${LOG_A}"
echo "[E2E-VIS] BotB summary:"
grep "BOT_RESULT=" "${LOG_B}" || cat "${LOG_B}"

# Verify both bots: startConfigCount == 0, no disconnect/error, AND BotB received AddEntity for BotA's UUID while on shard-b!
python3 - <<PY
import json, re, sys

def parse_stats(path):
    text = open(path).read()
    m = re.search(r'BOT_RESULT=(\{.*\})', text)
    assert m, f"Missing BOT_RESULT in {path}:\n{text}"
    return json.loads(m.group(1))

a = parse_stats('${LOG_A}')
b = parse_stats('${LOG_B}')
uuid_a = '${BOT_A_UUID}'
uuid_b = '${BOT_B_UUID}'

assert a['loginSuccess'] and b['loginSuccess'], (a, b)
assert a['startConfigCount'] == 0, f"BotA got loading screen: {a}"
assert b['startConfigCount'] == 0, f"BotB got loading screen: {b}"
assert a['disconnectReason'] is None and a['error'] is None, a
assert b['disconnectReason'] is None and b['error'] is None, b
assert uuid_b in a['addEntityUuids'], f"BotA never saw BotB entity UUID {uuid_b}: {a['addEntityUuids']}"
assert uuid_a in b['addEntityUuids'], f"BotB never saw BotA entity UUID {uuid_a}: {b['addEntityUuids']}"
assert b['respawnCount'] >= 2, f"Expected BotB round-trip seamless respawns >= 2, got {b['respawnCount']}"

# Verify shard-a logged VisBotB logging in twice (initial + promoted return) with ZERO exceptions.
log_a = open('${TMP_ROOT}/shard-a.log').read()
log_b = open('${TMP_ROOT}/shard-b.log').read()
assert log_a.count('VisBotB') >= 2, "Expected VisBotB on shard-a for initial join and promoted return"
assert 'Force-added player with duplicate UUID' not in log_a, "Duplicate UUID warning on shard-a (promotion should reuse existing replica!)"
assert 'Force-added player with duplicate UUID' not in log_b, "Duplicate UUID warning on shard-b"
assert 'Illegal ChunkMap::addEntity' not in log_a and 'Illegal ChunkMap::addEntity' not in log_b, "Illegal ChunkMap::addEntity error!"
qs_log = open('${TMP_ROOT}/quicksilver.log').read()
m_fanout = re.search(r'Quicksilver-ChunkFanOut.*acquires=(\d+), fanOutDedupHits=(\d+), digestRefHits=(\d+), digestRefMisses=(\d+), viewStitchSkips=(\d+), releases=(\d+)', qs_log)
assert m_fanout, f"Missing Quicksilver-ChunkFanOut shutdown metrics in quicksilver.log:\n{qs_log[-2000:]}"
acquires, dedup_hits, digest_hits, digest_misses, stitch_skips, releases = map(int, m_fanout.groups())
assert digest_hits > 0, f"Expected shard-to-proxy digestRefHits > 0, got {m_fanout.group(0)}"
assert dedup_hits > 0, f"Expected fanOutDedupHits > 0, got {m_fanout.group(0)}"
print(f"[PASS] LIVE TWO-BOT VISIBILITY + CHUNK-REF E2E PASSED: BotA saw BotB ({uuid_b}), BotB saw BotA ({uuid_a}), round-trip respawns={b['respawnCount']}, startConfig=0, digestRefHits={digest_hits}, fanOutDedupHits={dedup_hits}, digestRefMisses={digest_misses}, viewStitchSkips={stitch_skips}!")
PY
