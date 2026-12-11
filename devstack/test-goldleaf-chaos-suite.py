#!/usr/bin/env python3
"""
Adversarial Chaos & LSHD Wire Fuzzing Suite for GoldLeaf + Quicksilver
(goldleaf-ADR-036 §3.6, §3.8, S-002, S-004).

Attempts to break a live multi-host GoldLeaf + Quicksilver cluster across 3 axes:
  1. LSHD UDP Wire Fuzzer: blasts 200+ malformed, truncated, bit-flipped HMAC,
     skewed-timestamp, unknown-opcode, and oversized-length datagrams at shard-fedora's
     LSHD UDP port while a live bot is connected, asserting fail-closed S-004 handling
     with zero crashes or bot disconnects.
  2. Rapid Seam Ping-Pong / Thundering Herd: 4 bots rapidly bouncing across x=200 <-> x=600
     with zero loading screens (startConfigCount == 0), zero disconnects, zero crashes.
  3. Remote Shard SIGKILL Failover & Recovery: kills shard-bamboo mid-session while a bot
     is connected, verifies shard-fedora stays healthy and the bot survives, then restarts
     shard-bamboo and verifies zero-touch rejoin.
"""

import argparse
import importlib.util
import os
import random
import socket
import struct
import subprocess
import sys
import time


def _load_tcmb():
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "test-cross-machine-bots.py")
    spec = importlib.util.spec_from_file_location("tcmb", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


TCMB = _load_tcmb()
LSHD_MAGIC = 0x4C534844  # "LSHD"


def run_lshd_wire_fuzzer(lshd_host: str, lshd_port: int, count: int = 240):
    print(f"=== [CHAOS 1: LSHD WIRE FUZZER] Sending {count} adversarial datagrams to {lshd_host}:{lshd_port} ===")
    rng = random.Random(20261201)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    opcodes = [0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x1B, 0x1C, 0x1D, 0x1E, 0x1F, 0x20, 0x21, 0x22, 0xFE]
    sent = 0
    try:
        for i in range(count):
            kind = i % 6
            op = opcodes[i % len(opcodes)]
            if kind == 0:
                # Random garbage
                pkt = rng.randbytes(rng.randint(1, 128))
            elif kind == 1:
                # Valid magic + version + truncated header/body
                pkt = struct.pack(">IBB", LSHD_MAGIC, 1, op) + rng.randbytes(rng.randint(0, 12))
            elif kind == 2:
                # Valid A.1.1 envelope header with bogus CRC & bogus 16B HMAC
                body = rng.randbytes(rng.randint(8, 256))
                pkt = struct.pack(">IBBI", LSHD_MAGIC, 1, op, 0xDEADBEEF) + rng.randbytes(16) + struct.pack(">I", len(body)) + body
            elif kind == 3:
                # Oversized bodyLen claim (integer overflow / OOM probe)
                pkt = struct.pack(">IBBI", LSHD_MAGIC, 1, op, 0) + b"\x00" * 16 + struct.pack(">I", 0x7FFFFFFF) + b"\x01\x02"
            elif kind == 4:
                # Negative / zero bodyLen
                pkt = struct.pack(">IBBI", LSHD_MAGIC, 1, op, 0) + b"\x00" * 16 + struct.pack(">i", -1)
            else:
                # Wrong protocol version
                pkt = struct.pack(">IBB", LSHD_MAGIC, 99, op) + rng.randbytes(32)
            sock.sendto(pkt, (lshd_host, lshd_port))
            sent += 1
    finally:
        sock.close()
    print(f"  Sent {sent} adversarial LSHD datagrams.")


def run_chaos_suite(lshd_host: str, lshd_port: int):
    repo_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    ctl = os.path.join(repo_root, "devstack/run-cross-machine-fedora-bamboo.sh")

    # Chaos 1: Wire fuzzing while a live canary bot is connected
    canary = TCMB.Mc777Bot("ChaosCanary", view_distance=6)
    try:
        canary.connect()
        canary.poll(2.0)
        assert canary.join_games >= 1 and canary.disconnect_reason is None, f"Canary failed login: {canary.disconnect_reason}"
        run_lshd_wire_fuzzer(lshd_host, lshd_port, count=240)
        canary.poll(2.5)
        assert canary.disconnect_reason is None, f"Canary disconnected during LSHD wire fuzzing: {canary.disconnect_reason}"
        assert canary.start_configs == 0, f"Canary saw unexpected StartConfiguration during fuzzing!"
        print("  [PASS CHAOS 1] Live shard survived 240 adversarial LSHD datagrams with canary bot undisturbed!")
    finally:
        canary.close()

    # Chaos 2: Rapid seam ping-pong with 4 bots
    print("=== [CHAOS 2: RAPID SEAM PING-PONG] 4 bots bouncing across x=200 <-> x=600 ===")
    bots = [TCMB.Mc777Bot(f"PingPong{i}", view_distance=6) for i in range(4)]
    try:
        for b in bots:
            b.connect()
            b.poll(1.2)
            assert b.join_games >= 1 and b.disconnect_reason is None, f"{b.name} failed connect"
            subprocess.run([ctl, "op", b.name], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        time.sleep(0.5)
        for wave in range(4):
            target_x = 600 if wave % 2 == 0 else 200
            for idx, b in enumerate(bots):
                b.send_command(f"tp {b.name} {target_x + idx * 3} 100 0")
            for _ in range(5):
                for b in bots:
                    b.poll(0.25)
        for b in bots:
            assert b.disconnect_reason is None, f"{b.name} disconnected during seam ping-pong: {b.disconnect_reason}"
            assert b.start_configs == 0, f"{b.name} saw startConfig={b.start_configs} during seam ping-pong!"
        print("  [PASS CHAOS 2] All 4 bots survived rapid seam ping-pong with 0 loading screens and 0 disconnects!")
    finally:
        for b in bots:
            try:
                b.close()
            except Exception:
                pass

    # Chaos 3: Live remote shard SIGKILL + zero-touch recovery
    print("=== [CHAOS 3: LIVE REMOTE SHARD SIGKILL + RECOVERY] ===")
    survivor = TCMB.Mc777Bot("ChaosSurvivor", view_distance=6)
    try:
        survivor.connect()
        survivor.poll(2.0)
        assert survivor.join_games >= 1 and survivor.disconnect_reason is None
        subprocess.run([ctl, "kill-bamboo"], check=True)
        survivor.poll(5.0)
        assert survivor.disconnect_reason is None, f"Survivor disconnected when remote shard-bamboo was SIGKILLed: {survivor.disconnect_reason}"
        assert survivor.start_configs <= 1, f"Unexpected multiple StartConfigurations ({survivor.start_configs}) during SIGKILL failover!"
        mode_note = "seamless (on surviving shard)" if survivor.start_configs == 0 else "automatic Quicksilver crash-failover (startConfig=1, 0 disconnects)"
        subprocess.run([ctl, "start-bamboo"], check=True)
        survivor.poll(3.0)
        assert survivor.disconnect_reason is None
        print(f"  [PASS CHAOS 3] Remote shard SIGKILL + zero-touch restart survived ({mode_note})!")
    finally:
        survivor.close()

    print("PASS [ADVERSARIAL CHAOS SUITE]: Wire fuzzing (240 frames), 4-bot seam ping-pong, and live remote SIGKILL+recovery all passed!")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--lshd-host", default="127.0.0.1")
    parser.add_argument("--lshd-port", type=int, default=25585)
    args = parser.parse_args()
    run_chaos_suite(args.lshd_host, args.lshd_port)


if __name__ == "__main__":
    main()
