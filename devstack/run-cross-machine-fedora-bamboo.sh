#!/usr/bin/env bash
set -euo pipefail

# Live 2-machine GoldLeaf + Quicksilver cross-host sharding cluster:
#   - fedora (100.126.156.48): Quicksilver proxy (:25565, LSHD :25585) + shard-fedora (:25571, LSHD :25591)
#   - bamboo (100.111.32.47):  shard-bamboo (:25572, LSHD :25592), zero-touch join via Quicksilver
#
# Usage:
#   ./devstack/run-cross-machine-fedora-bamboo.sh start
#   ./devstack/run-cross-machine-fedora-bamboo.sh status
#   ./devstack/run-cross-machine-fedora-bamboo.sh op <PlayerName>
#   ./devstack/run-cross-machine-fedora-bamboo.sh kill-bamboo
#   ./devstack/run-cross-machine-fedora-bamboo.sh start-bamboo
#   ./devstack/run-cross-machine-fedora-bamboo.sh cmd-fedora "<mc command>"
#   ./devstack/run-cross-machine-fedora-bamboo.sh cmd-bamboo "<mc command>"
#   ./devstack/run-cross-machine-fedora-bamboo.sh stop

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FEDORA_IP="${FEDORA_IP:-100.126.156.48}"
BAMBOO_IP="${BAMBOO_IP:-100.111.32.47}"
BAMBOO_SSH="${BAMBOO_SSH:-bamboo}"

GOLDLEAF_JAR="${GOLDLEAF_JAR:-${REPO_ROOT}/GoldLeaf/folia-server/build/libs/folia-bundler-26.3.local-SNAPSHOT.jar}"
QUICKSILVER_JAR="${QUICKSILVER_JAR:-${REPO_ROOT}/Quicksilver/proxy/build/libs/velocity-proxy-4.3.2-SNAPSHOT-all.jar}"

LOCAL_WORK="${LOCAL_WORK:-/tmp/goldleaf-cross-host}"
REMOTE_WORK="${REMOTE_WORK:-goldleaf-cross-host}"

FORWARDING_SECRET="quicksilver-cross-host-forwarding-secret"
CLUSTER_SECRET="cross-host-fedora-bamboo-hmac-secret"
WORLD_SEED="${WORLD_SEED:-20260401}"
LEVEL_TYPE="${LEVEL_TYPE:-minecraft\:normal}"
SPLIT_SEAM="${SPLIT_SEAM:-0}"

require_artifacts() {
  for f in "${GOLDLEAF_JAR}" "${QUICKSILVER_JAR}"; do
    if [[ ! -f "${f}" ]]; then
      echo "ERROR: Missing artifact: ${f}" >&2
      exit 1
    fi
  done
}

resolve_java25() {
  if [[ -n "${JAVA_BIN:-}" ]]; then
    echo "${JAVA_BIN}"
    return 0
  fi
  local candidates=()
  local path_java
  path_java="$(command -v java 2>/dev/null || true)"
  [[ -n "${path_java}" ]] && candidates+=("${path_java}")
  candidates+=(
    "/usr/lib/jvm/java-25-openjdk/bin/java"
    "/usr/lib/jvm/java-25/bin/java"
    "/usr/bin/java"
  )
  local cand ver major
  for cand in "${candidates[@]}"; do
    if [[ -x "${cand}" ]]; then
      ver="$("${cand}" -version 2>&1 | head -n 1 || true)"
      major="$(echo "${ver}" | sed -nE 's/.*version "([0-9]+).*/\1/p')"
      if [[ -n "${major}" ]] && (( major >= 25 )); then
        echo "${cand}"
        return 0
      fi
    fi
  done
  echo "ERROR: Java 25+ is required for Quicksilver and GoldLeaf (MC 26.3), but none was found (set JAVA_BIN=/path/to/java)." >&2
  return 1
}

