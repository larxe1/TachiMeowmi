"""TachiMeowmi Windows Suwayomi Sync Bridge CLI.

Zero-dependency Python 3.12 tool that syncs a local Suwayomi-Server library
with TachiMeowmi Android via Google Drive appDataFolder (tachimeowmi_sync_v1.json.gz).
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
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
    StateDirLock,
    atomic_write_json,
    build_chapter_app_properties,
    compute_chapter_hash,
    compute_manga_key_prop,
    format_chapter_cbz_name,
    get_state_dir,
    load_account_file_map,
    load_or_create_device_identity,
    load_snapshot,
    normalize_account_email,
    read_json_file,
    sanitize_drive_name,
    save_account_file_map,
    save_snapshot,
)
from suwayomi_client import (
    MangaPresenceStatus,
    SuwayomiChapter,
    SuwayomiClient,
    SuwayomiError,
    SuwayomiLibraryData,
    SuwayomiManga,
    build_local_envelope,
    build_snapshot_from_library,
    classify_vault_entities,
    encode_mihon_backup_gz,
    normalize_graphql_url,
    plan_chapter_group_choice_updates,
    plan_linked_source_updates,
    plan_suwayomi_updates,
)
from sync_merger import SyncEnvelopeV1, merge_windows_with_remote, normalize_pkg_name

LAST_SYNC_SUMMARY_FILENAME = "last_sync_summary.json"
DRIVE_CHAPTER_BACKUPS_FILENAME = "drive_chapter_backups.json"
PENDING_REMOVAL_REVIEW_FILENAME = "pending_removal_review.json"
VAULT_HIDDEN_CATEGORIES_FILENAME = "vault_hidden_categories.json"
CLOUD_DELETE_POLICY_VERSION = 2

DEFAULT_CONFIG: dict[str, Any] = {
    "googleClientId": "YOUR_DESKTOP_OAUTH_CLIENT_ID.apps.googleusercontent.com",
    "googleClientSecret": "",
    "suwayomiUrl": "http://127.0.0.1:4567",
    "suwayomiAuthMode": "NONE",
    "suwayomiUsername": "",
    "suwayomiPassword": "",
    "syncIntervalMinutes": 15,
    "backupDownloadedChapters": False,
    "deleteDriveBackupOnLocalDelete": False,
    "cloudDeletePolicyVersion": CLOUD_DELETE_POLICY_VERSION,
    "windowsVaultEnabled": False,
    "syncCovers": True,
    "suwayomiDataDir": "",
}


def _config_path(state_dir: Path | None = None) -> Path:
    return (state_dir or get_state_dir()) / "config.json"


def migrate_config_dict(cfg: dict[str, Any]) -> tuple[dict[str, Any], bool]:
    """Migrate config.json for SYNC-001 Phase 1A policy (cloudDeletePolicyVersion = 2).

    When ``cloudDeletePolicyVersion`` is missing or < 2, forces
    ``deleteDriveBackupOnLocalDelete = False`` and sets ``cloudDeletePolicyVersion = 2``.
    """
    updated = dict(cfg)
    raw_ver = updated.get("cloudDeletePolicyVersion")
    version_ok = (
        isinstance(raw_ver, int)
        and not isinstance(raw_ver, bool)
        and raw_ver >= CLOUD_DELETE_POLICY_VERSION
    )
    if not version_ok:
        updated["deleteDriveBackupOnLocalDelete"] = False
        updated["cloudDeletePolicyVersion"] = CLOUD_DELETE_POLICY_VERSION
        return updated, True
    return updated, False


def _load_config(state_dir: Path | None = None) -> dict[str, Any]:
    path = _config_path(state_dir)
    data = read_json_file(path)
    if data is None:
        return dict(DEFAULT_CONFIG)
    migrated_raw, changed = migrate_config_dict(data)
    if changed:
        atomic_write_json(path, migrated_raw)
    merged = dict(DEFAULT_CONFIG)
    merged.update(migrated_raw)
    return merged


def _load_vault_hidden_categories(state_dir: Path) -> dict[str, Any]:
    data = read_json_file(state_dir / VAULT_HIDDEN_CATEGORIES_FILENAME)
    return data if isinstance(data, dict) else {"hiddenCategoryNames": [], "hiddenMangaKeys": []}


def _save_vault_hidden_categories(
    state_dir: Path,
    hidden_category_names: set[str],
    hidden_manga_keys: set[str],
) -> dict[str, list[str]]:
    payload = {
        "hiddenCategoryNames": sorted({c for c in hidden_category_names if c}),
        "hiddenMangaKeys": sorted({k for k in hidden_manga_keys if k}),
    }
    atomic_write_json(state_dir / VAULT_HIDDEN_CATEGORIES_FILENAME, payload)
    return payload


def compute_removal_confirmation_token(
    account_email: str,
    snapshot_ts: int,
    candidate_keys: list[str],
) -> str:
    """Compute SHA-256 confirmation token bound to (accountEmail, snapshotTs, sorted(candidateKeys))."""
    norm_email = normalize_account_email(account_email)
    sorted_keys = sorted(set(candidate_keys))
    payload = f"{norm_email}|{int(snapshot_ts)}|{json.dumps(sorted_keys, separators=(',', ':'))}"
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()


def detect_collapse_reason(
    prev_manga: dict[str, Any],
    curr_in_library_keys: set[str],
    *,
    prev_library_identity: str = "",
    curr_library_identity: str = "",
    excluded_keys: set[str] | None = None,
) -> tuple[str | None, list[str]]:
    """Evaluate collapse circuit-breaker rules.

    Pauses removals on:
    - wrong-library identity mismatch
    - zero-out (prev >= 1 -> 0)
    - wrong-library scan (prev >= 3 and 0 overlap)
    - large drop (prev >= 5 and drop >= 50%)
    """
    excluded = set(excluded_keys or set())
    prev_keys = {k for k in prev_manga.keys() if k not in excluded}
    prev_count = len(prev_keys)
    curr_count = len(curr_in_library_keys)
    missing_keys = sorted(prev_keys - curr_in_library_keys)

    if prev_count == 0 or not missing_keys:
        return None, []
    if prev_library_identity and curr_library_identity and prev_library_identity != curr_library_identity:
        return "wrong_library", missing_keys
    if prev_count >= 1 and curr_count == 0:
        return "zero_out", missing_keys
    if prev_count >= 3 and len(prev_keys & curr_in_library_keys) == 0:
        return "wrong_library", missing_keys
    if prev_count >= 5 and (len(missing_keys) / prev_count) >= 0.5:
        return "large_drop", missing_keys
    return None, missing_keys


def build_pending_removal_review(
    *,
    account_email: str,
    snapshot_ts: int,
    prev_manga: dict[str, Any],
    current_count: int,
    candidate_keys: list[str],
    reason: str,
    hidden_category_names: set[str] | None = None,
    hidden_manga_keys: set[str] | None = None,
) -> dict[str, Any]:
    """Build pending_removal_review.json payload (NEVER includes Vault titles)."""
    vault_cats = set(hidden_category_names or set())
    vault_keys = set(hidden_manga_keys or set())
    sample_titles: list[str] = []
    for key in sorted(set(candidate_keys)):
        if key in vault_keys:
            continue
        entry = prev_manga.get(key)
        if not isinstance(entry, dict):
            continue
        meta = entry.get("metaSig")
        if not isinstance(meta, dict):
            continue
        cats = meta.get("categories") or []
        if isinstance(cats, list) and any(str(c) in vault_cats for c in cats):
            continue
        title = str(meta.get("title") or "").strip()
        if title:
            sample_titles.append(title)
            if len(sample_titles) >= 5:
                break

    sorted_candidates = sorted(set(candidate_keys))
    token = compute_removal_confirmation_token(account_email, snapshot_ts, sorted_candidates)
    return {
        "token": token,
        "accountEmail": normalize_account_email(account_email),
        "snapshotTimestamp": int(snapshot_ts),
        "previousCount": len(prev_manga),
        "currentCount": int(current_count),
        "candidateCount": len(sorted_candidates),
        "sampleNonVaultTitles": sample_titles,
        "reason": reason,
    }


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
    hidden_category_names: set[str] | None = None,
    hidden_manga_keys: set[str] | None = None,
) -> dict[str, Any]:
    """Back up newly downloaded Suwayomi chapters to Google Drive.

    Phase 1A guarantee: NEVER automatically deletes or trashes Drive CBZ backups
    because a chapter row is missing, not downloaded, or an incomplete scan occurred.
    Phase 1C guarantee: When ``windowsVaultEnabled`` is False, all Vault and
    mixed-privacy manga are withheld from Drive chapter backup.
    """
    resolved_now = int(time.time() * 1000) if now_ms is None else now_ms
    warnings: list[str] = []
    uploaded = 0
    linked_existing = 0
    deleted = 0

    if not library.mangas_complete:
        warnings.append(
            "Skipped chapter backup because the Suwayomi library scan was incomplete."
        )
        return {
            "uploaded": uploaded,
            "linkedExisting": linked_existing,
            "deleted": deleted,
            "warnings": warnings,
        }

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

    windows_vault_enabled = bool(cfg.get("windowsVaultEnabled", False))
    if not windows_vault_enabled:
        if hidden_category_names is None or hidden_manga_keys is None:
            persisted_vault = _load_vault_hidden_categories(state_dir)
            vault_cats = (
                set(hidden_category_names)
                if hidden_category_names is not None
                else {str(c) for c in persisted_vault.get("hiddenCategoryNames") or [] if c}
            )
            vault_keys = (
                set(hidden_manga_keys)
                if hidden_manga_keys is not None
                else {str(k) for k in persisted_vault.get("hiddenMangaKeys") or [] if k}
            )
        else:
            vault_cats = set(hidden_category_names)
            vault_keys = set(hidden_manga_keys)
    else:
        vault_cats = set()
        vault_keys = set()

    backups = _load_chapter_backups(state_dir)
    dirty = False
    root_folder_id_box: list[str | None] = [None]
    manga_folder_cache: dict[str, str] = {}

    for manga in library.mangas:
        if (manga.source_id, manga.url) in library.incomplete_chapter_manga_keys:
            continue
        raw_manga_key = f"{manga.source_id}|{manga.url}"
        if not windows_vault_enabled and (
            raw_manga_key in vault_keys or any(c in vault_cats for c in manga.category_names)
        ):
            continue
        for ch in manga.chapters:
            ch_hash = compute_chapter_hash(manga.source_id, manga.url, ch.url)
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

    if dirty:
        _save_chapter_backups(state_dir, backups)

    return {
        "uploaded": uploaded,
        "linkedExisting": linked_existing,
        "deleted": deleted,
        "warnings": warnings,
    }


def trash_chapter_backup(
    drive: GoogleDriveClient,
    state_dir: Path,
    chapter_hash: str,
    *,
    expected_account_email: str,
) -> dict[str, Any]:
    """Explicitly trash one backed-up chapter .cbz on Drive via verified PATCH trashed=true.

    Preserves the local backup record intact on ANY denial or mismatch.
    """
    backups = _load_chapter_backups(state_dir)
    entry = backups.get(chapter_hash)
    if not isinstance(entry, dict):
        raise DriveError(f"Local backup record not found for chapter hash '{chapter_hash}'.")
    file_id = str(entry.get("driveFileId") or "")
    manga_key = str(entry.get("mangaKey") or "")
    result = drive.trash_drive_file(
        file_id,
        expected_account_email,
        manga_key,
        chapter_hash,
    )
    del backups[chapter_hash]
    _save_chapter_backups(state_dir, backups)
    return result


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


# --- Cover images shared by the phone -------------------------------------------------------------
# The Android app saves one copy of each library cover in the Drive appDataFolder. Some sources cannot
# be reached from the desktop (blocked by Cloudflare, dead image host, extension not installed), so
# their covers stay blank here. For those titles only, the bridge copies the phone's cover into the
# folder Suwayomi serves covers from. It never replaces a cover that already exists.
COVER_BLOB_PREFIX = "meowmi_cover_v1_"
COVER_BLOB_SUFFIX = ".bin"
MAX_COVER_BLOB_BYTES = 2 * 1024 * 1024
COVER_SYNC_MAX_DOWNLOADS = 30
COVER_SYNC_TIME_BUDGET_SECONDS = 20.0
COVER_SYNC_MAX_FAILURES = 3
# Suwayomi treats any file named "<mangaId>.<anything>" as that title's cover, so a half-written file
# must not look like one.
COVER_TEMP_PREFIX = ".meowmi-cover-"
# Image types the desktop window can show. HEIF and JPEG XL covers are left for Suwayomi to fetch.
COVER_DESKTOP_EXTENSIONS = frozenset({"jpg", "png", "gif", "webp", "avif"})


def cover_blob_filename(source_id: int, manga_url: str) -> str:
    """Drive file name for a title's cover. Must stay identical to MeowmiCoverSync.coverBlobFileName."""
    digest = hashlib.sha256(f"{source_id}|{manga_url}".encode("utf-8")).hexdigest()
    return f"{COVER_BLOB_PREFIX}{digest}{COVER_BLOB_SUFFIX}"


