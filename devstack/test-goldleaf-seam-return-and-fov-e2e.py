#!/usr/bin/env python3
"""Live multi-host regression test for GoldLeaf + Quicksilver seam return & sprint FOV continuity.

Reproduces the exact human MC 26.3 flight path that exposed:
  1. Empty void west of X=512 when returning to X=528 on shard-bamboo after X<512 chunks unloaded.
  2. FOV / flight-sprint drop across shard crossings when transient sprinting state was omitted from 0x15.
  3. ReceivingLevelScreen ("Loading terrain...") stalls when the spawn chunk failed to arrive.
"""

from __future__ import annotations

import importlib.util
import os
import subprocess
import sys
import time

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))


def load_bots_module():
    spec = importlib.util.spec_from_file_location(
        "cross_machine_bots", os.path.join(SCRIPT_DIR, "test-cross-machine-bots.py")
    )
    mod = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(mod)
    return mod


def op_bot(name: str):
    subprocess.run(
        [os.path.join(SCRIPT_DIR, "run-cross-machine-fedora-bamboo.sh"), "op", name],
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )


def wait_for_proxy_connect(log_path: str, start_offset: int, needle: str, timeout: float = 10.0) -> bool:
    deadline = time.time() + timeout
    while time.time() < deadline:
        with open(log_path, "r", encoding="utf-8", errors="ignore") as f:
            f.seek(start_offset)
            if needle in f.read():
                return True
        time.sleep(0.15)
    return False