write_local_configs() {
  mkdir -p "${LOCAL_WORK}/proxy" "${LOCAL_WORK}/shard-fedora/config" "${LOCAL_WORK}/cold-store" "${LOCAL_WORK}/pids"

  printf "%s" "${FORWARDING_SECRET}" > "${LOCAL_WORK}/proxy/forwarding.secret"

  cat > "${LOCAL_WORK}/proxy/velocity.toml" <<EOF
config-version = "2.7"
bind = "0.0.0.0:25565"
motd = "GoldLeaf Cross-Host Sharding (fedora + bamboo)"
show-max-players = 20
online-mode = false
force-key-authentication = false
player-info-forwarding-mode = "modern"
forwarding-secret-file = "forwarding.secret"
compression-threshold = 256
compression-level = -1

[servers]
shard-fedora = "${FEDORA_IP}:25571"
try = ["shard-fedora"]

[forced-hosts]

[advanced]
connection-timeout = 5000
read-timeout = 30000
login-ratelimit = 0
EOF

  cat > "${LOCAL_WORK}/proxy/quicksilver.toml" <<EOF
enabled = true
proxy-id = "proxy-fedora"
locale-group = "na-east"
public-address = "${FEDORA_IP}:25565"
bind-host = "${FEDORA_IP}"
bind-port = 25585
cluster-secret = "${CLUSTER_SECRET}"
clock-skew-max-ms = 15000
peer-proxies = []
membership-gossip-interval-ms = 1500
shard-evict-timeout-ms = 6000
handoff-cooldown-ms = 1500
gate-timeout-ms = 10000
fallback-to-standard-on-mismatch = true
default-shard = "shard-fedora"
chunk-fanout-dedup-enabled = true

[shard-to-server]
shard-fedora = "shard-fedora"
EOF

  echo "eula=true" > "${LOCAL_WORK}/shard-fedora/eula.txt"

  cat > "${LOCAL_WORK}/shard-fedora/server.properties" <<EOF
server-ip=${FEDORA_IP}
server-port=25571
online-mode=false
white-list=false
enforce-whitelist=false
level-seed=${WORLD_SEED}
level-type=${LEVEL_TYPE}
generate-structures=true
gamemode=creative
force-gamemode=false
allow-flight=true
difficulty=peaceful
spawn-protection=0
view-distance=8
simulation-distance=6
max-players=20
motd=GoldLeaf shard-fedora
enable-rcon=false
enforce-secure-profile=false
pause-when-empty-seconds=0
EOF

  cat > "${LOCAL_WORK}/shard-fedora/config/paper-global.yml" <<EOF
proxies:
  velocity:
    enabled: true
    online-mode: false
    secret: '${FORWARDING_SECRET}'
EOF

  local placement_extra crowd_extra
  if [[ "${CROWD_OFFLOAD:-0}" == "1" ]]; then
    crowd_extra="  crowd-offload:
    enabled: true
    player-threshold: 3
    release-threshold: 2
    mspt-threshold: 35.0
    hold-sec: 3
    cooldown-sec: 3
    max-offload-shards-per-section: 2
    ring1-max-live-replicas: 2
    ring2-max-decimated-players: 8
    ring2-update-hz: 4
    per-observer-max-bytes-per-sec: 32768"
  else
    crowd_extra="  crowd-offload:
    enabled: false"
  fi
  if [[ "${SPLIT_SEAM}" == "1" ]]; then
    placement_extra="    rebalance-enabled: false
    static-territories:
      - world: minecraft:overworld
        min-region-x: -1
        max-region-x: 0
        min-region-z: -1
        max-region-z: 0
        primary-shard: shard-fedora
      - world: minecraft:overworld
        min-region-x: 1
        max-region-x: 2
        min-region-z: -1
        max-region-z: 0
        primary-shard: shard-bamboo"
  else
    placement_extra="    rebalance-enabled: true
    rebalance-mspt-delta: 12.0
    rebalance-hold-sec: 15
    rebalance-cooldown-sec: 30
    seam-perimeter-weight: 1.5
    static-territories: []"
  fi

  cat > "${LOCAL_WORK}/shard-fedora/config/goldleaf.yml" <<EOF
sharding:
  enabled: true
  node-id: shard-fedora
  bind-host: ${FEDORA_IP}
  bind-port: 25591
  mc-advertise-host: ${FEDORA_IP}
  mc-advertise-port: 25571
  lshd-advertise-host: ${FEDORA_IP}
  lshd-advertise-port: 25591
  locale-group: na-east
  cluster-secret: '${CLUSTER_SECRET}'
  clock-skew-max-ms: 15000
  join:
    - '${FEDORA_IP}:25585'
  lease-ttl-ms: $( [[ "${CROWD_OFFLOAD:-0}" == "1" ]] && echo 20000 || echo 10000 )
  handoff-cooldown-ms: 1500
  visibility:
    enabled: true
    sync-tab-list: true
  placement:
    policy: SPATIAL_DECLUSTERED_RAID1
    replication-factor: 2
    overlap-as-replica: true
    offload-as-replica: true
    auto-failover-enabled: true
    mirror-sync-interval-sec: 5
    heartbeat-interval-ms: 2000
    heartbeat-miss-threshold: 3
    lease-transfer-pre-warm-timeout-ms: 5000
    lease-transfer-quiesce-timeout-ms: 1500
    soft-player-cap: $( [[ "${CROWD_OFFLOAD:-0}" == "1" ]] && echo 3 || echo 100 )
${placement_extra}
${crowd_extra}
  storage:
    enforce-lease-write-fence: true
    cold-store-dir: '${LOCAL_WORK}/cold-store'
    cold-sync-interval-sec: 30
    overlap-ring-regions: 1
    peer-delta-sync-enabled: true
    inline-player-state-handoff: true
worldgen:
  opencl-gpu-enabled: false
EOF
}

