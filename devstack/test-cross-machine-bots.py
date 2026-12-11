#!/usr/bin/env python3
"""
End-to-end live MC 26.3 (protocol 777) bot verification suite for the
cross-machine GoldLeaf + Quicksilver cluster (fedora + bamboo).

Tests every claim directly against the running cluster:
  1. Automatic live lease claiming (localLeases >= 1 on both shards, zero manual injection).
  2. Normal world terrain (not flat: spawn Y > 0).
  3. Chunk delivery across fly-away + revisit (0 missing chunks in view circle with dedup on).
  4. Command tab-completion (/goldleaf, /goldleaf shard, /goldleaf shard drain, /bot).
  5. Cross-machine border crossing (X >= 512 -> shard-bamboo, startConfigCount == 0).
  6. Live warm-reboot drain (/goldleaf shard drain -> seamless handoff, startConfigCount == 0).
  7. Live SIGKILL crash failover (kill-bamboo -> Quicksilver redirects player back to shard-fedora).
"""

import math
import re
import socket
import struct
import subprocess
import sys
import time
import uuid
import zlib

CTL = "/home/leaf26/RTP/devstack/run-cross-machine-fedora-bamboo.sh"
PROXY_HOST = "127.0.0.1"
PROXY_PORT = 25565
FEDORA_LOG = "/tmp/goldleaf-cross-host/shard-fedora.log"
PROXY_LOG = "/tmp/goldleaf-cross-host/proxy.log"


def varint(v: int) -> bytes:
    out = bytearray()
    v &= 0xFFFFFFFF
    while True:
        b = v & 0x7F
        v >>= 7
        if v:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def read_varint(buf: bytes, off: int = 0):
    res = 0
    shift = 0
    while True:
        b = buf[off]
        off += 1
        res |= (b & 0x7F) << shift
        if not (b & 0x80):
            return res, off
        shift += 7


def read_mc_str(buf: bytes, off: int = 0):
    n, off = read_varint(buf, off)
    return buf[off : off + n].decode("utf-8", errors="replace"), off + n


def mc_str(st: str) -> bytes:
    b = st.encode("utf-8")
    return varint(len(b)) + b


def recv_exact(s: socket.socket, n: int) -> bytes:
    data = bytearray()
    while len(data) < n:
        chunk = s.recv(n - len(data))
        if not chunk:
            raise EOFError("socket closed")
        data.extend(chunk)
    return bytes(data)


def recv_varint(s: socket.socket) -> int:
    res = 0
    shift = 0
    while True:
        b = recv_exact(s, 1)[0]
        res |= (b & 0x7F) << shift
        if not (b & 0x80):
            return res
        shift += 7


def send_pkt(s: socket.socket, pid: int, payload: bytes, comp_thresh: int = -1):
    raw = varint(pid) + payload
    if comp_thresh >= 0:
        if len(raw) >= comp_thresh:
            z = zlib.compress(raw)
            body = varint(len(raw)) + z
        else:
            body = varint(0) + raw
    else:
        body = raw
    s.sendall(varint(len(body)) + body)


def recv_pkt(s: socket.socket, comp_thresh: int = -1):
    plen = recv_varint(s)
    body = recv_exact(s, plen)
    if comp_thresh >= 0:
        dlen, off = read_varint(body, 0)
        raw = zlib.decompress(body[off:]) if dlen > 0 else body[off:]
    else:
        raw = body
    pid, off = read_varint(raw, 0)
    return pid, raw[off:]


def run_ctl(*args) -> str:
    res = subprocess.run([CTL, *args], capture_output=True, text=True, check=False)
    return (res.stdout or "") + (res.stderr or "")


def read_bamboo_log(lines: int = 80) -> str:
    res = subprocess.run(
        ["ssh", "-o", "BatchMode=yes", "bamboo", f"tail -n {lines} ~/goldleaf-cross-host/shard-bamboo.log"],
        capture_output=True,
        text=True,
        check=False,
    )
    return res.stdout or ""


def read_file_tail(path: str, lines: int = 80) -> str:
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            return "".join(f.readlines()[-lines:])
    except OSError:
        return ""


