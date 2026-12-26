"""Deterministic v1 merge and wire-schema helpers for TachiMeowmi Cloud Sync.

Implements the exact ``tachimeowmi_sync_v1.json.gz`` schema and merge/tombstone
rules shared between the Android app and the Windows Suwayomi Sync Bridge.
Uses only the Python 3.12 standard library.
"""

from __future__ import annotations

from dataclasses import dataclass, field
import gzip
import json
import time
from typing import Any

SCHEMA_VERSION = 1
SYNC_FILENAME = "tachimeowmi_sync_v1.json.gz"


def _now_ms() -> int:
    return int(time.time() * 1000)


def _as_int(value: Any, default: int = 0) -> int:
    if value is None or isinstance(value, bool):
        return default
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def _as_float(value: Any, default: float = 0.0) -> float:
    if value is None or isinstance(value, bool):
        return default
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def _as_str(value: Any, default: str = "") -> str:
    if value is None:
        return default
    return str(value)


def _as_opt_str(value: Any) -> str | None:
    if value is None:
        return None
    return str(value)


def _as_bool(value: Any, default: bool = False) -> bool:
    if value is None:
        return default
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)):
        return bool(value)
    if isinstance(value, str):
        return value.strip().lower() in {"true", "1", "yes"}
    return default


def _as_opt_bool(value: Any) -> bool | None:
    if value is None:
        return None
    return _as_bool(value)


def _as_str_list(value: Any) -> list[str]:
    if not isinstance(value, list):
        return []
    return [str(item) for item in value if item is not None]


def _pick_non_blank(primary: str | None, secondary: str | None) -> str | None:
    if primary is not None and primary.strip() != "":
        return primary
    if secondary is not None and secondary.strip() != "":
        return secondary
    return primary if primary is not None else secondary


def _pick_non_empty_list(primary: list[str], secondary: list[str]) -> list[str]:
    return list(primary) if primary else list(secondary)


def _earliest_positive(a: int, b: int) -> int:
    if a > 0 and b > 0:
        return min(a, b)
    if a > 0:
        return a
    if b > 0:
        return b
    return 0


@dataclass
class SyncCategoryV1:
    name: str
    order: int = 0
    flags: int = 0
    shelfKind: str | None = None
    isHiddenVault: bool | None = None
    updatedAt: int = 0

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncCategoryV1:
        return cls(
            name=_as_str(data.get("name")),
            order=_as_int(data.get("order"), 0),
            flags=_as_int(data.get("flags"), 0),
            shelfKind=_as_opt_str(data.get("shelfKind")),
            isHiddenVault=_as_opt_bool(data.get("isHiddenVault")),
            updatedAt=_as_int(data.get("updatedAt"), 0),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "order": self.order,
            "flags": self.flags,
            "shelfKind": self.shelfKind,
            "isHiddenVault": self.isHiddenVault,
            "updatedAt": self.updatedAt,
        }


@dataclass
class SyncCategoryTombstoneV1:
    name: str
    deletedAt: int = 0

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncCategoryTombstoneV1:
        return cls(
            name=_as_str(data.get("name")),
            deletedAt=_as_int(data.get("deletedAt"), 0),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "deletedAt": self.deletedAt,
        }


@dataclass
class SyncChapterV1:
    url: str
    name: str = ""
    scanlator: str | None = None
    read: bool = False
    bookmark: bool = False
    lastPageRead: int = 0
    chapterNumber: float = -1.0
    sourceOrder: int = 0
    dateFetch: int = 0
    dateUpload: int = 0
    lastModifiedAt: int = 0

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncChapterV1:
        return cls(
            url=_as_str(data.get("url")),
            name=_as_str(data.get("name")),
            scanlator=_as_opt_str(data.get("scanlator")),
            read=_as_bool(data.get("read"), False),
            bookmark=_as_bool(data.get("bookmark"), False),
            lastPageRead=_as_int(data.get("lastPageRead"), 0),
            chapterNumber=_as_float(data.get("chapterNumber"), -1.0),
            sourceOrder=_as_int(data.get("sourceOrder"), 0),
            dateFetch=_as_int(data.get("dateFetch"), 0),
            dateUpload=_as_int(data.get("dateUpload"), 0),
            lastModifiedAt=_as_int(data.get("lastModifiedAt"), 0),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "url": self.url,
            "name": self.name,
            "scanlator": self.scanlator,
            "read": self.read,
            "bookmark": self.bookmark,
            "lastPageRead": self.lastPageRead,
            "chapterNumber": self.chapterNumber,
            "sourceOrder": self.sourceOrder,
            "dateFetch": self.dateFetch,
            "dateUpload": self.dateUpload,
            "lastModifiedAt": self.lastModifiedAt,
        }


