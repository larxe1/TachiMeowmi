"""Local Suwayomi-Server GraphQL + REST client and SyncEnvelopeV1 mapper.

Supports authMode values ``NONE``, ``SIMPLE_LOGIN``, and ``UI_LOGIN``.
Includes extension repo/extension sync, pure-Python Mihon protobuf backup
encoding for missing-manga import, tracker export/best-effort sync, and
snapshot-safe post-sync state tracking.
Uses only the Python 3.12 standard library.
"""

from __future__ import annotations

import base64
from dataclasses import dataclass, field
import gzip
import json
import secrets
import struct
import time
from typing import Any, Callable
import urllib.error
import urllib.request

from sync_merger import (
    SyncCategoryTombstoneV1,
    SyncCategoryV1,
    SyncChapterV1,
    SyncEnvelopeV1,
    SyncExtensionRepoTombstoneV1,
    SyncExtensionRepoV1,
    SyncExtensionTombstoneV1,
    SyncExtensionV1,
    SyncHistoryV1,
    SyncMangaTombstoneV1,
    SyncMangaV1,
    SyncSourceV1,
    SyncTrackV1,
    normalize_pkg_name,
    normalize_repo_url,
)

UPDATE_STRATEGY_STR_TO_INT = {
    "ALWAYS_UPDATE": 0,
    "ONLY_FETCH_ONCE": 1,
}

STATUS_STR_TO_INT = {
    "UNKNOWN": 0,
    "ONGOING": 1,
    "COMPLETED": 2,
    "LICENSED": 3,
    "PUBLISHING_FINISHED": 4,
    "CANCELLED": 5,
    "ON_HIATUS": 6,
}

STATUS_INT_TO_STR = {v: k for k, v in STATUS_STR_TO_INT.items()}

BACKUP_UPLOAD_FIELD = "backup.proto.gz"
BACKUP_UPLOAD_FILENAME = "tachimeowmi_sync_delta.tachibk"


class SuwayomiError(RuntimeError):
    """Raised when Suwayomi-Server cannot be reached or returns GraphQL errors."""


def normalize_graphql_url(base_url: str) -> str:
    cleaned = base_url.strip().rstrip("/")
    if not cleaned:
        cleaned = "http://127.0.0.1:4567"
    if cleaned.endswith("/api/graphql"):
        return cleaned
    return f"{cleaned}/api/graphql"


def normalize_base_url(base_or_graphql_url: str) -> str:
    cleaned = base_or_graphql_url.strip().rstrip("/")
    if cleaned.endswith("/api/graphql"):
        cleaned = cleaned[: -len("/api/graphql")].rstrip("/")
    return cleaned or "http://127.0.0.1:4567"


def to_epoch_ms(value: Any) -> int:
    if value is None or isinstance(value, bool):
        return 0
    try:
        num = int(str(value).strip())
    except (TypeError, ValueError):
        return 0
    if num <= 0:
        return 0
    if num < 10_000_000_000:
        return num * 1000
    return num


def _to_int64(value: Any, default: int = 0) -> int:
    if value is None or isinstance(value, bool):
        return default
    try:
        return int(str(value).strip())
    except (TypeError, ValueError):
        return default


def _to_float(value: Any, default: float = 0.0) -> float:
    if value is None or isinstance(value, bool):
        return default
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def _status_to_int(value: Any) -> int:
    if isinstance(value, int):
        return value
    if isinstance(value, str):
        return STATUS_STR_TO_INT.get(value.strip().upper(), 0)
    return 0


def _update_strategy_to_int(value: Any) -> int:
    if isinstance(value, int) and not isinstance(value, bool):
        return value
    if isinstance(value, str):
        return UPDATE_STRATEGY_STR_TO_INT.get(value.strip().upper(), 0)
    return 0


# ---------------------------------------------------------------------------
# Pure-Python stdlib Mihon protobuf Backup encoder
# ---------------------------------------------------------------------------


def _pb_varint(value: int) -> bytes:
    """Encode an integer as a protobuf base-128 varint (two's-complement int64 if negative)."""
    v = int(value)
    if v < 0:
        v &= 0xFFFFFFFFFFFFFFFF
    out = bytearray()
    while v > 0x7F:
        out.append((v & 0x7F) | 0x80)
        v >>= 7
    out.append(v & 0x7F)
    return bytes(out)


def _pb_tag(field_number: int, wire_type: int) -> bytes:
    return _pb_varint((field_number << 3) | wire_type)


def _pb_varint_field(field_number: int, value: int) -> bytes:
    return _pb_tag(field_number, 0) + _pb_varint(value)


def _pb_bool_field(field_number: int, value: bool) -> bytes:
    return _pb_tag(field_number, 0) + (b"\x01" if value else b"\x00")


def _pb_float32_field(field_number: int, value: float) -> bytes:
    return _pb_tag(field_number, 5) + struct.pack("<f", float(value))


def _pb_bytes_field(field_number: int, data: bytes) -> bytes:
    return _pb_tag(field_number, 2) + _pb_varint(len(data)) + data


def _pb_string_field(field_number: int, text: str) -> bytes:
    return _pb_bytes_field(field_number, text.encode("utf-8"))


def _pb_message_field(field_number: int, msg_bytes: bytes) -> bytes:
    return _pb_bytes_field(field_number, msg_bytes)


def _encode_backup_category(name: str, order: int, cat_id: int = 0, flags: int = 0) -> bytes:
    parts = [
        _pb_string_field(1, name),
        _pb_varint_field(2, order),
    ]
    if cat_id:
        parts.append(_pb_varint_field(3, cat_id))
    parts.append(_pb_varint_field(100, flags))
    return b"".join(parts)


def _encode_backup_chapter(ch: SyncChapterV1) -> bytes:
    parts = [
        _pb_string_field(1, ch.url),
        _pb_string_field(2, ch.name),
    ]
    if ch.scanlator:
        parts.append(_pb_string_field(3, ch.scanlator))
    parts.extend(
        [
            _pb_bool_field(4, ch.read),
            _pb_bool_field(5, ch.bookmark),
            _pb_varint_field(6, ch.lastPageRead),
            _pb_varint_field(7, ch.dateFetch),
            _pb_varint_field(8, ch.dateUpload),
            _pb_float32_field(9, ch.chapterNumber),
            _pb_varint_field(10, ch.sourceOrder),
        ]
    )
    return b"".join(parts)


def _encode_backup_history(h: SyncHistoryV1) -> bytes:
    return b"".join(
        [
            _pb_string_field(1, h.chapterUrl),
            _pb_varint_field(2, h.lastRead),
            _pb_varint_field(3, h.readDuration),
        ]
    )


def _encode_backup_tracking(t: SyncTrackV1) -> bytes:
    return b"".join(
        [
            _pb_varint_field(1, t.trackerId),
            _pb_varint_field(2, 0),  # libraryId
            _pb_string_field(4, t.remoteUrl),
            _pb_string_field(5, t.title),
            _pb_float32_field(6, t.lastChapterRead),
            _pb_varint_field(7, t.totalChapters),
            _pb_float32_field(8, t.score),
            _pb_varint_field(9, t.status),
            _pb_varint_field(10, t.startDate),
            _pb_varint_field(11, t.finishDate),
            _pb_bool_field(12, False),  # private
            _pb_varint_field(100, t.remoteId),
        ]
    )


def _encode_backup_source(src: SyncSourceV1) -> bytes:
    return b"".join(
        [
            _pb_string_field(1, src.name or ""),
            _pb_varint_field(2, src.sourceId),
        ]
    )


def _encode_backup_extension_store(repo: SyncExtensionRepoV1) -> bytes:
    extra = repo.extra or {}
    badge_label = extra.get("badgeLabel")
    contact_website = str(extra.get("contactWebsite") or "")
    contact_discord = extra.get("contactDiscord")
    parts = [
        _pb_string_field(1, normalize_repo_url(repo.indexUrl)),
        _pb_string_field(2, repo.name or ""),
    ]
    if badge_label is not None:
        parts.append(_pb_string_field(3, str(badge_label)))
    parts.append(_pb_string_field(4, contact_website))
    parts.append(_pb_string_field(5, repo.signingKey or ""))
    if contact_discord is not None:
        parts.append(_pb_string_field(6, str(contact_discord)))
    if repo.isLegacy is not None:
        parts.append(_pb_bool_field(7, bool(repo.isLegacy)))
    if repo.extensionListUrl is not None:
        parts.append(_pb_string_field(8, repo.extensionListUrl))
    return b"".join(parts)


def _encode_backup_manga(manga: SyncMangaV1, cat_name_to_idx: dict[str, int]) -> bytes:
    parts = [
        _pb_varint_field(1, manga.source),
        _pb_string_field(2, manga.url),
        _pb_string_field(3, manga.title),
    ]
    if manga.artist is not None:
        parts.append(_pb_string_field(4, manga.artist))
    if manga.author is not None:
        parts.append(_pb_string_field(5, manga.author))
    if manga.description is not None:
        parts.append(_pb_string_field(6, manga.description))
    for g in manga.genre:
        parts.append(_pb_string_field(7, g))
    parts.append(_pb_varint_field(8, manga.status))
    if manga.thumbnailUrl is not None:
        parts.append(_pb_string_field(9, manga.thumbnailUrl))
    parts.append(_pb_varint_field(13, manga.dateAdded))
    for ch in manga.chapters:
        parts.append(_pb_message_field(16, _encode_backup_chapter(ch)))
    for cat_name in manga.categories:
        idx = cat_name_to_idx.get(cat_name)
        if idx is not None:
            parts.append(_pb_varint_field(17, idx))
    for t in manga.tracks:
        parts.append(_pb_message_field(18, _encode_backup_tracking(t)))
    parts.append(_pb_bool_field(100, manga.favorite))
    parts.append(_pb_varint_field(101, manga.chapterFlags))
    parts.append(_pb_varint_field(103, manga.viewerFlags))
    for h in manga.history:
        parts.append(_pb_message_field(104, _encode_backup_history(h)))
    parts.append(_pb_varint_field(105, manga.updateStrategy))
    for scanlator in manga.excludedScanlators:
        parts.append(_pb_string_field(108, scanlator))
    if manga.notes is not None and manga.notes != "":
        parts.append(_pb_string_field(110, manga.notes))
    parts.append(_pb_bool_field(111, manga.initialized))
    return b"".join(parts)