class Mc777Bot:
    def __init__(self, name: str, view_distance: int = 10, host: str = PROXY_HOST, port: int = PROXY_PORT):
        self.name = name
        self.view_distance = view_distance
        self.host = host
        self.port = port
        self.uuid = uuid.uuid3(uuid.NAMESPACE_DNS, "OfflinePlayer:" + name)
        self.sock = socket.create_connection((self.host, self.port), timeout=10)
        self.sock.settimeout(0.1)
        self.comp = -1
        self.state = "login"
        self.held_chunks = set()
        self.held_chunk_digests = {}
        self.ever_chunks = 0
        self.duplicate_identical_chunk_resends = 0
        self.overlapping_chunk_reloads = 0
        self.forgets = 0
        self.center_x = 0
        self.center_z = 0
        self.radius = 0
        self.radius_packets = 0
        self.simdist_packets = 0
        self.spawn_pos = None
        self.entity_id = None
        self.self_attribute_packets = []
        self.self_motion_packets = 0
        self.join_games = 0
        self.respawns = 0
        self.start_configs = 0
        self.disconnect_reason = None
        self.tab_replies = {}
        self._tab_id = 1
        self.level_chunks_load_starts = 0
        self.awaiting_level_chunks_load_start = False
        self.join_leave_chats = []
        self.system_chats = []
        self.action_bars = []
        self.position_setbacks = []
        self.recording_setbacks = False
        self.add_entity_uuids = set()
        self.play_packets = 0

    def connect(self, timeout: float = 10.0):
        send_pkt(
            self.sock,
            0x00,
            varint(777) + mc_str(self.host) + struct.pack(">H", self.port) + varint(2),
        )
        send_pkt(self.sock, 0x00, mc_str(self.name) + self.uuid.bytes)
        deadline = time.time() + timeout
        while time.time() < deadline and self.join_games == 0 and self.disconnect_reason is None:
            self.poll(0.1)
        if self.disconnect_reason is not None:
            raise AssertionError(f"{self.name} disconnected during connect: {self.disconnect_reason}")
        if self.join_games == 0:
            raise AssertionError(f"{self.name} timed out waiting for JoinGame")

    def request_tab_complete(self, text: str, timeout: float = 3.0) -> list[str]:
        tx_id = self._tab_id
        self._tab_id += 1
        # ServerboundCommandSuggestionPacket = 0x0F (MC 26.3): VarInt id, String command
        send_pkt(self.sock, 0x0F, varint(tx_id) + mc_str(text), self.comp)
        deadline = time.time() + timeout
        while time.time() < deadline:
            self.poll(0.1)
            if tx_id in self.tab_replies:
                return self.tab_replies.pop(tx_id)
        return []

    def send_command(self, cmd: str):
        # ServerboundChatCommandPacket = 0x07 (MC 26.3: line 93 - 86 = 7)
        send_pkt(self.sock, 0x07, mc_str(cmd), self.comp)

    def send_flying(self, flying: bool = True):
        # ServerboundPlayerAbilitiesPacket = 0x28 (MC 26.3): flags byte (bit 1 = isFlying)
        send_pkt(self.sock, 0x28, struct.pack("B", 0x02 if flying else 0x00), self.comp)

    def send_sprint(self, sprinting: bool = True):
        # ServerboundPlayerCommandPacket = 0x2A (MC 26.3): VarInt entityId, VarInt action (1=START_SPRINTING, 2=STOP_SPRINTING), VarInt data
        eid = self.entity_id if self.entity_id is not None else 0
        send_pkt(self.sock, 0x2A, varint(eid) + varint(1 if sprinting else 2) + varint(0), self.comp)

    def send_start_fall_flying(self):
        # ServerboundPlayerCommandPacket = 0x2A (MC 26.3): action 6 = START_FALL_FLYING
        eid = self.entity_id if self.entity_id is not None else 0
        send_pkt(self.sock, 0x2A, varint(eid) + varint(6) + varint(0), self.comp)

    def send_move_pos_rot(self, x: float, y: float, z: float, yaw: float, pitch: float, on_ground: bool = False):
        # ServerboundMovePlayerPacket.PosRot = 0x1F (MC 26.3): double x, y, z, float yRot, xRot, byte flags
        send_pkt(self.sock, 0x1F, struct.pack(">dddffB", x, y, z, yaw, pitch, 0x01 if on_ground else 0x00), self.comp)
        send_pkt(self.sock, 0x0D, b"", self.comp)

    def send_move_pos(self, x: float, y: float, z: float, on_ground: bool = False):
        # ServerboundMovePlayerPacket.Pos = 0x1E (MC 26.3): double x, y, z, byte flags
        send_pkt(self.sock, 0x1E, struct.pack(">dddB", x, y, z, 0x01 if on_ground else 0x00), self.comp)
        # ServerboundClientTickEndPacket = 0x0D (MC 26.3): empty payload, resets receivedPositionThisTick
        send_pkt(self.sock, 0x0D, b"", self.comp)

    def fly_continuously(self, start_x: float, end_x: float, y: float, z: float, step: float = 0.9, tick_delay: float = 0.05):
        self.send_flying(True)
        cur_x = start_x
        direction = 1.0 if end_x >= start_x else -1.0
        while (direction > 0 and cur_x < end_x) or (direction < 0 and cur_x > end_x):
            nxt = cur_x + direction * step
            if (direction > 0 and nxt > end_x) or (direction < 0 and nxt < end_x):
                nxt = end_x
            cur_x = nxt
            self.send_move_pos(cur_x, y, z, on_ground=False)
            self.poll(tick_delay)
            if self.disconnect_reason is not None:
                break
        return cur_x

    def poll(self, duration: float = 0.5):
        end = time.time() + duration
        while time.time() < end:
            try:
                pid, data = recv_pkt(self.sock, self.comp)
            except socket.timeout:
                continue
            except EOFError:
                if self.disconnect_reason is None:
                    self.disconnect_reason = "EOF"
                return

            if self.state == "login":
                if pid == 0x03:
                    self.comp, _ = read_varint(data, 0)
                elif pid == 0x02:
                    send_pkt(self.sock, 0x03, b"", self.comp)
                    self.state = "config"
                elif pid == 0x00:
                    self.disconnect_reason = data[:200].decode("utf-8", errors="replace")
                    return
            elif self.state == "config":
                if pid == 0x03:
                    send_pkt(self.sock, 0x03, b"", self.comp)
                    self.state = "play"
                elif pid == 0x0F:
                    send_pkt(self.sock, 0x07, varint(0), self.comp)
                elif pid == 0x04:
                    send_pkt(self.sock, 0x04, data, self.comp)
                elif pid == 0x02:
                    self.disconnect_reason = data[:200].decode("utf-8", errors="replace")
                    return
            elif self.state == "play":
                self.play_packets += 1
                if pid == 0x01:  # ClientboundAddEntityPacket: VarInt entityId + UUID(16B)
                    try:
                        _, off = read_varint(data, 0)
                        if len(data) >= off + 16:
                            self.add_entity_uuids.add(str(uuid.UUID(bytes=data[off : off + 16])))
                    except Exception:
                        pass
                if pid == 0x2D:  # KeepAlive
                    send_pkt(self.sock, 0x1C, data, self.comp)
                elif pid == 0x0B:  # ChunkBatchFinished -> ServerboundChunkBatchReceivedPacket (0x0B in MC 26.3)
                    send_pkt(self.sock, 0x0B, struct.pack(">f", 20.0), self.comp)
                elif pid == 0x32:  # JoinGame
                    self.join_games += 1
                    if len(data) >= 4:
                        (self.entity_id,) = struct.unpack(">i", data[:4])
                    self.awaiting_level_chunks_load_start = True
                    # Send ClientInformation (0x0E)
                    send_pkt(
                        self.sock,
                        0x0E,
                        mc_str("en_us")
                        + struct.pack("b", self.view_distance)
                        + varint(0)
                        + struct.pack("?B", True, 0x7F)
                        + varint(1)
                        + struct.pack("??", False, True)
                        + varint(0),
                        self.comp,
                    )
                elif pid == 0x49:  # PlayerPosition
                    tpid, off = read_varint(data, 0)
                    if len(data) >= off + 24:
                        pos = struct.unpack(">ddd", data[off : off + 24])
                        self.spawn_pos = pos
                        # PositionMoveRotation: pos(3*double) + delta(3*double) + yRot(float) + xRot(float)
                        y_rot, x_rot = (0.0, 0.0)
                        if len(data) >= off + 56:
                            y_rot, x_rot = struct.unpack(">ff", data[off + 48 : off + 56])
                        # MC 26.3 ServerboundAcceptTeleportationPacket (0x00): id, x, y, z, yRot, xRot
                        send_pkt(
                            self.sock,
                            0x00,
                            varint(tpid) + struct.pack(">dddff", pos[0], pos[1], pos[2], y_rot, x_rot),
                            self.comp,
                        )
                        if self.recording_setbacks:
                            self.position_setbacks.append((tpid, pos[0], pos[1], pos[2]))
                elif pid == 0x54:  # Respawn
                    self.respawns += 1
                    self.awaiting_level_chunks_load_start = True
                    self.held_chunks.clear()
                    self.held_chunk_digests.clear()
                elif pid == 0x78:  # StartConfiguration
                    self.start_configs += 1
                    send_pkt(self.sock, 0x10, b"", self.comp)
                    self.state = "config"
                elif pid == 0x60:  # SetChunkCacheCenter
                    cx, off = read_varint(data, 0)
                    cz, _ = read_varint(data, off)
                    if cx & 0x80000000:
                        cx -= 0x100000000
                    if cz & 0x80000000:
                        cz -= 0x100000000
                    self.center_x, self.center_z = cx, cz
                    # Mirror vanilla MC 26.3 ClientChunkCache circular eviction outside radius + 1
                    if self.radius > 0:
                        keep_dist = self.radius + 1
                        evict = [
                            c for c in self.held_chunks
                            if max(abs(c[0] - cx), abs(c[1] - cz)) > keep_dist
                        ]
                        for c in evict:
                            self.held_chunks.discard(c)
                            self.held_chunk_digests.pop(c, None)
                elif pid == 0x61:  # SetChunkCacheRadius
                    self.radius, _ = read_varint(data, 0)
                    self.radius_packets += 1
                elif pid == 0x71:  # SetSimulationDistance
                    self.simdist_packets += 1
                elif pid == 0x2E and len(data) >= 8:  # LevelChunkWithLight
                    cx, cz = struct.unpack(">ii", data[:8])
                    digest = (len(data), zlib.crc32(data))
                    if (cx, cz) in self.held_chunks:
                        self.overlapping_chunk_reloads += 1
                        if self.held_chunk_digests.get((cx, cz)) == digest:
                            self.duplicate_identical_chunk_resends += 1
                    self.held_chunks.add((cx, cz))
                    self.held_chunk_digests[(cx, cz)] = digest
                    self.ever_chunks += 1
                elif pid == 0x26 and len(data) >= 8:  # ForgetLevelChunk
                    (packed,) = struct.unpack(">q", data[:8])
                    cx = packed & 0xFFFFFFFF
                    if cx >= 0x80000000:
                        cx -= 0x100000000
                    cz = (packed >> 32) & 0xFFFFFFFF
                    if cz >= 0x80000000:
                        cz -= 0x100000000
                    self.held_chunks.discard((cx, cz))
                    self.held_chunk_digests.pop((cx, cz), None)
                    self.forgets += 1
                elif pid == 0x0F:  # ClientboundCommandSuggestionsPacket
                    tx_id, off = read_varint(data, 0)
                    _start, off = read_varint(data, off)
                    _length, off = read_varint(data, off)
                    count, off = read_varint(data, off)
                    matches = []
                    for _ in range(count):
                        txt, off = read_mc_str(data, off)
                        matches.append(txt)
                        has_tooltip = data[off]
                        off += 1
                        if has_tooltip:
                            # Skip remainder if tooltip present (GoldLeaf doesn't emit tooltips)
                            break
                    self.tab_replies[tx_id] = matches
                elif pid == 0x27 and len(data) >= 1:  # GameEvent
                    if data[0] == 13:  # LEVEL_CHUNKS_LOAD_START
                        self.level_chunks_load_starts += 1
                        self.awaiting_level_chunks_load_start = False
                elif pid == 0x59:  # SetActionBarText
                    self.action_bars.append(data.decode("utf-8", errors="ignore"))
                elif pid == 0x7C:  # SystemChat
                    text = data.decode("utf-8", errors="ignore")
                    self.system_chats.append(text)
                    if "Shard '" in text:
                        self.action_bars.append(text)
                    if (
                        "joined the game" in text
                        or "left the game" in text
                        or "multiplayer.player.joined" in text
                        or "multiplayer.player.left" in text
                    ):
                        self.join_leave_chats.append(text)
                elif pid == 0x67 and len(data) >= 2:  # ClientboundSetEntityMotionPacket
                    eid, _ = read_varint(data, 0)
                    if self.entity_id is not None and eid == self.entity_id:
                        self.self_motion_packets += 1
                elif pid == 0x86 and len(data) >= 2:  # ClientboundUpdateAttributesPacket
                    eid, _ = read_varint(data, 0)
                    if self.entity_id is not None and eid == self.entity_id:
                        self.self_attribute_packets.append((b"sprinting" in data, len(data)))
                elif pid == 0x20:  # Disconnect
                    self.disconnect_reason = data[:250].decode("utf-8", errors="replace")
                    return

    def assert_not_stuck_on_loading_screen(self, timeout: float = 5.0):
        deadline = time.time() + timeout
        while time.time() < deadline:
            spawn_loaded = True
            if self.spawn_pos is not None:
                scx = int(math.floor(self.spawn_pos[0])) >> 4
                scz = int(math.floor(self.spawn_pos[2])) >> 4
                spawn_loaded = (scx, scz) in self.held_chunks
            if not self.awaiting_level_chunks_load_start and spawn_loaded:
                return
            self.poll(0.1)
            if self.disconnect_reason is not None:
                raise AssertionError(
                    f"{self.name} disconnected while waiting for LEVEL_CHUNKS_LOAD_START: {self.disconnect_reason}"
                )
        spawn_chunk = (
            (int(math.floor(self.spawn_pos[0])) >> 4, int(math.floor(self.spawn_pos[2])) >> 4)
            if self.spawn_pos is not None
            else None
        )
        raise AssertionError(
            f"{self.name} stuck on ReceivingLevelScreen (Loading terrain...): "
            f"awaiting_load_start={self.awaiting_level_chunks_load_start}, "
            f"spawn_chunk={spawn_chunk}, spawn_loaded={spawn_chunk in self.held_chunks if spawn_chunk else None}, "
            f"join_games={self.join_games}, respawns={self.respawns}, "
            f"level_chunks_load_starts={self.level_chunks_load_starts}, held_chunks={len(self.held_chunks)}"
        )

    def missing_chunks_in_radius(self) -> list[tuple[int, int]]:
        r = self.radius
        missing = []
        for dx in range(-r, r + 1):
            for dz in range(-r, r + 1):
                if dx * dx + dz * dz <= r * r:
                    if (self.center_x + dx, self.center_z + dz) not in self.held_chunks:
                        missing.append((self.center_x + dx, self.center_z + dz))
        return missing

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