@dataclass
class SyncHistoryV1:
    chapterUrl: str
    lastRead: int = 0
    readDuration: int = 0

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncHistoryV1:
        return cls(
            chapterUrl=_as_str(data.get("chapterUrl")),
            lastRead=_as_int(data.get("lastRead"), 0),
            readDuration=_as_int(data.get("readDuration"), 0),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "chapterUrl": self.chapterUrl,
            "lastRead": self.lastRead,
            "readDuration": self.readDuration,
        }


@dataclass
class SyncTrackV1:
    trackerId: int
    remoteId: int = 0
    title: str = ""
    lastChapterRead: float = 0.0
    totalChapters: int = 0
    status: int = 0
    score: float = 0.0
    remoteUrl: str = ""
    startDate: int = 0
    finishDate: int = 0
    updatedAt: int = 0

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncTrackV1:
        return cls(
            trackerId=_as_int(data.get("trackerId"), 0),
            remoteId=_as_int(data.get("remoteId"), 0),
            title=_as_str(data.get("title")),
            lastChapterRead=_as_float(data.get("lastChapterRead"), 0.0),
            totalChapters=_as_int(data.get("totalChapters"), 0),
            status=_as_int(data.get("status"), 0),
            score=_as_float(data.get("score"), 0.0),
            remoteUrl=_as_str(data.get("remoteUrl")),
            startDate=_as_int(data.get("startDate"), 0),
            finishDate=_as_int(data.get("finishDate"), 0),
            updatedAt=_as_int(data.get("updatedAt"), 0),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "trackerId": self.trackerId,
            "remoteId": self.remoteId,
            "title": self.title,
            "lastChapterRead": self.lastChapterRead,
            "totalChapters": self.totalChapters,
            "status": self.status,
            "score": self.score,
            "remoteUrl": self.remoteUrl,
            "startDate": self.startDate,
            "finishDate": self.finishDate,
            "updatedAt": self.updatedAt,
        }


@dataclass
class SyncMangaV1:
    source: int
    url: str
    title: str = ""
    artist: str | None = None
    author: str | None = None
    description: str | None = None
    genre: list[str] = field(default_factory=list)
    status: int = 0
    thumbnailUrl: str | None = None
    favorite: bool = True
    dateAdded: int = 0
    viewerFlags: int = 0
    chapterFlags: int = 0
    categories: list[str] = field(default_factory=list)
    updatedAt: int = 0
    chapters: list[SyncChapterV1] = field(default_factory=list)
    history: list[SyncHistoryV1] = field(default_factory=list)
    tracks: list[SyncTrackV1] = field(default_factory=list)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncMangaV1:
        raw_chapters = data.get("chapters")
        raw_history = data.get("history")
        raw_tracks = data.get("tracks")
        return cls(
            source=_as_int(data.get("source"), 0),
            url=_as_str(data.get("url")),
            title=_as_str(data.get("title")),
            artist=_as_opt_str(data.get("artist")),
            author=_as_opt_str(data.get("author")),
            description=_as_opt_str(data.get("description")),
            genre=_as_str_list(data.get("genre")),
            status=_as_int(data.get("status"), 0),
            thumbnailUrl=_as_opt_str(data.get("thumbnailUrl")),
            favorite=_as_bool(data.get("favorite"), True),
            dateAdded=_as_int(data.get("dateAdded"), 0),
            viewerFlags=_as_int(data.get("viewerFlags"), 0),
            chapterFlags=_as_int(data.get("chapterFlags"), 0),
            categories=_as_str_list(data.get("categories")),
            updatedAt=_as_int(data.get("updatedAt"), 0),
            chapters=[
                SyncChapterV1.from_dict(item)
                for item in raw_chapters
                if isinstance(item, dict)
            ]
            if isinstance(raw_chapters, list)
            else [],
            history=[
                SyncHistoryV1.from_dict(item)
                for item in raw_history
                if isinstance(item, dict)
            ]
            if isinstance(raw_history, list)
            else [],
            tracks=[
                SyncTrackV1.from_dict(item)
                for item in raw_tracks
                if isinstance(item, dict)
            ]
            if isinstance(raw_tracks, list)
            else [],
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "source": self.source,
            "url": self.url,
            "title": self.title,
            "artist": self.artist,
            "author": self.author,
            "description": self.description,
            "genre": list(self.genre),
            "status": self.status,
            "thumbnailUrl": self.thumbnailUrl,
            "favorite": self.favorite,
            "dateAdded": self.dateAdded,
            "viewerFlags": self.viewerFlags,
            "chapterFlags": self.chapterFlags,
            "categories": list(self.categories),
            "updatedAt": self.updatedAt,
            "chapters": [c.to_dict() for c in self.chapters],
            "history": [h.to_dict() for h in self.history],
            "tracks": [t.to_dict() for t in self.tracks],
        }