def sniff_image_extension(header: bytes) -> str | None:
    """File extension for the image type in ``header`` (first bytes of a file), or None if not an image."""
    if header.startswith(b"\xff\xd8\xff"):
        return "jpg"
    if header.startswith(b"\x89PNG\r\n\x1a\n"):
        return "png"
    if header.startswith((b"GIF87a", b"GIF89a")):
        return "gif"
    if header[0:4] == b"RIFF" and header[8:12] == b"WEBP":
        return "webp"
    if header[4:8] == b"ftyp":
        if len(header) < 12:
            return None
        major = header[8:12]
        if major in (b"avif", b"avis"):
            return "avif"
        if major in (b"heic", b"heix", b"hevc", b"hevx", b"heim", b"heis"):
            return "heif"
        if major in (b"mif1", b"msf1"):
            compatible = header[16:]
            return "avif" if (b"avif" in compatible or b"avis" in compatible) else "heif"
        return None
    if header.startswith(b"\xff\x0a") or header.startswith(b"\x00\x00\x00\x0cJXL \r\n\x87\n"):
        return "jxl"
    return None


def resolve_thumbnails_dir(cfg: dict[str, Any]) -> Path | None:
    """Folder Suwayomi serves cover files from, or None when it cannot be located.

    Mirrors the launcher: Suwayomi's data lives in ``D:\\DevTools\\suwayomi\\data`` when a D: drive
    exists, otherwise in ``%LOCALAPPDATA%\\TachiMeowmi\\suwayomi\\data``. ``suwayomiDataDir`` in
    config.json overrides that. A custom downloads folder set inside Suwayomi is not detected.
    """
    override = str(cfg.get("suwayomiDataDir") or "").strip()
    if override:
        data_dir = Path(override)
    elif os.name != "nt":
        return None
    elif Path("D:\\").exists():
        data_dir = Path("D:\\DevTools\\suwayomi\\data")
    else:
        local_app_data = os.environ.get("LOCALAPPDATA", "").strip()
        if not local_app_data:
            return None
        data_dir = Path(local_app_data) / "TachiMeowmi" / "suwayomi" / "data"
    if not data_dir.is_dir():
        return None
    return data_dir / "downloads" / "thumbnails"