def main() -> int:
    bots = load_bots_module()
    proxy_log = "/tmp/goldleaf-cross-host/proxy/logs/latest.log"
    name = f"SeamFov{int(time.time()) % 10000}"

    bot = bots.Mc777Bot(name, view_distance=8)
    try:
        print(f"[SEAM-FOV] Connecting {name} to localhost:25565 (view_distance=8)...")
        bot.connect(timeout=15.0)
        bot.assert_not_stuck_on_loading_screen(timeout=10.0)
        op_bot(name)
        bot.poll(0.5)

        # Start on shard-fedora at X=450, Y=120, Z=16 in creative flight + sprinting
        bot.send_command(f"gamemode creative {name}")
        bot.poll(0.4)
        bot.send_command(f"tp {name} 450 120 16")
        bot.poll(2.0)
        bot.send_flying(True)
        bot.send_sprint(True)
        bot.poll(0.5)

        # Record baseline counters before flying east
        bot.recording_setbacks = True
        bot.position_setbacks.clear()
        bot.self_attribute_packets.clear()
        bot.self_motion_packets = 0
        overlaps_before = bot.overlapping_chunk_reloads
        radius_before = bot.radius_packets
        simdist_before = bot.simdist_packets
        log_pos = os.path.getsize(proxy_log)

        print(f"[SEAM-FOV] Flying east X=450 -> 750 while sprinting (crossing X=544 onto shard-bamboo)...")
        cur_x = bot.fly_continuously(450.0, 750.0, 120.0, 16.0, step=1.1, tick_delay=0.04)
        bot.poll(2.5)

        assert wait_for_proxy_connect(proxy_log, log_pos, f"{name} -> shard-bamboo has connected", timeout=5.0), (
            f"Expected {name} to hand off to shard-bamboo during X=450->750 flight"
        )
        assert bot.disconnect_reason is None, f"Disconnected during east flight: {bot.disconnect_reason}"
        assert bot.join_games == 1, f"Expected join_games=1, got {bot.join_games}"
        assert bot.start_configs == 0, f"Expected start_configs=0, got {bot.start_configs}"
        assert bot.respawns == 0, f"Expected respawns=0, got {bot.respawns}"
        assert len(bot.position_setbacks) == 0, f"Unexpected position setbacks flying east: {bot.position_setbacks}"

        # Confirm target shard sent UpdateAttributes with minecraft:sprinting preserved (no FOV drop)
        sprint_attrs_east = [has_sprint for (has_sprint, _sz) in bot.self_attribute_packets]
        print(f"[SEAM-FOV] East flight complete (X={cur_x:.1f}): held={len(bot.held_chunks)}, "
              f"self_attr_sprinting={sprint_attrs_east}, overlaps_delta={bot.overlapping_chunk_reloads - overlaps_before}, "
              f"radius_delta={bot.radius_packets - radius_before}, simdist_delta={bot.simdist_packets - simdist_before}")
        assert any(sprint_attrs_east), (
            f"Expected target shard to preserve minecraft:sprinting modifier in UpdateAttributes, got {sprint_attrs_east}"
        )

        # Confirm chunks immediately west of X=512 (cx in 24..31) actually unloaded at X=750
        # so the return flight to X=528 forces shard-bamboo to stream fenced sectionX=0 chunks fresh.
        near_west_of_512_at_750 = [c for c in bot.held_chunks if 24 <= c[0] < 32]
        assert len(near_west_of_512_at_750) == 0, (
            f"Expected all chunks in cx=24..31 to be unloaded at X=750, still held {len(near_west_of_512_at_750)}"
        )

        # Fly back west to X=528 (STILL on shard-bamboo, inside hysteresis zone looking west across X=512)
        print("[SEAM-FOV] Flying west X=750 -> 528 (still on shard-bamboo, reloading fenced X<512 chunks)...")
        bot.fly_continuously(750.0, 528.0, 120.0, 16.0, step=1.1, tick_delay=0.04)
        bot.poll(3.0)

        missing_at_528 = bot.missing_chunks_in_radius()
        missing_west_of_512 = [c for c in missing_at_528 if c[0] < 32]
        held_west_of_512 = [c for c in bot.held_chunks if 24 <= c[0] < 32]
        print(f"[SEAM-FOV] At X=528 (on shard-bamboo): center=({bot.center_x},{bot.center_z}), radius={bot.radius}, "
              f"held_west_of_512={len(held_west_of_512)}, missing_west_of_512={len(missing_west_of_512)}, "
              f"missing_total={len(missing_at_528)}")
        assert len(held_west_of_512) > 0, "Expected shard-bamboo to stream X<512 halo chunks at X=528"
        assert len(missing_west_of_512) == 0, (
            f"Missing fenced X<512 halo chunks while standing on shard-bamboo at X=528: {missing_west_of_512[:10]}"
        )
        assert len(missing_at_528) == 0, f"Missing chunks in radius at X=528: {missing_at_528[:10]}"

        # Continue west past X=480 back onto shard-fedora while sprinting
        log_pos_west = os.path.getsize(proxy_log)
        bot.send_sprint(True)
        bot.poll(0.2)
        bot.self_attribute_packets.clear()
        print("[SEAM-FOV] Flying west X=528 -> 450 (crossing X=480 back onto shard-fedora)...")
        bot.fly_continuously(528.0, 450.0, 120.0, 16.0, step=1.1, tick_delay=0.04)
        deadline_450 = time.time() + 6.0
        while time.time() < deadline_450:
            bot.poll(0.3)
            if not bot.missing_chunks_in_radius():
                break

        assert wait_for_proxy_connect(proxy_log, log_pos_west, f"{name} -> shard-fedora has connected", timeout=5.0), (
            f"Expected {name} to hand off back to shard-fedora during X=528->450 flight"
        )
        missing_at_450 = bot.missing_chunks_in_radius()
        sprint_attrs_west = [has_sprint for (has_sprint, _sz) in bot.self_attribute_packets]
        print(f"[SEAM-FOV] West return complete: held={len(bot.held_chunks)}, missing={len(missing_at_450)}, "
              f"self_attr_sprinting={sprint_attrs_west}, overlaps_total={bot.overlapping_chunk_reloads - overlaps_before}, "
              f"setbacks={len(bot.position_setbacks)}, radius_delta={bot.radius_packets - radius_before}, "
              f"simdist_delta={bot.simdist_packets - simdist_before}")

        assert bot.disconnect_reason is None, f"Disconnected during west flight: {bot.disconnect_reason}"
        assert bot.join_games == 1
        assert bot.start_configs == 0
        assert bot.respawns == 0
        assert len(bot.position_setbacks) == 0, f"Unexpected setbacks returning west: {bot.position_setbacks}"
        assert bot.overlapping_chunk_reloads - overlaps_before == 0, (
            f"Unexpected overlapping chunk reloads: {bot.overlapping_chunk_reloads - overlaps_before}"
        )
        assert bot.radius_packets - radius_before == 0, (
            f"Unexpected redundant SetChunkCacheRadius packets: {bot.radius_packets - radius_before}"
        )
        assert bot.simdist_packets - simdist_before == 0, (
            f"Unexpected redundant SetSimulationDistance packets: {bot.simdist_packets - simdist_before}"
        )
        assert len(missing_at_450) == 0, f"Missing chunks at X=450: {missing_at_450[:10]}"
        assert any(sprint_attrs_west), (
            f"Expected shard-fedora to preserve minecraft:sprinting modifier on return, got {sprint_attrs_west}"
        )
        assert bot.self_motion_packets == 0, (
            f"Expected 0 stale ClientboundSetEntityMotionPacket wipes during seamless flight, got {bot.self_motion_packets}"
        )

        # Part 2: Live Elytra glide across X=512 (halo entry) and X=544 (shard-bamboo) and back west to shard-fedora
        print("[SEAM-FOV] Part 2: Live Elytra glide X=495 -> 565 -> 465 (verifying 0 off-main crashes & 0 loading stalls)...")
        fedora_log = "/tmp/goldleaf-cross-host/shard-fedora/logs/latest.log"
        fedora_log_pos = os.path.getsize(fedora_log)
        bot.recording_setbacks = False
        bot.send_command(f"item replace entity {name} armor.chest with minecraft:elytra")
        bot.poll(0.2)
        bot.send_command(f"gamemode survival {name}")
        bot.poll(0.2)
        bot.send_command(f"tp {name} 495 160 16")
        bot.poll(1.0)
        bot.send_flying(False)
        bot.send_start_fall_flying()
        bot.poll(0.2)
        bot.self_motion_packets = 0
        log_pos_elytra_east = os.path.getsize(proxy_log)
        cur_x = 495.0
        cur_y = 160.0
        while cur_x < 565.0 and bot.disconnect_reason is None:
            cur_x = min(565.0, cur_x + 1.4)
            cur_y -= 0.08
            bot.send_move_pos_rot(cur_x, cur_y, 16.0, -90.0, 0.0, on_ground=False)
            bot.poll(0.05)
        bot.poll(1.5)
        assert bot.disconnect_reason is None, f"Disconnected during Elytra east glide: {bot.disconnect_reason}"
        assert wait_for_proxy_connect(proxy_log, log_pos_elytra_east, f"{name} -> shard-bamboo has connected", timeout=6.0), (
            f"Expected {name} to hand off to shard-bamboo during Elytra glide"
        )
        log_pos_elytra_west = os.path.getsize(proxy_log)
        while cur_x > 465.0 and bot.disconnect_reason is None:
            cur_x = max(465.0, cur_x - 1.4)
            cur_y -= 0.08
            bot.send_move_pos_rot(cur_x, cur_y, 16.0, 90.0, 0.0, on_ground=False)
            bot.poll(0.05)
        bot.poll(1.5)
        assert bot.disconnect_reason is None, f"Disconnected during Elytra west glide: {bot.disconnect_reason}"
        assert wait_for_proxy_connect(proxy_log, log_pos_elytra_west, f"{name} -> shard-fedora has connected", timeout=6.0), (
            f"Expected {name} to hand off back to shard-fedora during Elytra glide"
        )
        assert bot.join_games == 1, f"Expected join_games=1 after Elytra glide, got {bot.join_games}"
        assert bot.start_configs == 0, f"Expected start_configs=0 after Elytra glide, got {bot.start_configs}"
        assert bot.respawns == 0, f"Expected respawns=0 after Elytra glide, got {bot.respawns}"
        assert bot.self_motion_packets == 0, (
            f"Expected 0 stale SetEntityMotion packets during Elytra glide, got {bot.self_motion_packets}"
        )
        # Part 2b: High-speed Elytra boundary-straddle right at X=512 (exercises Entity#move silent halo transfer
        # when pos + (targetX - lastGoodX) crosses X=512 before targetX does; verifies 0 off-main add/move crashes).
        print("[SEAM-FOV] Part 2b: High-speed Elytra X=511.5<->512.5 straddle burst...")
        bot.send_command(f"tp {name} 510.5 160 16")
        bot.poll(0.6)
        bot.send_start_fall_flying()
        bot.poll(0.1)
        for sx in (511.2, 511.8, 511.95, 512.4, 513.8, 512.2, 511.6, 510.9, 511.9, 512.7, 514.5):
            bot.send_move_pos_rot(sx, 159.5, 16.0, -90.0, 0.0, on_ground=False)
            bot.poll(0.02)
        bot.poll(1.5)
        assert bot.disconnect_reason is None, f"Disconnected during Elytra X=512 straddle burst: {bot.disconnect_reason}"
        assert bot.join_games == 1, f"Expected join_games=1 after Elytra straddle burst, got {bot.join_games}"
        assert bot.start_configs == 0, f"Expected start_configs=0 after Elytra straddle burst, got {bot.start_configs}"
        assert bot.respawns == 0, f"Expected respawns=0 after Elytra straddle burst, got {bot.respawns}"
        # Part 2c: Non-player entity (FireworkRocket) + Elytra re-login right at X=510.8 crossing X=512
        # Exercises ServerGamePacketListenerImpl#tickPlayer() post-doTick guard, handleAcceptTeleportPacket guard,
        # and Entity#goldleaf$trySilentHaloTransferOnMove for non-player projectiles/fireworks.
        print("[SEAM-FOV] Part 2c: Firework rocket across X=512 + Elytra re-login at X=510.8...")
        bot.send_command("summon minecraft:firework_rocket 511.2 159 16 {LifeTime:20,Motion:[1.5,0.0,0.0]}")
        bot.poll(0.15)
        bot.send_command(f"tp {name} 510.8 160 16 -90 0")
        bot.poll(0.4)
        bot.send_start_fall_flying()
        bot.send_move_pos_rot(511.3, 159.9, 16.0, -90.0, 0.0, on_ground=False)
        bot.poll(0.05)
        bot.close()
        time.sleep(0.5)
        bot = bots.Mc777Bot(name, view_distance=8)
        bot.connect(timeout=15.0)
        bot.poll(1.5)
        assert bot.disconnect_reason is None, f"Disconnected on Elytra X=510.8 re-login: {bot.disconnect_reason}"
        assert bot.join_games == 1, f"Expected join_games=1 on Elytra re-login, got {bot.join_games}"
        assert bot.respawns == 0, f"Expected respawns=0 on Elytra re-login, got {bot.respawns}"
        bot.assert_not_stuck_on_loading_screen(timeout=10.0)
        with open(fedora_log, "r", encoding="utf-8", errors="ignore") as f:
            f.seek(fedora_log_pos)
            fed_delta = f.read()
        assert "Cannot move entity off-main" not in fed_delta, (
            "shard-fedora threw 'Cannot move entity off-main' during Elytra/firework halo crossing!"
        )
        assert "Cannot add entity off-main thread" not in fed_delta, (
            "shard-fedora threw 'Cannot add entity off-main thread' during Elytra halo straddle/re-login!"
        )
        assert "failed to tick" not in fed_delta, (
            "shard-fedora region failed to tick during Elytra halo straddle/re-login!"
        )
        print("[SEAM-FOV] PASS: 0 missing X<512 halo chunks at X=528, sprint/FOV preserved both ways, 0 motion wipes, 0 Elytra/firework crashes/overlaps/setbacks/respawns.")
        return 0
    finally:
        bot.close()


if __name__ == "__main__":
    sys.exit(main())
