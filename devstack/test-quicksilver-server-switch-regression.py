#!/usr/bin/env python3
"""
Live regression test for the Quicksilver `/server <shard>` infinite Loading terrain screen bug.

Verifies against the live fedora + bamboo cluster:
  1. Initial login receives JoinGame + GameEvent(13) (LEVEL_CHUNKS_LOAD_START) and exits ReceivingLevelScreen.
  2. Running `/server shard-bamboo` while on `shard-fedora` (same sharded realm) is cleanly
     blocked by Quicksilver with an informative message instead of triggering a destructive
     non-seamless CONFIG/JoinGame bounce-back.
  3. The bot remains connected (`disconnect_reason is None`), never sees an unexpected
     `StartConfiguration` or second `JoinGame`, and never gets stuck on `ReceivingLevelScreen`.
"""

from __future__ import annotations

import os
import sys
import time

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)
from test_cross_machine_bots_loader import load_mc777_bot  # noqa: E402


def main() -> int:
    Mc777Bot = load_mc777_bot()
    bot_name = f"SrvSw{int(time.time()) % 10000}"
    bot = Mc777Bot(bot_name, host="127.0.0.1", port=25565)
    try:
        bot.connect(timeout=12.0)
        bot.assert_not_stuck_on_loading_screen(timeout=6.0)
        print(
            f"[SRV-SW] Connected {bot_name}: join_games={bot.join_games}, "
            f"load_starts={bot.level_chunks_load_starts}, held_chunks={len(bot.held_chunks)}"
        )
        assert bot.level_chunks_load_starts >= 1, "Expected initial LEVEL_CHUNKS_LOAD_START (event 13)"

        # Attempt manual `/server shard-bamboo` within the same sharded realm
        bot.send_command("server shard-bamboo")
        bot.poll(3.0)
        bot.assert_not_stuck_on_loading_screen(timeout=5.0)

        blocked_msg = any("Cannot manually switch" in msg for msg in bot.system_chats)
        print(
            f"[SRV-SW] After /server shard-bamboo: join_games={bot.join_games}, "
            f"start_configs={bot.start_configs}, awaiting_load_start={bot.awaiting_level_chunks_load_start}, "
            f"blocked_msg={blocked_msg}, disconnect={bot.disconnect_reason}"
        )
        assert bot.disconnect_reason is None, f"Unexpected disconnect: {bot.disconnect_reason}"
        assert bot.start_configs == 0, f"Expected 0 StartConfiguration packets, got {bot.start_configs}"
        assert bot.join_games == 1, f"Expected 1 JoinGame packet, got {bot.join_games}"
        assert blocked_msg, f"Expected intra-realm /server guard message, got system_chats={bot.system_chats[-5:]}"

        print("[SRV-SW] PASS: /server shard-bamboo cleanly guarded; 0 loading screens, 0 hangs.")
        return 0
    finally:
        bot.close()


if __name__ == "__main__":
    raise SystemExit(main())