def _existing_thumbnail_ids(thumbnails_dir: Path) -> set[str]:
    """Manga ids that already have a cover file, using Suwayomi's own rule (name starts with "<id>.")."""
    ids: set[str] = set()
    try:
        names = os.listdir(thumbnails_dir)
    except FileNotFoundError:
        return ids
    for name in names:
        head, dot, _rest = name.partition(".")
        if dot and head.isdigit():
            ids.add(head)
    return ids


def _write_cover_file(thumbnails_dir: Path, manga_id: int, extension: str, data: bytes) -> bool:
    """Save a cover as ``<mangaId>.<extension>``. Returns False if a cover appeared in the meantime."""
    thumbnails_dir.mkdir(parents=True, exist_ok=True)
    temp_path = thumbnails_dir / f"{COVER_TEMP_PREFIX}{manga_id}.part"
    final_path = thumbnails_dir / f"{manga_id}.{extension}"
    try:
        temp_path.write_bytes(data)
        if str(manga_id) in _existing_thumbnail_ids(thumbnails_dir):
            return False
        try:
            # os.rename refuses to replace an existing file on Windows, which is the behaviour wanted here.
            os.rename(temp_path, final_path)
        except FileExistsError:
            return False
        return True
    finally:
        try:
            temp_path.unlink()
        except OSError:
            pass