def encode_mihon_backup_pb(
    mangas: list[SyncMangaV1],
    categories: list[SyncCategoryV1] | None = None,
    sources: list[SyncSourceV1] | None = None,
    extension_repos: list[SyncExtensionRepoV1] | None = None,
) -> bytes:
    """Encode a Mihon Backup protobuf containing the supplied manga, categories, sources, and repos."""
    ordered_cats: list[SyncCategoryV1] = []
    seen_names: set[str] = set()
    for cat in sorted(categories or [], key=lambda c: (c.order, c.name)):
        if cat.name and cat.name not in seen_names:
            seen_names.add(cat.name)
            ordered_cats.append(cat)
    for m in mangas:
        for cat_name in m.categories:
            if cat_name and cat_name not in seen_names:
                seen_names.add(cat_name)
                ordered_cats.append(SyncCategoryV1(name=cat_name, order=len(ordered_cats)))

    cat_name_to_idx = {cat.name: idx for idx, cat in enumerate(ordered_cats)}
    parts: list[bytes] = []
    for m in mangas:
        parts.append(_pb_message_field(1, _encode_backup_manga(m, cat_name_to_idx)))
    for idx, cat in enumerate(ordered_cats):
        parts.append(_pb_message_field(2, _encode_backup_category(cat.name, idx, cat_id=idx + 1, flags=cat.flags)))
    for src in sources or []:
        parts.append(_pb_message_field(101, _encode_backup_source(src)))
    for repo in extension_repos or []:
        if normalize_repo_url(repo.indexUrl):
            parts.append(_pb_message_field(106, _encode_backup_extension_store(repo)))
    return b"".join(parts)


def encode_mihon_backup_gz(
    mangas: list[SyncMangaV1],
    categories: list[SyncCategoryV1] | None = None,
    sources: list[SyncSourceV1] | None = None,
    extension_repos: list[SyncExtensionRepoV1] | None = None,
) -> bytes:
    """Encode a gzipped Mihon ``.tachibk`` protobuf backup payload."""
    return gzip.compress(
        encode_mihon_backup_pb(
            mangas,
            categories,
            sources=sources,
            extension_repos=extension_repos,
        ),
        mtime=0,
    )


def build_multipart_form_data(
    field_name: str,
    filename: str,
    payload: bytes,
    content_type: str = "application/gzip",
) -> tuple[bytes, str]:
    boundary = f"tachimeowmi_{secrets.token_hex(12)}"
    body = b"".join(
        [
            f"--{boundary}\r\n".encode("ascii"),
            f'Content-Disposition: form-data; name="{field_name}"; filename="{filename}"\r\n'.encode("utf-8"),
            f"Content-Type: {content_type}\r\n\r\n".encode("ascii"),
            payload,
            f"\r\n--{boundary}--\r\n".encode("ascii"),
        ]
    )
    return body, f"multipart/form-data; boundary={boundary}"


# ---------------------------------------------------------------------------
# Dataclasses
# ---------------------------------------------------------------------------


@dataclass
class SuwayomiExtensionStore:
    index_url: str
    name: str = ""
    signing_key: str | None = None
    is_legacy: bool | None = None
    extension_list_url: str | None = None


@dataclass
class SuwayomiExtension:
    pkg_name: str
    name: str = ""
    lang: str = ""
    repo: str | None = None
    store_index_url: str | None = None
    version_name: str = ""
    version_code: int = 0
    is_installed: bool = False
    is_obsolete: bool = False
    has_update: bool = False


@dataclass
class SuwayomiTracker:
    id: int
    name: str = ""
    is_logged_in: bool = False


@dataclass
class SuwayomiTrackRecord:
    id: int
    manga_id: int
    tracker_id: int
    remote_id: int = 0
    title: str = ""
    last_chapter_read: float = 0.0
    total_chapters: int = 0
    status: int = 0
    score: float = 0.0
    remote_url: str = ""
    start_date: int = 0
    finish_date: int = 0


@dataclass
class SuwayomiCategory:
    id: int
    name: str
    order: int = 0
    is_default: bool = False


@dataclass
class SuwayomiChapter:
    id: int
    url: str
    name: str = ""
    scanlator: str | None = None
    is_read: bool = False
    is_bookmarked: bool = False
    is_downloaded: bool = False
    last_page_read: int = 0
    chapter_number: float = -1.0
    source_order: int = 0
    fetched_at_ms: int = 0
    upload_date_ms: int = 0
    last_read_at_ms: int = 0


@dataclass
class SuwayomiManga:
    id: int
    source_id: int
    url: str
    title: str = ""
    artist: str | None = None
    author: str | None = None
    description: str | None = None
    genre: list[str] = field(default_factory=list)
    status: int = 0
    thumbnail_url: str | None = None
    in_library: bool = True
    in_library_at_ms: int = 0
    category_names: list[str] = field(default_factory=list)
    chapters: list[SuwayomiChapter] = field(default_factory=list)
    tracks: list[SuwayomiTrackRecord] = field(default_factory=list)
    source_name: str = ""
    update_strategy: int = 0
    initialized: bool = False


@dataclass
class SuwayomiLibraryData:
    categories: list[SuwayomiCategory] = field(default_factory=list)
    mangas: list[SuwayomiManga] = field(default_factory=list)
    extension_repos: list[SuwayomiExtensionStore] = field(default_factory=list)
    extensions: list[SuwayomiExtension] = field(default_factory=list)
    settings_extension_repos: list[str] = field(default_factory=list)
    extension_repos_fetched: bool = True
    extensions_fetched: bool = True


@dataclass
class SuwayomiApplyPlan:
    categories_to_create: list[str] = field(default_factory=list)
    category_order_updates: list[tuple[int, int]] = field(default_factory=list)
    category_ids_to_delete: list[int] = field(default_factory=list)
    manga_in_library_updates: list[tuple[int, bool]] = field(default_factory=list)
    manga_category_updates: list[tuple[int, list[str], list[str]]] = field(default_factory=list)
    chapter_updates: list[dict[str, Any]] = field(default_factory=list)
    repos_to_add: list[str] = field(default_factory=list)
    repos_to_remove: list[str] = field(default_factory=list)
    extensions_to_install: list[str] = field(default_factory=list)
    extensions_to_uninstall: list[str] = field(default_factory=list)
    missing_manga_to_import: list[SyncMangaV1] = field(default_factory=list)
    manga_ids_needing_chapter_fetch: list[int] = field(default_factory=list)
    track_updates: list[tuple[int, SyncTrackV1]] = field(default_factory=list)


GraphQLCaller = Callable[[str, dict[str, Any] | None], dict[str, Any]]
MultipartCaller = Callable[[str, dict[str, str], bytes, int], tuple[int, bytes]]
BinaryGetCaller = Callable[[str, dict[str, str], int], tuple[int, bytes]]


def _manga_key_str(source: int, url: str) -> str:
    return f"{source}|{url}"


def _chapter_sig(read: bool, bookmark: bool, last_page_read: int) -> list[Any]:
    return [bool(read), bool(bookmark), int(last_page_read)]


def _repo_sig(name: str, signing_key: str | None, is_legacy: bool | None, extension_list_url: str | None) -> dict[str, Any]:
    return {
        "name": name,
        "signingKey": signing_key,
        "isLegacy": is_legacy,
        "extensionListUrl": extension_list_url,
    }


def _extension_sig(name: str, lang: str, repo_url: str | None, version_code: int) -> dict[str, Any]:
    return {
        "name": name,
        "lang": lang,
        "repoUrl": normalize_repo_url(repo_url) if repo_url else None,
        "versionCode": int(version_code),
    }


def _track_sig(
    remote_id: int,
    last_chapter_read: float,
    total_chapters: int,
    status: int,
    score: float,
    start_date: int,
    finish_date: int,
) -> dict[str, Any]:
    return {
        "remoteId": int(remote_id),
        "lastChapterRead": float(last_chapter_read),
        "totalChapters": int(total_chapters),
        "status": int(status),
        "score": float(score),
        "startDate": int(start_date),
        "finishDate": int(finish_date),
    }


def _manga_meta_sig(manga: SyncMangaV1) -> dict[str, Any]:
    return {
        "title": manga.title,
        "artist": manga.artist,
        "author": manga.author,
        "description": manga.description,
        "genre": sorted(manga.genre),
        "status": manga.status,
        "thumbnailUrl": manga.thumbnailUrl,
        "favorite": manga.favorite,
        "categories": sorted(manga.categories),
        "updateStrategy": manga.updateStrategy,
    }


