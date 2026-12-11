#!/usr/bin/env python3
"""
Live NAS-less 0x22 PlayerData Inventory & XP Survival E2E Test (goldleaf-ADR-036 §3.7).

Verifies across two physical hosts (fedora + bamboo) with zero shared filesystem:
  1. Bot joins shard-fedora via Quicksilver, receives a diamond_sword and 17 XP levels.
  2. Bot disconnects -> PlayerDataStorage#save replicates playerdata/<uuid>.dat via 0x22 to shard-bamboo.
  3. Confirms ~/goldleaf-cross-host/shard-bamboo/goldleaf-playerdata-replicas/<uuid>.dat exists on bamboo.
  4. Deletes shard-fedora's local world/playerdata/<uuid>.dat* (simulating permanent local disk loss).
  5. Bot reconnects -> shard-fedora fetches the 0x22 backup over UDP from shard-bamboo and hydrates it.
  6. Confirms live server reports exact 17 XP levels and 1 diamond_sword on the reconnected bot.
"""

from __future__ import annotations

import hashlib
import os
import subprocess
import sys
import time
import uuid

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)
from test_cross_machine_bots_loader import load_mc777_bot  # noqa: E402


def offline_uuid(username: str) -> str:
    digest = bytearray(hashlib.md5(f"OfflinePlayer:{username}".encode("utf-8")).digest())
    digest[6] = (digest[6] & 0x0F) | 0x30
    digest[8] = (digest[8] & 0x3F) | 0x80
    return str(uuid.UUID(bytes=bytes(digest)))


def run_cmd(args: list[str], check: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run(args, capture_output=True, text=True, check=check)


def main() -> int:
    Mc777Bot = load_mc777_bot()
    ctl = os.path.join(SCRIPT_DIR, "run-cross-machine-fedora-bamboo.sh")
    local_work = os.environ.get("LOCAL_WORK", "/tmp/goldleaf-cross-host")
    bamboo_ssh = os.environ.get("BAMBOO_SSH", "bamboo")
    remote_work = os.environ.get("REMOTE_WORK", "goldleaf-cross-host")
    fedora_log = os.path.join(local_work, "shard-fedora.log")
    if not os.path.exists(fedora_log):
        fedora_log = os.path.join(local_work, "shard-fedora", "logs", "latest.log")

    bot_name = f"InvSurv{int(time.time()) % 10000}"
    player_uuid = offline_uuid(bot_name)
    print(f"[INV-E2E] Testing NAS-less 0x22 inventory/XP survival for {bot_name} ({player_uuid})")

    # 1. Connect bot and grant items + XP
    bot = Mc777Bot(bot_name, host="127.0.0.1", port=25565)
    bot.connect()
    bot.poll(1.0)

    run_cmd([ctl, "cmd-fedora", f"clear {bot_name}"])
    run_cmd([ctl, "cmd-fedora", f"give {bot_name} minecraft:diamond_sword 1"])
    run_cmd([ctl, "cmd-fedora", f"xp set {bot_name} 17 levels"])
    bot.poll(1.5)

    # 2. Disconnect bot to trigger PlayerDataStorage#save -> 0x22 peer PUT to shard-bamboo
    bot.sock.close()
    print("[INV-E2E] Bot disconnected; waiting for 0x22 peer replica on bamboo...")

    remote_replica = f"{remote_work}/shard-bamboo/goldleaf-playerdata-replicas/{player_uuid}.dat"
    replica_found = False
    for _ in range(25):
        res = run_cmd(["ssh", bamboo_ssh, f"test -s {remote_replica} && wc -c < {remote_replica}"], check=False)
        if res.returncode == 0 and res.stdout.strip().isdigit() and int(res.stdout.strip()) > 0:
            print(f"[INV-E2E] Confirmed 0x22 replica on bamboo: {remote_replica} ({res.stdout.strip()} bytes)")
            replica_found = True
            break
        time.sleep(0.4)

    if not replica_found:
        print(f"[INV-E2E] FAIL: 0x22 peer replica not found on bamboo at {remote_replica}", file=sys.stderr)
        return 1

    # 3. Wipe shard-fedora's local playerdata files (simulating permanent local disk loss)
    pd_dir = os.path.join(local_work, "shard-fedora", "world", "players", "data")
    if not os.path.isdir(pd_dir):
        pd_dir = os.path.join(local_work, "shard-fedora", "world", "playerdata")
    removed = []
    for suffix in (".dat", ".dat_old"):
        p = os.path.join(pd_dir, f"{player_uuid}{suffix}")
        if os.path.exists(p):
            os.remove(p)
            removed.append(p)
    # Also remove any local replica on fedora just in case
    local_rep = os.path.join(local_work, "shard-fedora", "goldleaf-playerdata-replicas", f"{player_uuid}.dat")
    if os.path.exists(local_rep):
        os.remove(local_rep)
    print(f"[INV-E2E] Wiped local playerdata on shard-fedora: {removed}")
    if not removed:
        print(f"[INV-E2E] FAIL: Expected local playerdata file under {pd_dir} before wipe!", file=sys.stderr)
        return 1

    log_offset = os.path.getsize(fedora_log) if os.path.exists(fedora_log) else 0

    # 4. Reconnect bot -> shard-fedora must fetch 0x22 backup from bamboo over UDP
    bot2 = Mc777Bot(bot_name, host="127.0.0.1", port=25565)
    try:
        bot2.connect()
        bot2.poll(1.5)

        run_cmd([ctl, "cmd-fedora", f"xp query {bot_name} levels"])
        run_cmd([ctl, "cmd-fedora", f"clear {bot_name} minecraft:diamond_sword 0"])
        bot2.poll(1.5)
    finally:
        bot2.sock.close()

    with open(fedora_log, "r", encoding="utf-8", errors="replace") as fh:
        fh.seek(log_offset)
        delta_log = fh.read()

    has_xp = f"{bot_name} has 17 experience levels" in delta_log
    has_sword = (
        f"Found 1 matching item(s) on player {bot_name}" in delta_log
        or f"Found 1 matching items on player {bot_name}" in delta_log
    )
    hydrated_local = os.path.isfile(os.path.join(pd_dir, f"{player_uuid}.dat"))

    print(
        f"[INV-E2E] Results: hydrated_local={hydrated_local}, "
        f"has_xp_17={has_xp}, has_diamond_sword={has_sword}"
    )
    if not (hydrated_local and has_xp and has_sword):
        print("[INV-E2E] FAIL: Player inventory/XP did not survive local disk wipe via 0x22!", file=sys.stderr)
        print("--- shard-fedora log delta ---")
        print(delta_log[-2000:])
        return 1

    print("[INV-E2E] PASS: Exact inventory (1x diamond_sword) and XP (17 levels) recovered via 0x22 from bamboo!")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