def main():
    print("=== [TEST 1] Automatic Live Leases (zero manual injection) ===")
    run_ctl("cmd-fedora", "goldleaf shard status")
    run_ctl("cmd-bamboo", "goldleaf shard status")
    time.sleep(1.5)
    f_log = read_file_tail(FEDORA_LOG, 30)
    b_log = read_bamboo_log(30)
    m_f = re.findall(r"GoldLeaf Shard 'shard-fedora' \| draining=false \| localLeases=(\d+)", f_log)
    m_b = re.findall(r"GoldLeaf Shard 'shard-bamboo' \| draining=false \| localLeases=(\d+)", b_log)
    assert m_f and int(m_f[-1]) >= 1, f"Expected shard-fedora localLeases >= 1, got: {f_log[-400:]}"
    assert m_b and int(m_b[-1]) >= 1, f"Expected shard-bamboo localLeases >= 1, got: {b_log[-400:]}"
    print(f"PASS [TEST 1]: shard-fedora localLeases={m_f[-1]}, shard-bamboo localLeases={m_b[-1]}")

    print("\n=== [TEST 2] Normal World + Fly-Away & Revisit Chunk Delivery (dedup ON) ===")
    bot1 = Mc777Bot("VerifyBot1", view_distance=10)
    try:
        bot1.connect()
        bot1.poll(2.5)
        assert bot1.spawn_pos is not None, "Never received initial PlayerPosition"
        print(f"  Spawn pos: {bot1.spawn_pos}, radius={bot1.radius}, held={len(bot1.held_chunks)}")
        assert bot1.spawn_pos[1] > 0.0, f"World looks flat! Spawn Y={bot1.spawn_pos[1]} <= 0"
        assert bot1.radius >= 8, f"Expected view radius >= 8, got {bot1.radius}"

        # Fly away 300 blocks so spawn chunks unload, then fly back and check for chunk holes
        for tx, ty, tz in [(-300, 120, 0), (0, 120, 0), (-128, 120, -48)]:
            run_ctl("cmd-fedora", f"tp VerifyBot1 {tx} {ty} {tz}")
            bot1.poll(3.5)
        # Allow up to 10s for fresh normal-world chunk generation to finish at destination
        wait_deadline = time.time() + 10.0
        missing = bot1.missing_chunks_in_radius()
        while missing and time.time() < wait_deadline:
            bot1.poll(0.5)
            missing = bot1.missing_chunks_in_radius()
        print(
            f"  After fly-away+revisit: center=({bot1.center_x},{bot1.center_z}) "
            f"radius={bot1.radius} held={len(bot1.held_chunks)} forgets={bot1.forgets} missing={len(missing)}"
        )
        assert bot1.forgets > 50, f"Expected >50 chunk unloads during fly-away, got {bot1.forgets}"
        assert len(missing) == 0, f"Chunk holes detected on revisit! missing={missing[:15]}"
        print("PASS [TEST 2]: Normal terrain (Y > 0) and 0 missing chunks after fly-away + revisit!")

        print("\n=== [TEST 3] Command Tab-Completion (/goldleaf, /goldleaf shard, /bot) ===")
        run_ctl("op", "VerifyBot1")
        bot1.poll(1.0)
        gl_root = bot1.request_tab_complete("/goldleaf ")
        gl_shard = bot1.request_tab_complete("/goldleaf shard ")
        gl_drain = bot1.request_tab_complete("/goldleaf shard drain ")
        bot_root = bot1.request_tab_complete("/bot ")
        print(f"  /goldleaf -> {gl_root}")
        print(f"  /goldleaf shard -> {gl_shard}")
        print(f"  /goldleaf shard drain -> {gl_drain}")
        print(f"  /bot -> {bot_root}")
        assert {"hud", "status", "tp", "shard"}.issubset(set(gl_root)), f"Missing /goldleaf completions: {gl_root}"
        assert {"drain", "status"}.issubset(set(gl_shard)), f"Missing /goldleaf shard completions: {gl_shard}"
        assert "shard-bamboo" in gl_drain, f"Missing live peer 'shard-bamboo' in drain completions: {gl_drain}"
        assert {"spawn", "despawn", "list"}.issubset(set(bot_root)), f"Missing /bot completions: {bot_root}"
        print("PASS [TEST 3]: All /goldleaf and /bot commands tab-complete cleanly!")

        print("\n=== [TEST 4] Continuous Tick-by-Tick Flight Across Fenced Seam (X=400 -> 446 -> 512 -> 580) ===")
        bot1.send_command("goldleaf hud")
        hud_deadline = time.time() + 5.0
        while time.time() < hud_deadline and not any("Shard 'shard-fedora'" in s for s in bot1.action_bars):
            bot1.poll(0.3)
        assert any("Shard 'shard-fedora'" in s for s in bot1.action_bars), (
            f"Expected /goldleaf hud action bar on shard-fedora before crossing, got: {bot1.action_bars}"
        )
        # Position bot at X=400, Y=140, Z=16 well inside shard-fedora, wait for chunks to load
        run_ctl("cmd-fedora", "tp VerifyBot1 400 140 16")
        bot1.poll(3.0)
        wait_400 = time.time() + 8.0
        while bot1.missing_chunks_in_radius() and time.time() < wait_400:
            bot1.poll(0.4)
        bot1.level_chunks_load_starts = 0
        bot1.join_leave_chats.clear()
        bot1.action_bars.clear()
        bot1.position_setbacks.clear()
        bot1.recording_setbacks = True

        # Fly continuously tick-by-tick using real ServerboundMovePlayerPacket.Pos (0x1E) packets!
        # No /tp allowed across X=446, X=512 (seam), or X=544 (hysteresis)!
        cur_x = 400.0
        backward_setbacks = []
        crossed = False
        synced_handoff_pos = False
        bot1.send_flying(True)
        while cur_x < 580.0:
            prev_setback_count = len(bot1.position_setbacks)
            cur_x = min(580.0, cur_x + 0.9)
            bot1.send_move_pos(cur_x, 140.0, 16.0, on_ground=False)
            bot1.poll(0.05)
            if bot1.disconnect_reason is not None:
                break
            if len(bot1.position_setbacks) > prev_setback_count:
                for sb in bot1.position_setbacks[prev_setback_count:]:
                    tpid, sx, sy, sz = sb
                    # Initial spawn position on shard-bamboo after seamless 0x14 handoff resets tpid to 1..2 at X >= 543
                    if tpid <= 2 and sx >= 543.0:
                        if not synced_handoff_pos:
                            cur_x = sx
                            synced_handoff_pos = True
                        continue
                    # Any other PlayerPosition pushing the player backward is a rubber-band/wall setback
                    if sx < cur_x - 1.5:
                        backward_setbacks.append((cur_x, sb))
            if not crossed and "VerifyBot1 -> shard-bamboo has connected" in read_file_tail(PROXY_LOG, 30):
                crossed = True
        bot1.recording_setbacks = False
        if not crossed:
            deadline = time.time() + 8.0
            while time.time() < deadline:
                bot1.poll(0.4)
                if "VerifyBot1 -> shard-bamboo has connected" in read_file_tail(PROXY_LOG, 30):
                    crossed = True
                    break
        print(
            f"  Continuous flight X=400->580: crossed={crossed} totalPosPackets={len(bot1.position_setbacks)} "
            f"backwardSetbacks={len(backward_setbacks)}"
        )
        assert len(backward_setbacks) == 0, (
            f"Rubber-band / invisible wall setback detected during continuous flight across X=400->580! "
            f"backward_setbacks={backward_setbacks[:10]}"
        )
        assert crossed, f"VerifyBot1 did not cross onto shard-bamboo during continuous flight! proxy.log:\n{read_file_tail(PROXY_LOG, 25)}"
        assert bot1.start_configs == 0, f"Expected seamless border crossing (startConfigCount==0), got {bot1.start_configs}"
        assert bot1.respawns == 0, f"Expected 0 RespawnPacket loading screens on same-dimension border crossing, got {bot1.respawns}"
        assert bot1.level_chunks_load_starts == 0, (
            f"Expected 0 LEVEL_CHUNKS_LOAD_START loading-screen packets on border crossing, got {bot1.level_chunks_load_starts}"
        )
        assert bot1.duplicate_identical_chunk_resends == 0, (
            f"Expected 0 identical overlap chunk resends across seam, got {bot1.duplicate_identical_chunk_resends} "
            f"(overlapping_reloads={bot1.overlapping_chunk_reloads})"
        )
        assert len(bot1.join_leave_chats) == 0, (
            f"Expected 0 join/leave chat messages on border crossing, got {bot1.join_leave_chats}"
        )
        assert bot1.disconnect_reason is None, f"Unexpected disconnect on border crossing: {bot1.disconnect_reason}"
        hud_b_deadline = time.time() + 5.0
        while time.time() < hud_b_deadline and not any("Shard 'shard-bamboo'" in s for s in bot1.action_bars):
            bot1.poll(0.3)
        assert any("Shard 'shard-bamboo'" in s for s in bot1.action_bars), (
            f"Expected /goldleaf hud to persist automatically on shard-bamboo! action_bars={bot1.action_bars}"
        )
        wait_b = time.time() + 10.0
        missing_b = bot1.missing_chunks_in_radius()
        while missing_b and time.time() < wait_b:
            bot1.poll(0.5)
            missing_b = bot1.missing_chunks_in_radius()
        print(
            f"  On shard-bamboo: startConfigCount={bot1.start_configs} respawns={bot1.respawns} "
            f"loadStartPkts={bot1.level_chunks_load_starts} dupChunkResends={bot1.duplicate_identical_chunk_resends} "
            f"overlapReloads={bot1.overlapping_chunk_reloads} joinLeaveChats={len(bot1.join_leave_chats)} hudPersisted=True "
            f"center=({bot1.center_x},{bot1.center_z}) held={len(bot1.held_chunks)} missing={len(missing_b)}"
        )
        assert len(missing_b) == 0, f"Missing chunks on shard-bamboo after crossing: {missing_b[:15]}"
        print("PASS [TEST 4]: Seamless cross-machine X >= 512 crossing onto bamboo (0 load-screen pkts, 0 join/leave chat, HUD persisted, 0 missing chunks)!")

        print("\n=== [TEST 4b] Cross-Seam Flowing Water Safety (X=511->512 & Z=-513->-512) ===")
        run_ctl("cmd-fedora", "forceload add 511 16")
        run_ctl("cmd-fedora", "forceload add 546 -513")
        bot1.poll(1.0)
        run_ctl("cmd-fedora", "setblock 511 120 16 minecraft:air")
        run_ctl("cmd-fedora", "setblock 546 120 -513 minecraft:air")
        bot1.poll(0.3)
        run_ctl("cmd-fedora", "setblock 511 120 16 minecraft:water")
        run_ctl("cmd-fedora", "setblock 546 120 -513 minecraft:water")
        bot1.poll(3.0)
        run_ctl("cmd-fedora", "forceload remove 511 16")
        run_ctl("cmd-fedora", "forceload remove 546 -513")
        f_tail_fluid = read_file_tail(FEDORA_LOG, 80)
        assert "Updating block asynchronously" not in f_tail_fluid, (
            f"shard-fedora hit cross-seam setBlock crash during fluid test!\n{f_tail_fluid[-600:]}"
        )
        assert "failed to tick" not in f_tail_fluid, (
            f"shard-fedora region failed to tick during fluid test!\n{f_tail_fluid[-600:]}"
        )
        assert bot1.disconnect_reason is None, f"Bot disconnected during seam fluid test: {bot1.disconnect_reason}"
        print("PASS [TEST 4b]: Flowing water across X=511->512 and Z=-513->-512 seams caused 0 TickThread crashes!")
    finally:
        bot1.close()

    print("\n=== [TEST 5] Live Warm Reboot Drain (/goldleaf shard drain shard-bamboo) ===")
    bot2 = Mc777Bot("VerifyBot2", view_distance=8)
    try:
        bot2.connect()
        bot2.poll(2.0)
        run_ctl("op", "VerifyBot2")
        bot2.poll(0.5)
        bot2.send_command("goldleaf hud")
        hud2_deadline = time.time() + 5.0
        while time.time() < hud2_deadline and not any("Shard 'shard-fedora'" in s for s in bot2.action_bars):
            bot2.poll(0.3)
        assert any("Shard 'shard-fedora'" in s for s in bot2.action_bars), (
            f"Expected /goldleaf hud on shard-fedora before drain, got: {bot2.action_bars}"
        )
        bot2.level_chunks_load_starts = 0
        bot2.join_leave_chats.clear()
        bot2.action_bars.clear()

        run_ctl("cmd-fedora", "give VerifyBot2 minecraft:diamond_sword 1")
        run_ctl("cmd-fedora", "tp VerifyBot2 16 120 16")
        bot2.poll(1.5)
        run_ctl("cmd-fedora", "goldleaf shard drain shard-bamboo")
        deadline = time.time() + 15.0
        drained = False
        while time.time() < deadline:
            bot2.poll(0.5)
            if "VerifyBot2 -> shard-bamboo has connected" in read_file_tail(PROXY_LOG, 30):
                drained = True
                break
        assert drained, f"VerifyBot2 did not drain onto shard-bamboo! fedora:\n{read_file_tail(FEDORA_LOG, 25)}\nproxy:\n{read_file_tail(PROXY_LOG, 25)}"
        assert bot2.start_configs == 0, f"Expected seamless warm drain (startConfigCount==0), got {bot2.start_configs}"
        assert bot2.respawns == 0, f"Expected 0 RespawnPackets on warm drain, got {bot2.respawns}"
        assert bot2.level_chunks_load_starts == 0, (
            f"Expected 0 LEVEL_CHUNKS_LOAD_START loading-screen packets on warm drain, got {bot2.level_chunks_load_starts}"
        )
        assert len(bot2.join_leave_chats) == 0, (
            f"Expected 0 join/leave chat messages on warm drain, got {bot2.join_leave_chats}"
        )
        assert bot2.disconnect_reason is None, f"Unexpected disconnect during drain: {bot2.disconnect_reason}"
        hud2_b_deadline = time.time() + 5.0
        while time.time() < hud2_b_deadline and not any("Shard 'shard-bamboo'" in s for s in bot2.action_bars):
            bot2.poll(0.3)
        assert any("Shard 'shard-bamboo'" in s for s in bot2.action_bars), (
            f"Expected /goldleaf hud to persist automatically after warm drain! action_bars={bot2.action_bars}"
        )
        print(
            f"PASS [TEST 5]: /goldleaf shard drain transferred VerifyBot2 seamlessly to shard-bamboo "
            f"(startConfigCount=0, loadStartPkts=0, joinLeaveChats=0, hudPersisted=True)!"
        )

        print("\n=== [TEST 6] Live SIGKILL Crash Failover (kill-bamboo -> redirect to shard-fedora) ===")
        # Clear draining flag? Restart shard-fedora cleanly? Wait: shard-fedora is DRAINING after Test 5!
        # So for a realistic failover test, let's verify proxy behavior OR bounce shard-fedora first so it's healthy,
        # then SIGKILL shard-bamboo while VerifyBot2 is playing on shard-bamboo!
        # Wait: let's check if shard-fedora accepts VerifyBot2 if shard-fedora is healthy -> restart shard-fedora isn't needed
        # if we instead drain bamboo -> fedora OR test SIGKILL right after restarting fedora!
        # Move VerifyBot2 into shard-bamboo's own territory BEFORE rebooting shard-fedora so fail-back
        # returns fedora's empty sections while VerifyBot2 stays resident on shard-bamboo.
        target_x, target_y, target_z = 680.5, 130.0, 24.5
        run_ctl("cmd-bamboo", f"tp VerifyBot2 {target_x} {target_y} {target_z}")
        bot2.poll(2.0)

        print("  (Clearing shard-fedora DRAINING state by restarting shard-fedora cleanly to complete the warm reboot...)")
        subprocess.run(
            ["bash", "-lc", 'printf "stop\\n" > /tmp/goldleaf-cross-host/pids/shard-fedora.in'],
            check=False,
        )
        bot2.poll(4.0)
        run_ctl("start", "--split-seam")
        # Wait for shard-fedora to join and receive at least one periodic 3s 0x15 failover checkpoint from shard-bamboo.
        bot2.poll(6.0)
        assert bot2.disconnect_reason is None, f"VerifyBot2 disconnected while shard-fedora rebooted: {bot2.disconnect_reason}"
        print("  Verified VerifyBot2 stayed online on shard-bamboo while shard-fedora completely stopped & rebooted!")

        bot2.action_bars.clear()
        bot2.spawn_pos = None

        # Now SIGKILL shard-bamboo while VerifyBot2 is playing on shard-bamboo!
        run_ctl("kill-bamboo")
        deadline = time.time() + 15.0
        recovered = False
        while time.time() < deadline:
            bot2.poll(0.5)
            tail = read_file_tail(PROXY_LOG, 25)
            if "VerifyBot2 -> shard-fedora has connected" in tail:
                # Ensure this is the NEW connection after bamboo disconnect
                if tail.rfind("VerifyBot2 -> shard-fedora has connected") > tail.rfind("VerifyBot2 -> shard-bamboo has connected"):
                    recovered = True
                    break
        assert recovered, f"VerifyBot2 was not redirected back to shard-fedora after SIGKILL! proxy.log:\n{read_file_tail(PROXY_LOG, 30)}"
        assert bot2.disconnect_reason is None, f"VerifyBot2 disconnected on SIGKILL failover: {bot2.disconnect_reason}"
        pos_deadline = time.time() + 5.0
        while time.time() < pos_deadline and (
            bot2.spawn_pos is None or not any("Shard 'shard-fedora'" in s for s in bot2.action_bars)
        ):
            bot2.poll(0.3)
        assert bot2.spawn_pos is not None, "VerifyBot2 did not receive PlayerPosition on shard-fedora after SIGKILL failover"
        dx = abs(bot2.spawn_pos[0] - target_x)
        dy = abs(bot2.spawn_pos[1] - target_y)
        dz = abs(bot2.spawn_pos[2] - target_z)
        print(f"  Post-SIGKILL position on shard-fedora: {bot2.spawn_pos} (expected ~({target_x}, {target_y}, {target_z}), delta=({dx:.1f},{dy:.1f},{dz:.1f}))")
        assert dx < 5.0 and dz < 5.0, (
            f"SIGKILL crash failover did NOT preserve player location! Got {bot2.spawn_pos}, expected ~({target_x}, {target_y}, {target_z})"
        )
        assert "Consumed inbound 0x15 player-state snapshot for VerifyBot2" in read_file_tail(FEDORA_LOG, 40), (
            f"Expected shard-fedora to consume 0x15 failover checkpoint for VerifyBot2!\n{read_file_tail(FEDORA_LOG, 30)}"
        )
        assert any("Shard 'shard-fedora'" in s for s in bot2.action_bars), (
            f"Expected /goldleaf hud to survive SIGKILL crash failover! action_bars={bot2.action_bars}"
        )
        print("PASS [TEST 6]: SIGKILL on shard-bamboo redirected VerifyBot2 to shard-fedora preserving exact position, 0x15 state, and /goldleaf hud!")
    finally:
        bot2.close()

    # Bring shard-bamboo back online and verify automatic static-territory fail-back!
    print("\n=== [TEST 7] Automatic Static-Territory Fail-Back After SIGKILL Recovery ===")
    run_ctl("start-bamboo")
    fb_deadline = time.time() + 25.0
    f_leases = -1
    b_leases = -1
    while time.time() < fb_deadline:
        run_ctl("cmd-fedora", "goldleaf shard status")
        run_ctl("cmd-bamboo", "goldleaf shard status")
        time.sleep(2.0)
        m_f = re.findall(r"GoldLeaf Shard 'shard-fedora' \| draining=false \| localLeases=(\d+)", read_file_tail(FEDORA_LOG, 25))
        m_b = re.findall(r"GoldLeaf Shard 'shard-bamboo' \| draining=false \| localLeases=(\d+)", read_bamboo_log(25))
        if m_f:
            f_leases = int(m_f[-1])
        if m_b:
            b_leases = int(m_b[-1])
        if f_leases >= 16 and b_leases == 16:
            break
    assert f_leases >= 16 and b_leases == 16, (
        f"Static territories did not fail back cleanly after SIGKILL recovery! "
        f"shard-fedora localLeases={f_leases}, shard-bamboo localLeases={b_leases}"
    )
    print(f"  Static-territory fail-back converged: shard-fedora localLeases={f_leases}, shard-bamboo localLeases={b_leases}")

    bot3 = Mc777Bot("VerifyBot3", view_distance=8)
    try:
        bot3.connect()
        bot3.poll(2.0)
        bot3.level_chunks_load_starts = 0
        bot3.join_leave_chats.clear()
        run_ctl("cmd-fedora", "tp VerifyBot3 824 93 -327")
        deadline = time.time() + 12.0
        crossed3 = False
        while time.time() < deadline:
            bot3.poll(0.5)
            if "VerifyBot3 -> shard-bamboo has connected" in read_file_tail(PROXY_LOG, 30):
                crossed3 = True
                break
        assert crossed3, f"VerifyBot3 at (824, 93, -327) did not hand off to shard-bamboo after fail-back! proxy.log:\n{read_file_tail(PROXY_LOG, 25)}"
        assert bot3.start_configs == 0, f"Expected seamless handoff at (824,93,-327), got startConfigCount={bot3.start_configs}"
        assert bot3.respawns == 0, f"Expected 0 RespawnPackets at (824,93,-327), got {bot3.respawns}"
        assert bot3.level_chunks_load_starts == 0, f"Expected 0 load-start pkts at (824,93,-327), got {bot3.level_chunks_load_starts}"
        assert len(bot3.join_leave_chats) == 0, f"Expected 0 join/leave chats at (824,93,-327), got {bot3.join_leave_chats}"
        print("PASS [TEST 7]: Automatic static-territory fail-back restored 16/16 leases and (824, 93, -327) handed off cleanly to shard-bamboo!")
    finally:
        bot3.close()

    print("\nALL 7 LIVE CROSS-MACHINE BOT TESTS PASSED!")