@dataclass
class SyncMangaTombstoneV1:
    source: int
    url: str
    deletedAt: int = 0

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncMangaTombstoneV1:
        return cls(
            source=_as_int(data.get("source"), 0),
            url=_as_str(data.get("url")),
            deletedAt=_as_int(data.get("deletedAt"), 0),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "source": self.source,
            "url": self.url,
            "deletedAt": self.deletedAt,
        }


@dataclass
class SyncWorkSourceV1:
    source: int
    url: str
    priority: int = 1

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncWorkSourceV1:
        return cls(
            source=_as_int(data.get("source"), 0),
            url=_as_str(data.get("url")),
            priority=_as_int(data.get("priority"), 1),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "source": self.source,
            "url": self.url,
            "priority": self.priority,
        }


@dataclass
class SyncUnifiedWorkV1:
    primarySource: int
    primaryUrl: str
    downloadMode: str = "WATERFALL_FAILOVER"
    checkAllSources: bool = False
    updatedAt: int = 0
    sources: list[SyncWorkSourceV1] = field(default_factory=list)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncUnifiedWorkV1:
        raw_sources = data.get("sources")
        return cls(
            primarySource=_as_int(data.get("primarySource"), 0),
            primaryUrl=_as_str(data.get("primaryUrl")),
            downloadMode=_as_str(data.get("downloadMode"), "WATERFALL_FAILOVER"),
            checkAllSources=_as_bool(data.get("checkAllSources"), False),
            updatedAt=_as_int(data.get("updatedAt"), 0),
            sources=[
                SyncWorkSourceV1.from_dict(item)
                for item in raw_sources
                if isinstance(item, dict)
            ]
            if isinstance(raw_sources, list)
            else [],
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "primarySource": self.primarySource,
            "primaryUrl": self.primaryUrl,
            "downloadMode": self.downloadMode,
            "checkAllSources": self.checkAllSources,
            "updatedAt": self.updatedAt,
            "sources": [s.to_dict() for s in self.sources],
        }


@dataclass
class SyncWorkTombstoneV1:
    primarySource: int
    primaryUrl: str
    deletedAt: int = 0

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncWorkTombstoneV1:
        return cls(
            primarySource=_as_int(data.get("primarySource"), 0),
            primaryUrl=_as_str(data.get("primaryUrl")),
            deletedAt=_as_int(data.get("deletedAt"), 0),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "primarySource": self.primarySource,
            "primaryUrl": self.primaryUrl,
            "deletedAt": self.deletedAt,
        }


@dataclass
class SyncPanelBookmarkV1:
    bookmarkKey: str
    source: int
    mangaUrl: str
    chapterUrl: str
    pageIndex: int = 0
    note: str | None = None
    mangaTitle: str | None = None
    chapterTitle: str | None = None
    createdAt: int = 0
    snapshotFileName: str | None = None
    snapshotSha256: str | None = None

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncPanelBookmarkV1:
        source = _as_int(data.get("source"), 0)
        manga_url = _as_str(data.get("mangaUrl"))
        chapter_url = _as_str(data.get("chapterUrl"))
        page_index = _as_int(data.get("pageIndex"), 0)
        created_at = _as_int(data.get("createdAt"), 0)
        raw_key = data.get("bookmarkKey")
        bookmark_key = (
            str(raw_key)
            if raw_key is not None and str(raw_key) != ""
            else f"{source}|{manga_url}|{chapter_url}|{page_index}|{created_at}"
        )
        return cls(
            bookmarkKey=bookmark_key,
            source=source,
            mangaUrl=manga_url,
            chapterUrl=chapter_url,
            pageIndex=page_index,
            note=_as_opt_str(data.get("note")),
            mangaTitle=_as_opt_str(data.get("mangaTitle")),
            chapterTitle=_as_opt_str(data.get("chapterTitle")),
            createdAt=created_at,
            snapshotFileName=_as_opt_str(data.get("snapshotFileName")),
            snapshotSha256=_as_opt_str(data.get("snapshotSha256")),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "bookmarkKey": self.bookmarkKey,
            "source": self.source,
            "mangaUrl": self.mangaUrl,
            "chapterUrl": self.chapterUrl,
            "pageIndex": self.pageIndex,
            "note": self.note,
            "mangaTitle": self.mangaTitle,
            "chapterTitle": self.chapterTitle,
            "createdAt": self.createdAt,
            "snapshotFileName": self.snapshotFileName,
            "snapshotSha256": self.snapshotSha256,
        }


