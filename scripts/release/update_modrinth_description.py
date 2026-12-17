#!/usr/bin/env python3
"""
Updates the Modrinth project description (body) using the generated
scripts/release/generated/FRONT_PAGE_MODRINTH.md (built from docs/publishing/FRONT_PAGE.md
by scripts/release/build_front_pages.py).
Usage:
    python scripts/release/update_modrinth_description.py [--project-id TZNIQSHX] [--dry-run]
Environment:
    MODRINTH_TOKEN: Personal access token with PROJECT_WRITE permission.
"""

import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.request

# Modrinth project `leafrtp`; the immutable ID keeps working if the slug is renamed.
DEFAULT_PROJECT_ID = "TZNIQSHX"
DEFAULT_SOURCE_FILE = os.path.join("scripts", "release", "generated", "FRONT_PAGE_MODRINTH.md")


def read_description(file_path: str) -> str:
    if not os.path.isfile(file_path):
        raise FileNotFoundError(f"Source description file not found: {file_path} "
                                "(run python scripts/release/build_front_pages.py first)")

    with open(file_path, "r", encoding="utf-8") as f:
        content = f.read()

    # Strip top comment metadata if present (<!-- ... -->)
    content = re.sub(r"^<!--[\s\S]*?-->\s*", "", content)
    return content.strip()


USER_AGENT = "DailyStruggle/RTP-Release-Pipeline (github.com/dailystruggle/RTP)"


def fetch_current_description(project_id: str) -> str | None:
    url = f"https://api.modrinth.com/v2/project/{project_id}"
    req = urllib.request.Request(
        url,
        headers={"User-Agent": USER_AGENT},
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            current = data.get("body")
            return current.strip() if isinstance(current, str) else None
    except (urllib.error.HTTPError, urllib.error.URLError, ValueError) as e:
        print(f"::warning::Could not fetch current Modrinth description for '{project_id}' ({e}); proceeding with PATCH.")
        return None


def update_modrinth(project_id: str, body: str, token: str, dry_run: bool = False) -> None:
    url = f"https://api.modrinth.com/v2/project/{project_id}"
    payload = json.dumps({"body": body}).encode("utf-8")

    if dry_run:
        print(f"[DRY-RUN] Would PATCH {url}")
        print(f"[DRY-RUN] Payload length: {len(body)} chars, {len(payload)} bytes")
        print(f"[DRY-RUN] Headers: Authorization: Bearer ***, Content-Type: application/json")
        return

    current = fetch_current_description(project_id)
    if current is not None and current == body:
        print(f"::notice::Modrinth project '{project_id}' description is already up to date; skipping redundant PATCH.")
        return

    req = urllib.request.Request(
        url,
        data=payload,
        headers={
            "Authorization": token,
            "Content-Type": "application/json",
            "User-Agent": USER_AGENT,
        },
        method="PATCH",
    )

    try:
        with urllib.request.urlopen(req) as resp:
            status = resp.status
            print(f"Modrinth project '{project_id}' description updated successfully (HTTP {status}).")
    except urllib.error.HTTPError as e:
        err_body = e.read().decode("utf-8", errors="replace")
        print(f"::error::Failed to update Modrinth project '{project_id}' description: HTTP {e.code} - {err_body}", file=sys.stderr)
        sys.exit(1)
    except urllib.error.URLError as e:
        print(f"::error::Network error updating Modrinth project '{project_id}' description: {e.reason}", file=sys.stderr)
        sys.exit(1)


def main() -> None:
    parser = argparse.ArgumentParser(description="Update Modrinth project description from the generated Modrinth front page")
    parser.add_argument("--project-id", default=DEFAULT_PROJECT_ID, help="Modrinth project ID or slug (default: TZNIQSHX = leafrtp)")
    parser.add_argument("--source-file", default=DEFAULT_SOURCE_FILE, help="Path to markdown source file")
    parser.add_argument("--dry-run", action="store_true", help="Perform a dry run without sending the request")
    args = parser.parse_args()

    token = os.environ.get("MODRINTH_TOKEN")
    if not token and not args.dry_run:
        print("::error::MODRINTH_TOKEN environment variable not set.", file=sys.stderr)
        sys.exit(1)

    try:
        body = read_description(args.source_file)
    except Exception as e:
        print(f"::error::{e}", file=sys.stderr)
        sys.exit(1)

    update_modrinth(args.project_id, body, token or "", args.dry_run)


if __name__ == "__main__":
    main()