def run_dynamic_mode_tests():
    print("=== [DYNAMIC TEST 1] Single-Player Low-Load Consolidation + Warm RAID-1 Backup ===")
    run_ctl("cmd-fedora", "goldleaf shard status")
    run_ctl("cmd-bamboo", "goldleaf shard status")
    time.sleep(1.5)
    f_log = read_file_tail(FEDORA_LOG, 30)
    b_log = read_bamboo_log(30)
    assert "rebalanceEnabled=true" in f_log, f"Expected rebalanceEnabled=true on shard-fedora, got:\n{f_log[-400:]}"
    assert "rebalanceEnabled=true" in b_log, f"Expected rebalanceEnabled=true on shard-bamboo, got:\n{b_log[-400:]}"

    bot = Mc777Bot("SoloExplorer", view_distance=8)
    try:
        bot.connect()
        bot.poll(2.0)
        run_ctl("op", "SoloExplorer")
        bot.poll(0.5)
        bot.send_command("goldleaf hud")
        hud_deadline = time.time() + 5.0
        while time.time() < hud_deadline and not any("Shard 'shard-fedora'" in s for s in bot.action_bars):
            bot.poll(0.3)
        assert any("Shard 'shard-fedora'" in s for s in bot.action_bars), (
            f"Expected SoloExplorer on shard-fedora, got action_bars={bot.action_bars}"
        )

        # Fly continuously across 600+ blocks (multiple sections: X=0 -> 620) in dynamic mode.
        # Must stay consolidated on shard-fedora with 0 unnecessary cross-shard handoffs and 0 setbacks!
        run_ctl("cmd-fedora", "tp SoloExplorer 0 140 0")
        bot.poll(2.5)
        bot.position_setbacks.clear()
        bot.recording_setbacks = True
        cur_x = 0.0
        backward_setbacks = []
        bot.send_flying(True)
        while cur_x < 620.0:
            prev_sb = len(bot.position_setbacks)
            cur_x = min(620.0, cur_x + 1.5)
            bot.send_move_pos(cur_x, 140.0, 0.0, on_ground=False)
            bot.poll(0.04)
            if bot.disconnect_reason is not None:
                break
            if len(bot.position_setbacks) > prev_sb:
                for sb in bot.position_setbacks[prev_sb:]:
                    if sb[1] < cur_x - 2.0:
                        backward_setbacks.append((cur_x, sb))
        bot.recording_setbacks = False
        assert len(backward_setbacks) == 0, f"Unexpected setbacks in dynamic solo flight: {backward_setbacks[:10]}"
        assert "SoloExplorer -> shard-bamboo has connected" not in read_file_tail(PROXY_LOG, 40), (
            f"Single player in dynamic low-load mode should NOT have been split onto shard-bamboo!\n{read_file_tail(PROXY_LOG, 30)}"
        )
        print("PASS [DYNAMIC TEST 1]: Single player flew X=0->620 cleanly on shard-fedora with 0 unnecessary splits and 0 setbacks!")

        print("\n=== [DYNAMIC TEST 2] Warm RAID-1 Failover (SIGKILL shard-fedora -> shard-bamboo preserves position & HUD) ===")
        # Wait 4s for periodic 0x15 failover checkpoint to reach warm backup shard-bamboo
        bot.poll(4.5)
        bot.action_bars.clear()
        bot.spawn_pos = None

        # SIGKILL shard-fedora while SoloExplorer is at X~620
        subprocess.run(
            ["bash", "-lc", 'kill -9 "$(cat /tmp/goldleaf-cross-host/pids/shard-fedora.pid)" 2>/dev/null || true; rm -f /tmp/goldleaf-cross-host/pids/shard-fedora.pid'],
            check=False,
        )
        deadline = time.time() + 15.0
        failed_over = False
        while time.time() < deadline:
            bot.poll(0.5)
            if "SoloExplorer -> shard-bamboo has connected" in read_file_tail(PROXY_LOG, 25):
                failed_over = True
                break
        assert failed_over, f"SoloExplorer did not fail over to warm backup shard-bamboo after shard-fedora SIGKILL!\n{read_file_tail(PROXY_LOG, 30)}"
        assert bot.disconnect_reason is None, f"SoloExplorer disconnected during dynamic failover: {bot.disconnect_reason}"
        pos_deadline = time.time() + 25.0
        while time.time() < pos_deadline and (
            bot.spawn_pos is None or not any("Shard 'shard-bamboo'" in s for s in bot.action_bars)
        ):
            bot.poll(0.4)
        assert bot.spawn_pos is not None, "Never received PlayerPosition on shard-bamboo after failover"
        dx = abs(bot.spawn_pos[0] - 620.0)
        print(f"  Post-SIGKILL failover position on shard-bamboo: {bot.spawn_pos} (expected X~620, dx={dx:.1f})")
        assert dx < 15.0, f"Dynamic RAID-1 failover did not preserve location! Got {bot.spawn_pos}, expected X~620"
        assert "Consumed inbound 0x15 player-state snapshot for SoloExplorer" in read_bamboo_log(40), (
            f"Expected shard-bamboo to consume 0x15 failover checkpoint!\n{read_bamboo_log(30)}"
        )
        assert any("Shard 'shard-bamboo'" in s for s in bot.action_bars), (
            f"Expected /goldleaf hud to survive dynamic failover onto shard-bamboo! action_bars={bot.action_bars}"
        )
        print("PASS [DYNAMIC TEST 2]: SIGKILL on shard-fedora failed over cleanly to warm backup shard-bamboo preserving position and HUD!")
    finally:
        bot.close()

    # Bring shard-fedora back online so the cluster is left healthy
    run_ctl("start")
    print("\nALL DYNAMIC-MODE CROSS-MACHINE BOT TESTS PASSED!")


