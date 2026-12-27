"""Deterministic v1 merge and wire-schema helpers for TachiMeowmi Cloud Sync.

Implements the exact ``tachimeowmi_sync_v1.json.gz`` schema and merge/tombstone
rules shared between the Android app and the Windows Suwayomi Sync Bridge.
Uses only the Python 3.12 standard library.
"""

from __future__ import annotations

import copy
from dataclasses import dataclass, field
import gzip
import json
import time
from typing import Any

SCHEMA_VERSION = 1
SYNC_FILENAME = "tachimeowmi_sync_v1.json.gz"


def _now_ms() -> int:
    return int(time.time() * 1000)


def normalize_repo_url(index_url: str) -> str:
    """Canonical extension repo key: trim whitespace and strip trailing slashes."""
    return index_url.strip().rstrip("/")


def normalize_pkg_name(pkg_name: str) -> str:
    """Canonical extension key: trimmed package name."""
    return pkg_name.strip()


def _extract_extra(data: dict[str, Any], known_keys: frozenset[str]) -> dict[str, Any]:
    return {k: copy.deepcopy(v) for k, v in data.items() if k not in known_keys}


def _merge_extra(base: dict[str, Any], overlay: dict[str, Any]) -> dict[str, Any]:
    merged = {k: copy.deepcopy(v) for k, v in base.items()}
    for k, v in overlay.items():
        merged[k] = copy.deepcopy(v)
    return merged


def _apply_extra(target: dict[str, Any], extra: dict[str, Any]) -> dict[str, Any]:
    if extra:
        for k, v in extra.items():
            if k not in target:
                target[k] = copy.deepcopy(v)
    return target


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


_CATEGORY_KEYS = frozenset({"name", "order", "flags", "shelfKind", "isHiddenVault", "updatedAt"})
_CATEGORY_TOMBSTONE_KEYS = frozenset({"name", "deletedAt"})
_CHAPTER_KEYS = frozenset(
    {
        "url",
        "name",
        "scanlator",
        "read",
        "bookmark",
        "lastPageRead",
        "chapterNumber",
        "sourceOrder",
        "dateFetch",
        "dateUpload",
        "lastModifiedAt",
    }
)
_HISTORY_KEYS = frozenset({"chapterUrl", "lastRead", "readDuration"})
_TRACK_KEYS = frozenset(
    {
        "trackerId",
        "remoteId",
        "title",
        "lastChapterRead",
        "totalChapters",
        "status",
        "score",
        "remoteUrl",
        "startDate",
        "finishDate",
        "updatedAt",
    }
)
_MANGA_KEYS = frozenset(
    {
        "source",
        "url",
        "title",
        "artist",
        "author",
        "description",
        "genre",
        "status",
        "thumbnailUrl",
        "favorite",
        "dateAdded",
        "viewerFlags",
        "chapterFlags",
        "categories",
        "updatedAt",
        "chapters",
        "history",
        "tracks",
        "notes",
        "excludedScanlators",
        "updateStrategy",
        "initialized",
    }
)
_SOURCE_KEYS = frozenset({"sourceId", "name"})
_MANGA_TOMBSTONE_KEYS = frozenset({"source", "url", "deletedAt"})
_WORK_SOURCE_KEYS = frozenset({"source", "url", "priority"})
_UNIFIED_WORK_KEYS = frozenset(
    {"primarySource", "primaryUrl", "downloadMode", "checkAllSources", "updatedAt", "sources"}
)
_WORK_TOMBSTONE_KEYS = frozenset({"primarySource", "primaryUrl", "deletedAt"})
_PANEL_BOOKMARK_KEYS = frozenset(
    {
        "bookmarkKey",
        "source",
        "mangaUrl",
        "chapterUrl",
        "pageIndex",
        "note",
        "mangaTitle",
        "chapterTitle",
        "createdAt",
        "snapshotFileName",
        "snapshotSha256",
    }
)
_BOOKMARK_TOMBSTONE_KEYS = frozenset({"bookmarkKey", "deletedAt"})
_EXTENSION_REPO_KEYS = frozenset(
    {"indexUrl", "name", "signingKey", "isLegacy", "extensionListUrl", "updatedAt"}
)
_EXTENSION_REPO_TOMBSTONE_KEYS = frozenset({"indexUrl", "deletedAt"})
_EXTENSION_KEYS = frozenset({"pkgName", "name", "lang", "repoUrl", "versionCode", "updatedAt"})
_EXTENSION_TOMBSTONE_KEYS = frozenset({"pkgName", "deletedAt"})
_ENVELOPE_KEYS = frozenset(
    {
        "schemaVersion",
        "updatedAt",
        "lastWriterDeviceId",
        "lastWriterPlatform",
        "categories",
        "deletedCategories",
        "manga",
        "deletedManga",
        "unifiedWorks",
        "deletedUnifiedWorks",
        "panelBookmarks",
        "deletedPanelBookmarks",
        "extensionRepos",
        "deletedExtensionRepos",
        "extensions",
        "deletedExtensions",
        "extensionStorePriority",
        "extensionStorePriorityUpdatedAt",
        "sources",
    }
)