@dataclass
class SyncBookmarkTombstoneV1:
    bookmarkKey: str
    deletedAt: int = 0

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncBookmarkTombstoneV1:
        return cls(
            bookmarkKey=_as_str(data.get("bookmarkKey")),
            deletedAt=_as_int(data.get("deletedAt"), 0),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "bookmarkKey": self.bookmarkKey,
            "deletedAt": self.deletedAt,
        }


@dataclass
class SyncEnvelopeV1:
    schemaVersion: int = SCHEMA_VERSION
    updatedAt: int = 0
    lastWriterDeviceId: str = ""
    lastWriterPlatform: str = "windows"
    categories: list[SyncCategoryV1] = field(default_factory=list)
    deletedCategories: list[SyncCategoryTombstoneV1] = field(default_factory=list)
    manga: list[SyncMangaV1] = field(default_factory=list)
    deletedManga: list[SyncMangaTombstoneV1] = field(default_factory=list)
    unifiedWorks: list[SyncUnifiedWorkV1] = field(default_factory=list)
    deletedUnifiedWorks: list[SyncWorkTombstoneV1] = field(default_factory=list)
    panelBookmarks: list[SyncPanelBookmarkV1] = field(default_factory=list)
    deletedPanelBookmarks: list[SyncBookmarkTombstoneV1] = field(default_factory=list)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncEnvelopeV1:
        def _list_of(key: str, factory: Any) -> list[Any]:
            raw = data.get(key)
            if not isinstance(raw, list):
                return []
            return [factory(item) for item in raw if isinstance(item, dict)]

        return cls(
            schemaVersion=_as_int(data.get("schemaVersion"), SCHEMA_VERSION),
            updatedAt=_as_int(data.get("updatedAt"), 0),
            lastWriterDeviceId=_as_str(data.get("lastWriterDeviceId")),
            lastWriterPlatform=_as_str(data.get("lastWriterPlatform"), "android"),
            categories=_list_of("categories", SyncCategoryV1.from_dict),
            deletedCategories=_list_of("deletedCategories", SyncCategoryTombstoneV1.from_dict),
            manga=_list_of("manga", SyncMangaV1.from_dict),
            deletedManga=_list_of("deletedManga", SyncMangaTombstoneV1.from_dict),
            unifiedWorks=_list_of("unifiedWorks", SyncUnifiedWorkV1.from_dict),
            deletedUnifiedWorks=_list_of("deletedUnifiedWorks", SyncWorkTombstoneV1.from_dict),
            panelBookmarks=_list_of("panelBookmarks", SyncPanelBookmarkV1.from_dict),
            deletedPanelBookmarks=_list_of("deletedPanelBookmarks", SyncBookmarkTombstoneV1.from_dict),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "schemaVersion": self.schemaVersion,
            "updatedAt": self.updatedAt,
            "lastWriterDeviceId": self.lastWriterDeviceId,
            "lastWriterPlatform": self.lastWriterPlatform,
            "categories": [c.to_dict() for c in self.categories],
            "deletedCategories": [c.to_dict() for c in self.deletedCategories],
            "manga": [m.to_dict() for m in self.manga],
            "deletedManga": [m.to_dict() for m in self.deletedManga],
            "unifiedWorks": [w.to_dict() for w in self.unifiedWorks],
            "deletedUnifiedWorks": [w.to_dict() for w in self.deletedUnifiedWorks],
            "panelBookmarks": [b.to_dict() for b in self.panelBookmarks],
            "deletedPanelBookmarks": [b.to_dict() for b in self.deletedPanelBookmarks],
        }


def encode_gzip_json(envelope: SyncEnvelopeV1) -> bytes:
    """Serialize a SyncEnvelopeV1 to deterministic gzip-compressed UTF-8 JSON."""
    payload = json.dumps(
        envelope.to_dict(),
        ensure_ascii=False,
        separators=(",", ":"),
        sort_keys=True,
    ).encode("utf-8")
    return gzip.compress(payload, mtime=0)


def decode_gzip_json(raw_bytes: bytes) -> SyncEnvelopeV1:
    """Decompress gzip UTF-8 JSON into SyncEnvelopeV1, ignoring unknown keys."""
    if raw_bytes.startswith(b"\x1f\x8b"):
        decoded = gzip.decompress(raw_bytes)
    else:
        decoded = raw_bytes
    data = json.loads(decoded.decode("utf-8"))
    if not isinstance(data, dict):
        raise ValueError("Sync envelope JSON root must be an object.")
    return SyncEnvelopeV1.from_dict(data)