def run_crowd_offload_mode_tests():
    """
    Live multi-bot Crowd Offload + Global Tab List + Owner-Proxy Tagging E2E test
    (goldleaf-ADR-036 §3.3, §7, A.5, A.6, A.7).
    Requires cluster started with: run-cross-machine-fedora-bamboo.sh start --crowd-offload
    """
    print("=== [CROWD OFFLOAD E2E] Spawning 4 bots into section (0,0) ===")
    bots = [Mc777Bot(f"CrowdBot{i}", view_distance=6) for i in range(4)]
    try:
        for idx, bot in enumerate(bots):
            bot.connect()
            bot.poll(1.5)
            assert bot.disconnect_reason is None, (
                f"CrowdBot{idx} disconnected during goldleaf:proxy_tag / login: {bot.disconnect_reason}"
            )
            run_ctl("op", f"CrowdBot{idx}")
            bot.poll(0.3)

        # Gather all bots in the same 16x16 section (0,0) and wait for 0x1E crowd-offload hold-sec (3s)
        for idx, bot in enumerate(bots):
            bot.send_command(f"tp CrowdBot{idx} {idx * 2} 100 0")
        scale_up_seen = False
        for _ in range(25):
            for bot in bots:
                bot.poll(0.3)
            if "Crowd offload 0x1E updated for minecraft:overworld(0,0)" in read_file_tail(FEDORA_LOG, 40) and "offloads=[shard-bamboo]" in read_file_tail(FEDORA_LOG, 40):
                scale_up_seen = True
                break
        assert scale_up_seen, (
            f"Expected 0x1E crowd-offload scale-up for minecraft:overworld(0,0) -> [shard-bamboo] in shard-fedora.log!\n{read_file_tail(FEDORA_LOG, 30)}"
        )
        print("  Verified: 0x1E crowd-offload scaled up minecraft:overworld(0,0) -> offloads=[shard-bamboo]!")

        for idx, bot in enumerate(bots):
            assert bot.start_configs == 0, (
                f"CrowdBot{idx} saw startConfigCount={bot.start_configs} during crowd offload!"
            )
            assert bot.respawns == 0, (
                f"CrowdBot{idx} saw respawns={bot.respawns} during crowd offload!"
            )

        # Verify block edit + status remain healthy across shards
        bots[0].send_command("setblock 4 100 4 minecraft:gold_block")
        run_ctl("cmd-fedora", "goldleaf shard status")
        run_ctl("cmd-bamboo", "goldleaf shard status")
        for bot in bots:
            bot.poll(0.25)

        # Drain overflow bots while keeping CrowdBot0 online (players=1 < release-threshold=2)
        # so the (0,0) lease remains renewed and 0x1E hysteresis explicitly scales down to offloads=[]
        for bot in bots[1:]:
            bot.close()
        drain_seen = False
        deadline = time.time() + 18.0
        while time.time() < deadline:
            bots[0].poll(0.5)
            tail = read_file_tail(FEDORA_LOG, 30)
            if "Crowd offload 0x1E updated for minecraft:overworld(0,0) (players=1): offloads=[]" in tail:
                drain_seen = True
                break
        assert drain_seen, (
            f"Expected 0x1E crowd-offload scale-down to offloads=[] after drain!\n{read_file_tail(FEDORA_LOG, 30)}"
        )
        assert bots[0].disconnect_reason is None, (
            f"Primary CrowdBot0 disconnected during scale-down drain: {bots[0].disconnect_reason}"
        )
        print("PASS [CROWD OFFLOAD E2E]: 4-bot login (goldleaf:proxy_tag), 0x1E scale-up ([shard-bamboo]), block edit, and hysteresis drain-back ([]) succeeded!")
    finally:
        for bot in bots:
            try:
                bot.close()
            except Exception:
                pass


if __name__ == "__main__":
    if "--dynamic" in sys.argv:
        run_dynamic_mode_tests()
    elif "--crowd-offload" in sys.argv:
        run_crowd_offload_mode_tests()
    else:
        main()