@dataclass
class SyncSourceV1:
    sourceId: int
    name: str = ""
    extra: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncSourceV1:
        return cls(
            sourceId=_as_int(data.get("sourceId"), 0),
            name=_as_str(data.get("name")),
            extra=_extract_extra(data, _SOURCE_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "sourceId": self.sourceId,
                "name": self.name,
            },
            self.extra,
        )


@dataclass
class SyncCategoryV1:
    name: str
    order: int = 0
    flags: int = 0
    shelfKind: str | None = None
    isHiddenVault: bool | None = None
    updatedAt: int = 0
    extra: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncCategoryV1:
        return cls(
            name=_as_str(data.get("name")),
            order=_as_int(data.get("order"), 0),
            flags=_as_int(data.get("flags"), 0),
            shelfKind=_as_opt_str(data.get("shelfKind")),
            isHiddenVault=_as_opt_bool(data.get("isHiddenVault")),
            updatedAt=_as_int(data.get("updatedAt"), 0),
            extra=_extract_extra(data, _CATEGORY_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "name": self.name,
                "order": self.order,
                "flags": self.flags,
                "shelfKind": self.shelfKind,
                "isHiddenVault": self.isHiddenVault,
                "updatedAt": self.updatedAt,
            },
            self.extra,
        )


@dataclass
class SyncCategoryTombstoneV1:
    name: str
    deletedAt: int = 0
    extra: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncCategoryTombstoneV1:
        return cls(
            name=_as_str(data.get("name")),
            deletedAt=_as_int(data.get("deletedAt"), 0),
            extra=_extract_extra(data, _CATEGORY_TOMBSTONE_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "name": self.name,
                "deletedAt": self.deletedAt,
            },
            self.extra,
        )


@dataclass
class SyncExtensionRepoV1:
    indexUrl: str
    name: str = ""
    signingKey: str | None = None
    isLegacy: bool | None = None
    extensionListUrl: str | None = None
    updatedAt: int = 0
    extra: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncExtensionRepoV1:
        return cls(
            indexUrl=normalize_repo_url(_as_str(data.get("indexUrl"))),
            name=_as_str(data.get("name")),
            signingKey=_as_opt_str(data.get("signingKey")),
            isLegacy=_as_opt_bool(data.get("isLegacy")),
            extensionListUrl=_as_opt_str(data.get("extensionListUrl")),
            updatedAt=_as_int(data.get("updatedAt"), 0),
            extra=_extract_extra(data, _EXTENSION_REPO_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "indexUrl": normalize_repo_url(self.indexUrl),
                "name": self.name,
                "signingKey": self.signingKey,
                "isLegacy": self.isLegacy,
                "extensionListUrl": self.extensionListUrl,
                "updatedAt": self.updatedAt,
            },
            self.extra,
        )


@dataclass
class SyncExtensionRepoTombstoneV1:
    indexUrl: str
    deletedAt: int = 0
    extra: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncExtensionRepoTombstoneV1:
        return cls(
            indexUrl=normalize_repo_url(_as_str(data.get("indexUrl"))),
            deletedAt=_as_int(data.get("deletedAt"), 0),
            extra=_extract_extra(data, _EXTENSION_REPO_TOMBSTONE_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "indexUrl": normalize_repo_url(self.indexUrl),
                "deletedAt": self.deletedAt,
            },
            self.extra,
        )