def _merge_extension_stores(
    store_nodes: list[dict[str, Any]] | None,
    settings_urls: list[str] | None,
) -> list[SuwayomiExtensionStore]:
    by_url: dict[str, SuwayomiExtensionStore] = {}
    for node in store_nodes or []:
        if not isinstance(node, dict):
            continue
        raw_url = str(node.get("indexUrl") or "").strip()
        if not raw_url:
            continue
        norm = normalize_repo_url(raw_url)
        by_url[norm] = SuwayomiExtensionStore(
            index_url=norm,
            name=str(node.get("name") or ""),
            signing_key=str(node["signingKey"]) if node.get("signingKey") is not None else None,
            is_legacy=bool(node["isLegacy"]) if node.get("isLegacy") is not None else None,
            extension_list_url=(
                str(node["extensionListUrl"]) if node.get("extensionListUrl") is not None else None
            ),
        )
    for raw_url in settings_urls or []:
        if not isinstance(raw_url, str):
            continue
        norm = normalize_repo_url(raw_url)
        if norm and norm not in by_url:
            by_url[norm] = SuwayomiExtensionStore(index_url=norm)
    return [by_url[k] for k in sorted(by_url.keys())]


def _parse_extensions(ext_nodes: list[dict[str, Any]] | None) -> list[SuwayomiExtension]:
    result: list[SuwayomiExtension] = []
    for node in ext_nodes or []:
        if not isinstance(node, dict):
            continue
        pkg = normalize_pkg_name(str(node.get("pkgName") or ""))
        if not pkg:
            continue
        raw_repo = node.get("storeIndexUrl") or node.get("repo")
        repo_str = normalize_repo_url(str(raw_repo)) if raw_repo is not None and str(raw_repo).strip() else None
        raw_vc = node.get("versionCode")
        if raw_vc is None:
            raw_vc = node.get("versionCodeLong")
        result.append(
            SuwayomiExtension(
                pkg_name=pkg,
                name=str(node.get("name") or ""),
                lang=str(node.get("lang") or ""),
                repo=str(node["repo"]) if node.get("repo") is not None else None,
                store_index_url=repo_str,
                version_name=str(node.get("versionName") or ""),
                version_code=_to_int64(raw_vc, 0),
                is_installed=bool(node.get("isInstalled", False)),
                is_obsolete=bool(node.get("isObsolete", False)),
                has_update=bool(node.get("hasUpdate", False)),
            )
        )
    return result


def parse_library_response(
    categories_nodes: list[dict[str, Any]],
    mangas_nodes: list[dict[str, Any]],
    extension_stores_nodes: list[dict[str, Any]] | None = None,
    settings_repos: list[str] | None = None,
    extensions_nodes: list[dict[str, Any]] | None = None,
) -> SuwayomiLibraryData:
    categories: list[SuwayomiCategory] = []
    for node in categories_nodes:
        if not isinstance(node, dict):
            continue
        name = str(node.get("name", "")).strip()
        if not name:
            continue
        categories.append(
            SuwayomiCategory(
                id=_to_int64(node.get("id")),
                name=name,
                order=_to_int64(node.get("order")),
                is_default=bool(node.get("default", False)),
            )
        )

    mangas: list[SuwayomiManga] = []
    for node in mangas_nodes:
        if not isinstance(node, dict):
            continue
        url = str(node.get("url", ""))
        if not url:
            continue
        manga_id = _to_int64(node.get("id"))
        raw_cats = node.get("categories") or {}
        cat_nodes = raw_cats.get("nodes", []) if isinstance(raw_cats, dict) else []
        cat_names = [
            str(c.get("name", "")).strip()
            for c in cat_nodes
            if isinstance(c, dict) and str(c.get("name", "")).strip()
        ]
        raw_chapters = node.get("chapters") or {}
        ch_nodes = raw_chapters.get("nodes", []) if isinstance(raw_chapters, dict) else []
        chapters: list[SuwayomiChapter] = []
        for ch in ch_nodes:
            if not isinstance(ch, dict):
                continue
            ch_url = str(ch.get("url", ""))
            if not ch_url:
                continue
            chapters.append(
                SuwayomiChapter(
                    id=_to_int64(ch.get("id")),
                    url=ch_url,
                    name=str(ch.get("name", "")),
                    scanlator=str(ch["scanlator"]) if ch.get("scanlator") is not None else None,
                    is_read=bool(ch.get("isRead", False)),
                    is_bookmarked=bool(ch.get("isBookmarked", False)),
                    is_downloaded=bool(ch.get("isDownloaded", False)),
                    last_page_read=_to_int64(ch.get("lastPageRead")),
                    chapter_number=float(ch.get("chapterNumber", -1.0)),
                    source_order=_to_int64(ch.get("sourceOrder")),
                    fetched_at_ms=to_epoch_ms(ch.get("fetchedAt")),
                    upload_date_ms=to_epoch_ms(ch.get("uploadDate")),
                    last_read_at_ms=to_epoch_ms(ch.get("lastReadAt")),
                )
            )

        raw_tracks = node.get("trackRecords") or {}
        tr_nodes = raw_tracks.get("nodes", []) if isinstance(raw_tracks, dict) else []
        tracks: list[SuwayomiTrackRecord] = []
        for tr in tr_nodes:
            if not isinstance(tr, dict):
                continue
            tracker_id = _to_int64(tr.get("trackerId"))
            if tracker_id <= 0:
                continue
            tracks.append(
                SuwayomiTrackRecord(
                    id=_to_int64(tr.get("id")),
                    manga_id=_to_int64(tr.get("mangaId"), manga_id),
                    tracker_id=tracker_id,
                    remote_id=_to_int64(tr.get("remoteId")),
                    title=str(tr.get("title") or ""),
                    last_chapter_read=_to_float(tr.get("lastChapterRead"), 0.0),
                    total_chapters=_to_int64(tr.get("totalChapters")),
                    status=_to_int64(tr.get("status")),
                    score=_to_float(tr.get("score"), 0.0),
                    remote_url=str(tr.get("remoteUrl") or ""),
                    start_date=to_epoch_ms(tr.get("startDate")),
                    finish_date=to_epoch_ms(tr.get("finishDate")),
                )
            )

        raw_genre = node.get("genre")
        genres = [str(g) for g in raw_genre if g is not None] if isinstance(raw_genre, list) else []
        raw_source = node.get("source")
        source_obj = raw_source if isinstance(raw_source, dict) else {}
        source_id = _to_int64(node.get("sourceId"))
        if source_id == 0 and source_obj.get("id") is not None:
            source_id = _to_int64(source_obj.get("id"))
        source_name = str(source_obj.get("name") or "")

        mangas.append(
            SuwayomiManga(
                id=manga_id,
                source_id=source_id,
                url=url,
                title=str(node.get("title", "")),
                artist=str(node["artist"]) if node.get("artist") is not None else None,
                author=str(node["author"]) if node.get("author") is not None else None,
                description=str(node["description"]) if node.get("description") is not None else None,
                genre=genres,
                status=_status_to_int(node.get("status")),
                thumbnail_url=str(node["thumbnailUrl"]) if node.get("thumbnailUrl") is not None else None,
                in_library=bool(node.get("inLibrary", True)),
                in_library_at_ms=to_epoch_ms(node.get("inLibraryAt")),
                category_names=cat_names,
                chapters=chapters,
                tracks=tracks,
                source_name=source_name,
                update_strategy=_update_strategy_to_int(node.get("updateStrategy")),
                initialized=bool(node.get("initialized", False)),
            )
        )

    norm_settings_repos = sorted(
        {normalize_repo_url(u) for u in (settings_repos or []) if isinstance(u, str) and normalize_repo_url(u)}
    )
    return SuwayomiLibraryData(
        categories=categories,
        mangas=mangas,
        extension_repos=_merge_extension_stores(extension_stores_nodes, settings_repos),
        extensions=_parse_extensions(extensions_nodes),
        settings_extension_repos=norm_settings_repos,
    )


