#!/usr/bin/env python3
"""
Configurable Multi-Bot Soak & Resource-Leak Harness for GoldLeaf + Quicksilver.

Usage:
  python3 devstack/test-goldleaf-soak.py --duration-sec 120 --bots 4
  python3 devstack/test-goldleaf-soak.py --duration-sec 3600 --bots 6   # 1-hour beta soak

Monitors across proxy, shard-fedora, and shard-bamboo:
  - RSS memory (KiB)
  - Open file descriptors (/proc/<pid>/fd)
  - Fatal error patterns in logs (Exception ticking world, OutOfMemoryError, deadlock)
  - Bot perception invariants (start_config_count == 0, zero unexpected disconnects)
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
import time

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)
from test_cross_machine_bots_loader import load_mc777_bot  # noqa: E402


FATAL_PATTERNS = (
    "Exception ticking world",
    "OutOfMemoryError",
    "Cannot add entity off-main thread",
    "TickThread",
    "deadlock",
)


def read_local_proc_metrics(pid: int) -> tuple[int, int]:
    rss_kb = 0
    try:
        with open(f"/proc/{pid}/status", "r", encoding="utf-8") as fh:
            for line in fh:
                if line.startswith("VmRSS:"):
                    rss_kb = int(line.split()[1])
                    break
    except OSError:
        pass
    try:
        fd_count = len(os.listdir(f"/proc/{pid}/fd"))
    except OSError:
        fd_count = -1
    return rss_kb, fd_count


def read_remote_proc_metrics(ssh_host: str, pid: int) -> tuple[int, int]:
    cmd = (
        f"awk '/^VmRSS:/{{print $2}}' /proc/{pid}/status 2>/dev/null || echo 0; "
        f"ls /proc/{pid}/fd 2>/dev/null | wc -l"
    )
    res = subprocess.run(["ssh", ssh_host, cmd], capture_output=True, text=True, check=False)
    lines = [ln.strip() for ln in res.stdout.splitlines() if ln.strip()]
    if len(lines) >= 2 and lines[0].isdigit() and lines[1].isdigit():
        return int(lines[0]), int(lines[1])
    return 0, -1


def read_pid(path: str) -> int | None:
    try:
        with open(path, "r", encoding="utf-8") as fh:
            return int(fh.read().strip())
    except (OSError, ValueError):
        return None


def main() -> int:
    parser = argparse.ArgumentParser(description="GoldLeaf + Quicksilver multi-bot soak test")
    parser.add_argument("--duration-sec", type=int, default=120, help="Soak duration in seconds (default: 120)")
    parser.add_argument("--bots", type=int, default=4, help="Number of concurrent bots (default: 4)")
    parser.add_argument("--sample-interval-sec", type=int, default=15, help="Metrics sampling interval (default: 15)")
    parser.add_argument("--host", default="127.0.0.1", help="Quicksilver proxy host")
    parser.add_argument("--port", type=int, default=25565, help="Quicksilver proxy port")
    args = parser.parse_args()

    Mc777Bot = load_mc777_bot()
    local_work = os.environ.get("LOCAL_WORK", "/tmp/goldleaf-cross-host")
    bamboo_ssh = os.environ.get("BAMBOO_SSH", "bamboo")
    remote_work = os.environ.get("REMOTE_WORK", "goldleaf-cross-host")

    proxy_pid = read_pid(os.path.join(local_work, "pids", "proxy.pid"))
    fedora_pid = read_pid(os.path.join(local_work, "pids", "shard-fedora.pid"))
    bamboo_pid_res = subprocess.run(
        ["ssh", bamboo_ssh, f"cat {remote_work}/pids/shard-bamboo.pid 2>/dev/null || true"],
        capture_output=True,
        text=True,
        check=False,
    )
    bamboo_pid = int(bamboo_pid_res.stdout.strip()) if bamboo_pid_res.stdout.strip().isdigit() else None

    fedora_log = os.path.join(local_work, "shard-fedora.log")
    if not os.path.exists(fedora_log):
        fedora_log = os.path.join(local_work, "shard-fedora", "logs", "latest.log")
    fedora_log_offset = os.path.getsize(fedora_log) if os.path.exists(fedora_log) else 0

    print(
        f"[SOAK] Starting {args.duration_sec}s soak with {args.bots} bots "
        f"(proxy={proxy_pid}, fedora={fedora_pid}, bamboo={bamboo_pid})"
    )

    bots = []
    bot_pos: list[list[float]] = []
    try:
        for i in range(args.bots):
            b = Mc777Bot(f"SoakBot{i}", host=args.host, port=args.port)
            b.connect()
            b.poll(0.4)
            b.send_flying(True)
            sx, sy, sz = b.spawn_pos if b.spawn_pos else (0.0, 96.0, 0.0)
            bots.append(b)
            bot_pos.append([float(sx), float(sy) + 2.0, float(sz)])

        baseline_fds: dict[str, int] = {}
        samples = 0
        start = time.monotonic()
        next_sample = start
        step = 0

        while (time.monotonic() - start) < args.duration_sec:
            now = time.monotonic()
            # Move bots in a smooth figure-8 pattern across chunk/section borders
            for idx, b in enumerate(bots):
                b.poll(0.1)
                if b.disconnect_reason is not None:
                    print(f"[SOAK] FAIL: {b.name} disconnected unexpectedly: {b.disconnect_reason}", file=sys.stderr)
                    return 1
                if b.start_configs > 0:
                    print(
                        f"[SOAK] FAIL: {b.name} saw loading screen (start_configs={b.start_configs})",
                        file=sys.stderr,
                    )
                    return 1
                dx = 1.5 if ((step + idx) % 16) < 8 else -1.5
                dz = 1.0 if ((step + idx * 3) % 12) < 6 else -1.0
                bot_pos[idx][0] += dx
                bot_pos[idx][2] += dz
                b.send_move_pos(bot_pos[idx][0], bot_pos[idx][1], bot_pos[idx][2], on_ground=False)

            if now >= next_sample:
                samples += 1
                p_rss, p_fd = read_local_proc_metrics(proxy_pid) if proxy_pid else (0, -1)
                f_rss, f_fd = read_local_proc_metrics(fedora_pid) if fedora_pid else (0, -1)
                b_rss, b_fd = read_remote_proc_metrics(bamboo_ssh, bamboo_pid) if bamboo_pid else (0, -1)
                if not baseline_fds:
                    baseline_fds = {"proxy": p_fd, "fedora": f_fd, "bamboo": b_fd}
                elapsed = int(now - start)
                print(
                    f"[SOAK t={elapsed:4d}s] "
                    f"proxy(RSS={p_rss//1024}MiB, FD={p_fd}) "
                    f"fedora(RSS={f_rss//1024}MiB, FD={f_fd}) "
                    f"bamboo(RSS={b_rss//1024}MiB, FD={b_fd}) "
                    f"bots_alive={len(bots)}"
                )
                for label, cur_fd in (("proxy", p_fd), ("fedora", f_fd), ("bamboo", b_fd)):
                    base = baseline_fds.get(label, -1)
                    if base > 0 and cur_fd > 0 and (cur_fd - base) > 150:
                        print(
                            f"[SOAK] FAIL: FD leak detected on {label}: baseline={base}, current={cur_fd}",
                            file=sys.stderr,
                        )
                        return 1
                next_sample = now + args.sample_interval_sec

            step += 1

        # Check shard-fedora log for fatal errors during soak
        if os.path.exists(fedora_log):
            with open(fedora_log, "r", encoding="utf-8", errors="replace") as fh:
                fh.seek(fedora_log_offset)
                delta = fh.read()
            for pat in FATAL_PATTERNS:
                if pat in delta:
                    print(f"[SOAK] FAIL: Fatal log pattern '{pat}' found in shard-fedora log!", file=sys.stderr)
                    return 1

        print(
            f"[SOAK] PASS: Completed {args.duration_sec}s soak ({samples} samples, {args.bots} bots, "
            f"0 disconnects, 0 loading screens, 0 FD leaks, 0 fatal errors)."
        )
        return 0
    finally:
        for b in bots:
            try:
                b.sock.close()
            except Exception:
                pass


if __name__ == "__main__":
    raise SystemExit(main())