@dataclass
class SyncExtensionV1:
    pkgName: str
    name: str = ""
    lang: str = ""
    repoUrl: str | None = None
    versionCode: int = 0
    updatedAt: int = 0
    extra: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncExtensionV1:
        raw_repo = _as_opt_str(data.get("repoUrl"))
        repo_url = normalize_repo_url(raw_repo) if raw_repo is not None and raw_repo.strip() != "" else raw_repo
        return cls(
            pkgName=normalize_pkg_name(_as_str(data.get("pkgName"))),
            name=_as_str(data.get("name")),
            lang=_as_str(data.get("lang")),
            repoUrl=repo_url,
            versionCode=_as_int(data.get("versionCode"), 0),
            updatedAt=_as_int(data.get("updatedAt"), 0),
            extra=_extract_extra(data, _EXTENSION_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "pkgName": normalize_pkg_name(self.pkgName),
                "name": self.name,
                "lang": self.lang,
                "repoUrl": self.repoUrl,
                "versionCode": self.versionCode,
                "updatedAt": self.updatedAt,
            },
            self.extra,
        )


@dataclass
class SyncExtensionTombstoneV1:
    pkgName: str
    deletedAt: int = 0
    extra: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncExtensionTombstoneV1:
        return cls(
            pkgName=normalize_pkg_name(_as_str(data.get("pkgName"))),
            deletedAt=_as_int(data.get("deletedAt"), 0),
            extra=_extract_extra(data, _EXTENSION_TOMBSTONE_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "pkgName": normalize_pkg_name(self.pkgName),
                "deletedAt": self.deletedAt,
            },
            self.extra,
        )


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
    extra: dict[str, Any] = field(default_factory=dict)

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
            extra=_extract_extra(data, _CHAPTER_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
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
            },
            self.extra,
        )


@dataclass
class SyncHistoryV1:
    chapterUrl: str
    lastRead: int = 0
    readDuration: int = 0
    extra: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncHistoryV1:
        return cls(
            chapterUrl=_as_str(data.get("chapterUrl")),
            lastRead=_as_int(data.get("lastRead"), 0),
            readDuration=_as_int(data.get("readDuration"), 0),
            extra=_extract_extra(data, _HISTORY_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "chapterUrl": self.chapterUrl,
                "lastRead": self.lastRead,
                "readDuration": self.readDuration,
            },
            self.extra,
        )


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
    extra: dict[str, Any] = field(default_factory=dict)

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
            extra=_extract_extra(data, _TRACK_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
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
            },
            self.extra,
        )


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
    notes: str | None = None
    excludedScanlators: list[str] = field(default_factory=list)
    updateStrategy: int = 0
    initialized: bool = False
    extra: dict[str, Any] = field(default_factory=dict)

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
            notes=_as_opt_str(data.get("notes")),
            excludedScanlators=_as_str_list(data.get("excludedScanlators")),
            updateStrategy=_as_int(data.get("updateStrategy"), 0),
            initialized=_as_bool(data.get("initialized"), False),
            extra=_extract_extra(data, _MANGA_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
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
                "notes": self.notes,
                "excludedScanlators": list(self.excludedScanlators),
                "updateStrategy": self.updateStrategy,
                "initialized": self.initialized,
            },
            self.extra,
        )


@dataclass
class SyncMangaTombstoneV1:
    source: int
    url: str
    deletedAt: int = 0
    extra: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncMangaTombstoneV1:
        return cls(
            source=_as_int(data.get("source"), 0),
            url=_as_str(data.get("url")),
            deletedAt=_as_int(data.get("deletedAt"), 0),
            extra=_extract_extra(data, _MANGA_TOMBSTONE_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "source": self.source,
                "url": self.url,
                "deletedAt": self.deletedAt,
            },
            self.extra,
        )


@dataclass
class SyncWorkSourceV1:
    source: int
    url: str
    priority: int = 1
    extra: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncWorkSourceV1:
        return cls(
            source=_as_int(data.get("source"), 0),
            url=_as_str(data.get("url")),
            priority=_as_int(data.get("priority"), 1),
            extra=_extract_extra(data, _WORK_SOURCE_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "source": self.source,
                "url": self.url,
                "priority": self.priority,
            },
            self.extra,
        )


@dataclass
class SyncUnifiedWorkV1:
    primarySource: int
    primaryUrl: str
    downloadMode: str = "WATERFALL_FAILOVER"
    checkAllSources: bool = False
    updatedAt: int = 0
    sources: list[SyncWorkSourceV1] = field(default_factory=list)
    extra: dict[str, Any] = field(default_factory=dict)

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
            extra=_extract_extra(data, _UNIFIED_WORK_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "primarySource": self.primarySource,
                "primaryUrl": self.primaryUrl,
                "downloadMode": self.downloadMode,
                "checkAllSources": self.checkAllSources,
                "updatedAt": self.updatedAt,
                "sources": [s.to_dict() for s in self.sources],
            },
            self.extra,
        )


