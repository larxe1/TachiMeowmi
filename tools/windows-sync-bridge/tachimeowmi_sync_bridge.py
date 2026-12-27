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
    DRIVE_LIBRARY_ROOT_NAME,
    DriveError,
    GoogleDriveClient,
    atomic_write_json,
    build_chapter_app_properties,
    compute_chapter_hash,
    compute_manga_key_prop,
    format_chapter_cbz_name,
    get_state_dir,
    load_snapshot,
    read_json_file,
    sanitize_drive_name,
    save_snapshot,
)
from suwayomi_client import (
    SuwayomiChapter,
    SuwayomiClient,
    SuwayomiError,
    SuwayomiLibraryData,
    SuwayomiManga,
    build_local_envelope,
    build_snapshot_from_library,
    encode_mihon_backup_gz,
    normalize_graphql_url,
    plan_suwayomi_updates,
)
from sync_merger import SYNC_FILENAME, SyncEnvelopeV1, merge_windows_with_remote, normalize_pkg_name

LAST_SYNC_SUMMARY_FILENAME = "last_sync_summary.json"
DRIVE_CHAPTER_BACKUPS_FILENAME = "drive_chapter_backups.json"

DEFAULT_CONFIG: dict[str, Any] = {
    "googleClientId": "YOUR_DESKTOP_OAUTH_CLIENT_ID.apps.googleusercontent.com",
    "googleClientSecret": "",
    "suwayomiUrl": "http://127.0.0.1:4567",
    "suwayomiAuthMode": "NONE",
    "suwayomiUsername": "",
    "suwayomiPassword": "",
    "syncIntervalMinutes": 15,
    "backupDownloadedChapters": False,
    "deleteDriveBackupOnLocalDelete": True,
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


def _format_iso_utc(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000.0, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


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


def _load_chapter_backups(state_dir: Path) -> dict[str, Any]:
    path = state_dir / DRIVE_CHAPTER_BACKUPS_FILENAME
    data = read_json_file(path)
    return data if isinstance(data, dict) else {}


def _save_chapter_backups(state_dir: Path, backups: dict[str, Any]) -> None:
    atomic_write_json(state_dir / DRIVE_CHAPTER_BACKUPS_FILENAME, backups)


def _record_chapter_backup(
    backups: dict[str, Any],
    *,
    chapter_hash: str,
    drive_file_id: str,
    folder_id: str,
    manga_key: str,
    chapter_url: str,
    file_name: str,
    size_bytes: int,
    uploaded_at_ms: int,
) -> None:
    backups[chapter_hash] = {
        "driveFileId": drive_file_id,
        "folderId": folder_id,
        "mangaKey": manga_key,
        "chapterUrl": chapter_url,
        "fileName": file_name,
        "sizeBytes": int(size_bytes),
        "uploadedAtMs": int(uploaded_at_ms),
    }


def _upload_or_link_chapter_backup(
    drive: GoogleDriveClient,
    suwayomi: SuwayomiClient,
    manga: SuwayomiManga,
    chapter: SuwayomiChapter,
    backups: dict[str, Any],
    *,
    now_ms: int,
    root_folder_id_box: list[str | None],
    manga_folder_cache: dict[str, str],
) -> tuple[str, dict[str, Any]]:
    """Link an existing Drive backup by hash or upload chapter .cbz. Returns ('uploaded'|'linked', entry)."""
    chapter_hash = compute_chapter_hash(manga.source_id, manga.url, chapter.url)
    manga_key = compute_manga_key_prop(manga.source_id, manga.url)
    file_name = format_chapter_cbz_name(chapter.chapter_number, chapter.name)

    existing = drive.find_chapter_backup_by_hash(chapter_hash)
    if existing is not None and existing.get("id"):
        parents = existing.get("parents")
        folder_id = str(parents[0]) if isinstance(parents, list) and parents else ""
        try:
            size_bytes = int(existing.get("size") or 0)
        except (TypeError, ValueError):
            size_bytes = 0
        _record_chapter_backup(
            backups,
            chapter_hash=chapter_hash,
            drive_file_id=str(existing["id"]),
            folder_id=folder_id,
            manga_key=manga_key,
            chapter_url=chapter.url,
            file_name=str(existing.get("name") or file_name),
            size_bytes=size_bytes,
            uploaded_at_ms=now_ms,
        )
        return "linked", backups[chapter_hash]

    cbz_bytes = suwayomi.download_chapter_cbz(chapter.id)
    if root_folder_id_box[0] is None:
        root_folder_id_box[0] = drive.find_or_create_folder(
            DRIVE_LIBRARY_ROOT_NAME,
            parent_id=None,
            app_properties={"tachimeowmiRole": "library_root"},
        )
    folder_id = manga_folder_cache.get(manga_key)
    if not folder_id:
        folder_id = drive.find_or_create_folder(
            sanitize_drive_name(manga.title, 100),
            parent_id=root_folder_id_box[0],
            app_properties={
                "tachimeowmiRole": "manga_folder",
                "tachimeowmiMangaKey": manga_key,
            },
        )
        manga_folder_cache[manga_key] = folder_id

    app_props = build_chapter_app_properties(
        manga.source_id,
        manga.url,
        chapter.url,
        chapter.chapter_number,
    )
    uploaded_meta = drive.upload_cbz_resumable(
        folder_id,
        file_name,
        cbz_bytes,
        app_props,
    )
    _record_chapter_backup(
        backups,
        chapter_hash=chapter_hash,
        drive_file_id=str(uploaded_meta["id"]),
        folder_id=folder_id,
        manga_key=manga_key,
        chapter_url=chapter.url,
        file_name=str(uploaded_meta.get("name") or file_name),
        size_bytes=len(cbz_bytes),
        uploaded_at_ms=now_ms,
    )
    return "uploaded", backups[chapter_hash]


def sync_downloaded_chapters_to_drive(
    drive: GoogleDriveClient,
    suwayomi: SuwayomiClient,
    library: SuwayomiLibraryData,
    cfg: dict[str, Any],
    state_dir: Path,
    *,
    now_ms: int | None = None,
) -> dict[str, Any]:
    """Back up newly downloaded Suwayomi chapters and optionally propagate local deletes."""
    resolved_now = int(time.time() * 1000) if now_ms is None else now_ms
    warnings: list[str] = []
    uploaded = 0
    linked_existing = 0
    deleted = 0

    if not drive.has_drive_file_scope():
        warnings.append(
            "Drive Library permission not granted yet. Reconnect Google to enable chapter backup."
        )
        return {
            "uploaded": uploaded,
            "linkedExisting": linked_existing,
            "deleted": deleted,
            "warnings": warnings,
        }

    backups = _load_chapter_backups(state_dir)
    dirty = False
    root_folder_id_box: list[str | None] = [None]
    manga_folder_cache: dict[str, str] = {}

    library_mangas_by_key: dict[str, SuwayomiManga] = {}
    chapters_by_manga_key: dict[str, dict[str, SuwayomiChapter]] = {}

    for manga in library.mangas:
        manga_key = compute_manga_key_prop(manga.source_id, manga.url)
        library_mangas_by_key[manga_key] = manga
        ch_map: dict[str, SuwayomiChapter] = {}
        for ch in manga.chapters:
            ch_hash = compute_chapter_hash(manga.source_id, manga.url, ch.url)
            ch_map[ch_hash] = ch
            if not ch.is_downloaded or ch_hash in backups:
                continue
            try:
                status, _entry = _upload_or_link_chapter_backup(
                    drive,
                    suwayomi,
                    manga,
                    ch,
                    backups,
                    now_ms=resolved_now,
                    root_folder_id_box=root_folder_id_box,
                    manga_folder_cache=manga_folder_cache,
                )
                dirty = True
                if status == "linked":
                    linked_existing += 1
                else:
                    uploaded += 1
            except (DriveError, SuwayomiError) as exc:
                warnings.append(f"Failed to back up chapter '{ch.name or ch.url}' of '{manga.title}': {exc}")
        chapters_by_manga_key[manga_key] = ch_map

    if cfg.get("deleteDriveBackupOnLocalDelete", True):
        for ch_hash, entry in list(backups.items()):
            if not isinstance(entry, dict):
                continue
            manga_key = str(entry.get("mangaKey") or "")
            if manga_key not in library_mangas_by_key:
                continue
            ch_obj = chapters_by_manga_key[manga_key].get(ch_hash)
            if ch_obj is not None and ch_obj.is_downloaded:
                continue
            drive_file_id = str(entry.get("driveFileId") or "")
            if not drive_file_id:
                del backups[ch_hash]
                dirty = True
                continue
            try:
                if drive.delete_drive_file(drive_file_id):
                    del backups[ch_hash]
                    deleted += 1
                    dirty = True
            except DriveError as exc:
                warnings.append(
                    f"Failed to delete Drive backup '{entry.get('fileName') or drive_file_id}': {exc}"
                )

    if dirty:
        _save_chapter_backups(state_dir, backups)

    return {
        "uploaded": uploaded,
        "linkedExisting": linked_existing,
        "deleted": deleted,
        "warnings": warnings,
    }


def backup_single_chapter(
    drive: GoogleDriveClient,
    suwayomi: SuwayomiClient,
    chapter_id: int,
    *,
    state_dir: Path | None = None,
    now_ms: int | None = None,
) -> tuple[str, dict[str, Any]]:
    """Upload (or link if already on Drive) a single downloaded Suwayomi chapter .cbz."""
    if not drive.has_drive_file_scope():
        raise DriveError(
            "Drive Library permission not granted yet. Reconnect Google to enable chapter backup."
        )
    resolved_state_dir = state_dir or drive.state_dir
    resolved_now = int(time.time() * 1000) if now_ms is None else now_ms
    manga, chapter = suwayomi.fetch_chapter_with_manga(chapter_id)
    if not chapter.is_downloaded:
        raise SuwayomiError(f"Chapter {chapter_id} ('{chapter.name or chapter.url}') is not downloaded in Suwayomi.")

    backups = _load_chapter_backups(resolved_state_dir)
    status, entry = _upload_or_link_chapter_backup(
        drive,
        suwayomi,
        manga,
        chapter,
        backups,
        now_ms=resolved_now,
        root_folder_id_box=[None],
        manga_folder_cache={},
    )
    _save_chapter_backups(resolved_state_dir, backups)
    return status, entry


def run_sync_once(
    drive: GoogleDriveClient,
    suwayomi: SuwayomiClient,
    *,
    state_dir: Path | None = None,
    now_ms: int | None = None,
    config: dict[str, Any] | None = None,
) -> dict[str, Any]:
    resolved_now = int(time.time() * 1000) if now_ms is None else now_ms
    resolved_state_dir = state_dir or drive.state_dir
    resolved_cfg = dict(DEFAULT_CONFIG)
    if config is not None:
        resolved_cfg.update(config)
    snapshot_path = resolved_state_dir / "sync_snapshot.json"
    summary_path = resolved_state_dir / LAST_SYNC_SUMMARY_FILENAME
    device_id = f"windows-{socket.gethostname()}"
    snapshot = load_snapshot(snapshot_path)

    warnings: list[str] = []
    repos_added = 0
    extensions_installed = 0
    manga_imported = 0

    library = suwayomi.fetch_library()
    local_env = build_local_envelope(
        library,
        snapshot=snapshot,
        now_ms=resolved_now,
        device_id=device_id,
    )

    def _merge(remote: SyncEnvelopeV1 | None) -> SyncEnvelopeV1:
        base_remote = remote if remote is not None else SyncEnvelopeV1(lastWriterPlatform="android")
        return merge_windows_with_remote(
            local_env,
            base_remote,
            now_ms=resolved_now,
            device_id=device_id,
        )

    result = drive.sync_with_etag_retry(_merge, filename=SYNC_FILENAME, max_retries=3)
    merged = result.envelope
    initial_plan = plan_suwayomi_updates(library, merged)

    # Phase A: Sync extension repos (add missing, remove tombstoned).
    current_settings_repos = list(library.settings_extension_repos)
    for repo_url in initial_plan.repos_to_add:
        ok, err = suwayomi.add_extension_repo(repo_url, current_settings_repos=current_settings_repos)
        if ok:
            repos_added += 1
            if repo_url not in current_settings_repos:
                current_settings_repos.append(repo_url)
            if err:
                warnings.append(err)
        elif err:
            warnings.append(err)

    for repo_url in initial_plan.repos_to_remove:
        ok, err = suwayomi.remove_extension_repo(repo_url, current_settings_repos=current_settings_repos)
        if ok and repo_url in current_settings_repos:
            current_settings_repos.remove(repo_url)
        if err:
            warnings.append(err)

    # Phase B: Refresh extension index if needed and install/uninstall extensions.
    if repos_added > 0 or initial_plan.extensions_to_install or initial_plan.extensions_to_uninstall:
        try:
            suwayomi.refresh_extensions_index()
        except SuwayomiError as exc:
            warnings.append(f"Could not refresh extension index: {exc}")

        try:
            available_exts = suwayomi.fetch_extensions()
        except SuwayomiError as exc:
            available_exts = list(library.extensions)
            warnings.append(f"Could not query extensions after refresh: {exc}")

        ext_by_pkg = {normalize_pkg_name(e.pkg_name): e for e in available_exts}

        for pkg_name in initial_plan.extensions_to_install:
            ext_info = ext_by_pkg.get(pkg_name)
            if ext_info is None:
                warnings.append(f"Extension not found in configured repos: {pkg_name}")
                continue
            if ext_info.is_installed:
                continue
            try:
                suwayomi.install_extension(pkg_name)
                extensions_installed += 1
            except SuwayomiError as exc:
                warnings.append(f"Failed to install extension {pkg_name}: {exc}")

        for pkg_name in initial_plan.extensions_to_uninstall:
            ext_info = ext_by_pkg.get(pkg_name)
            if ext_info is not None and not ext_info.is_installed:
                continue
            try:
                suwayomi.uninstall_extension(pkg_name)
            except SuwayomiError as exc:
                warnings.append(f"Failed to uninstall extension {pkg_name}: {exc}")

    # Phase D (pre-patch): Import missing favorite manga into Suwayomi.
    missing_manga = list(initial_plan.missing_manga_to_import)
    if missing_manga:
        existing_non_lib = suwayomi.find_existing_mangas([(m.source, m.url) for m in missing_manga])
        truly_missing = []
        for m in missing_manga:
            existing = existing_non_lib.get((m.source, m.url))
            if existing is not None:
                if not existing.in_library:
                    try:
                        suwayomi.set_manga_in_library(existing.id, True)
                        manga_imported += 1
                    except SuwayomiError as exc:
                        warnings.append(f"Failed to re-add manga '{m.title or m.url}': {exc}")
            else:
                truly_missing.append(m)

        if truly_missing:
            try:
                backup_gz = encode_mihon_backup_gz(
                    truly_missing,
                    merged.categories,
                    sources=merged.sources,
                    extension_repos=merged.extensionRepos,
                )
                suwayomi.import_backup_gz(backup_gz)
                manga_imported += len(truly_missing)
            except SuwayomiError as exc:
                warnings.append(f"Failed to import {len(truly_missing)} missing manga backup: {exc}")

    # Re-fetch library after repo/extension/import operations for authoritative patching.
    current_library = suwayomi.fetch_library()
    patch_plan = plan_suwayomi_updates(current_library, merged)

    # Best-effort fetchChapters for existing library manga missing chapters from merged envelope.
    fetched_any_chapters = False
    for manga_id in patch_plan.manga_ids_needing_chapter_fetch:
        if suwayomi.fetch_chapters(manga_id):
            fetched_any_chapters = True
    if fetched_any_chapters:
        current_library = suwayomi.fetch_library()
        patch_plan = plan_suwayomi_updates(current_library, merged)

    # Phases C & E: Apply authoritative GraphQL updates (categories, membership, chapters, deletions).
    applied = suwayomi.apply_plan(current_library, patch_plan)

    # Best-effort tracker sync for trackers logged in on Suwayomi.
    if patch_plan.track_updates:
        try:
            trackers = suwayomi.fetch_trackers()
            logged_in_ids = {t.id for t in trackers if t.is_logged_in}
        except SuwayomiError as exc:
            logged_in_ids = set()
            warnings.append(f"Could not query Suwayomi trackers: {exc}")

        local_manga_by_id = {m.id: m for m in current_library.mangas}
        for manga_id, st in patch_plan.track_updates:
            if st.trackerId not in logged_in_ids:
                continue
            lm = local_manga_by_id.get(manga_id)
            if lm is None:
                continue
            existing_tr = next((t for t in lm.tracks if t.tracker_id == st.trackerId), None)
            try:
                record_id = existing_tr.id if existing_tr is not None else None
                if record_id is None:
                    record_id = suwayomi.bind_track(manga_id, st.trackerId, st.remoteId)
                if record_id is not None:
                    suwayomi.update_track(
                        record_id,
                        status=st.status,
                        last_chapter_read=st.lastChapterRead,
                        start_date=st.startDate if st.startDate > 0 else None,
                        finish_date=st.finishDate if st.finishDate > 0 else None,
                    )
            except SuwayomiError as exc:
                warnings.append(f"Tracker sync skipped for manga {manga_id} (tracker {st.trackerId}): {exc}")

    # CRITICAL SNAPSHOT SAFETY: Build snapshot strictly from ACTUAL post-sync local Suwayomi state.
    # Unapplied remote entities are NEVER written to sync_snapshot.json.
    post_library = suwayomi.fetch_library()
    save_snapshot(
        build_snapshot_from_library(
            post_library,
            resolved_now,
            merged_envelope=merged,
            prev_snapshot=snapshot,
        ),
        snapshot_path,
    )

    backup_result: dict[str, Any] = {"uploaded": 0, "linkedExisting": 0, "deleted": 0, "warnings": []}
    if bool(resolved_cfg.get("backupDownloadedChapters", False)):
        backup_result = sync_downloaded_chapters_to_drive(
            drive,
            suwayomi,
            post_library,
            resolved_cfg,
            resolved_state_dir,
            now_ms=resolved_now,
        )
        warnings.extend(backup_result["warnings"])

    actual_ext_count = sum(1 for e in post_library.extensions if e.is_installed)
    actual_cat_count = sum(1 for c in post_library.categories if not c.is_default)
    actual_manga_count = sum(1 for m in post_library.mangas if m.in_library)

    last_sync_summary: dict[str, Any] = {
        "syncedAt": _format_iso_utc(resolved_now),
        "extensionRepos": len(post_library.extension_repos),
        "extensionReposAdded": repos_added,
        "extensions": actual_ext_count,
        "extensionsInstalled": extensions_installed,
        "manga": actual_manga_count,
        "mangaImported": manga_imported,
        "categories": actual_cat_count,
        "chaptersUpdated": applied["chaptersUpdated"],
        "chaptersBackedUp": backup_result["uploaded"],
        "chaptersBackupLinked": backup_result["linkedExisting"],
        "chaptersBackupDeleted": backup_result["deleted"],
        "warnings": warnings,
    }
    atomic_write_json(summary_path, last_sync_summary)

    return {
        "syncedAtMs": resolved_now,
        "created": result.created,
        "skippedUpload": result.skipped,
        "retries": result.retries,
        "mangaCount": len(merged.manga),
        "categoryCount": len(merged.categories),
        "unifiedWorkCount": len(merged.unifiedWorks),
        "panelBookmarkCount": len(merged.panelBookmarks),
        "extensionRepoCount": len(merged.extensionRepos),
        "extensionCount": len(merged.extensions),
        "applied": applied,
        "summary": last_sync_summary,
    }


def cmd_login(_args: argparse.Namespace) -> int:
    cfg = _load_config()
    drive, _ = _build_clients(cfg)
    profile = drive.login_interactive()
    email = profile.get("emailAddress") or "(unknown email)"
    print(f"Signed in to Google Drive appDataFolder as: {email}")
    print(f"Tokens saved locally under: {drive.tokens_path}")
    return 0


def cmd_logout(_args: argparse.Namespace) -> int:
    state_dir = get_state_dir()
    removed: list[str] = []
    for filename in ("tokens.json", "sync_snapshot.json", LAST_SYNC_SUMMARY_FILENAME, DRIVE_CHAPTER_BACKUPS_FILENAME):
        path = state_dir / filename
        if path.is_file():
            path.unlink()
            removed.append(filename)
    if removed:
        print(f"Signed out and cleared local sync state: {', '.join(removed)}")
    else:
        print("Already signed out (no local tokens or sync state found).")
    return 0


def cmd_sync(_args: argparse.Namespace) -> int:
    cfg = _load_config()
    drive, suwayomi = _build_clients(cfg)
    result = run_sync_once(drive, suwayomi, config=cfg)
    applied = result["applied"]
    summary = result["summary"]
    action = "created" if result["created"] else ("unchanged" if result["skippedUpload"] else "updated")
    print(
        f"Sync complete ({action}, retries={result['retries']}): "
        f"manga={summary['manga']}, categories={summary['categories']}, "
        f"repos={summary['extensionRepos']}, extensions={summary['extensions']}, "
        f"unifiedWorks={result['unifiedWorkCount']}, panelBookmarks={result['panelBookmarkCount']}"
    )
    print(
        "Applied to Suwayomi: "
        f"reposAdded={summary['extensionReposAdded']}, "
        f"extensionsInstalled={summary['extensionsInstalled']}, "
        f"mangaImported={summary['mangaImported']}, "
        f"categoriesCreated={applied['categoriesCreated']}, "
        f"categoriesDeleted={applied['categoriesDeleted']}, "
        f"mangaUpdated={applied['mangaUpdated']}, "
        f"mangaCategoriesUpdated={applied['mangaCategoriesUpdated']}, "
        f"chaptersUpdated={applied['chaptersUpdated']}"
    )
    for warning in summary["warnings"]:
        print(f"Warning: {warning}", file=sys.stderr)
    return 0


def cmd_backup_chapter(args: argparse.Namespace) -> int:
    cfg = _load_config()
    drive, suwayomi = _build_clients(cfg)
    status, entry = backup_single_chapter(drive, suwayomi, int(args.chapter_id))
    action = "Linked existing Drive backup" if status == "linked" else "Backed up chapter to Drive"
    print(f"{action}: {entry['fileName']} (fileId={entry['driveFileId']}, size={entry['sizeBytes']} bytes)")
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
                result = run_sync_once(drive, suwayomi, config=cfg)
                summary = result["summary"]
                print(
                    f"[{_format_ts(result['syncedAtMs'])}] Sync OK: "
                    f"manga={summary['manga']}, categories={summary['categories']}, "
                    f"repos={summary['extensionRepos']}, extensions={summary['extensions']}, "
                    f"chaptersUpdated={summary['chaptersUpdated']}"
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

    p_logout = sub.add_parser("logout", help="Sign out and delete local tokens, snapshot, and summary.")
    p_logout.set_defaults(func=cmd_logout)

    p_sync = sub.add_parser("sync", help="Run one bidirectional ETag-safe sync cycle.")
    p_sync.set_defaults(func=cmd_sync)

    p_backup = sub.add_parser(
        "backup-chapter",
        help="Upload a single downloaded Suwayomi chapter .cbz to Google Drive.",
    )
    p_backup.add_argument(
        "--chapter-id",
        type=int,
        required=True,
        help="Suwayomi chapter ID to back up.",
    )
    p_backup.set_defaults(func=cmd_backup_chapter)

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