def sync_missing_covers_from_drive(
    drive: GoogleDriveClient,
    library: SuwayomiLibraryData,
    thumbnails_dir: Path,
    *,
    max_downloads: int = COVER_SYNC_MAX_DOWNLOADS,
    time_budget_seconds: float = COVER_SYNC_TIME_BUDGET_SECONDS,
    clock: Any = time.monotonic,
) -> dict[str, Any]:
    """Copy covers the phone saved to Drive into Suwayomi, only for library titles that have none.

    Never raises for Drive or disk problems; they are returned as warnings so a finished sync stays a
    success. Work is capped per run because the launcher stops a sync that takes too long; whatever is
    left over is picked up by the next sync.
    """
    result: dict[str, Any] = {
        "missing": 0,
        "downloaded": 0,
        "notOnDrive": 0,
        "skipped": 0,
        "deferred": 0,
        "warnings": [],
    }
    try:
        have = _existing_thumbnail_ids(thumbnails_dir)
    except OSError as exc:
        result["warnings"].append(f"Cover sync skipped: cannot read {thumbnails_dir}: {exc}")
        return result

    wanted = [m for m in library.mangas if m.in_library and m.url and str(m.id) not in have]
    result["missing"] = len(wanted)
    if not wanted:
        return result

    started = clock()
    try:
        blobs = drive.list_app_data_files_by_prefix(COVER_BLOB_PREFIX)
    except DriveError as exc:
        result["warnings"].append(f"Cover sync skipped: {exc}")
        return result

    failures = 0
    for manga in wanted:
        blob = blobs.get(cover_blob_filename(manga.source_id, manga.url))
        if blob is None:
            result["notOnDrive"] += 1
            continue
        if (
            failures >= COVER_SYNC_MAX_FAILURES
            or result["downloaded"] >= max_downloads
            or clock() - started >= time_budget_seconds
        ):
            result["deferred"] += 1
            continue
        try:
            listed_size = int(blob.get("size") or 0)
        except (TypeError, ValueError):
            listed_size = 0
        if listed_size > MAX_COVER_BLOB_BYTES:
            result["skipped"] += 1
            continue
        try:
            data = drive.download_app_data_file_bytes(str(blob["id"]))
        except DriveError as exc:
            failures += 1
            if failures == 1:
                result["warnings"].append(f"Cover download failed for manga {manga.id}: {exc}")
            continue
        extension = sniff_image_extension(data[:32]) if data else None
        if len(data) > MAX_COVER_BLOB_BYTES or extension not in COVER_DESKTOP_EXTENSIONS:
            result["skipped"] += 1
            continue
        try:
            if _write_cover_file(thumbnails_dir, manga.id, str(extension), data):
                result["downloaded"] += 1
            else:
                result["skipped"] += 1
        except OSError as exc:
            result["warnings"].append(f"Cover sync stopped: cannot write to {thumbnails_dir}: {exc}")
            break
    return result