def build_local_envelope(
    library: SuwayomiLibraryData,
    snapshot: dict[str, Any] | None = None,
    *,
    now_ms: int | None = None,
    device_id: str = "windows-suwayomi",
) -> SyncEnvelopeV1:
    """Convert Suwayomi library state + previous snapshot into a SyncEnvelopeV1.

    Uses snapshot diffing to detect deletions (tombstones) and to avoid bumping
    ``manga.updatedAt`` on chapter reads. On first sync (no prior snapshot),
    local entities with real state receive ``now_ms`` (never ``0``).
    """
    ts = int(time.time() * 1000) if now_ms is None else now_ms
    prev_repos = (snapshot or {}).get("extensionRepos") or {}
    prev_exts = (snapshot or {}).get("extensions") or {}
    prev_cats = (snapshot or {}).get("categories") or {}
    prev_manga = (snapshot or {}).get("manga") or {}

    # Extension repos
    sync_repos: list[SyncExtensionRepoV1] = []
    seen_repos: set[str] = set()
    for repo in library.extension_repos:
        norm_url = normalize_repo_url(repo.index_url)
        if not norm_url:
            continue
        seen_repos.add(norm_url)
        prev_repo = prev_repos.get(norm_url)
        cur_sig = _repo_sig(repo.name, repo.signing_key, repo.is_legacy, repo.extension_list_url)
        if isinstance(prev_repo, dict) and prev_repo.get("sig") == cur_sig:
            updated_at = _to_int64(prev_repo.get("updatedAt"), ts)
        else:
            updated_at = ts
        sync_repos.append(
            SyncExtensionRepoV1(
                indexUrl=norm_url,
                name=repo.name,
                signingKey=repo.signing_key,
                isLegacy=repo.is_legacy,
                extensionListUrl=repo.extension_list_url,
                updatedAt=updated_at,
            )
        )

    deleted_repos: list[SyncExtensionRepoTombstoneV1] = []
    if library.extension_repos_fetched:
        for prev_url in prev_repos.keys():
            norm_prev = normalize_repo_url(prev_url)
            if norm_prev and norm_prev not in seen_repos:
                deleted_repos.append(SyncExtensionRepoTombstoneV1(indexUrl=norm_prev, deletedAt=ts))

    # Installed extensions (only export is_installed == True)
    sync_exts: list[SyncExtensionV1] = []
    seen_exts: set[str] = set()
    for ext in library.extensions:
        if not ext.is_installed:
            continue
        pkg = normalize_pkg_name(ext.pkg_name)
        if not pkg:
            continue
        seen_exts.add(pkg)
        prev_ext = prev_exts.get(pkg)
        repo_url = ext.store_index_url or (normalize_repo_url(ext.repo) if ext.repo else None)
        cur_sig = _extension_sig(ext.name, ext.lang, repo_url, ext.version_code)
        if isinstance(prev_ext, dict) and prev_ext.get("sig") == cur_sig:
            updated_at = _to_int64(prev_ext.get("updatedAt"), ts)
        else:
            updated_at = ts
        sync_exts.append(
            SyncExtensionV1(
                pkgName=pkg,
                name=ext.name,
                lang=ext.lang,
                repoUrl=repo_url,
                versionCode=ext.version_code,
                updatedAt=updated_at,
            )
        )

    deleted_exts: list[SyncExtensionTombstoneV1] = []
    if library.extensions_fetched:
        for prev_pkg in prev_exts.keys():
            norm_prev = normalize_pkg_name(prev_pkg)
            if norm_prev and norm_prev not in seen_exts:
                deleted_exts.append(SyncExtensionTombstoneV1(pkgName=norm_prev, deletedAt=ts))

    # Categories
    sync_categories: list[SyncCategoryV1] = []
    seen_cats: set[str] = set()
    for cat in library.categories:
        if cat.is_default:
            continue
        seen_cats.add(cat.name)
        prev_cat = prev_cats.get(cat.name)
        if isinstance(prev_cat, dict) and prev_cat.get("order") == cat.order:
            updated_at = _to_int64(prev_cat.get("updatedAt"), ts)
        else:
            updated_at = ts
        sync_categories.append(
            SyncCategoryV1(
                name=cat.name,
                order=cat.order,
                flags=0,
                shelfKind=None,
                isHiddenVault=None,
                updatedAt=updated_at,
            )
        )

    deleted_categories: list[SyncCategoryTombstoneV1] = []
    for prev_name in prev_cats.keys():
        if prev_name not in seen_cats:
            deleted_categories.append(SyncCategoryTombstoneV1(name=prev_name, deletedAt=ts))

    # Manga, chapters, history, tracks, and sources
    sync_manga: list[SyncMangaV1] = []
    seen_manga: set[str] = set()
    sources_by_id: dict[int, str] = {}
    for m in library.mangas:
        mkey = _manga_key_str(m.source_id, m.url)
        seen_manga.add(mkey)
        prev_src_name = sources_by_id.get(m.source_id, "")
        if m.source_name.strip() or m.source_id not in sources_by_id:
            sources_by_id[m.source_id] = m.source_name if m.source_name.strip() else prev_src_name
        prev_entry = prev_manga.get(mkey) if isinstance(prev_manga.get(mkey), dict) else None
        prev_chapters = (prev_entry or {}).get("chapters") or {}
        prev_tracks = (prev_entry or {}).get("tracks") or {}

        chapters: list[SyncChapterV1] = []
        history: list[SyncHistoryV1] = []
        for ch in m.chapters:
            prev_ch = prev_chapters.get(ch.url)
            cur_sig = _chapter_sig(ch.is_read, ch.is_bookmarked, ch.last_page_read)
            has_state = bool(ch.is_read or ch.is_bookmarked or ch.last_page_read > 0)
            if isinstance(prev_ch, dict):
                if prev_ch.get("sig") == cur_sig:
                    last_mod = _to_int64(prev_ch.get("lastModifiedAt"), 0)
                else:
                    last_mod = ts
            else:
                last_mod = ts if has_state else 0
            chapters.append(
                SyncChapterV1(
                    url=ch.url,
                    name=ch.name,
                    scanlator=ch.scanlator,
                    read=ch.is_read,
                    bookmark=ch.is_bookmarked,
                    lastPageRead=ch.last_page_read,
                    chapterNumber=ch.chapter_number,
                    sourceOrder=ch.source_order,
                    dateFetch=ch.fetched_at_ms,
                    dateUpload=ch.upload_date_ms,
                    lastModifiedAt=last_mod,
                )
            )
            if ch.last_read_at_ms > 0:
                history.append(
                    SyncHistoryV1(
                        chapterUrl=ch.url,
                        lastRead=ch.last_read_at_ms,
                        readDuration=0,
                    )
                )

        tracks: list[SyncTrackV1] = []
        for tr in m.tracks:
            tr_key = str(tr.tracker_id)
            prev_tr = prev_tracks.get(tr_key)
            cur_tr_sig = _track_sig(
                tr.remote_id,
                tr.last_chapter_read,
                tr.total_chapters,
                tr.status,
                tr.score,
                tr.start_date,
                tr.finish_date,
            )
            if isinstance(prev_tr, dict) and prev_tr.get("sig") == cur_tr_sig:
                tr_updated = _to_int64(prev_tr.get("updatedAt"), ts)
            else:
                tr_updated = ts
            tracks.append(
                SyncTrackV1(
                    trackerId=tr.tracker_id,
                    remoteId=tr.remote_id,
                    title=tr.title,
                    lastChapterRead=tr.last_chapter_read,
                    totalChapters=tr.total_chapters,
                    status=tr.status,
                    score=tr.score,
                    remoteUrl=tr.remote_url,
                    startDate=tr.start_date,
                    finishDate=tr.finish_date,
                    updatedAt=tr_updated,
                )
            )

        candidate = SyncMangaV1(
            source=m.source_id,
            url=m.url,
            title=m.title,
            artist=m.artist,
            author=m.author,
            description=m.description,
            genre=list(m.genre),
            status=m.status,
            thumbnailUrl=m.thumbnail_url,
            favorite=m.in_library,
            dateAdded=m.in_library_at_ms,
            viewerFlags=0,
            chapterFlags=0,
            categories=list(m.category_names),
            updatedAt=0,
            chapters=chapters,
            history=history,
            tracks=tracks,
            updateStrategy=m.update_strategy,
            initialized=m.initialized,
        )
        cur_meta_sig = _manga_meta_sig(candidate)
        if prev_entry is not None and prev_entry.get("metaSig") == cur_meta_sig:
            candidate.updatedAt = _to_int64(prev_entry.get("updatedAt"), 0)
        elif prev_entry is not None:
            # Only metadata/category changes bump manga.updatedAt; chapter reads never do.
            candidate.updatedAt = ts
        else:
            if m.in_library_at_ms > 0:
                candidate.updatedAt = m.in_library_at_ms
            else:
                candidate.updatedAt = ts if m.in_library else 0
        sync_manga.append(candidate)

    deleted_manga: list[SyncMangaTombstoneV1] = []
    for prev_key in prev_manga.keys():
        if prev_key not in seen_manga and "|" in prev_key:
            src_str, url = prev_key.split("|", 1)
            deleted_manga.append(
                SyncMangaTombstoneV1(source=_to_int64(src_str), url=url, deletedAt=ts)
            )

    return SyncEnvelopeV1(
        schemaVersion=1,
        updatedAt=ts,
        lastWriterDeviceId=device_id,
        lastWriterPlatform="windows",
        categories=sync_categories,
        deletedCategories=deleted_categories,
        manga=sync_manga,
        deletedManga=deleted_manga,
        extensionRepos=sync_repos,
        deletedExtensionRepos=deleted_repos,
        extensions=sync_exts,
        deletedExtensions=deleted_exts,
        sources=[
            SyncSourceV1(sourceId=src_id, name=sources_by_id[src_id])
            for src_id in sorted(sources_by_id.keys())
        ],
    )


def build_snapshot_from_envelope(envelope: SyncEnvelopeV1, synced_at_ms: int) -> dict[str, Any]:
    repos: dict[str, Any] = {}
    for repo in envelope.extensionRepos:
        norm_url = normalize_repo_url(repo.indexUrl)
        if norm_url:
            repos[norm_url] = {
                "sig": _repo_sig(repo.name, repo.signingKey, repo.isLegacy, repo.extensionListUrl),
                "updatedAt": repo.updatedAt,
            }

    exts: dict[str, Any] = {}
    for ext in envelope.extensions:
        pkg = normalize_pkg_name(ext.pkgName)
        if pkg:
            exts[pkg] = {
                "sig": _extension_sig(ext.name, ext.lang, ext.repoUrl, ext.versionCode),
                "updatedAt": ext.updatedAt,
            }

    cats: dict[str, Any] = {}
    for cat in envelope.categories:
        cats[cat.name] = {"order": cat.order, "updatedAt": cat.updatedAt}

    mangas: dict[str, Any] = {}
    for m in envelope.manga:
        chapters: dict[str, Any] = {}
        for ch in m.chapters:
            chapters[ch.url] = {
                "sig": _chapter_sig(ch.read, ch.bookmark, ch.lastPageRead),
                "lastModifiedAt": ch.lastModifiedAt,
            }
        tracks: dict[str, Any] = {}
        for tr in m.tracks:
            tracks[str(tr.trackerId)] = {
                "sig": _track_sig(
                    tr.remoteId,
                    tr.lastChapterRead,
                    tr.totalChapters,
                    tr.status,
                    tr.score,
                    tr.startDate,
                    tr.finishDate,
                ),
                "updatedAt": tr.updatedAt,
            }
        mangas[_manga_key_str(m.source, m.url)] = {
            "metaSig": _manga_meta_sig(m),
            "updatedAt": m.updatedAt,
            "chapters": chapters,
            "tracks": tracks,
        }

    return {
        "schemaVersion": 1,
        "lastSyncedAtMs": synced_at_ms,
        "extensionRepos": repos,
        "extensions": exts,
        "extensionStorePriority": list(envelope.extensionStorePriority),
        "extensionStorePriorityUpdatedAt": envelope.extensionStorePriorityUpdatedAt,
        "categories": cats,
        "manga": mangas,
    }