def merge_category(local: SyncCategoryV1, remote: SyncCategoryV1) -> SyncCategoryV1:
    """Merge two category records by updatedAt while never clearing Android-only fields."""
    if local.updatedAt > remote.updatedAt:
        winner, loser = local, remote
    elif remote.updatedAt > local.updatedAt:
        winner, loser = remote, local
    else:
        winner, loser = remote, local

    shelf_kind = winner.shelfKind if winner.shelfKind is not None else loser.shelfKind
    is_hidden_vault = winner.isHiddenVault if winner.isHiddenVault is not None else loser.isHiddenVault
    return SyncCategoryV1(
        name=winner.name,
        order=winner.order,
        flags=winner.flags,
        shelfKind=shelf_kind,
        isHiddenVault=is_hidden_vault,
        updatedAt=max(local.updatedAt, remote.updatedAt),
    )


def merge_chapter(local: SyncChapterV1, remote: SyncChapterV1) -> SyncChapterV1:
    """Merge two chapter records using lastModifiedAt or monotonic fallback."""
    if local.lastModifiedAt == 0 and remote.lastModifiedAt == 0:
        read = local.read or remote.read
        bookmark = local.bookmark or remote.bookmark
        last_page_read = max(local.lastPageRead, remote.lastPageRead)
        meta_winner, meta_loser = remote, local
    elif local.lastModifiedAt != remote.lastModifiedAt:
        if local.lastModifiedAt > remote.lastModifiedAt:
            meta_winner, meta_loser = local, remote
        else:
            meta_winner, meta_loser = remote, local
        read = meta_winner.read
        bookmark = meta_winner.bookmark
        last_page_read = meta_winner.lastPageRead
    else:
        read = local.read or remote.read
        bookmark = local.bookmark or remote.bookmark
        last_page_read = max(local.lastPageRead, remote.lastPageRead)
        meta_winner, meta_loser = remote, local

    name = meta_winner.name if meta_winner.name.strip() != "" else meta_loser.name
    scanlator = _pick_non_blank(meta_winner.scanlator, meta_loser.scanlator)
    chapter_number = (
        meta_winner.chapterNumber if meta_winner.chapterNumber != -1.0 else meta_loser.chapterNumber
    )
    source_order = meta_winner.sourceOrder if meta_winner.sourceOrder != 0 else meta_loser.sourceOrder
    date_fetch = max(local.dateFetch, remote.dateFetch)
    date_upload = meta_winner.dateUpload if meta_winner.dateUpload > 0 else meta_loser.dateUpload

    return SyncChapterV1(
        url=meta_winner.url,
        name=name,
        scanlator=scanlator,
        read=read,
        bookmark=bookmark,
        lastPageRead=last_page_read,
        chapterNumber=chapter_number,
        sourceOrder=source_order,
        dateFetch=date_fetch,
        dateUpload=date_upload,
        lastModifiedAt=max(local.lastModifiedAt, remote.lastModifiedAt),
    )


def merge_history(local: SyncHistoryV1, remote: SyncHistoryV1) -> SyncHistoryV1:
    return SyncHistoryV1(
        chapterUrl=remote.chapterUrl or local.chapterUrl,
        lastRead=max(local.lastRead, remote.lastRead),
        readDuration=max(local.readDuration, remote.readDuration),
    )


def merge_track(local: SyncTrackV1, remote: SyncTrackV1) -> SyncTrackV1:
    if local.updatedAt > remote.updatedAt:
        return SyncTrackV1.from_dict(local.to_dict())
    if remote.updatedAt > local.updatedAt:
        return SyncTrackV1.from_dict(remote.to_dict())
    if local.lastChapterRead > remote.lastChapterRead:
        return SyncTrackV1.from_dict(local.to_dict())
    return SyncTrackV1.from_dict(remote.to_dict())