@dataclass
class SyncWorkTombstoneV1:
    primarySource: int
    primaryUrl: str
    deletedAt: int = 0
    extra: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncWorkTombstoneV1:
        return cls(
            primarySource=_as_int(data.get("primarySource"), 0),
            primaryUrl=_as_str(data.get("primaryUrl")),
            deletedAt=_as_int(data.get("deletedAt"), 0),
            extra=_extract_extra(data, _WORK_TOMBSTONE_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "primarySource": self.primarySource,
                "primaryUrl": self.primaryUrl,
                "deletedAt": self.deletedAt,
            },
            self.extra,
        )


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
    extra: dict[str, Any] = field(default_factory=dict)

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
            extra=_extract_extra(data, _PANEL_BOOKMARK_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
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
            },
            self.extra,
        )


@dataclass
class SyncBookmarkTombstoneV1:
    bookmarkKey: str
    deletedAt: int = 0
    extra: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SyncBookmarkTombstoneV1:
        return cls(
            bookmarkKey=_as_str(data.get("bookmarkKey")),
            deletedAt=_as_int(data.get("deletedAt"), 0),
            extra=_extract_extra(data, _BOOKMARK_TOMBSTONE_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
                "bookmarkKey": self.bookmarkKey,
                "deletedAt": self.deletedAt,
            },
            self.extra,
        )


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
    extensionRepos: list[SyncExtensionRepoV1] = field(default_factory=list)
    deletedExtensionRepos: list[SyncExtensionRepoTombstoneV1] = field(default_factory=list)
    extensions: list[SyncExtensionV1] = field(default_factory=list)
    deletedExtensions: list[SyncExtensionTombstoneV1] = field(default_factory=list)
    extensionStorePriority: list[str] = field(default_factory=list)
    extensionStorePriorityUpdatedAt: int = 0
    sources: list[SyncSourceV1] = field(default_factory=list)
    extra: dict[str, Any] = field(default_factory=dict)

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
            lastWriterPlatform=_as_str(data.get("lastWriterPlatform"), "windows"),
            categories=_list_of("categories", SyncCategoryV1.from_dict),
            deletedCategories=_list_of("deletedCategories", SyncCategoryTombstoneV1.from_dict),
            manga=_list_of("manga", SyncMangaV1.from_dict),
            deletedManga=_list_of("deletedManga", SyncMangaTombstoneV1.from_dict),
            unifiedWorks=_list_of("unifiedWorks", SyncUnifiedWorkV1.from_dict),
            deletedUnifiedWorks=_list_of("deletedUnifiedWorks", SyncWorkTombstoneV1.from_dict),
            panelBookmarks=_list_of("panelBookmarks", SyncPanelBookmarkV1.from_dict),
            deletedPanelBookmarks=_list_of("deletedPanelBookmarks", SyncBookmarkTombstoneV1.from_dict),
            extensionRepos=_list_of("extensionRepos", SyncExtensionRepoV1.from_dict),
            deletedExtensionRepos=_list_of("deletedExtensionRepos", SyncExtensionRepoTombstoneV1.from_dict),
            extensions=_list_of("extensions", SyncExtensionV1.from_dict),
            deletedExtensions=_list_of("deletedExtensions", SyncExtensionTombstoneV1.from_dict),
            extensionStorePriority=_as_str_list(data.get("extensionStorePriority")),
            extensionStorePriorityUpdatedAt=_as_int(data.get("extensionStorePriorityUpdatedAt"), 0),
            sources=_list_of("sources", SyncSourceV1.from_dict),
            extra=_extract_extra(data, _ENVELOPE_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        return _apply_extra(
            {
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
                "extensionRepos": [r.to_dict() for r in self.extensionRepos],
                "deletedExtensionRepos": [r.to_dict() for r in self.deletedExtensionRepos],
                "extensions": [e.to_dict() for e in self.extensions],
                "deletedExtensions": [e.to_dict() for e in self.deletedExtensions],
                "extensionStorePriority": list(self.extensionStorePriority),
                "extensionStorePriorityUpdatedAt": self.extensionStorePriorityUpdatedAt,
                "sources": [s.to_dict() for s in self.sources],
            },
            self.extra,
        )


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
    """Decompress gzip UTF-8 JSON into SyncEnvelopeV1, preserving unknown keys."""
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
        extra=_merge_extra(loser.extra, winner.extra),
    )