def build_snapshot_from_library(
    library: SuwayomiLibraryData,
    synced_at_ms: int,
    merged_envelope: SyncEnvelopeV1 | None = None,
    prev_snapshot: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Build a tombstone-safe snapshot from ACTUAL post-sync local Suwayomi state.

    Entities that exist in ``merged_envelope`` but failed to import/install or are
    otherwise absent locally are NEVER included, preventing false deletion
    tombstones on the next sync cycle. If a sub-fetch failed (``*_fetched=False``),
    prior snapshot entries for that entity type are preserved verbatim.
    """
    env_repos = {normalize_repo_url(r.indexUrl): r for r in (merged_envelope.extensionRepos if merged_envelope else [])}
    env_exts = {normalize_pkg_name(e.pkgName): e for e in (merged_envelope.extensions if merged_envelope else [])}
    env_cats = {c.name: c for c in (merged_envelope.categories if merged_envelope else [])}
    env_manga = {(m.source, m.url): m for m in (merged_envelope.manga if merged_envelope else [])}

    if library.extension_repos_fetched:
        repos: dict[str, Any] = {}
        for repo in library.extension_repos:
            norm_url = normalize_repo_url(repo.index_url)
            if not norm_url:
                continue
            matched = env_repos.get(norm_url)
            repos[norm_url] = {
                "sig": _repo_sig(repo.name, repo.signing_key, repo.is_legacy, repo.extension_list_url),
                "updatedAt": matched.updatedAt if matched is not None and matched.updatedAt > 0 else synced_at_ms,
            }
    else:
        repos = dict((prev_snapshot or {}).get("extensionRepos") or {})

    if library.extensions_fetched:
        exts: dict[str, Any] = {}
        for ext in library.extensions:
            if not ext.is_installed:
                continue
            pkg = normalize_pkg_name(ext.pkg_name)
            if not pkg:
                continue
            matched_ext = env_exts.get(pkg)
            repo_url = ext.store_index_url or (normalize_repo_url(ext.repo) if ext.repo else None)
            exts[pkg] = {
                "sig": _extension_sig(ext.name, ext.lang, repo_url, ext.version_code),
                "updatedAt": (
                    matched_ext.updatedAt if matched_ext is not None and matched_ext.updatedAt > 0 else synced_at_ms
                ),
            }
    else:
        exts = dict((prev_snapshot or {}).get("extensions") or {})

    cats: dict[str, Any] = {}
    for cat in library.categories:
        if cat.is_default:
            continue
        matched_cat = env_cats.get(cat.name)
        cats[cat.name] = {
            "order": cat.order,
            "updatedAt": (
                matched_cat.updatedAt if matched_cat is not None and matched_cat.updatedAt > 0 else synced_at_ms
            ),
        }

    mangas: dict[str, Any] = {}
    for m in library.mangas:
        if not m.in_library:
            continue
        matched_m = env_manga.get((m.source_id, m.url))
        matched_chapters = {c.url: c for c in matched_m.chapters} if matched_m is not None else {}
        matched_tracks = {t.trackerId: t for t in matched_m.tracks} if matched_m is not None else {}

        chapters: dict[str, Any] = {}
        for ch in m.chapters:
            cur_sig = _chapter_sig(ch.is_read, ch.is_bookmarked, ch.last_page_read)
            has_state = bool(ch.is_read or ch.is_bookmarked or ch.last_page_read > 0)
            matched_ch = matched_chapters.get(ch.url)
            if (
                matched_ch is not None
                and _chapter_sig(matched_ch.read, matched_ch.bookmark, matched_ch.lastPageRead) == cur_sig
            ):
                last_mod = matched_ch.lastModifiedAt
            else:
                last_mod = synced_at_ms if has_state else 0
            chapters[ch.url] = {"sig": cur_sig, "lastModifiedAt": last_mod}

        tracks: dict[str, Any] = {}
        for tr in m.tracks:
            cur_tr_sig = _track_sig(
                tr.remote_id,
                tr.last_chapter_read,
                tr.total_chapters,
                tr.status,
                tr.score,
                tr.start_date,
                tr.finish_date,
            )
            matched_tr = matched_tracks.get(tr.tracker_id)
            if matched_tr is not None and matched_tr.updatedAt > 0:
                tr_updated = matched_tr.updatedAt
            else:
                tr_updated = synced_at_ms
            tracks[str(tr.tracker_id)] = {"sig": cur_tr_sig, "updatedAt": tr_updated}

        local_candidate = SyncMangaV1(
            source=m.source_id,
            url=m.url,
            title=m.title,
            artist=m.artist,
            author=m.author,
            description=m.description,
            genre=list(m.genre),
            status=m.status,
            thumbnailUrl=m.thumbnail_url,
            favorite=m.in_library,
            categories=list(m.category_names),
            updateStrategy=m.update_strategy,
            initialized=m.initialized,
        )
        m_updated = (
            matched_m.updatedAt
            if matched_m is not None and matched_m.updatedAt > 0
            else (m.in_library_at_ms if m.in_library_at_ms > 0 else synced_at_ms)
        )
        mangas[_manga_key_str(m.source_id, m.url)] = {
            "metaSig": _manga_meta_sig(local_candidate),
            "updatedAt": m_updated,
            "chapters": chapters,
            "tracks": tracks,
        }

    return {
        "schemaVersion": 1,
        "lastSyncedAtMs": synced_at_ms,
        "extensionRepos": repos,
        "extensions": exts,
        "extensionStorePriority": list(merged_envelope.extensionStorePriority) if merged_envelope else [],
        "extensionStorePriorityUpdatedAt": (
            merged_envelope.extensionStorePriorityUpdatedAt if merged_envelope else 0
        ),
        "categories": cats,
        "manga": mangas,
    }


def plan_suwayomi_updates(
    library: SuwayomiLibraryData,
    merged: SyncEnvelopeV1,
) -> SuwayomiApplyPlan:
    """Compute idempotent Suwayomi mutations required to reflect merged state."""
    plan = SuwayomiApplyPlan()

    # Extension repos
    if library.extension_repos_fetched:
        local_repo_urls = {
            normalize_repo_url(r.index_url) for r in library.extension_repos if normalize_repo_url(r.index_url)
        }
        deleted_repo_urls = {
            normalize_repo_url(tb.indexUrl) for tb in merged.deletedExtensionRepos if normalize_repo_url(tb.indexUrl)
        }
        for repo in merged.extensionRepos:
            norm = normalize_repo_url(repo.indexUrl)
            if norm and norm not in local_repo_urls and norm not in deleted_repo_urls:
                plan.repos_to_add.append(norm)
        for norm in sorted(local_repo_urls):
            if norm in deleted_repo_urls:
                plan.repos_to_remove.append(norm)

    # Installed extensions
    if library.extensions_fetched:
        local_installed_pkgs = {
            normalize_pkg_name(e.pkg_name)
            for e in library.extensions
            if e.is_installed and normalize_pkg_name(e.pkg_name)
        }
        deleted_ext_pkgs = {
            normalize_pkg_name(tb.pkgName) for tb in merged.deletedExtensions if normalize_pkg_name(tb.pkgName)
        }
        for ext in merged.extensions:
            pkg = normalize_pkg_name(ext.pkgName)
            if pkg and pkg not in local_installed_pkgs and pkg not in deleted_ext_pkgs:
                plan.extensions_to_install.append(pkg)
        for pkg in sorted(local_installed_pkgs):
            if pkg in deleted_ext_pkgs:
                plan.extensions_to_uninstall.append(pkg)

    # Categories
    local_cats_by_name = {c.name: c for c in library.categories}
    deleted_cat_names = {tb.name for tb in merged.deletedCategories}

    for cat in merged.categories:
        existing = local_cats_by_name.get(cat.name)
        if existing is None and cat.name not in deleted_cat_names:
            plan.categories_to_create.append(cat.name)
        elif (
            existing is not None
            and not existing.is_default
            and cat.name not in deleted_cat_names
            and cat.order > 0
            and cat.order != existing.order
        ):
            plan.category_order_updates.append((existing.id, cat.order))

    for cat in library.categories:
        if not cat.is_default and cat.name in deleted_cat_names:
            plan.category_ids_to_delete.append(cat.id)

    # Manga, chapters, tracks
    local_manga_by_key = {(m.source_id, m.url): m for m in library.mangas}
    deleted_manga_keys = {(tb.source, tb.url) for tb in merged.deletedManga}

    for key, lm in local_manga_by_key.items():
        if key in deleted_manga_keys and lm.in_library:
            plan.manga_in_library_updates.append((lm.id, False))

    for sm in merged.manga:
        key = (sm.source, sm.url)
        lm = local_manga_by_key.get(key)
        if lm is None:
            if sm.favorite and key not in deleted_manga_keys:
                plan.missing_manga_to_import.append(sm)
            continue

        if bool(sm.favorite) != bool(lm.in_library):
            plan.manga_in_library_updates.append((lm.id, bool(sm.favorite)))

        local_cat_set = set(lm.category_names)
        merged_cat_set = {c for c in sm.categories if c not in deleted_cat_names}
        to_add = sorted(merged_cat_set - local_cat_set)
        to_remove = sorted(local_cat_set - merged_cat_set)
        if to_add or to_remove:
            plan.manga_category_updates.append((lm.id, to_add, to_remove))

        local_ch_by_url = {c.url: c for c in lm.chapters}
        missing_any_chapter = False
        for sc in sm.chapters:
            lc = local_ch_by_url.get(sc.url)
            if lc is None:
                missing_any_chapter = True
                continue
            if (
                bool(sc.read) != bool(lc.is_read)
                or bool(sc.bookmark) != bool(lc.is_bookmarked)
                or int(sc.lastPageRead) != int(lc.last_page_read)
            ):
                plan.chapter_updates.append(
                    {
                        "id": lc.id,
                        "isRead": bool(sc.read),
                        "isBookmarked": bool(sc.bookmark),
                        "lastPageRead": int(sc.lastPageRead),
                    }
                )
        if missing_any_chapter:
            plan.manga_ids_needing_chapter_fetch.append(lm.id)

        local_tracks_by_id = {t.tracker_id: t for t in lm.tracks}
        for st in sm.tracks:
            if st.remoteId <= 0:
                continue
            lt = local_tracks_by_id.get(st.trackerId)
            if lt is None:
                plan.track_updates.append((lm.id, st))
            elif (
                lt.status != st.status
                or abs(lt.last_chapter_read - st.lastChapterRead) > 1e-6
                or (st.startDate > 0 and lt.start_date != st.startDate)
                or (st.finishDate > 0 and lt.finish_date != st.finishDate)
            ):
                plan.track_updates.append((lm.id, st))

    return plan


class SuwayomiClient:
    """GraphQL + REST client for a local Suwayomi-Server instance."""

    def __init__(
        self,
        base_url: str = "http://127.0.0.1:4567",
        auth_mode: str = "NONE",
        username: str = "",
        password: str = "",
        *,
        timeout: int = 30,
        graphql_caller: GraphQLCaller | None = None,
        multipart_caller: MultipartCaller | None = None,
        binary_get_caller: BinaryGetCaller | None = None,
    ) -> None:
        self.base_url = normalize_base_url(base_url)
        self.graphql_url = normalize_graphql_url(base_url)
        self.auth_mode = (auth_mode or "NONE").strip().upper()
        self.username = username
        self.password = password
        self.timeout = timeout
        self._access_token: str | None = None
        self._refresh_token: str | None = None
        self._custom_caller = graphql_caller
        self._custom_multipart_caller = multipart_caller
        self._custom_binary_get_caller = binary_get_caller

    def _build_headers(self, content_type: str = "application/json") -> dict[str, str]:
        headers = {"Accept": "application/json"}
        if content_type:
            headers["Content-Type"] = content_type
        if self.auth_mode == "SIMPLE_LOGIN" and self.username:
            token = base64.b64encode(f"{self.username}:{self.password}".encode("utf-8")).decode("ascii")
            headers["Authorization"] = f"Basic {token}"
        elif self.auth_mode == "UI_LOGIN" and self._access_token:
            headers["Authorization"] = f"Bearer {self._access_token}"
        return headers

    def _post_graphql(
        self,
        query: str,
        variables: dict[str, Any] | None = None,
        skip_auth: bool = False,
    ) -> dict[str, Any]:
        if self._custom_caller is not None:
            return self._custom_caller(query, variables)

        headers = (
            {"Content-Type": "application/json", "Accept": "application/json"}
            if skip_auth
            else self._build_headers()
        )
        body = json.dumps({"query": query, "variables": variables or {}}).encode("utf-8")
        req = urllib.request.Request(url=self.graphql_url, data=body, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                raw = resp.read()
        except urllib.error.HTTPError as exc:
            if exc.code == 401 and self.auth_mode == "UI_LOGIN" and not skip_auth and self._refresh_token:
                self._refresh_ui_login()
                return self._post_graphql(query, variables, skip_auth=False)
            raise SuwayomiError(
                f"Suwayomi-Server returned HTTP {exc.code} at {self.graphql_url}. "
                "Check authMode, username, and password in config.json."
            ) from exc
        except urllib.error.URLError as exc:
            raise SuwayomiError(
                f"Could not reach Suwayomi-Server at {self.graphql_url}. "
                "Make sure Suwayomi-Server is running and try again."
            ) from exc

        payload = json.loads(raw.decode("utf-8"))
        if payload.get("errors"):
            first = payload["errors"][0]
            msg = first.get("message", "Unknown GraphQL error") if isinstance(first, dict) else str(first)
            raise SuwayomiError(f"Suwayomi GraphQL error: {msg}")
        data = payload.get("data")
        return data if isinstance(data, dict) else {}

    def _post_multipart(self, path: str, body: bytes, content_type: str) -> tuple[int, bytes]:
        url = f"{self.base_url}{path}"
        headers = self._build_headers(content_type=content_type)
        if self._custom_multipart_caller is not None:
            return self._custom_multipart_caller(url, headers, body, max(self.timeout, 120))

        req = urllib.request.Request(url=url, data=body, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=max(self.timeout, 120)) as resp:
                return resp.status, resp.read()
        except urllib.error.HTTPError as exc:
            if exc.code == 401 and self.auth_mode == "UI_LOGIN" and self._refresh_token:
                self._refresh_ui_login()
                retry_headers = self._build_headers(content_type=content_type)
                retry_req = urllib.request.Request(url=url, data=body, headers=retry_headers, method="POST")
                with urllib.request.urlopen(retry_req, timeout=max(self.timeout, 120)) as resp:
                    return resp.status, resp.read()
            err_body = exc.read() if exc.fp is not None else b""
            return exc.code, err_body
        except urllib.error.URLError as exc:
            raise SuwayomiError(f"Could not reach Suwayomi-Server at {url}: {exc.reason}") from exc

    def _ensure_ui_login(self) -> None:
        if self.auth_mode != "UI_LOGIN" or self._custom_caller is not None:
            return
        if self._access_token:
            return
        if not self.username:
            raise SuwayomiError("Suwayomi authMode is UI_LOGIN but suwayomiUsername is empty.")
        mutation = """
        mutation Login($input: LoginInput!) {
          login(input: $input) {
            accessToken
            refreshToken
          }
        }
        """
        data = self._post_graphql(
            mutation,
            {"input": {"username": self.username, "password": self.password}},
            skip_auth=True,
        )
        login_res = data.get("login") or {}
        self._access_token = login_res.get("accessToken")
        self._refresh_token = login_res.get("refreshToken")
        if not self._access_token:
            raise SuwayomiError("Suwayomi UI_LOGIN did not return an accessToken.")

    def _refresh_ui_login(self) -> None:
        mutation = """
        mutation RefreshToken($input: RefreshTokenInput!) {
          refreshToken(input: $input) {
            accessToken
          }
        }
        """
        data = self._post_graphql(
            mutation,
            {"input": {"refreshToken": self._refresh_token}},
            skip_auth=True,
        )
        refresh_res = data.get("refreshToken") or {}
        new_token = refresh_res.get("accessToken")
        if new_token:
            self._access_token = new_token

    def check_health(self) -> str:
        """Verify Suwayomi GraphQL connectivity and return server version string."""
        self._ensure_ui_login()
        data = self._post_graphql("query { aboutServer { version name } }")
        about = data.get("aboutServer") or {}
        name = about.get("name") or "Suwayomi-Server"
        version = about.get("version") or "unknown"
        return f"{name} {version}"

    def fetch_extension_repos(self) -> tuple[list[SuwayomiExtensionStore], list[str]]:
        """Query both extensionStores and settings.extensionRepos/extensionStores."""
        self._ensure_ui_login()
        store_nodes: list[dict[str, Any]] = []
        settings_urls: list[str] = []

        try:
            data = self._post_graphql(
                """
                query TachiMeowmiExtensionRepos {
                  extensionStores {
                    nodes {
                      indexUrl
                      name
                      signingKey
                      isLegacy
                      extensionListUrl
                    }
                  }
                  settings {
                    extensionRepos
                    extensionStores
                  }
                }
                """
            )
            store_nodes = ((data.get("extensionStores") or {}).get("nodes")) or []
            settings = data.get("settings") or {}
            raw_repos = settings.get("extensionRepos") or []
            raw_stores = settings.get("extensionStores") or []
            if isinstance(raw_repos, list):
                settings_urls.extend(str(u) for u in raw_repos if isinstance(u, str))
            if isinstance(raw_stores, list):
                settings_urls.extend(str(u) for u in raw_stores if isinstance(u, str))
        except SuwayomiError:
            # Fallback for servers that only expose settings.extensionRepos
            data = self._post_graphql(
                """
                query TachiMeowmiSettingsRepos {
                  settings {
                    extensionRepos
                  }
                }
                """
            )
            raw_repos = (data.get("settings") or {}).get("extensionRepos") or []
            if isinstance(raw_repos, list):
                settings_urls = [str(u) for u in raw_repos if isinstance(u, str)]

        norm_settings = sorted({normalize_repo_url(u) for u in settings_urls if normalize_repo_url(u)})
        return _merge_extension_stores(store_nodes, settings_urls), norm_settings

    def add_extension_repo(
        self,
        index_url: str,
        current_settings_repos: list[str] | None = None,
    ) -> tuple[bool, str | None]:
        """Add an extension repo via addExtensionStore with fallback to setSettings.extensionRepos."""
        self._ensure_ui_login()
        norm_url = normalize_repo_url(index_url)
        if not norm_url:
            return False, "Empty extension repo URL."

        mutation = """
        mutation AddExtensionStore($input: AddExtensionStoreInput!) {
          addExtensionStore(input: $input) {
            extensionStore {
              indexUrl
              name
              signingKey
              isLegacy
              extensionListUrl
            }
          }
        }
        """
        try:
            self._post_graphql(mutation, {"input": {"indexUrl": norm_url}})
            return True, None
        except SuwayomiError as add_exc:
            # Fallback to legacy settings.extensionRepos list
            existing = {normalize_repo_url(u) for u in (current_settings_repos or []) if normalize_repo_url(u)}
            if current_settings_repos is None:
                try:
                    _, fetched = self.fetch_extension_repos()
                    existing.update(fetched)
                except SuwayomiError:
                    pass
            existing.add(norm_url)
            set_mutation = """
            mutation SetExtensionRepos($input: SetSettingsInput!) {
              setSettings(input: $input) {
                settings {
                  extensionRepos
                }
              }
            }
            """
            try:
                self._post_graphql(
                    set_mutation,
                    {"input": {"settings": {"extensionRepos": sorted(existing)}}},
                )
                return True, f"Added legacy repo via settings fallback ({norm_url})"
            except SuwayomiError as set_exc:
                return False, f"Failed to add extension repo {norm_url}: {add_exc}; fallback failed: {set_exc}"

    def remove_extension_repo(
        self,
        index_url: str,
        current_settings_repos: list[str] | None = None,
    ) -> tuple[bool, str | None]:
        """Remove an extension repo via removeExtensionStore and update settings.extensionRepos."""
        self._ensure_ui_login()
        norm_url = normalize_repo_url(index_url)
        if not norm_url:
            return False, None

        removed_any = False
        errors: list[str] = []

        mutation = """
        mutation RemoveExtensionStore($input: RemoveExtensionStoreInput!) {
          removeExtensionStore(input: $input) {
            extensionStore {
              indexUrl
            }
          }
        }
        """
        try:
            self._post_graphql(mutation, {"input": {"indexUrl": norm_url}})
            removed_any = True
        except SuwayomiError as exc:
            errors.append(str(exc))

        existing = {normalize_repo_url(u) for u in (current_settings_repos or []) if normalize_repo_url(u)}
        if norm_url in existing:
            existing.discard(norm_url)
            set_mutation = """
            mutation SetExtensionRepos($input: SetSettingsInput!) {
              setSettings(input: $input) {
                settings {
                  extensionRepos
                }
              }
            }
            """
            try:
                self._post_graphql(
                    set_mutation,
                    {"input": {"settings": {"extensionRepos": sorted(existing)}}},
                )
                removed_any = True
            except SuwayomiError as exc:
                errors.append(str(exc))

        if removed_any:
            return True, None
        if errors:
            return False, f"Failed to remove extension repo {norm_url}: {'; '.join(errors)}"
        return True, None

    def fetch_extensions(self) -> list[SuwayomiExtension]:
        self._ensure_ui_login()
        query = """
        query TachiMeowmiExtensions {
          extensions {
            nodes {
              pkgName
              name
              repo
              storeIndexUrl
              versionName
              versionCode
              lang
              isInstalled
              isObsolete
              hasUpdate
            }
          }
        }
        """
        data = self._post_graphql(query)
        nodes = ((data.get("extensions") or {}).get("nodes")) or []
        return _parse_extensions(nodes)

    def refresh_extensions_index(self) -> None:
        self._ensure_ui_login()
        mutation = """
        mutation FetchExtensions($input: FetchExtensionsInput!) {
          fetchExtensions(input: $input) {
            extensions {
              pkgName
            }
          }
        }
        """
        self._post_graphql(mutation, {"input": {}})

    def install_extension(self, pkg_name: str) -> None:
        self._ensure_ui_login()
        mutation = """
        mutation InstallExtension($input: UpdateExtensionInput!) {
          updateExtension(input: $input) {
            extension {
              pkgName
              isInstalled
            }
          }
        }
        """
        self._post_graphql(
            mutation,
            {"input": {"id": normalize_pkg_name(pkg_name), "patch": {"install": True}}},
        )

    def uninstall_extension(self, pkg_name: str) -> None:
        self._ensure_ui_login()
        mutation = """
        mutation UninstallExtension($input: UpdateExtensionInput!) {
          updateExtension(input: $input) {
            extension {
              pkgName
              isInstalled
            }
          }
        }
        """
        self._post_graphql(
            mutation,
            {"input": {"id": normalize_pkg_name(pkg_name), "patch": {"uninstall": True}}},
        )

    def fetch_library(self, *, include_extensions: bool = True) -> SuwayomiLibraryData:
        self._ensure_ui_login()
        query = """
        query TachiMeowmiLibrary {
          categories {
            nodes {
              id
              name
              order
              default
            }
          }
          mangas(condition: { inLibrary: true }) {
            nodes {
              id
              sourceId
              url
              title
              artist
              author
              description
              genre
              status
              thumbnailUrl
              inLibrary
              inLibraryAt
              initialized
              updateStrategy
              source {
                id
                name
              }
              categories {
                nodes {
                  name
                }
              }
              chapters {
                nodes {
                  id
                  url
                  name
                  scanlator
                  isRead
                  isBookmarked
                  isDownloaded
                  lastPageRead
                  chapterNumber
                  sourceOrder
                  fetchedAt
                  uploadDate
                  lastReadAt
                }
              }
              trackRecords {
                nodes {
                  id
                  mangaId
                  trackerId
                  remoteId
                  title
                  lastChapterRead
                  totalChapters
                  status
                  score
                  remoteUrl
                  startDate
                  finishDate
                }
              }
            }
          }
        }
        """
        data = self._post_graphql(query)
        cat_nodes = ((data.get("categories") or {}).get("nodes")) or []
        manga_nodes = ((data.get("mangas") or {}).get("nodes")) or []
        library = parse_library_response(cat_nodes, manga_nodes)

        if include_extensions:
            try:
                repos, settings_repos = self.fetch_extension_repos()
                library.extension_repos = repos
                library.settings_extension_repos = settings_repos
                library.extension_repos_fetched = True
            except SuwayomiError:
                library.extension_repos_fetched = False
            try:
                library.extensions = self.fetch_extensions()
                library.extensions_fetched = True
            except SuwayomiError:
                library.extensions_fetched = False
        else:
            library.extension_repos_fetched = False
            library.extensions_fetched = False
        return library

    def find_existing_mangas(self, keys: list[tuple[int, str]]) -> dict[tuple[int, str], SuwayomiManga]:
        """Look up whether missing favorite manga already exist in Suwayomi DB with inLibrary=False."""
        self._ensure_ui_login()
        found: dict[tuple[int, str], SuwayomiManga] = {}
        if not keys:
            return found

        query = """
        query FindManga($sourceId: LongString!, $url: String!) {
          mangas(condition: { sourceId: $sourceId, url: $url }) {
            nodes {
              id
              sourceId
              url
              title
              inLibrary
            }
          }
        }
        """
        for source_id, url in keys:
            try:
                data = self._post_graphql(query, {"sourceId": str(source_id), "url": url})
            except SuwayomiError:
                continue
            nodes = ((data.get("mangas") or {}).get("nodes")) or []
            for node in nodes:
                if not isinstance(node, dict):
                    continue
                node_url = str(node.get("url") or "")
                node_src = _to_int64(node.get("sourceId"))
                if (node_src, node_url) == (source_id, url):
                    found[(source_id, url)] = SuwayomiManga(
                        id=_to_int64(node.get("id")),
                        source_id=node_src,
                        url=node_url,
                        title=str(node.get("title") or ""),
                        in_library=bool(node.get("inLibrary", False)),
                    )
                    break
        return found

    def set_manga_in_library(self, manga_id: int, in_library: bool) -> None:
        self._ensure_ui_login()
        mutation = """
        mutation UpdateManga($input: UpdateMangaInput!) {
          updateManga(input: $input) {
            manga {
              id
              inLibrary
            }
          }
        }
        """
        self._post_graphql(
            mutation,
            {"input": {"id": manga_id, "patch": {"inLibrary": bool(in_library)}}},
        )

    def import_backup_gz(self, payload_gz: bytes) -> None:
        """Upload a gzipped Mihon .tachibk backup to Suwayomi REST import endpoint."""
        self._ensure_ui_login()
        body, content_type = build_multipart_form_data(
            BACKUP_UPLOAD_FIELD,
            BACKUP_UPLOAD_FILENAME,
            payload_gz,
            content_type="application/gzip",
        )
        status, resp_body = self._post_multipart("/api/v1/backup/import/file", body, content_type)
        if status not in {200, 201, 202, 204}:
            detail = resp_body.decode("utf-8", errors="replace")[:300]
            raise SuwayomiError(f"Suwayomi backup import failed (HTTP {status}): {detail}")

    def fetch_chapter_with_manga(self, chapter_id: int) -> tuple[SuwayomiManga, SuwayomiChapter]:
        """Fetch a single chapter and its parent manga metadata via GraphQL."""
        self._ensure_ui_login()
        query = """
        query TachiMeowmiChapterWithManga($id: Int!) {
          chapter(id: $id) {
            id
            url
            name
            scanlator
            isRead
            isBookmarked
            isDownloaded
            lastPageRead
            chapterNumber
            sourceOrder
            fetchedAt
            uploadDate
            lastReadAt
            manga {
              id
              sourceId
              url
              title
              source {
                id
                name
              }
            }
          }
        }
        """
        data = self._post_graphql(query, {"id": int(chapter_id)})
        ch = data.get("chapter")
        if not isinstance(ch, dict) or not str(ch.get("url") or ""):
            raise SuwayomiError(f"Chapter {chapter_id} not found in Suwayomi.")
        m = ch.get("manga")
        if not isinstance(m, dict) or not str(m.get("url") or ""):
            raise SuwayomiError(f"Parent manga for chapter {chapter_id} not found in Suwayomi.")
        raw_source = m.get("source")
        source_obj = raw_source if isinstance(raw_source, dict) else {}
        source_id = _to_int64(m.get("sourceId"))
        if source_id == 0 and source_obj.get("id") is not None:
            source_id = _to_int64(source_obj.get("id"))
        manga = SuwayomiManga(
            id=_to_int64(m.get("id")),
            source_id=source_id,
            url=str(m.get("url") or ""),
            title=str(m.get("title") or ""),
            source_name=str(source_obj.get("name") or ""),
        )
        chapter = SuwayomiChapter(
            id=_to_int64(ch.get("id"), int(chapter_id)),
            url=str(ch.get("url") or ""),
            name=str(ch.get("name") or ""),
            scanlator=str(ch["scanlator"]) if ch.get("scanlator") is not None else None,
            is_read=bool(ch.get("isRead", False)),
            is_bookmarked=bool(ch.get("isBookmarked", False)),
            is_downloaded=bool(ch.get("isDownloaded", False)),
            last_page_read=_to_int64(ch.get("lastPageRead")),
            chapter_number=float(ch.get("chapterNumber", -1.0)),
            source_order=_to_int64(ch.get("sourceOrder")),
            fetched_at_ms=to_epoch_ms(ch.get("fetchedAt")),
            upload_date_ms=to_epoch_ms(ch.get("uploadDate")),
            last_read_at_ms=to_epoch_ms(ch.get("lastReadAt")),
        )
        return manga, chapter

    def _get_binary(self, path: str, timeout: int = 120) -> tuple[int, bytes]:
        url = f"{self.base_url}{path}"
        headers = self._build_headers(content_type="")
        headers["Accept"] = "application/vnd.comicbook+zip, application/octet-stream, */*"
        if self._custom_binary_get_caller is not None:
            return self._custom_binary_get_caller(url, headers, timeout)

        req = urllib.request.Request(url=url, headers=headers, method="GET")
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return resp.status, resp.read()
        except urllib.error.HTTPError as exc:
            if exc.code == 401 and self.auth_mode == "UI_LOGIN" and self._refresh_token:
                self._refresh_ui_login()
                retry_headers = self._build_headers(content_type="")
                retry_headers["Accept"] = "application/vnd.comicbook+zip, application/octet-stream, */*"
                retry_req = urllib.request.Request(url=url, headers=retry_headers, method="GET")
                with urllib.request.urlopen(retry_req, timeout=timeout) as resp:
                    return resp.status, resp.read()
            err_body = exc.read() if exc.fp is not None else b""
            return exc.code, err_body
        except urllib.error.URLError as exc:
            raise SuwayomiError(f"Could not reach Suwayomi-Server at {url}: {exc.reason}") from exc

    def download_chapter_cbz(self, chapter_id: int) -> bytes:
        """Download a Suwayomi chapter as a .cbz archive via native REST endpoint."""
        self._ensure_ui_login()
        status, data = self._get_binary(f"/api/v1/chapter/{int(chapter_id)}/download", timeout=max(self.timeout, 120))
        if status != 200:
            detail = data.decode("utf-8", errors="replace")[:300]
            raise SuwayomiError(
                f"Failed to download chapter {chapter_id} CBZ from Suwayomi (HTTP {status}): {detail}"
            )
        if not data.startswith(b"PK\x03\x04"):
            raise SuwayomiError(
                f"Suwayomi returned invalid CBZ data for chapter {chapter_id} (missing ZIP magic header)."
            )
        return data

    def fetch_chapters(self, manga_id: int) -> bool:
        """Best-effort fetchChapters mutation for an existing manga."""
        self._ensure_ui_login()
        mutation = """
        mutation FetchChapters($input: FetchChaptersInput!) {
          fetchChapters(input: $input) {
            chapters {
              id
            }
          }
        }
        """
        try:
            self._post_graphql(mutation, {"input": {"mangaId": manga_id}})
            return True
        except SuwayomiError:
            return False

    def update_category_order(self, category_id: int, position: int) -> None:
        self._ensure_ui_login()
        mutation = """
        mutation UpdateCategoryOrder($input: UpdateCategoryOrderInput!) {
          updateCategoryOrder(input: $input) {
            categories {
              id
              order
            }
          }
        }
        """
        self._post_graphql(mutation, {"input": {"id": category_id, "position": position}})

    def fetch_trackers(self) -> list[SuwayomiTracker]:
        self._ensure_ui_login()
        query = """
        query TachiMeowmiTrackers {
          trackers {
            nodes {
              id
              name
              isLoggedIn
            }
          }
        }
        """
        data = self._post_graphql(query)
        nodes = ((data.get("trackers") or {}).get("nodes")) or []
        trackers: list[SuwayomiTracker] = []
        for node in nodes:
            if not isinstance(node, dict):
                continue
            tid = _to_int64(node.get("id"))
            if tid <= 0:
                continue
            trackers.append(
                SuwayomiTracker(
                    id=tid,
                    name=str(node.get("name") or ""),
                    is_logged_in=bool(node.get("isLoggedIn", False)),
                )
            )
        return trackers

    def bind_track(self, manga_id: int, tracker_id: int, remote_id: int) -> int | None:
        self._ensure_ui_login()
        mutation = """
        mutation BindTrack($input: BindTrackInput!) {
          bindTrack(input: $input) {
            trackRecord {
              id
            }
          }
        }
        """
        res = self._post_graphql(
            mutation,
            {"input": {"mangaId": manga_id, "trackerId": tracker_id, "remoteId": remote_id}},
        )
        rec = ((res.get("bindTrack") or {}).get("trackRecord")) or {}
        return _to_int64(rec.get("id")) if rec.get("id") is not None else None

    def update_track(
        self,
        record_id: int,
        *,
        status: int | None = None,
        last_chapter_read: float | None = None,
        start_date: int | None = None,
        finish_date: int | None = None,
    ) -> None:
        self._ensure_ui_login()
        payload: dict[str, Any] = {"recordId": record_id}
        if status is not None:
            payload["status"] = int(status)
        if last_chapter_read is not None:
            payload["lastChapterRead"] = float(last_chapter_read)
        if start_date is not None and start_date > 0:
            payload["startDate"] = int(start_date)
        if finish_date is not None and finish_date > 0:
            payload["finishDate"] = int(finish_date)
        mutation = """
        mutation UpdateTrack($input: UpdateTrackInput!) {
          updateTrack(input: $input) {
            trackRecord {
              id
            }
          }
        }
        """
        self._post_graphql(mutation, {"input": payload})

    def apply_plan(self, library: SuwayomiLibraryData, plan: SuwayomiApplyPlan) -> dict[str, int]:
        self._ensure_ui_login()
        counts = {
            "categoriesCreated": 0,
            "categoriesDeleted": 0,
            "categoryOrdersUpdated": 0,
            "mangaUpdated": 0,
            "mangaCategoriesUpdated": 0,
            "chaptersUpdated": 0,
        }

        cat_name_to_id = {c.name: c.id for c in library.categories}
        for name in plan.categories_to_create:
            mutation = """
            mutation CreateCategory($input: CreateCategoryInput!) {
              createCategory(input: $input) {
                category {
                  id
                  name
                }
              }
            }
            """
            res = self._post_graphql(mutation, {"input": {"name": name}})
            created = ((res.get("createCategory") or {}).get("category")) or {}
            if created.get("id") is not None:
                cat_name_to_id[name] = _to_int64(created["id"])
                counts["categoriesCreated"] += 1

        for cat_id, position in plan.category_order_updates:
            try:
                self.update_category_order(cat_id, position)
                counts["categoryOrdersUpdated"] += 1
            except SuwayomiError:
                pass

        for manga_id, in_library in plan.manga_in_library_updates:
            self.set_manga_in_library(manga_id, in_library)
            counts["mangaUpdated"] += 1

        for manga_id, add_names, remove_names in plan.manga_category_updates:
            add_ids = [cat_name_to_id[n] for n in add_names if n in cat_name_to_id]
            remove_ids = [cat_name_to_id[n] for n in remove_names if n in cat_name_to_id]
            if not add_ids and not remove_ids:
                continue
            mutation = """
            mutation UpdateMangaCategories($input: UpdateMangaCategoriesInput!) {
              updateMangaCategories(input: $input) {
                manga {
                  id
                }
              }
            }
            """
            self._post_graphql(
                mutation,
                {
                    "input": {
                        "id": manga_id,
                        "patch": {
                            "addToCategories": add_ids,
                            "removeFromCategories": remove_ids,
                        },
                    }
                },
            )
            counts["mangaCategoriesUpdated"] += 1

        # Group chapter updates by identical patch payload to minimize round-trips.
        grouped: dict[tuple[bool, bool, int], list[int]] = {}
        for upd in plan.chapter_updates:
            patch_key = (bool(upd["isRead"]), bool(upd["isBookmarked"]), int(upd["lastPageRead"]))
            grouped.setdefault(patch_key, []).append(int(upd["id"]))

        for (is_read, is_bookmarked, last_page_read), ids in grouped.items():
            mutation = """
            mutation UpdateChapters($input: UpdateChaptersInput!) {
              updateChapters(input: $input) {
                chapters {
                  id
                }
              }
            }
            """
            self._post_graphql(
                mutation,
                {
                    "input": {
                        "ids": ids,
                        "patch": {
                            "isRead": is_read,
                            "isBookmarked": is_bookmarked,
                            "lastPageRead": last_page_read,
                        },
                    }
                },
            )
            counts["chaptersUpdated"] += len(ids)

        for cat_id in plan.category_ids_to_delete:
            mutation = """
            mutation DeleteCategory($input: DeleteCategoryInput!) {
              deleteCategory(input: $input) {
                category {
                  id
                }
              }
            }
            """
            self._post_graphql(mutation, {"input": {"categoryId": cat_id}})
            counts["categoriesDeleted"] += 1

        return counts