def merge_manga(
    local: SyncMangaV1,
    remote: SyncMangaV1,
    preserve_remote_android_fields: bool = False,
) -> SyncMangaV1:
    """Merge two manga records keyed by (source, url)."""
    if local.updatedAt > remote.updatedAt:
        winner, loser = local, remote
        title = winner.title
        artist = winner.artist
        author = winner.author
        description = winner.description
        genre = list(winner.genre)
        status = winner.status
        thumbnail_url = winner.thumbnailUrl
        viewer_flags = winner.viewerFlags
        chapter_flags = winner.chapterFlags
        favorite = winner.favorite
        categories = list(winner.categories)
    elif remote.updatedAt > local.updatedAt:
        winner, loser = remote, local
        title = winner.title
        artist = winner.artist
        author = winner.author
        description = winner.description
        genre = list(winner.genre)
        status = winner.status
        thumbnail_url = winner.thumbnailUrl
        viewer_flags = winner.viewerFlags
        chapter_flags = winner.chapterFlags
        favorite = winner.favorite
        categories = list(winner.categories)
    else:
        winner, loser = remote, local
        title = winner.title if winner.title.strip() != "" else loser.title
        artist = _pick_non_blank(winner.artist, loser.artist)
        author = _pick_non_blank(winner.author, loser.author)
        description = _pick_non_blank(winner.description, loser.description)
        genre = _pick_non_empty_list(winner.genre, loser.genre)
        status = winner.status if winner.status != 0 else loser.status
        thumbnail_url = _pick_non_blank(winner.thumbnailUrl, loser.thumbnailUrl)
        viewer_flags = winner.viewerFlags if winner.viewerFlags != 0 else loser.viewerFlags
        chapter_flags = winner.chapterFlags if winner.chapterFlags != 0 else loser.chapterFlags
        favorite = winner.favorite
        categories = _pick_non_empty_list(winner.categories, loser.categories)

    if preserve_remote_android_fields:
        # Suwayomi does not model Mihon viewerFlags or chapterFlags; preserve Android values verbatim.
        viewer_flags = remote.viewerFlags
        chapter_flags = remote.chapterFlags

    chapter_map: dict[str, SyncChapterV1] = {}
    for ch in local.chapters:
        existing = chapter_map.get(ch.url)
        chapter_map[ch.url] = merge_chapter(existing, ch) if existing else SyncChapterV1.from_dict(ch.to_dict())
    for ch in remote.chapters:
        existing = chapter_map.get(ch.url)
        chapter_map[ch.url] = merge_chapter(existing, ch) if existing else SyncChapterV1.from_dict(ch.to_dict())

    history_map: dict[str, SyncHistoryV1] = {}
    for h in local.history:
        existing = history_map.get(h.chapterUrl)
        history_map[h.chapterUrl] = merge_history(existing, h) if existing else SyncHistoryV1.from_dict(h.to_dict())
    for h in remote.history:
        existing = history_map.get(h.chapterUrl)
        history_map[h.chapterUrl] = merge_history(existing, h) if existing else SyncHistoryV1.from_dict(h.to_dict())

    track_map: dict[int, SyncTrackV1] = {}
    for t in local.tracks:
        existing = track_map.get(t.trackerId)
        track_map[t.trackerId] = merge_track(existing, t) if existing else SyncTrackV1.from_dict(t.to_dict())
    for t in remote.tracks:
        existing = track_map.get(t.trackerId)
        track_map[t.trackerId] = merge_track(existing, t) if existing else SyncTrackV1.from_dict(t.to_dict())

    return SyncMangaV1(
        source=remote.source,
        url=remote.url,
        title=title,
        artist=artist,
        author=author,
        description=description,
        genre=genre,
        status=status,
        thumbnailUrl=thumbnail_url,
        favorite=favorite,
        dateAdded=_earliest_positive(local.dateAdded, remote.dateAdded),
        viewerFlags=viewer_flags,
        chapterFlags=chapter_flags,
        categories=categories,
        updatedAt=max(local.updatedAt, remote.updatedAt),
        chapters=sorted(chapter_map.values(), key=lambda c: c.url),
        history=sorted(history_map.values(), key=lambda h: h.chapterUrl),
        tracks=sorted(track_map.values(), key=lambda t: t.trackerId),
    )


def merge_unified_work(local: SyncUnifiedWorkV1, remote: SyncUnifiedWorkV1) -> SyncUnifiedWorkV1:
    winner = local if local.updatedAt > remote.updatedAt else remote
    return SyncUnifiedWorkV1.from_dict(winner.to_dict())