def merge_extension_repo(local: SyncExtensionRepoV1, remote: SyncExtensionRepoV1) -> SyncExtensionRepoV1:
    """Merge two extension repo records by updatedAt with deterministic metadata tie-break."""
    if local.updatedAt > remote.updatedAt:
        winner, loser = local, remote
    elif remote.updatedAt > local.updatedAt:
        winner, loser = remote, local
    else:
        winner, loser = remote, local

    name = _pick_non_blank(winner.name, loser.name) or ""
    signing_key = _pick_non_blank(winner.signingKey, loser.signingKey)
    extension_list_url = _pick_non_blank(winner.extensionListUrl, loser.extensionListUrl)
    is_legacy = winner.isLegacy if winner.isLegacy is not None else loser.isLegacy

    return SyncExtensionRepoV1(
        indexUrl=normalize_repo_url(winner.indexUrl or loser.indexUrl),
        name=name,
        signingKey=signing_key,
        isLegacy=is_legacy,
        extensionListUrl=extension_list_url,
        updatedAt=max(local.updatedAt, remote.updatedAt),
        extra=_merge_extra(loser.extra, winner.extra),
    )


def merge_extension(local: SyncExtensionV1, remote: SyncExtensionV1) -> SyncExtensionV1:
    """Merge two installed extension records by updatedAt with deterministic tie-break."""
    if local.updatedAt > remote.updatedAt:
        winner, loser = local, remote
        version_code = winner.versionCode if winner.versionCode > 0 else loser.versionCode
    elif remote.updatedAt > local.updatedAt:
        winner, loser = remote, local
        version_code = winner.versionCode if winner.versionCode > 0 else loser.versionCode
    else:
        if local.versionCode > remote.versionCode:
            winner, loser = local, remote
        else:
            winner, loser = remote, local
        version_code = max(local.versionCode, remote.versionCode)

    name = _pick_non_blank(winner.name, loser.name) or ""
    lang = _pick_non_blank(winner.lang, loser.lang) or ""
    raw_repo = _pick_non_blank(winner.repoUrl, loser.repoUrl)
    repo_url = normalize_repo_url(raw_repo) if raw_repo is not None and raw_repo.strip() != "" else raw_repo

    return SyncExtensionV1(
        pkgName=normalize_pkg_name(winner.pkgName or loser.pkgName),
        name=name,
        lang=lang,
        repoUrl=repo_url,
        versionCode=version_code,
        updatedAt=max(local.updatedAt, remote.updatedAt),
        extra=_merge_extra(loser.extra, winner.extra),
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
        extra=_merge_extra(meta_loser.extra, meta_winner.extra),
    )


def merge_history(local: SyncHistoryV1, remote: SyncHistoryV1) -> SyncHistoryV1:
    return SyncHistoryV1(
        chapterUrl=remote.chapterUrl or local.chapterUrl,
        lastRead=max(local.lastRead, remote.lastRead),
        readDuration=max(local.readDuration, remote.readDuration),
        extra=_merge_extra(local.extra, remote.extra),
    )


def merge_track(local: SyncTrackV1, remote: SyncTrackV1) -> SyncTrackV1:
    if local.updatedAt > remote.updatedAt:
        merged_extra = _merge_extra(remote.extra, local.extra)
        res = SyncTrackV1.from_dict(local.to_dict())
        res.extra = merged_extra
        return res
    if remote.updatedAt > local.updatedAt:
        merged_extra = _merge_extra(local.extra, remote.extra)
        res = SyncTrackV1.from_dict(remote.to_dict())
        res.extra = merged_extra
        return res
    if local.lastChapterRead > remote.lastChapterRead:
        merged_extra = _merge_extra(remote.extra, local.extra)
        res = SyncTrackV1.from_dict(local.to_dict())
        res.extra = merged_extra
        return res
    merged_extra = _merge_extra(local.extra, remote.extra)
    res = SyncTrackV1.from_dict(remote.to_dict())
    res.extra = merged_extra
    return res


