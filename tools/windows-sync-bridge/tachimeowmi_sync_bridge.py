"""TachiMeowmi Windows Suwayomi Sync Bridge CLI.

Zero-dependency Python 3.12 tool that syncs a local Suwayomi-Server library
with TachiMeowmi Android via Google Drive appDataFolder (tachimeowmi_sync_v1.json.gz).
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
import socket
import sys
import time
from typing import Any

# Ensure sibling modules resolve regardless of working directory.
_HERE = Path(__file__).resolve().parent
if str(_HERE) not in sys.path:
    sys.path.insert(0, str(_HERE))

from drive_client import (
    DriveError,
    GoogleDriveClient,
    atomic_write_json,
    get_state_dir,
    load_snapshot,
    read_json_file,
    save_snapshot,
)
from suwayomi_client import (
    SuwayomiClient,
    SuwayomiError,
    build_local_envelope,
    build_snapshot_from_envelope,
    normalize_graphql_url,
    plan_suwayomi_updates,
)
from sync_merger import SYNC_FILENAME, SyncEnvelopeV1, merge_windows_with_remote

DEFAULT_CONFIG: dict[str, Any] = {
    "googleClientId": "YOUR_DESKTOP_OAUTH_CLIENT_ID.apps.googleusercontent.com",
    "googleClientSecret": "",
    "suwayomiUrl": "http://127.0.0.1:4567",
    "suwayomiAuthMode": "NONE",
    "suwayomiUsername": "",
    "suwayomiPassword": "",
    "syncIntervalMinutes": 15,
}


def _config_path() -> Path:
    return get_state_dir() / "config.json"


def _load_config() -> dict[str, Any]:
    path = _config_path()
    data = read_json_file(path)
    if data is None:
        return dict(DEFAULT_CONFIG)
    merged = dict(DEFAULT_CONFIG)
    merged.update(data)
    return merged


def _format_ts(ms: int) -> str:
    if ms <= 0:
        return "never"
    dt = datetime.fromtimestamp(ms / 1000.0, tz=timezone.utc).astimezone()
    return dt.strftime("%Y-%m-%d %H:%M:%S %Z")


def _build_clients(cfg: dict[str, Any]) -> tuple[GoogleDriveClient, SuwayomiClient]:
    drive = GoogleDriveClient(
        client_id=str(cfg.get("googleClientId", "")),
        client_secret=str(cfg.get("googleClientSecret", "")),
    )
    suwayomi = SuwayomiClient(
        base_url=str(cfg.get("suwayomiUrl", "http://127.0.0.1:4567")),
        auth_mode=str(cfg.get("suwayomiAuthMode", "NONE")),
        username=str(cfg.get("suwayomiUsername", "")),
        password=str(cfg.get("suwayomiPassword", "")),
    )
    return drive, suwayomi


def run_sync_once(drive: GoogleDriveClient, suwayomi: SuwayomiClient) -> dict[str, Any]:
    now_ms = int(time.time() * 1000)
    device_id = f"windows-{socket.gethostname()}"
    snapshot = load_snapshot()

    library = suwayomi.fetch_library()
    local_env = build_local_envelope(
        library,
        snapshot=snapshot,
        now_ms=now_ms,
        device_id=device_id,
    )

    def _merge(remote: SyncEnvelopeV1 | None) -> SyncEnvelopeV1:
        base_remote = remote if remote is not None else SyncEnvelopeV1(lastWriterPlatform="android")
        return merge_windows_with_remote(
            local_env,
            base_remote,
            now_ms=now_ms,
            device_id=device_id,
        )

    result = drive.sync_with_etag_retry(_merge, filename=SYNC_FILENAME, max_retries=3)
    plan = plan_suwayomi_updates(library, result.envelope)
    applied = suwayomi.apply_plan(library, plan)
    save_snapshot(build_snapshot_from_envelope(result.envelope, now_ms))

    return {
        "syncedAtMs": now_ms,
        "created": result.created,
        "skippedUpload": result.skipped,
        "retries": result.retries,
        "mangaCount": len(result.envelope.manga),
        "categoryCount": len(result.envelope.categories),
        "unifiedWorkCount": len(result.envelope.unifiedWorks),
        "panelBookmarkCount": len(result.envelope.panelBookmarks),
        "applied": applied,
    }


def cmd_login(_args: argparse.Namespace) -> int:
    cfg = _load_config()
    drive, _ = _build_clients(cfg)
    profile = drive.login_interactive()
    email = profile.get("emailAddress") or "(unknown email)"
    print(f"Signed in to Google Drive appDataFolder as: {email}")
    print(f"Tokens saved locally under: {drive.tokens_path}")
    return 0


def cmd_sync(_args: argparse.Namespace) -> int:
    cfg = _load_config()
    drive, suwayomi = _build_clients(cfg)
    summary = run_sync_once(drive, suwayomi)
    applied = summary["applied"]
    action = "created" if summary["created"] else ("unchanged" if summary["skippedUpload"] else "updated")
    print(
        f"Sync complete ({action}, retries={summary['retries']}): "
        f"manga={summary['mangaCount']}, categories={summary['categoryCount']}, "
        f"unifiedWorks={summary['unifiedWorkCount']}, panelBookmarks={summary['panelBookmarkCount']}"
    )
    print(
        "Applied to Suwayomi: "
        f"categoriesCreated={applied['categoriesCreated']}, "
        f"categoriesDeleted={applied['categoriesDeleted']}, "
        f"mangaUpdated={applied['mangaUpdated']}, "
        f"mangaCategoriesUpdated={applied['mangaCategoriesUpdated']}, "
        f"chaptersUpdated={applied['chaptersUpdated']}"
    )
    return 0


def cmd_daemon(args: argparse.Namespace) -> int:
    cfg = _load_config()
    interval_min = int(args.interval if args.interval is not None else cfg.get("syncIntervalMinutes", 15))
    if interval_min < 1:
        print("Interval must be at least 1 minute.", file=sys.stderr)
        return 1
    drive, suwayomi = _build_clients(cfg)
    print(f"Starting TachiMeowmi sync daemon (every {interval_min} min). Press Ctrl+C to stop.")
    try:
        while True:
            try:
                summary = run_sync_once(drive, suwayomi)
                print(
                    f"[{_format_ts(summary['syncedAtMs'])}] Sync OK: "
                    f"manga={summary['mangaCount']}, categories={summary['categoryCount']}, "
                    f"chaptersUpdated={summary['applied']['chaptersUpdated']}"
                )
            except (DriveError, SuwayomiError, ValueError) as exc:
                print(f"[{_format_ts(int(time.time() * 1000))}] Sync warning: {exc}", file=sys.stderr)
            time.sleep(interval_min * 60)
    except KeyboardInterrupt:
        print("\nSync daemon stopped.")
        return 0


def cmd_status(_args: argparse.Namespace) -> int:
    cfg_path = _config_path()
    cfg = _load_config()
    drive, suwayomi = _build_clients(cfg)

    print(f"State directory: {get_state_dir()}")
    print(f"Config file:     {cfg_path} ({'found' if cfg_path.is_file() else 'missing'})")

    tokens = drive.load_tokens()
    if tokens and tokens.get("refresh_token"):
        email = tokens.get("email") or "(email pending refresh)"
        print(f"Google Drive:    signed in as {email}")
    else:
        print("Google Drive:    not signed in (run login)")

    try:
        ver = suwayomi.check_health()
        print(f"Suwayomi:        reachable ({ver} at {suwayomi.graphql_url})")
    except SuwayomiError as exc:
        print(f"Suwayomi:        unreachable ({exc})")

    snap = load_snapshot()
    last_ms = int((snap or {}).get("lastSyncedAtMs", 0))
    print(f"Last sync:       {_format_ts(last_ms)}")
    return 0


def cmd_setup_check(args: argparse.Namespace) -> int:
    ok = True
    py_ver = sys.version_info
    print(f"Python version:  {py_ver.major}.{py_ver.minor}.{py_ver.micro}")
    if (py_ver.major, py_ver.minor) < (3, 12):
        print("ERROR: Python 3.12 or newer is required.")
        ok = False

    cfg_path = _config_path()
    if not cfg_path.is_file():
        if args.init_config:
            atomic_write_json(cfg_path, DEFAULT_CONFIG)
            print(f"Created template config at: {cfg_path}")
            print("Edit googleClientId (and optional googleClientSecret) before running login.")
        else:
            print(f"ERROR: Config file missing at {cfg_path}")
            print(f"Copy tools/windows-sync-bridge/config.example.json to {cfg_path}")
            ok = False
    else:
        cfg = _load_config()
        client_id = str(cfg.get("googleClientId", ""))
        if not client_id or client_id.startswith("YOUR_"):
            print(f"WARNING: googleClientId is still a placeholder in {cfg_path}")
            ok = False
        else:
            print(f"Config file:     OK ({cfg_path})")

        suwayomi_url = normalize_graphql_url(str(cfg.get("suwayomiUrl", "http://127.0.0.1:4567")))
        suwayomi = SuwayomiClient(
            base_url=str(cfg.get("suwayomiUrl", "http://127.0.0.1:4567")),
            auth_mode=str(cfg.get("suwayomiAuthMode", "NONE")),
            username=str(cfg.get("suwayomiUsername", "")),
            password=str(cfg.get("suwayomiPassword", "")),
        )
        try:
            ver = suwayomi.check_health()
            print(f"Suwayomi:        OK ({ver} at {suwayomi_url})")
        except SuwayomiError as exc:
            print(f"WARNING: Suwayomi not reachable ({exc})")
            ok = False

    return 0 if ok else 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="tachimeowmi_sync_bridge",
        description="Sync local Suwayomi-Server with TachiMeowmi Android via Google Drive appDataFolder.",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_login = sub.add_parser("login", help="Sign in to Google Drive appDataFolder in your browser.")
    p_login.set_defaults(func=cmd_login)

    p_sync = sub.add_parser("sync", help="Run one bidirectional ETag-safe sync cycle.")
    p_sync.set_defaults(func=cmd_sync)

    p_daemon = sub.add_parser("daemon", help="Run periodic sync every N minutes.")
    p_daemon.add_argument("--interval", type=int, default=None, help="Sync interval in minutes (default: 15).")
    p_daemon.set_defaults(func=cmd_daemon)

    p_status = sub.add_parser("status", help="Show config, Google auth, Suwayomi health, and last sync.")
    p_status.set_defaults(func=cmd_status)

    p_check = sub.add_parser("setup-check", help="Validate Python version, config.json, and Suwayomi endpoint.")
    p_check.add_argument(
        "--init-config",
        action="store_true",
        help="Create a template config.json in %%LOCALAPPDATA%% if missing.",
    )
    p_check.set_defaults(func=cmd_setup_check)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return int(args.func(args))
    except (DriveError, SuwayomiError, ValueError, json.JSONDecodeError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