def merge_envelopes(
    local: SyncEnvelopeV1,
    remote: SyncEnvelopeV1,
    *,
    now_ms: int | None = None,
    device_id: str | None = None,
    platform: str = "windows",
    preserve_remote_android_only: bool = False,
) -> SyncEnvelopeV1:
    """Deterministically merge local and remote SyncEnvelopeV1 payloads."""
    # Categories & tombstones
    cat_tombstones: dict[str, int] = {}
    for tb in local.deletedCategories:
        cat_tombstones[tb.name] = max(cat_tombstones.get(tb.name, 0), tb.deletedAt)
    for tb in remote.deletedCategories:
        cat_tombstones[tb.name] = max(cat_tombstones.get(tb.name, 0), tb.deletedAt)

    cat_map: dict[str, SyncCategoryV1] = {}
    for cat in local.categories:
        existing = cat_map.get(cat.name)
        cat_map[cat.name] = merge_category(existing, cat) if existing else SyncCategoryV1.from_dict(cat.to_dict())
    for cat in remote.categories:
        existing = cat_map.get(cat.name)
        cat_map[cat.name] = merge_category(existing, cat) if existing else SyncCategoryV1.from_dict(cat.to_dict())

    if preserve_remote_android_only:
        remote_cat_map = {cat.name: cat for cat in remote.categories}
        for name, merged_cat in list(cat_map.items()):
            rem_cat = remote_cat_map.get(name)
            if rem_cat is not None:
                merged_cat.shelfKind = rem_cat.shelfKind
                merged_cat.isHiddenVault = rem_cat.isHiddenVault

    surviving_categories: list[SyncCategoryV1] = []
    surviving_cat_tombstones: dict[str, int] = dict(cat_tombstones)
    for name in sorted(cat_map.keys()):
        cat = cat_map[name]
        deleted_at = surviving_cat_tombstones.get(name)
        if deleted_at is not None and deleted_at > cat.updatedAt:
            continue
        surviving_cat_tombstones.pop(name, None)
        surviving_categories.append(cat)

    # Manga & tombstones
    manga_tombstones: dict[tuple[int, str], int] = {}
    for tb in local.deletedManga:
        key = (tb.source, tb.url)
        manga_tombstones[key] = max(manga_tombstones.get(key, 0), tb.deletedAt)
    for tb in remote.deletedManga:
        key = (tb.source, tb.url)
        manga_tombstones[key] = max(manga_tombstones.get(key, 0), tb.deletedAt)

    manga_map: dict[tuple[int, str], SyncMangaV1] = {}
    for m in local.manga:
        key = (m.source, m.url)
        existing = manga_map.get(key)
        manga_map[key] = (
            merge_manga(existing, m, preserve_remote_android_fields=False)
            if existing
            else SyncMangaV1.from_dict(m.to_dict())
        )
    for m in remote.manga:
        key = (m.source, m.url)
        existing = manga_map.get(key)
        manga_map[key] = (
            merge_manga(existing, m, preserve_remote_android_fields=preserve_remote_android_only)
            if existing
            else SyncMangaV1.from_dict(m.to_dict())
        )

    surviving_manga: list[SyncMangaV1] = []
    surviving_manga_tombstones: dict[tuple[int, str], int] = dict(manga_tombstones)
    for key in sorted(manga_map.keys()):
        manga = manga_map[key]
        deleted_at = surviving_manga_tombstones.get(key)
        if deleted_at is not None and deleted_at > manga.updatedAt:
            continue
        surviving_manga_tombstones.pop(key, None)
        surviving_manga.append(manga)

    # Unified works & Panel bookmarks
    if preserve_remote_android_only:
        # Windows Sync Bridge preserves Android-only structures verbatim.
        surviving_works = [SyncUnifiedWorkV1.from_dict(w.to_dict()) for w in remote.unifiedWorks]
        surviving_work_tombstones_list = [
            SyncWorkTombstoneV1.from_dict(tb.to_dict()) for tb in remote.deletedUnifiedWorks
        ]
        surviving_bookmarks = [SyncPanelBookmarkV1.from_dict(b.to_dict()) for b in remote.panelBookmarks]
        surviving_bookmark_tombstones_list = [
            SyncBookmarkTombstoneV1.from_dict(tb.to_dict()) for tb in remote.deletedPanelBookmarks
        ]
    else:
        work_tombstones: dict[tuple[int, str], int] = {}
        for tb in local.deletedUnifiedWorks:
            key = (tb.primarySource, tb.primaryUrl)
            work_tombstones[key] = max(work_tombstones.get(key, 0), tb.deletedAt)
        for tb in remote.deletedUnifiedWorks:
            key = (tb.primarySource, tb.primaryUrl)
            work_tombstones[key] = max(work_tombstones.get(key, 0), tb.deletedAt)

        work_map: dict[tuple[int, str], SyncUnifiedWorkV1] = {}
        for w in local.unifiedWorks:
            key = (w.primarySource, w.primaryUrl)
            existing = work_map.get(key)
            work_map[key] = merge_unified_work(existing, w) if existing else SyncUnifiedWorkV1.from_dict(w.to_dict())
        for w in remote.unifiedWorks:
            key = (w.primarySource, w.primaryUrl)
            existing = work_map.get(key)
            work_map[key] = merge_unified_work(existing, w) if existing else SyncUnifiedWorkV1.from_dict(w.to_dict())

        surviving_works = []
        surviving_work_tombstones: dict[tuple[int, str], int] = dict(work_tombstones)
        for key in sorted(work_map.keys()):
            work = work_map[key]
            deleted_at = surviving_work_tombstones.get(key)
            if deleted_at is not None and deleted_at > work.updatedAt:
                continue
            surviving_work_tombstones.pop(key, None)
            surviving_works.append(work)
        surviving_work_tombstones_list = [
            SyncWorkTombstoneV1(primarySource=k[0], primaryUrl=k[1], deletedAt=surviving_work_tombstones[k])
            for k in sorted(surviving_work_tombstones.keys())
        ]

        bm_tombstones: dict[str, int] = {}
        for tb in local.deletedPanelBookmarks:
            bm_tombstones[tb.bookmarkKey] = max(bm_tombstones.get(tb.bookmarkKey, 0), tb.deletedAt)
        for tb in remote.deletedPanelBookmarks:
            bm_tombstones[tb.bookmarkKey] = max(bm_tombstones.get(tb.bookmarkKey, 0), tb.deletedAt)

        bm_map: dict[str, SyncPanelBookmarkV1] = {}
        for bm in local.panelBookmarks:
            bm_map[bm.bookmarkKey] = SyncPanelBookmarkV1.from_dict(bm.to_dict())
        for bm in remote.panelBookmarks:
            bm_map[bm.bookmarkKey] = SyncPanelBookmarkV1.from_dict(bm.to_dict())

        surviving_bookmarks = []
        surviving_bm_tombstones: dict[str, int] = dict(bm_tombstones)
        for key in sorted(bm_map.keys()):
            bm = bm_map[key]
            deleted_at = surviving_bm_tombstones.get(key)
            if deleted_at is not None and deleted_at > bm.createdAt:
                continue
            surviving_bm_tombstones.pop(key, None)
            surviving_bookmarks.append(bm)
        surviving_bookmark_tombstones_list = [
            SyncBookmarkTombstoneV1(bookmarkKey=k, deletedAt=surviving_bm_tombstones[k])
            for k in sorted(surviving_bm_tombstones.keys())
        ]

    resolved_now = _now_ms() if now_ms is None else now_ms
    resolved_device_id = local.lastWriterDeviceId if device_id is None else device_id

    return SyncEnvelopeV1(
        schemaVersion=SCHEMA_VERSION,
        updatedAt=max(local.updatedAt, remote.updatedAt, resolved_now),
        lastWriterDeviceId=resolved_device_id,
        lastWriterPlatform=platform,
        categories=surviving_categories,
        deletedCategories=[
            SyncCategoryTombstoneV1(name=k, deletedAt=surviving_cat_tombstones[k])
            for k in sorted(surviving_cat_tombstones.keys())
        ],
        manga=surviving_manga,
        deletedManga=[
            SyncMangaTombstoneV1(source=k[0], url=k[1], deletedAt=surviving_manga_tombstones[k])
            for k in sorted(surviving_manga_tombstones.keys())
        ],
        unifiedWorks=surviving_works,
        deletedUnifiedWorks=surviving_work_tombstones_list,
        panelBookmarks=surviving_bookmarks,
        deletedPanelBookmarks=surviving_bookmark_tombstones_list,
    )