def merge_source(local: SyncSourceV1, remote: SyncSourceV1) -> SyncSourceV1:
    """Merge two source entries keyed by sourceId; prefer non-blank name, then remote."""
    return SyncSourceV1(
        sourceId=remote.sourceId,
        name=_pick_non_blank(remote.name, local.name) or "",
        extra=_merge_extra(local.extra, remote.extra),
    )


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
        notes = winner.notes
        excluded_scanlators = list(winner.excludedScanlators)
        update_strategy = winner.updateStrategy
        initialized = winner.initialized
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
        notes = winner.notes
        excluded_scanlators = list(winner.excludedScanlators)
        update_strategy = winner.updateStrategy
        initialized = winner.initialized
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
        notes = _pick_non_blank(winner.notes, loser.notes)
        excluded_scanlators = _pick_non_empty_list(winner.excludedScanlators, loser.excludedScanlators)
        update_strategy = winner.updateStrategy if winner.updateStrategy != 0 else loser.updateStrategy
        initialized = local.initialized or remote.initialized

    if preserve_remote_android_fields:
        # Suwayomi does not model Mihon viewerFlags or chapterFlags; preserve Android values verbatim.
        viewer_flags = remote.viewerFlags
        chapter_flags = remote.chapterFlags
        notes = notes if (notes is not None and notes.strip() != "") else remote.notes
        excluded_scanlators = excluded_scanlators if excluded_scanlators else list(remote.excludedScanlators)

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
        notes=notes,
        excludedScanlators=excluded_scanlators,
        updateStrategy=update_strategy,
        initialized=initialized,
        extra=_merge_extra(loser.extra, winner.extra),
    )


