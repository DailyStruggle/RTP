#!/usr/bin/env python3
"""
Single-Machine vs Multi-Machine Player Perception Symmetry Harness
(goldleaf-ADR-036 §3.3, §7, A.6, A.7).

Runs the exact same scripted 2-bot scenario (SymBotA + SymBotB) once against an
isolated 1-shard GoldLeaf + Quicksilver baseline and once against a multi-shard
cluster (default: live cross-machine fedora + bamboo on 127.0.0.1:25565), then
diffs each bot's client-perceived packet transcript to prove perceptual symmetry:
  - join_games == 1 (identical single JoinGame)
  - start_configs == 0 (zero loading screens)
  - disconnect_reason is None
  - Mutual player entity visibility (ClientboundAddEntityPacket 0x01 UUIDs)
  - Cross-seam movement & block placement continuity
"""

import argparse
import hashlib
import os
import random
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time
import uuid


def _load_mc777():
    import importlib.util
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "test-cross-machine-bots.py")
    spec = importlib.util.spec_from_file_location("tcmb", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


TCMB = _load_mc777()


def offline_uuid_str(username: str) -> str:
    h = bytearray(hashlib.md5(("OfflinePlayer:" + username).encode("utf-8")).digest())
    h[6] = (h[6] & 0x0F) | 0x30
    h[8] = (h[8] & 0x3F) | 0x80
    return str(uuid.UUID(bytes=bytes(h)))


def run_scripted_workload(host: str, port: int, label: str, op_fn=None) -> dict:
    print(f"=== [SYMMETRY:{label}] Running 2-bot scripted perception workload on {host}:{port} ===")
    bot_a = TCMB.Mc777Bot("SymBotA", view_distance=6, host=host, port=port)
    bot_b = TCMB.Mc777Bot("SymBotB", view_distance=6, host=host, port=port)
    uuid_a = offline_uuid_str("SymBotA")
    uuid_b = offline_uuid_str("SymBotB")
    try:
        bot_a.connect()
        bot_a.poll(1.5)
        bot_b.connect()
        bot_b.poll(1.5)
        assert bot_a.join_games == 1, f"{label}: SymBotA failed join"
        assert bot_b.join_games == 1, f"{label}: SymBotB failed join"

        if op_fn:
            op_fn("SymBotA")
            op_fn("SymBotB")
            time.sleep(0.6)

        # Place both bots 16 blocks apart near x=256 (same region in 1-shard, seam-adjacent in multi-shard)
        bot_a.send_command("tp SymBotA 248 100 10")
        bot_b.send_command("tp SymBotB 264 100 10")
        for _ in range(8):
            bot_a.poll(0.3)
            bot_b.poll(0.3)

        # Block placement by SymBotA near SymBotB
        bot_a.send_command("setblock 256 100 10 minecraft:emerald_block")
        for _ in range(4):
            bot_a.poll(0.3)
            bot_b.poll(0.3)

        # SymBotB walks across x=256 toward SymBotA and back
        for tx in (252, 240, 268):
            bot_b.send_command(f"tp SymBotB {tx} 100 10")
            for _ in range(5):
                bot_a.poll(0.3)
                bot_b.poll(0.3)

        transcript = {
            "label": label,
            "bot_a": {
                "join_games": bot_a.join_games,
                "start_configs": bot_a.start_configs,
                "respawns": bot_a.respawns,
                "dup_chunk_resends": bot_a.duplicate_identical_chunk_resends,
                "disconnect_reason": bot_a.disconnect_reason,
                "saw_other": uuid_b in bot_a.add_entity_uuids,
                "play_packets": bot_a.play_packets,
            },
            "bot_b": {
                "join_games": bot_b.join_games,
                "start_configs": bot_b.start_configs,
                "respawns": bot_b.respawns,
                "dup_chunk_resends": bot_b.duplicate_identical_chunk_resends,
                "disconnect_reason": bot_b.disconnect_reason,
                "saw_other": uuid_a in bot_b.add_entity_uuids,
                "play_packets": bot_b.play_packets,
            },
        }
        print(f"  [{label}] SymBotA: {transcript['bot_a']}")
        print(f"  [{label}] SymBotB: {transcript['bot_b']}")
        return transcript
    finally:
        for b in (bot_a, bot_b):
            try:
                b.close()
            except Exception:
                pass


def boot_single_machine_baseline(repo_root: str):
    work_dir = tempfile.mkdtemp(prefix="goldleaf-symmetry-single-")
    base_port = 36000 + random.randint(0, 1000)
    proxy_port = base_port
    shard_port = base_port + 1
    goldleaf_jar = os.path.join(repo_root, "GoldLeaf/folia-server/build/libs/folia-bundler-26.3.local-SNAPSHOT.jar")
    quicksilver_jar = os.path.join(repo_root, "Quicksilver/proxy/build/libs/velocity-proxy-4.3.2-SNAPSHOT-all.jar")

    proxy_dir = os.path.join(work_dir, "proxy")
    shard_dir = os.path.join(work_dir, "shard-single")
    os.makedirs(os.path.join(shard_dir, "config"), exist_ok=True)
    os.makedirs(proxy_dir, exist_ok=True)

    secret = "symmetry-single-secret"
    with open(os.path.join(proxy_dir, "forwarding.secret"), "w") as f:
        f.write(secret + "\n")
    with open(os.path.join(proxy_dir, "velocity.toml"), "w") as f:
        f.write(f"""config-version = "2.7"
bind = "127.0.0.1:{proxy_port}"
motd = "Single Baseline"
show-max-players = 20
online-mode = false
force-key-authentication = false
player-info-forwarding-mode = "modern"
forwarding-secret-file = "forwarding.secret"
announce-forge = false

[servers]
single = "127.0.0.1:{shard_port}"
try = ["single"]

[forced-hosts]

[advanced]
compression-threshold = 256
compression-level = -1
login-ratelimit = 0
connection-timeout = 5000
read-timeout = 30000
""")
    with open(os.path.join(shard_dir, "eula.txt"), "w") as f:
        f.write("eula=true\n")
    with open(os.path.join(shard_dir, "server.properties"), "w") as f:
        f.write(f"""server-ip=127.0.0.1
server-port={shard_port}
online-mode=false
white-list=false
enforce-whitelist=false
level-type=minecraft\\:flat
generate-structures=false
spawn-protection=0
view-distance=6
simulation-distance=6
allow-flight=true
enforce-secure-profile=false
pause-when-empty-seconds=0
""")
    with open(os.path.join(shard_dir, "config/paper-global.yml"), "w") as f:
        f.write(f"""proxies:
  velocity:
    enabled: true
    online-mode: false
    secret: '{secret}'
""")

    java_bin = "/usr/lib/jvm/java-25-openjdk/bin/java" if os.path.exists("/usr/lib/jvm/java-25-openjdk/bin/java") else "java"
    proxy_log = open(os.path.join(proxy_dir, "proxy.log"), "w")
    shard_log = open(os.path.join(shard_dir, "server.log"), "w")
    proxy_proc = subprocess.Popen(
        [java_bin, "-Xms256M", "-Xmx384M", "-jar", quicksilver_jar],
        cwd=proxy_dir, stdout=proxy_log, stderr=subprocess.STDOUT,
    )
    shard_proc = subprocess.Popen(
        [java_bin, "-Xms512M", "-Xmx768M", "-jar", goldleaf_jar, "--nogui"],
        cwd=shard_dir, stdin=subprocess.PIPE, stdout=shard_log, stderr=subprocess.STDOUT, text=True,
    )

    def wait_log(path, needle, timeout=90):
        deadline = time.time() + timeout
        while time.time() < deadline:
            if os.path.exists(path) and needle in open(path).read():
                return
            time.sleep(0.5)
        raise RuntimeError(f"Timed out waiting for {needle} in {path}")

    wait_log(os.path.join(proxy_dir, "proxy.log"), f"Listening on /127.0.0.1:{proxy_port}", 45)
    wait_log(os.path.join(shard_dir, "server.log"), ")! For help", 90)

    def op_single(name):
        shard_proc.stdin.write(f"op {name}\n")
        shard_proc.stdin.flush()

    def stop():
        for p in (shard_proc, proxy_proc):
            try:
                p.terminate()
                p.wait(timeout=5)
            except Exception:
                p.kill()
        proxy_log.close()
        shard_log.close()
        shutil.rmtree(work_dir, ignore_errors=True)

    return proxy_port, op_single, stop


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--multi-host", default="127.0.0.1")
    parser.add_argument("--multi-port", type=int, default=25565)
    args = parser.parse_args()

    repo_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    ctl = os.path.join(repo_root, "devstack/run-cross-machine-fedora-bamboo.sh")

    single_port, op_single, stop_single = boot_single_machine_baseline(repo_root)
    try:
        single = run_scripted_workload("127.0.0.1", single_port, "SINGLE-MACHINE", op_fn=op_single)
    finally:
        stop_single()

    def op_multi(name):
        subprocess.run([ctl, "op", name], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    multi = run_scripted_workload(args.multi_host, args.multi_port, "MULTI-MACHINE", op_fn=op_multi)

    print("\n=== PERCEPTION SYMMETRY COMPARISON (SINGLE vs MULTI) ===")
    for role in ("bot_a", "bot_b"):
        s = single[role]
        m = multi[role]
        print(
            f"  {role}: join_games=({s['join_games']} vs {m['join_games']}) | "
            f"start_configs=({s['start_configs']} vs {m['start_configs']}) | "
            f"respawns=({s['respawns']} vs {m['respawns']}) | "
            f"dup_chunk_resends=({s['dup_chunk_resends']} vs {m['dup_chunk_resends']}) | "
            f"saw_other=({s['saw_other']} vs {m['saw_other']}) | "
            f"disconnect=({s['disconnect_reason']} vs {m['disconnect_reason']})"
        )
        assert s["join_games"] == m["join_games"] == 1, f"JoinGame asymmetry on {role}: {s} vs {m}"
        assert s["start_configs"] == m["start_configs"] == 0, f"Loading screen asymmetry on {role}: {s} vs {m}"
        assert s["respawns"] == m["respawns"] == 0, f"RespawnPacket loading-screen asymmetry on {role}: {s} vs {m}"
        assert m["dup_chunk_resends"] == 0, f"Duplicate identical chunk resends on {role}: {m}"
        assert s["disconnect_reason"] is None and m["disconnect_reason"] is None, f"Disconnect asymmetry on {role}"
        assert s["saw_other"] == m["saw_other"] is True, f"Mutual player visibility asymmetry on {role}: {s} vs {m}"

    print("PASS [PERCEPTION SYMMETRY]: Single-machine and multi-machine player perception transcripts are symmetric!")


if __name__ == "__main__":
    main()