def merge_windows_with_remote(
    local: SyncEnvelopeV1,
    remote: SyncEnvelopeV1,
    *,
    now_ms: int | None = None,
    device_id: str | None = None,
) -> SyncEnvelopeV1:
    """Merge a Suwayomi-derived Windows envelope with a Drive envelope.

    Preserves Android-only structures verbatim: unifiedWorks,
    deletedUnifiedWorks, panelBookmarks, deletedPanelBookmarks, category
    shelfKind/isHiddenVault, and manga viewerFlags/chapterFlags/tracks.
    """
    return merge_envelopes(
        local,
        remote,
        now_ms=now_ms,
        device_id=device_id,
        platform="windows",
        preserve_remote_android_only=True,
    )


def envelopes_content_equal(a: SyncEnvelopeV1, b: SyncEnvelopeV1) -> bool:
    """Return True if two envelopes have identical synced content ignoring envelope metadata."""
    da = a.to_dict()
    db = b.to_dict()
    for meta_key in ("updatedAt", "lastWriterDeviceId", "lastWriterPlatform"):
        da.pop(meta_key, None)
        db.pop(meta_key, None)
    return json.dumps(da, sort_keys=True, separators=(",", ":")) == json.dumps(
        db, sort_keys=True, separators=(",", ":")
    )