def merge_unified_work(local: SyncUnifiedWorkV1, remote: SyncUnifiedWorkV1) -> SyncUnifiedWorkV1:
    if local.updatedAt > remote.updatedAt:
        winner, loser = local, remote
    else:
        winner, loser = remote, local
    res = SyncUnifiedWorkV1.from_dict(winner.to_dict())
    res.extra = _merge_extra(loser.extra, winner.extra)
    return res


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
    # Extension repos & tombstones (keyed by normalized indexUrl)
    repo_tombstones: dict[str, int] = {}
    repo_tb_extra: dict[str, dict[str, Any]] = {}
    for tb in local.deletedExtensionRepos:
        key = normalize_repo_url(tb.indexUrl)
        if not key:
            continue
        if tb.deletedAt >= repo_tombstones.get(key, -1):
            repo_tombstones[key] = tb.deletedAt
            repo_tb_extra[key] = _merge_extra(repo_tb_extra.get(key, {}), tb.extra)
    for tb in remote.deletedExtensionRepos:
        key = normalize_repo_url(tb.indexUrl)
        if not key:
            continue
        if tb.deletedAt >= repo_tombstones.get(key, -1):
            repo_tombstones[key] = tb.deletedAt
            repo_tb_extra[key] = _merge_extra(repo_tb_extra.get(key, {}), tb.extra)

    repo_map: dict[str, SyncExtensionRepoV1] = {}
    for repo in local.extensionRepos:
        key = normalize_repo_url(repo.indexUrl)
        if not key:
            continue
        existing = repo_map.get(key)
        repo_map[key] = (
            merge_extension_repo(existing, repo) if existing else SyncExtensionRepoV1.from_dict(repo.to_dict())
        )
    for repo in remote.extensionRepos:
        key = normalize_repo_url(repo.indexUrl)
        if not key:
            continue
        existing = repo_map.get(key)
        repo_map[key] = (
            merge_extension_repo(existing, repo) if existing else SyncExtensionRepoV1.from_dict(repo.to_dict())
        )

    surviving_repos: list[SyncExtensionRepoV1] = []
    surviving_repo_tombstones: dict[str, int] = dict(repo_tombstones)
    for key in sorted(repo_map.keys()):
        repo = repo_map[key]
        deleted_at = surviving_repo_tombstones.get(key)
        if deleted_at is not None and deleted_at > repo.updatedAt:
            continue
        surviving_repo_tombstones.pop(key, None)
        surviving_repos.append(repo)

    # Installed extensions & tombstones (keyed by trimmed pkgName)
    ext_tombstones: dict[str, int] = {}
    ext_tb_extra: dict[str, dict[str, Any]] = {}
    for tb in local.deletedExtensions:
        key = normalize_pkg_name(tb.pkgName)
        if not key:
            continue
        if tb.deletedAt >= ext_tombstones.get(key, -1):
            ext_tombstones[key] = tb.deletedAt
            ext_tb_extra[key] = _merge_extra(ext_tb_extra.get(key, {}), tb.extra)
    for tb in remote.deletedExtensions:
        key = normalize_pkg_name(tb.pkgName)
        if not key:
            continue
        if tb.deletedAt >= ext_tombstones.get(key, -1):
            ext_tombstones[key] = tb.deletedAt
            ext_tb_extra[key] = _merge_extra(ext_tb_extra.get(key, {}), tb.extra)

    ext_map: dict[str, SyncExtensionV1] = {}
    for ext in local.extensions:
        key = normalize_pkg_name(ext.pkgName)
        if not key:
            continue
        existing = ext_map.get(key)
        ext_map[key] = merge_extension(existing, ext) if existing else SyncExtensionV1.from_dict(ext.to_dict())
    for ext in remote.extensions:
        key = normalize_pkg_name(ext.pkgName)
        if not key:
            continue
        existing = ext_map.get(key)
        ext_map[key] = merge_extension(existing, ext) if existing else SyncExtensionV1.from_dict(ext.to_dict())

    surviving_extensions: list[SyncExtensionV1] = []
    surviving_ext_tombstones: dict[str, int] = dict(ext_tombstones)
    for key in sorted(ext_map.keys()):
        ext = ext_map[key]
        deleted_at = surviving_ext_tombstones.get(key)
        if deleted_at is not None and deleted_at > ext.updatedAt:
            continue
        surviving_ext_tombstones.pop(key, None)
        surviving_extensions.append(ext)

    # Extension store priority
    if preserve_remote_android_only:
        merged_priority = list(remote.extensionStorePriority)
        merged_priority_updated_at = remote.extensionStorePriorityUpdatedAt
    elif local.extensionStorePriorityUpdatedAt > remote.extensionStorePriorityUpdatedAt:
        merged_priority = list(local.extensionStorePriority)
        merged_priority_updated_at = local.extensionStorePriorityUpdatedAt
    elif remote.extensionStorePriorityUpdatedAt > local.extensionStorePriorityUpdatedAt:
        merged_priority = list(remote.extensionStorePriority)
        merged_priority_updated_at = remote.extensionStorePriorityUpdatedAt
    else:
        merged_priority = (
            list(remote.extensionStorePriority)
            if remote.extensionStorePriority
            else list(local.extensionStorePriority)
        )
        merged_priority_updated_at = max(
            local.extensionStorePriorityUpdatedAt,
            remote.extensionStorePriorityUpdatedAt,
        )

    # Categories & tombstones
    cat_tombstones: dict[str, int] = {}
    cat_tb_extra: dict[str, dict[str, Any]] = {}
    for tb in local.deletedCategories:
        if tb.deletedAt >= cat_tombstones.get(tb.name, -1):
            cat_tombstones[tb.name] = tb.deletedAt
            cat_tb_extra[tb.name] = _merge_extra(cat_tb_extra.get(tb.name, {}), tb.extra)
    for tb in remote.deletedCategories:
        if tb.deletedAt >= cat_tombstones.get(tb.name, -1):
            cat_tombstones[tb.name] = tb.deletedAt
            cat_tb_extra[tb.name] = _merge_extra(cat_tb_extra.get(tb.name, {}), tb.extra)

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
    manga_tb_extra: dict[tuple[int, str], dict[str, Any]] = {}
    for tb in local.deletedManga:
        key = (tb.source, tb.url)
        if tb.deletedAt >= manga_tombstones.get(key, -1):
            manga_tombstones[key] = tb.deletedAt
            manga_tb_extra[key] = _merge_extra(manga_tb_extra.get(key, {}), tb.extra)
    for tb in remote.deletedManga:
        key = (tb.source, tb.url)
        if tb.deletedAt >= manga_tombstones.get(key, -1):
            manga_tombstones[key] = tb.deletedAt
            manga_tb_extra[key] = _merge_extra(manga_tb_extra.get(key, {}), tb.extra)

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
        work_tb_extra: dict[tuple[int, str], dict[str, Any]] = {}
        for tb in local.deletedUnifiedWorks:
            key = (tb.primarySource, tb.primaryUrl)
            if tb.deletedAt >= work_tombstones.get(key, -1):
                work_tombstones[key] = tb.deletedAt
                work_tb_extra[key] = _merge_extra(work_tb_extra.get(key, {}), tb.extra)
        for tb in remote.deletedUnifiedWorks:
            key = (tb.primarySource, tb.primaryUrl)
            if tb.deletedAt >= work_tombstones.get(key, -1):
                work_tombstones[key] = tb.deletedAt
                work_tb_extra[key] = _merge_extra(work_tb_extra.get(key, {}), tb.extra)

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
            SyncWorkTombstoneV1(
                primarySource=k[0],
                primaryUrl=k[1],
                deletedAt=surviving_work_tombstones[k],
                extra=work_tb_extra.get(k, {}),
            )
            for k in sorted(surviving_work_tombstones.keys())
        ]

        bm_tombstones: dict[str, int] = {}
        bm_tb_extra: dict[str, dict[str, Any]] = {}
        for tb in local.deletedPanelBookmarks:
            if tb.deletedAt >= bm_tombstones.get(tb.bookmarkKey, -1):
                bm_tombstones[tb.bookmarkKey] = tb.deletedAt
                bm_tb_extra[tb.bookmarkKey] = _merge_extra(bm_tb_extra.get(tb.bookmarkKey, {}), tb.extra)
        for tb in remote.deletedPanelBookmarks:
            if tb.deletedAt >= bm_tombstones.get(tb.bookmarkKey, -1):
                bm_tombstones[tb.bookmarkKey] = tb.deletedAt
                bm_tb_extra[tb.bookmarkKey] = _merge_extra(bm_tb_extra.get(tb.bookmarkKey, {}), tb.extra)

        bm_map: dict[str, SyncPanelBookmarkV1] = {}
        for bm in local.panelBookmarks:
            bm_map[bm.bookmarkKey] = SyncPanelBookmarkV1.from_dict(bm.to_dict())
        for bm in remote.panelBookmarks:
            existing = bm_map.get(bm.bookmarkKey)
            merged_bm = SyncPanelBookmarkV1.from_dict(bm.to_dict())
            if existing is not None:
                merged_bm.extra = _merge_extra(existing.extra, merged_bm.extra)
            bm_map[bm.bookmarkKey] = merged_bm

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
            SyncBookmarkTombstoneV1(
                bookmarkKey=k,
                deletedAt=surviving_bm_tombstones[k],
                extra=bm_tb_extra.get(k, {}),
            )
            for k in sorted(surviving_bm_tombstones.keys())
        ]

    # Sources (union keyed by sourceId; prefer non-blank name, then remote)
    source_map: dict[int, SyncSourceV1] = {}
    for src in local.sources:
        existing = source_map.get(src.sourceId)
        source_map[src.sourceId] = (
            merge_source(existing, src) if existing else SyncSourceV1.from_dict(src.to_dict())
        )
    for src in remote.sources:
        existing = source_map.get(src.sourceId)
        source_map[src.sourceId] = (
            merge_source(existing, src) if existing else SyncSourceV1.from_dict(src.to_dict())
        )
    merged_sources = sorted(source_map.values(), key=lambda s: s.sourceId)

    resolved_now = _now_ms() if now_ms is None else now_ms
    resolved_device_id = local.lastWriterDeviceId if device_id is None else device_id

    if preserve_remote_android_only or remote.updatedAt >= local.updatedAt:
        merged_extra = _merge_extra(local.extra, remote.extra)
    else:
        merged_extra = _merge_extra(remote.extra, local.extra)

    return SyncEnvelopeV1(
        schemaVersion=SCHEMA_VERSION,
        updatedAt=max(local.updatedAt, remote.updatedAt, resolved_now),
        lastWriterDeviceId=resolved_device_id,
        lastWriterPlatform=platform,
        categories=surviving_categories,
        deletedCategories=[
            SyncCategoryTombstoneV1(
                name=k,
                deletedAt=surviving_cat_tombstones[k],
                extra=cat_tb_extra.get(k, {}),
            )
            for k in sorted(surviving_cat_tombstones.keys())
        ],
        manga=surviving_manga,
        deletedManga=[
            SyncMangaTombstoneV1(
                source=k[0],
                url=k[1],
                deletedAt=surviving_manga_tombstones[k],
                extra=manga_tb_extra.get(k, {}),
            )
            for k in sorted(surviving_manga_tombstones.keys())
        ],
        unifiedWorks=surviving_works,
        deletedUnifiedWorks=surviving_work_tombstones_list,
        panelBookmarks=surviving_bookmarks,
        deletedPanelBookmarks=surviving_bookmark_tombstones_list,
        extensionRepos=surviving_repos,
        deletedExtensionRepos=[
            SyncExtensionRepoTombstoneV1(
                indexUrl=k,
                deletedAt=surviving_repo_tombstones[k],
                extra=repo_tb_extra.get(k, {}),
            )
            for k in sorted(surviving_repo_tombstones.keys())
        ],
        extensions=surviving_extensions,
        deletedExtensions=[
            SyncExtensionTombstoneV1(
                pkgName=k,
                deletedAt=surviving_ext_tombstones[k],
                extra=ext_tb_extra.get(k, {}),
            )
            for k in sorted(surviving_ext_tombstones.keys())
        ],
        extensionStorePriority=merged_priority,
        extensionStorePriorityUpdatedAt=merged_priority_updated_at,
        sources=merged_sources,
        extra=merged_extra,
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
    shelfKind/isHiddenVault, manga viewerFlags/chapterFlags,
    extensionStorePriority, and unknown extra keys.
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