def describe_skipped_tracker_updates(track_updates: list, trackers: list) -> str | None:
    """Warning for tracker entries that cannot be applied because this PC is not signed in.

    Tracker entries from the phone need the same tracker account signed in on the PC. Without it they
    used to be dropped without a word, which made tracking look broken on the PC.
    """
    names_by_id = {t.id: t.name for t in trackers}
    logged_in_ids = {t.id for t in trackers if t.is_logged_in}
    skipped_ids = [st.trackerId for _, st in track_updates if st.trackerId not in logged_in_ids]
    if not skipped_ids:
        return None
    names = sorted({names_by_id.get(tid) or f"tracker #{tid}" for tid in skipped_ids})
    count = len(skipped_ids)
    noun = "tracker entry was" if count == 1 else "tracker entries were"
    return (
        f"{count} {noun} not applied on this PC because it is not signed in to {', '.join(names)}. "
        "Sign in under Settings > Tracking Accounts, then sync again."
    )


def run_sync_once(
    drive: GoogleDriveClient,
    suwayomi: SuwayomiClient,
    *,
    state_dir: Path | None = None,
    now_ms: int | None = None,
    config: dict[str, Any] | None = None,
    confirm_removal_token: str | None = None,
    machine_id: str | None = None,
    thumbnails_dir: Path | None = None,
) -> dict[str, Any]:
    resolved_now = int(time.time() * 1000) if now_ms is None else now_ms
    resolved_state_dir = state_dir or drive.state_dir
    resolved_cfg = dict(DEFAULT_CONFIG)
    if config is not None:
        migrated_cfg, _ = migrate_config_dict(config)
        resolved_cfg.update(migrated_cfg)
    windows_vault_enabled = bool(resolved_cfg.get("windowsVaultEnabled", False))

    snapshot_path = resolved_state_dir / "sync_snapshot.json"
    summary_path = resolved_state_dir / LAST_SYNC_SUMMARY_FILENAME
    pending_review_path = resolved_state_dir / PENDING_REMOVAL_REVIEW_FILENAME

    with StateDirLock(resolved_state_dir):
        identity = load_or_create_device_identity(
            resolved_state_dir,
            machine_id=machine_id,
            now_ms=resolved_now,
        )
        install_id = str(identity["installId"])
        device_id = install_id
        account_email = drive.get_active_account_email(fetch_if_missing=False)
        account_key = account_email or "_default"

        snapshot = load_snapshot(snapshot_path)
        account_file_map = load_account_file_map(resolved_state_dir)
        prior_vault = _load_vault_hidden_categories(resolved_state_dir)
        prior_hidden_cats = {
            str(c) for c in (prior_vault.get("hiddenCategoryNames") or []) if isinstance(c, str) and c
        }
        prior_hidden_manga = {
            str(k) for k in (prior_vault.get("hiddenMangaKeys") or []) if isinstance(k, str) and k
        }

        warnings: list[str] = []
        repos_added = 0
        extensions_installed = 0
        manga_imported = 0

        # Scan 1 (pre-merge)
        library = suwayomi.fetch_library()
        for w in library.scan_warnings:
            if w not in warnings:
                warnings.append(w)

        # Phase 1B: Strict removal verification + collapse circuit-breaker + confirmation binding.
        prev_manga = (snapshot or {}).get("manga") or {}
        snapshot_ts = int((snapshot or {}).get("lastSyncedAtMs") or 0)
        prev_identity = str((snapshot or {}).get("libraryIdentity") or "")
        confirmed_removed_manga_keys: set[str] = set()
        suppressed_import_keys: set[tuple[int, str]] = set()

        if library.mangas_complete and prev_manga:
            curr_in_lib_keys = {f"{m.source_id}|{m.url}" for m in library.mangas if m.in_library}
            collapse_reason, missing_keys = detect_collapse_reason(
                prev_manga,
                curr_in_lib_keys,
                prev_library_identity=prev_identity,
                curr_library_identity=library.server_identity,
                excluded_keys=set() if windows_vault_enabled else prior_hidden_manga,
            )

            if collapse_reason is not None:
                review = build_pending_removal_review(
                    account_email=account_email,
                    snapshot_ts=snapshot_ts,
                    prev_manga=prev_manga,
                    current_count=len(curr_in_lib_keys),
                    candidate_keys=missing_keys,
                    reason=collapse_reason,
                    hidden_category_names=prior_hidden_cats,
                    hidden_manga_keys=prior_hidden_manga,
                )
                if confirm_removal_token and confirm_removal_token.strip() == review["token"]:
                    confirmed_removed_manga_keys = set(missing_keys)
                    if pending_review_path.is_file():
                        pending_review_path.unlink()
                else:
                    atomic_write_json(pending_review_path, review)
                    if confirm_removal_token:
                        warnings.append(
                            "Removal confirmation token did not match the current pending candidate set; "
                            "library baseline left intact."
                        )
                    else:
                        warnings.append(
                            f"Sync paused by collapse brake ({collapse_reason}): "
                            f"{len(missing_keys)} manga missing ({len(prev_manga)} -> {len(curr_in_lib_keys)}). "
                            "Inspect pending_removal_review.json and pass --confirm-removal-token to proceed."
                        )
                    paused_summary: dict[str, Any] = {
                        "syncedAt": _format_iso_utc(resolved_now),
                        "paused": True,
                        "pauseReason": collapse_reason,
                        "installId": install_id,
                        "extensionRepos": len(library.extension_repos),
                        "extensionReposAdded": 0,
                        "extensions": sum(1 for e in library.extensions if e.is_installed),
                        "extensionsInstalled": 0,
                        "manga": len(curr_in_lib_keys),
                        "mangaImported": 0,
                        "categories": sum(1 for c in library.categories if not c.is_default),
                        "chaptersUpdated": 0,
                        "chaptersBackedUp": 0,
                        "chaptersBackupLinked": 0,
                        "chaptersBackupDeleted": 0,
                        "oldWriterWarning": None,
                        "warnings": warnings,
                    }
                    atomic_write_json(summary_path, paused_summary)
                    return {
                        "syncedAtMs": resolved_now,
                        "paused": True,
                        "pauseReason": collapse_reason,
                        "pendingRemovalReview": review,
                        "created": False,
                        "skippedUpload": True,
                        "retries": 0,
                        "mangaCount": len(curr_in_lib_keys),
                        "categoryCount": sum(1 for c in library.categories if not c.is_default),
                        "unifiedWorkCount": 0,
                        "panelBookmarkCount": 0,
                        "extensionRepoCount": len(library.extension_repos),
                        "extensionCount": sum(1 for e in library.extensions if e.is_installed),
                        "applied": {
                            "categoriesCreated": 0,
                            "categoriesDeleted": 0,
                            "categoryOrdersUpdated": 0,
                            "mangaUpdated": 0,
                            "mangaCategoriesUpdated": 0,
                            "chaptersUpdated": 0,
                        },
                        "summary": paused_summary,
                    }
            else:
                if pending_review_path.is_file():
                    pending_review_path.unlink()
                if missing_keys:
                    candidate_pairs: list[tuple[str, tuple[int, str]]] = []
                    for mkey in missing_keys:
                        if "|" not in mkey:
                            continue
                        src_str, murl = mkey.split("|", 1)
                        try:
                            candidate_pairs.append((mkey, (int(src_str), murl)))
                        except ValueError:
                            continue
                    lookups = suwayomi.find_existing_mangas([pair for _, pair in candidate_pairs])
                    for mkey, pair in candidate_pairs:
                        lookup = lookups.get(pair)
                        if lookup is not None and lookup.status == MangaPresenceStatus.EXPLICIT_FALSE:
                            confirmed_removed_manga_keys.add(mkey)
                        elif lookup is not None and lookup.status in {
                            MangaPresenceStatus.UNKNOWN,
                            MangaPresenceStatus.IN_LIBRARY_TRUE,
                        }:
                            suppressed_import_keys.add(pair)
                            warnings.append(
                                f"Skipped inferred removal for {mkey} (status={lookup.status.value}"
                                + (f": {lookup.reason}" if lookup.reason else "")
                                + ")."
                            )
                        else:
                            warnings.append(
                                f"Skipped inferred removal for {mkey} (not explicitly inLibrary=false)."
                            )
        elif not library.mangas_complete and prev_manga:
            warnings.append("Scan 1 was incomplete; suppressing inferred manga removals.")

        local_env = build_local_envelope(
            library,
            snapshot=snapshot,
            now_ms=resolved_now,
            device_id=device_id,
            confirmed_removed_manga_keys=confirmed_removed_manga_keys,
            hidden_category_names=prior_hidden_cats,
            hidden_manga_keys=prior_hidden_manga,
            windows_vault_enabled=windows_vault_enabled,
        )

        # Phase 1D: Enumerate all appDataFolder files, reduce N-way symmetrically, and write ONLY our device file.
        acct_entry = account_file_map.get(account_key)
        known_device_file_id = (
            str(acct_entry.get("deviceFileId") or "")
            if isinstance(acct_entry, dict) and acct_entry.get("installId") == install_id
            else None
        ) or None
        known_legacy_files = (
            acct_entry.get("legacyFiles")
            if isinstance(acct_entry, dict) and isinstance(acct_entry.get("legacyFiles"), dict)
            else None
        )

        def _merge(remote: SyncEnvelopeV1 | None) -> SyncEnvelopeV1:
            base_remote = remote if remote is not None else SyncEnvelopeV1(lastWriterPlatform="android")
            return merge_windows_with_remote(
                local_env,
                base_remote,
                now_ms=resolved_now,
                device_id=device_id,
                prior_vault=prior_vault,
            )

        result = drive.sync_per_device_with_retry(
            _merge,
            install_id=install_id,
            known_device_file_id=known_device_file_id,
            known_legacy_files=known_legacy_files,
            max_retries=3,
        )
        merged = result.envelope

        # Persist account-scoped file map ONLY after upload HTTP 200/201 (or verified skip).
        account_file_map[account_key] = {
            "deviceFileId": result.file_id,
            "installId": install_id,
            "filename": result.filename,
            "etag": result.etag,
            "legacyFiles": result.legacy_files,
            "updatedAtMs": resolved_now,
        }
        save_account_file_map(resolved_state_dir, account_file_map)

        if result.old_writer_warning:
            warnings.append(result.old_writer_warning)

        # Phase 1C: Classify and persist vault_hidden_categories.json on every sync.
        hidden_cats, hidden_manga = classify_vault_entities(merged, prior_vault=prior_vault)
        _save_vault_hidden_categories(resolved_state_dir, hidden_cats, hidden_manga)

        initial_plan = plan_suwayomi_updates(
            library,
            merged,
            windows_vault_enabled=windows_vault_enabled,
            hidden_category_names=hidden_cats,
            hidden_manga_keys=hidden_manga,
            suppress_import_manga_keys=suppressed_import_keys,
        )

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

        # Phase D (pre-patch): Import missing favorite manga into Suwayomi using tri-state lookup.
        missing_manga = list(initial_plan.missing_manga_to_import)
        if missing_manga:
            existing_lookup = suwayomi.find_existing_mangas([(m.source, m.url) for m in missing_manga])
            truly_missing = []
            for m in missing_manga:
                lookup = existing_lookup.get((m.source, m.url))
                if lookup is not None and lookup.status == MangaPresenceStatus.EXPLICIT_FALSE and lookup.manga is not None:
                    try:
                        suwayomi.set_manga_in_library(lookup.manga.id, True)
                        manga_imported += 1
                    except SuwayomiError as exc:
                        warnings.append(f"Failed to re-add manga '{m.title or m.url}': {exc}")
                elif lookup is not None and lookup.status in {
                    MangaPresenceStatus.IN_LIBRARY_TRUE,
                    MangaPresenceStatus.UNKNOWN,
                }:
                    if lookup.status == MangaPresenceStatus.UNKNOWN:
                        warnings.append(
                            f"Skipped importing manga '{m.title or m.url}' due to ambiguous lookup ({lookup.reason})."
                        )
                else:
                    truly_missing.append(m)

            if truly_missing:
                try:
                    import_categories = (
                        merged.categories
                        if windows_vault_enabled
                        else [c for c in merged.categories if c.name not in hidden_cats]
                    )
                    backup_gz = encode_mihon_backup_gz(
                        truly_missing,
                        import_categories,
                        sources=merged.sources,
                        extension_repos=merged.extensionRepos,
                    )
                    suwayomi.import_backup_gz(backup_gz)
                    manga_imported += len(truly_missing)
                except SuwayomiError as exc:
                    warnings.append(f"Failed to import {len(truly_missing)} missing manga backup: {exc}")

        # Re-fetch library after repo/extension/import operations for authoritative patching.
        current_library = suwayomi.fetch_library()
        patch_plan = plan_suwayomi_updates(
            current_library,
            merged,
            windows_vault_enabled=windows_vault_enabled,
            hidden_category_names=hidden_cats,
            hidden_manga_keys=hidden_manga,
            suppress_import_manga_keys=suppressed_import_keys,
        )

        # Best-effort fetchChapters for existing library manga missing chapters from merged envelope.
        fetched_any_chapters = False
        for manga_id in patch_plan.manga_ids_needing_chapter_fetch:
            if suwayomi.fetch_chapters(manga_id):
                fetched_any_chapters = True
        if fetched_any_chapters:
            current_library = suwayomi.fetch_library()
            patch_plan = plan_suwayomi_updates(
                current_library,
                merged,
                windows_vault_enabled=windows_vault_enabled,
                hidden_category_names=hidden_cats,
                hidden_manga_keys=hidden_manga,
                suppress_import_manga_keys=suppressed_import_keys,
            )

        # Phases C & E: Apply authoritative GraphQL updates (categories, membership, chapters, deletions).
        applied = suwayomi.apply_plan(current_library, patch_plan)

        # Best-effort: the translation group each title shows where several groups upload the same chapter.
        for manga_id, group_choice, chosen_at in plan_chapter_group_choice_updates(current_library, merged):
            try:
                suwayomi.set_chapter_group_choice(manga_id, group_choice, chosen_at)
            except SuwayomiError as exc:
                warnings.append(f"Translation group choice not applied for manga {manga_id}: {exc}")
                break

        # Best-effort: the other sources each title is read from, as linked on the phone or another PC.
        for manga_id, linked_note in plan_linked_source_updates(current_library, merged):
            try:
                suwayomi.set_linked_sources(manga_id, linked_note)
            except SuwayomiError as exc:
                warnings.append(f"Linked sources not applied for manga {manga_id}: {exc}")
                break
        # Best-effort tracker sync for trackers logged in on Suwayomi.
        if patch_plan.track_updates:
            try:
                trackers = suwayomi.fetch_trackers()
                logged_in_ids = {t.id for t in trackers if t.is_logged_in}
                skipped_warning = describe_skipped_tracker_updates(patch_plan.track_updates, trackers)
                if skipped_warning:
                    warnings.append(skipped_warning)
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

        # CRITICAL SNAPSHOT SAFETY (Scan 2): Build snapshot strictly from ACTUAL post-sync local Suwayomi state.
        # When Scan 2 is incomplete, preserve prior trusted sync_snapshot.json sections verbatim and skip backup cleanup.
        post_library = suwayomi.fetch_library()
        for w in post_library.scan_warnings:
            if w not in warnings:
                warnings.append(w)

        next_snapshot = build_snapshot_from_library(
            post_library,
            resolved_now,
            merged_envelope=merged,
            prev_snapshot=snapshot,
        )
        if not post_library.mangas_complete and snapshot is not None:
            next_snapshot["lastSyncedAtMs"] = int(snapshot.get("lastSyncedAtMs") or resolved_now)
        save_snapshot(next_snapshot, snapshot_path)

        backup_result: dict[str, Any] = {"uploaded": 0, "linkedExisting": 0, "deleted": 0, "warnings": []}
        if bool(resolved_cfg.get("backupDownloadedChapters", False)):
            backup_result = sync_downloaded_chapters_to_drive(
                drive,
                suwayomi,
                post_library,
                resolved_cfg,
                resolved_state_dir,
                now_ms=resolved_now,
                hidden_category_names=hidden_cats,
                hidden_manga_keys=hidden_manga,
            )
            warnings.extend(backup_result["warnings"])

        actual_ext_count = sum(1 for e in post_library.extensions if e.is_installed)
        actual_cat_count = sum(1 for c in post_library.categories if not c.is_default)
        actual_manga_count = sum(1 for m in post_library.mangas if m.in_library)

        last_sync_summary: dict[str, Any] = {
            "syncedAt": _format_iso_utc(resolved_now),
            "paused": False,
            "installId": install_id,
            "deviceSyncFilename": result.filename,
            "remoteFilesMerged": result.remote_files_count,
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
            "coversDownloaded": 0,
            "oldWriterWarning": result.old_writer_warning,
            "warnings": warnings,
        }
        atomic_write_json(summary_path, last_sync_summary)

        # Optional extra, run only after the sync result is safely on disk: if this step is slow or is
        # cut short, the sync itself has already succeeded. Callers that do not pass a folder skip it.
        if thumbnails_dir is not None and bool(resolved_cfg.get("syncCovers", True)):
            try:
                cover_result = sync_missing_covers_from_drive(drive, post_library, thumbnails_dir)
            except Exception as exc:  # noqa: BLE001 - covers must never fail a finished sync
                cover_result = {"downloaded": 0, "warnings": [f"Cover sync skipped: {exc}"]}
            if cover_result["downloaded"] or cover_result["warnings"]:
                last_sync_summary["coversDownloaded"] = cover_result["downloaded"]
                warnings.extend(cover_result["warnings"])
                atomic_write_json(summary_path, last_sync_summary)

        return {
            "syncedAtMs": resolved_now,
            "paused": False,
            "installId": install_id,
            "deviceSyncFilename": result.filename,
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
    for filename in (
        "tokens.json",
        "sync_snapshot.json",
        LAST_SYNC_SUMMARY_FILENAME,
        DRIVE_CHAPTER_BACKUPS_FILENAME,
        PENDING_REMOVAL_REVIEW_FILENAME,
        VAULT_HIDDEN_CATEGORIES_FILENAME,
    ):
        path = state_dir / filename
        if path.is_file():
            path.unlink()
            removed.append(filename)
    if removed:
        print(f"Signed out and cleared local sync state: {', '.join(removed)}")
    else:
        print("Already signed out (no local tokens or sync state found).")
    return 0


def cmd_sync(args: argparse.Namespace) -> int:
    cfg = _load_config()
    drive, suwayomi = _build_clients(cfg)
    result = run_sync_once(
        drive,
        suwayomi,
        config=cfg,
        confirm_removal_token=getattr(args, "confirm_removal_token", None),
        thumbnails_dir=resolve_thumbnails_dir(cfg),
    )
    applied = result["applied"]
    summary = result["summary"]
    if result.get("paused"):
        print(
            f"Sync paused ({result.get('pauseReason')}): review {get_state_dir() / PENDING_REMOVAL_REVIEW_FILENAME}"
        )
        for warning in summary["warnings"]:
            print(f"Warning: {warning}", file=sys.stderr)
        return 0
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
    if summary.get("coversDownloaded"):
        print(f"Covers copied from the phone: {summary['coversDownloaded']}")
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
                result = run_sync_once(
                    drive,
                    suwayomi,
                    config=cfg,
                    thumbnails_dir=resolve_thumbnails_dir(cfg),
                )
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
    p_sync.add_argument(
        "--confirm-removal-token",
        type=str,
        default=None,
        help="Confirm pending bulk removals matching the SHA-256 token in pending_removal_review.json.",
    )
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