write_remote_configs_and_sync_jar() {
  echo "[CROSS-HOST] Syncing GoldLeaf jar and config to ${BAMBOO_SSH} (${BAMBOO_IP})..."
  ssh -o BatchMode=yes "${BAMBOO_SSH}" "mkdir -p ~/${REMOTE_WORK}/shard-bamboo/config ~/${REMOTE_WORK}/cold-store ~/${REMOTE_WORK}/pids"

  local local_size remote_size
  local_size="$(stat -c%s "${GOLDLEAF_JAR}")"
  remote_size="$(ssh -o BatchMode=yes "${BAMBOO_SSH}" "stat -c%s ~/${REMOTE_WORK}/goldleaf-bundler.jar 2>/dev/null || echo 0")"
  if [[ "${local_size}" != "${remote_size}" ]] || [[ "${FORCE_SYNC:-0}" == "1" ]]; then
    scp -q "${GOLDLEAF_JAR}" "${BAMBOO_SSH}:~/${REMOTE_WORK}/goldleaf-bundler.jar"
  else
    # Also check mtime via rsync if available, else copy when newer
    if command -v rsync >/dev/null 2>&1; then
      rsync -az "${GOLDLEAF_JAR}" "${BAMBOO_SSH}:~/${REMOTE_WORK}/goldleaf-bundler.jar"
    else
      scp -q "${GOLDLEAF_JAR}" "${BAMBOO_SSH}:~/${REMOTE_WORK}/goldleaf-bundler.jar"
    fi
  fi

  ssh -o BatchMode=yes "${BAMBOO_SSH}" "cat > ~/${REMOTE_WORK}/shard-bamboo/eula.txt" <<EOF
eula=true
EOF

  ssh -o BatchMode=yes "${BAMBOO_SSH}" "cat > ~/${REMOTE_WORK}/shard-bamboo/server.properties" <<EOF
server-ip=${BAMBOO_IP}
server-port=25572
online-mode=false
white-list=false
enforce-whitelist=false
level-seed=${WORLD_SEED}
level-type=${LEVEL_TYPE}
generate-structures=true
gamemode=creative
force-gamemode=false
allow-flight=true
difficulty=peaceful
spawn-protection=0
view-distance=8
simulation-distance=6
max-players=20
motd=GoldLeaf shard-bamboo
enable-rcon=false
enforce-secure-profile=false
pause-when-empty-seconds=0
EOF

  ssh -o BatchMode=yes "${BAMBOO_SSH}" "cat > ~/${REMOTE_WORK}/shard-bamboo/config/paper-global.yml" <<EOF
proxies:
  velocity:
    enabled: true
    online-mode: false
    secret: '${FORWARDING_SECRET}'
EOF

  local remote_home placement_extra crowd_extra
  if [[ "${CROWD_OFFLOAD:-0}" == "1" ]]; then
    crowd_extra="  crowd-offload:
    enabled: true
    player-threshold: 3
    release-threshold: 2
    mspt-threshold: 35.0
    hold-sec: 3
    cooldown-sec: 3
    max-offload-shards-per-section: 2
    ring1-max-live-replicas: 2
    ring2-max-decimated-players: 8
    ring2-update-hz: 4
    per-observer-max-bytes-per-sec: 32768"
  else
    crowd_extra="  crowd-offload:
    enabled: false"
  fi
  remote_home="$(ssh -o BatchMode=yes "${BAMBOO_SSH}" 'printf "%s" "$HOME"')"
  if [[ "${SPLIT_SEAM}" == "1" ]]; then
    placement_extra="    rebalance-enabled: false
    static-territories:
      - world: minecraft:overworld
        min-region-x: -1
        max-region-x: 0
        min-region-z: -1
        max-region-z: 0
        primary-shard: shard-fedora
      - world: minecraft:overworld
        min-region-x: 1
        max-region-x: 2
        min-region-z: -1
        max-region-z: 0
        primary-shard: shard-bamboo"
  else
    placement_extra="    rebalance-enabled: true
    rebalance-mspt-delta: 12.0
    rebalance-hold-sec: 15
    rebalance-cooldown-sec: 30
    seam-perimeter-weight: 1.5
    static-territories: []"
  fi

  ssh -o BatchMode=yes "${BAMBOO_SSH}" "cat > ~/${REMOTE_WORK}/shard-bamboo/config/goldleaf.yml" <<EOF
sharding:
  enabled: true
  node-id: shard-bamboo
  bind-host: ${BAMBOO_IP}
  bind-port: 25592
  mc-advertise-host: ${BAMBOO_IP}
  mc-advertise-port: 25572
  lshd-advertise-host: ${BAMBOO_IP}
  lshd-advertise-port: 25592
  locale-group: na-east
  cluster-secret: '${CLUSTER_SECRET}'
  clock-skew-max-ms: 15000
  join:
    - '${FEDORA_IP}:25585'
  lease-ttl-ms: $( [[ "${CROWD_OFFLOAD:-0}" == "1" ]] && echo 20000 || echo 10000 )
  handoff-cooldown-ms: 1500
  visibility:
    enabled: true
    sync-tab-list: true
  placement:
    policy: SPATIAL_DECLUSTERED_RAID1
    replication-factor: 2
    overlap-as-replica: true
    offload-as-replica: true
    auto-failover-enabled: true
    mirror-sync-interval-sec: 5
    heartbeat-interval-ms: 2000
    heartbeat-miss-threshold: 3
    lease-transfer-pre-warm-timeout-ms: 5000
    lease-transfer-quiesce-timeout-ms: 1500
    soft-player-cap: $( [[ "${CROWD_OFFLOAD:-0}" == "1" ]] && echo 3 || echo 100 )
${placement_extra}
${crowd_extra}
  storage:
    enforce-lease-write-fence: true
    cold-store-dir: '${remote_home}/${REMOTE_WORK}/cold-store'
    cold-sync-interval-sec: 30
    overlap-ring-regions: 1
    peer-delta-sync-enabled: true
    inline-player-state-handoff: true
worldgen:
  opencl-gpu-enabled: false
EOF
}

