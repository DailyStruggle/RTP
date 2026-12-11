"""Helper to import Mc777Bot from hyphenated test-cross-machine-bots.py."""

from __future__ import annotations

import importlib.util
import os


def load_mc777_bot():
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "test-cross-machine-bots.py")
    spec = importlib.util.spec_from_file_location("test_cross_machine_bots", path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"Could not load {path}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod.Mc777Bot