start_local_proc() {
  local name="$1"
  local dir="$2"
  shift 2
  local pid_file="${LOCAL_WORK}/pids/${name}.pid"
  local fifo="${LOCAL_WORK}/pids/${name}.in"
  local log="${LOCAL_WORK}/${name}.log"

  if [[ -f "${pid_file}" ]] && kill -0 "$(cat "${pid_file}")" 2>/dev/null; then
    echo "[CROSS-HOST] ${name} already running (PID $(cat "${pid_file}"))"
    return 0
  fi
  rm -f "${fifo}"
  mkfifo "${fifo}"
  # Keep FIFO open for writers via a tiny background sleeper so multiple cmd-* invocations work
  nohup bash -c "exec 3<>\"${fifo}\"; cd \"${dir}\" && exec \"\$@\" <&3" _ "$@" > "${log}" 2>&1 </dev/null &
  echo $! > "${pid_file}"
  echo "[CROSS-HOST] Started ${name} (PID $!)"
}

start_bamboo_proc() {
  echo "[CROSS-HOST] Starting shard-bamboo on ${BAMBOO_SSH} (${BAMBOO_IP})..."
  ssh -o BatchMode=yes "${BAMBOO_SSH}" "bash -lc '
    mkdir -p ~/${REMOTE_WORK}/pids
    pid_file=~/${REMOTE_WORK}/pids/shard-bamboo.pid
    fifo=~/${REMOTE_WORK}/pids/shard-bamboo.in
    log=~/${REMOTE_WORK}/shard-bamboo.log
    if [[ -f \"\${pid_file}\" ]] && kill -0 \"\$(cat \"\${pid_file}\")\" 2>/dev/null; then
      echo \"shard-bamboo already running (PID \$(cat \"\${pid_file}\"))\"
      exit 0
    fi
    rm -f \"\${fifo}\"
    mkfifo \"\${fifo}\"
    nohup bash -c \"exec 3<>\\\"\${fifo}\\\"; cd ~/${REMOTE_WORK}/shard-bamboo && exec java -Xms1G -Xmx2G -jar ~/${REMOTE_WORK}/goldleaf-bundler.jar --nogui <&3\" > \"\${log}\" 2>&1 </dev/null &
    echo \$! > \"\${pid_file}\"
    echo \"Started shard-bamboo (PID \$!)\"
  '"
}

wait_local_log() {
  local log="$1"
  local pattern="$2"
  local label="$3"
  local timeout="${4:-90}"
  local elapsed=0
  while (( elapsed < timeout )); do
    if [[ -f "${log}" ]] && grep -qE "${pattern}" "${log}"; then
      echo "[CROSS-HOST] Ready: ${label} (${elapsed}s)"
      return 0
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done
  echo "ERROR: Timeout waiting for ${label} (${log})" >&2
  tail -n 30 "${log}" >&2 || true
  return 1
}

wait_bamboo_log() {
  local pattern="$1"
  local label="$2"
  local timeout="${3:-90}"
  local elapsed=0
  while (( elapsed < timeout )); do
    if ssh -o BatchMode=yes "${BAMBOO_SSH}" "grep -qE '${pattern}' ~/${REMOTE_WORK}/shard-bamboo.log 2>/dev/null"; then
      echo "[CROSS-HOST] Ready: ${label} (${elapsed}s)"
      return 0
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done
  echo "ERROR: Timeout waiting for ${label}" >&2
  ssh -o BatchMode=yes "${BAMBOO_SSH}" "tail -n 30 ~/${REMOTE_WORK}/shard-bamboo.log 2>/dev/null || true" >&2
  return 1
}

cmd_fedora() {
  local cmd="$1"
  printf "%s\n" "${cmd}" > "${LOCAL_WORK}/pids/shard-fedora.in"
}

cmd_bamboo() {
  local cmd="$1"
  printf "%s\n" "${cmd}" | ssh -o BatchMode=yes "${BAMBOO_SSH}" "cat > ~/${REMOTE_WORK}/pids/shard-bamboo.in"
}

cmd_stop() {
  echo "[CROSS-HOST] Stopping cluster..."
  if [[ -f "${LOCAL_WORK}/pids/shard-fedora.pid" ]] && kill -0 "$(cat "${LOCAL_WORK}/pids/shard-fedora.pid")" 2>/dev/null; then
    printf "stop\n" > "${LOCAL_WORK}/pids/shard-fedora.in" 2>/dev/null || true
  fi
  if [[ -f "${LOCAL_WORK}/pids/proxy.pid" ]] && kill -0 "$(cat "${LOCAL_WORK}/pids/proxy.pid")" 2>/dev/null; then
    printf "end\n" > "${LOCAL_WORK}/pids/proxy.in" 2>/dev/null || true
  fi
  ssh -o BatchMode=yes "${BAMBOO_SSH}" "bash -lc '
    pid_file=~/${REMOTE_WORK}/pids/shard-bamboo.pid
    if [[ -f \"\${pid_file}\" ]] && kill -0 \"\$(cat \"\${pid_file}\")\" 2>/dev/null; then
      printf \"stop\n\" > ~/${REMOTE_WORK}/pids/shard-bamboo.in 2>/dev/null || true
      sleep 3
      kill \"\$(cat \"\${pid_file}\")\" 2>/dev/null || true
      sleep 1
      kill -9 \"\$(cat \"\${pid_file}\")\" 2>/dev/null || true
    fi
    rm -f \"\${pid_file}\"
  '" 2>/dev/null || true
  sleep 2
  for name in shard-fedora proxy; do
    local pid_file="${LOCAL_WORK}/pids/${name}.pid"
    if [[ -f "${pid_file}" ]]; then
      local pid
      pid="$(cat "${pid_file}")"
      if kill -0 "${pid}" 2>/dev/null; then
        kill "${pid}" 2>/dev/null || true
        sleep 1
        kill -9 "${pid}" 2>/dev/null || true
      fi
      rm -f "${pid_file}"
    fi
  done
  echo "[CROSS-HOST] Stopped."
}

cmd_status() {
  for name in proxy shard-fedora; do
    local pid_file="${LOCAL_WORK}/pids/${name}.pid"
    if [[ -f "${pid_file}" ]] && kill -0 "$(cat "${pid_file}")" 2>/dev/null; then
      echo "  [fedora] ${name}: RUNNING (PID $(cat "${pid_file}"))"
    else
      echo "  [fedora] ${name}: STOPPED"
    fi
  done
  ssh -o BatchMode=yes "${BAMBOO_SSH}" "bash -lc '
    pid_file=~/${REMOTE_WORK}/pids/shard-bamboo.pid
    if [[ -f \"\${pid_file}\" ]] && kill -0 \"\$(cat \"\${pid_file}\")\" 2>/dev/null; then
      echo \"  [bamboo] shard-bamboo: RUNNING (PID \$(cat \"\${pid_file}\"))\"
    else
      echo \"  [bamboo] shard-bamboo: STOPPED\"
    fi
  '"
}

cmd_start() {
  require_artifacts
  write_local_configs
  write_remote_configs_and_sync_jar

  local java_bin
  java_bin="$(resolve_java25)"
  echo "[CROSS-HOST] Using Java: ${java_bin} ($("${java_bin}" -version 2>&1 | head -n 1))"

  start_local_proc "proxy" "${LOCAL_WORK}/proxy" "${java_bin}" -Xms256M -Xmx512M -jar "${QUICKSILVER_JAR}"
  start_local_proc "shard-fedora" "${LOCAL_WORK}/shard-fedora" "${java_bin}" -Xms1G -Xmx2G -jar "${GOLDLEAF_JAR}" --nogui
  start_bamboo_proc

  wait_local_log "${LOCAL_WORK}/proxy.log" "Quicksilver LSHD UDP listener bound|Done \(" "Quicksilver proxy (${FEDORA_IP}:25565)" 60
  wait_local_log "${LOCAL_WORK}/shard-fedora.log" "Done \([0-9.]+s\)! For help" "shard-fedora (${FEDORA_IP}:25571)" 120
  wait_bamboo_log "Done \([0-9.]+s\)! For help" "shard-bamboo (${BAMBOO_IP}:25572)" 120

  wait_local_log "${LOCAL_WORK}/proxy.log" "Dynamically registered GoldLeaf shard 'shard-bamboo'" "shard-bamboo zero-touch join via 0x1D->0x1F" 30

  # Wait briefly for first off-tick heartbeat + automatic static-territory lease claim (0x13)
  sleep 3

  echo ""
  echo "============================================================"
  echo " Cross-Machine GoldLeaf + Quicksilver Cluster is LIVE!"
  echo "============================================================"
  echo " Connect in Minecraft 26.3 to: localhost:25565"
  if [[ "${SPLIT_SEAM}" == "1" ]]; then
    echo "   Mode: FORCED SPLIT-SEAM (--split-seam)"
    echo "   shard-fedora (${FEDORA_IP}:25571) -> regions (-1..0, -1..0) [X=-512..511, spawn]"
    echo "   shard-bamboo (${BAMBOO_IP}:25572) -> regions ( 1..2, -1..0) [X= 512..1535]"
  else
    echo "   Mode: DYNAMIC LOAD-BALANCED (single-player consolidated on shard-fedora; shard-bamboo = warm RAID-1 mirror + dynamic rebalance target)"
  fi
  echo ""
  echo " Handy commands:"
  echo "   OP yourself on both shards:"
  echo "     $0 op <YourMinecraftUsername>"
  echo "   In-game:"
  echo "     /goldleaf hud                 (live action bar shows Shard 'shard-fedora' vs 'shard-bamboo')"
  echo "     /goldleaf shard status        (shows current shard, leases, transfers)"
  echo "     Walk/fly east past X = 512    (seamless fedora -> bamboo crossing)"
  echo "     /goldleaf shard drain shard-bamboo   (live warm reboot off fedora onto bamboo)"
  echo "   Crash failover test:"
  echo "     $0 kill-bamboo                (SIGKILL bamboo JVM -> Quicksilver + fedora failover)"
  echo "     $0 start-bamboo               (bring bamboo back online)"
  echo "   Reset worlds & restart fresh:"
  echo "     $0 reset"
  echo "   Stop everything:"
  echo "     $0 stop"
  echo "============================================================"
}

# Parse optional --split-seam / --crowd-offload flags anywhere in args
args=()
for arg in "$@"; do
  if [[ "${arg}" == "--split-seam" ]]; then
    SPLIT_SEAM=1
  elif [[ "${arg}" == "--crowd-offload" ]]; then
    CROWD_OFFLOAD=1
  else
    args+=("${arg}")
  fi
done
set -- "${args[@]}"

action="${1:-status}"
case "${action}" in
  start)
    cmd_start
    ;;
  reset)
    cmd_stop
    echo "[CROSS-HOST] Wiping world and cold-store data on fedora and bamboo..."
    rm -rf "${LOCAL_WORK}/shard-fedora/world" "${LOCAL_WORK}/shard-fedora/world_nether" "${LOCAL_WORK}/shard-fedora/world_the_end" "${LOCAL_WORK}/cold-store" "${LOCAL_WORK}"/*.log
    ssh -o BatchMode=yes "${BAMBOO_SSH}" "rm -rf ~/${REMOTE_WORK}/shard-bamboo/world ~/${REMOTE_WORK}/shard-bamboo/world_nether ~/${REMOTE_WORK}/shard-bamboo/world_the_end ~/${REMOTE_WORK}/cold-store ~/${REMOTE_WORK}/*.log"
    FORCE_SYNC=1 cmd_start
    ;;
  stop)
    cmd_stop
    ;;
  status)
    cmd_status
    ;;
  op)
    if [[ $# -lt 2 ]]; then
      echo "Usage: $0 op <PlayerName>" >&2
      exit 1
    fi
    cmd_fedora "op $2"
    cmd_bamboo "op $2"
    echo "[CROSS-HOST] Sent 'op $2' to both shard-fedora and shard-bamboo."
    ;;
  cmd-fedora)
    shift
    cmd_fedora "$*"
    ;;
  cmd-bamboo)
    shift
    cmd_bamboo "$*"
    ;;
  kill-bamboo)
    ssh -o BatchMode=yes "${BAMBOO_SSH}" "bash -lc '
      pid_file=~/${REMOTE_WORK}/pids/shard-bamboo.pid
      if [[ -f \"\${pid_file}\" ]]; then
        kill -9 \"\$(cat \"\${pid_file}\")\" 2>/dev/null || true
        rm -f \"\${pid_file}\"
        echo \"[CROSS-HOST] SIGKILL sent to shard-bamboo on bamboo.\"
      else
        echo \"[CROSS-HOST] shard-bamboo PID file not found.\"
      fi
    '"
    ;;
  start-bamboo)
    start_bamboo_proc
    wait_bamboo_log "Done \([0-9.]+s\)! For help" "shard-bamboo (${BAMBOO_IP}:25572)" 120
    ;;
  logs)
    echo "=== proxy.log ==="
    tail -n 20 "${LOCAL_WORK}/proxy.log" || true
    echo "=== shard-fedora.log ==="
    tail -n 20 "${LOCAL_WORK}/shard-fedora.log" || true
    echo "=== shard-bamboo.log ==="
    ssh -o BatchMode=yes "${BAMBOO_SSH}" "tail -n 20 ~/${REMOTE_WORK}/shard-bamboo.log" || true
    ;;
  *)
    echo "Usage: $0 {start|stop|status|op <name>|cmd-fedora <cmd>|cmd-bamboo <cmd>|kill-bamboo|start-bamboo|logs}" >&2
    exit 1
    ;;
esac
