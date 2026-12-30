"""Deterministic v1 merge and wire-schema helpers for TachiMeowmi Cloud Sync.

Implements the exact ``tachimeowmi_sync_v1.json.gz`` schema and merge/tombstone
rules shared between the Android app and the Windows Suwayomi Sync Bridge.
Uses only the Python 3.12 standard library.
"""

from __future__ import annotations

import copy
from dataclasses import dataclass, field
from datetime import date
import gzip
import json
import re
import time
from typing import Any

SCHEMA_VERSION = 1
SYNC_FILENAME = "tachimeowmi_sync_v1.json.gz"
DEVICE_SYNC_PREFIX = "tachimeowmi_device_"
DEVICE_SYNC_SUFFIX = ".json.gz"
READING_ANCHOR_MAX_LENGTH = 8192
READING_ANCHOR_OFFSET_PPM_MAX = 1_000_000
READING_ANCHOR_PAGE_COUNT_MAX = 2_147_483_647  # Kotlin Int.MAX_VALUE
READING_ANCHOR_UPDATED_AT_MAX = 9_007_199_254_740_991  # JS Number.MAX_SAFE_INTEGER
ACTIVITY_MAX_BYTES = 262_144
ACTIVITY_MAX_KEYS = 2_048


class UnsupportedSchemaVersionError(ValueError):
    """Raised when a remote sync envelope has a schemaVersion newer than supported."""


def device_sync_filename(install_id: str) -> str:
    """Return the canonical per-device appDataFolder filename for an opaque UUID v4 installId."""
    cleaned = install_id.strip().lower()
    if not cleaned:
        raise ValueError("install_id must be a non-empty UUID string.")
    return f"{DEVICE_SYNC_PREFIX}{cleaned}{DEVICE_SYNC_SUFFIX}"


def is_device_sync_filename(name: str) -> bool:
    return bool(name and name.startswith(DEVICE_SYNC_PREFIX) and name.endswith(DEVICE_SYNC_SUFFIX))


def is_sync_envelope_filename(name: str) -> bool:
    return name == SYNC_FILENAME or (DEVICE_SYNC_PREFIX in (name or ""))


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


def _merge_extra_symmetric(a: dict[str, Any], b: dict[str, Any]) -> dict[str, Any]:
    """Commutative, associative merge of unknown extra dicts for equal-timestamp ties."""
    merged: dict[str, Any] = {}
    for k in sorted(set(a.keys()) | set(b.keys())):
        if k in a and k in b:
            ja = json.dumps(a[k], sort_keys=True, separators=(",", ":"), ensure_ascii=False)
            jb = json.dumps(b[k], sort_keys=True, separators=(",", ":"), ensure_ascii=False)
            merged[k] = copy.deepcopy(a[k] if ja <= jb else b[k])
        elif k in a:
            merged[k] = copy.deepcopy(a[k])
        else:
            merged[k] = copy.deepcopy(b[k])
    return merged


def _sym_str(a: str, b: str) -> str:
    a_non_blank = a.strip() != ""
    b_non_blank = b.strip() != ""
    if a_non_blank and b_non_blank:
        return a if a <= b else b
    if a_non_blank:
        return a
    if b_non_blank:
        return b
    return a if a <= b else b


def _sym_opt_str(a: str | None, b: str | None) -> str | None:
    a_non_blank = a is not None and a.strip() != ""
    b_non_blank = b is not None and b.strip() != ""
    if a_non_blank and b_non_blank:
        return a if a <= b else b
    if a_non_blank:
        return a
    if b_non_blank:
        return b
    if a is not None and b is not None:
        return a if a <= b else b
    return a if a is not None else b


def _sym_str_list(a: list[str], b: list[str]) -> list[str]:
    if a and b:
        return list(a if a <= b else b)
    if a:
        return list(a)
    return list(b)


def _sym_int_nonzero(a: int, b: int) -> int:
    if a != 0 and b != 0:
        return min(a, b)
    if a != 0:
        return a
    return b


def _sym_opt_bool(a: bool | None, b: bool | None) -> bool | None:
    if a is not None and b is not None:
        return a and b
    return a if a is not None else b


def _merge_hidden_vault_pair(
    val_a: bool | None,
    ts_a: int,
    val_b: bool | None,
    ts_b: int,
) -> bool | None:
    """Privacy-wins ambiguity rule for SyncCategoryV1.isHiddenVault.

    - True beats None/False on equal updatedAt.
    - None NEVER clears True even if None carries a newer updatedAt.
    - Only explicit False with strictly newer updatedAt clears True.
    """
    if val_a is True and val_b is True:
        return True
    if val_a is True:
        if val_b is False and ts_b > ts_a:
            return False
        return True
    if val_b is True:
        if val_a is False and ts_a > ts_b:
            return False
        return True
    if val_a is False or val_b is False:
        return False
    return None


def _merge_shelf_kind_pair(
    val_a: str | None,
    ts_a: int,
    val_b: str | None,
    ts_b: int,
) -> str | None:
    """Symmetric shelfKind merge: strictly newer wins (non-blank preferred over blank/null);
    on equal updatedAt, non-blank wins or lexicographically smaller non-blank string.
    """
    a_val = val_a if (val_a is not None and val_a.strip() != "") else None
    b_val = val_b if (val_b is not None and val_b.strip() != "") else None
    if a_val is None and b_val is None:
        return None
    if a_val is None:
        return b_val
    if b_val is None:
        return a_val
    if ts_a > ts_b:
        return a_val
    if ts_b > ts_a:
        return b_val
    return a_val if a_val <= b_val else b_val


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


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _reject_json_constant(token: str) -> Any:
    raise ValueError(f"Unsupported JSON constant: {token}")


def _exceeds_json_depth(raw: str, max_depth: int = 32) -> bool:
    """Return True if JSON container nesting in ``raw`` exceeds ``max_depth``."""
    depth = 0
    in_string = False
    escaped = False
    for ch in raw:
        if in_string:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_string = False
            continue
        if ch == '"':
            in_string = True
        elif ch in "{[":
            depth += 1
            if depth > max_depth:
                return True
        elif ch in "}]":
            if depth > 0:
                depth -= 1
    return False


def merge_activity(*raw_values: Any) -> str | None:
    """Normalize and join per-day, per-device counters without consulting any clocks."""
    counters: dict[tuple[str, str], tuple[int, int]] = {}
    for raw in raw_values:
        if not isinstance(raw, str) or not raw or len(raw) > ACTIVITY_MAX_BYTES:
            continue
        try:
            if len(raw.encode("utf-8")) > ACTIVITY_MAX_BYTES:
                continue
            if _exceeds_json_depth(raw):
                continue
            rows = json.loads(raw, parse_constant=_reject_json_constant)
        except (ValueError, RecursionError):
            continue
        if not isinstance(rows, list):
            continue
        for row in rows:
            if not isinstance(row, list) or len(row) != 4:
                continue
            day, device, active_ms, completed = row
            if (
                not isinstance(day, str) or len(day) != 10
                or not isinstance(device, str) or not re.fullmatch("[0-9a-f]{32}", device)
                or not _is_strict_int(active_ms) or not 0 <= active_ms <= 86_400_000
                or not _is_strict_int(completed) or not 0 <= completed <= 100_000
            ):
                continue
            try:
                if date.fromisoformat(day).isoformat() != day:  # Reject ISO week dates too.
                    continue
            except ValueError:
                continue
            key = (day, device)
            prior_ms, prior_completed = counters.get(key, (0, 0))
            counters[key] = (max(active_ms, prior_ms), max(completed, prior_completed))
    if not counters:
        return None
    retained = sorted(counters)[-ACTIVITY_MAX_KEYS:]
    return json.dumps([[*key, *counters[key]] for key in retained], separators=(",", ":"))


def compare_reading_anchor_raw(a: str, b: str) -> int:
    """Compare two raw ``readingAnchor`` strings in UTF-16 code-unit order (matching Kotlin/JS)."""
    a_bytes = a.encode("utf-16-be", errors="surrogatepass")
    b_bytes = b.encode("utf-16-be", errors="surrogatepass")
    if a_bytes < b_bytes:
        return -1
    if a_bytes > b_bytes:
        return 1
    return 0


def parse_reading_anchor(raw: Any) -> dict[str, Any] | None:
    """Validate and parse a ``readingAnchor`` JSON string.

    Returns the decoded dict when valid, or ``None`` when ``raw`` is not a
    non-blank JSON object string within ``READING_ANCHOR_MAX_LENGTH`` characters
    and UTF-8 bytes containing:
    - ``chapterUrl``: non-blank ``str``
    - ``page``: strict ``int`` with ``0 <= page < pageCount``
    - ``pageCount``: strict ``int`` with ``1 <= pageCount <= Int.MAX_VALUE``
    - ``offsetPpm``: strict ``int`` in ``0..1_000_000``
    - ``updatedAt``: strict ``int`` in ``1..9_007_199_254_740_991`` (epoch ms)
    """
    if not isinstance(raw, str) or not raw.strip():
        return None
    if len(raw) > READING_ANCHOR_MAX_LENGTH:
        return None
    try:
        if len(raw.encode("utf-8")) > READING_ANCHOR_MAX_LENGTH:
            return None
        if _exceeds_json_depth(raw):
            return None
        parsed = json.loads(raw, parse_constant=_reject_json_constant)
    except (ValueError, TypeError, UnicodeError, RecursionError):
        return None
    if not isinstance(parsed, dict):
        return None
    chapter_url = parsed.get("chapterUrl")
    page = parsed.get("page")
    page_count = parsed.get("pageCount")
    offset_ppm = parsed.get("offsetPpm")
    updated_at = parsed.get("updatedAt")
    if not isinstance(chapter_url, str) or not chapter_url.strip():
        return None
    if not _is_strict_int(page_count) or page_count <= 0 or page_count > READING_ANCHOR_PAGE_COUNT_MAX:
        return None
    if not _is_strict_int(page) or page < 0 or page >= page_count:
        return None
    if not _is_strict_int(offset_ppm) or offset_ppm < 0 or offset_ppm > READING_ANCHOR_OFFSET_PPM_MAX:
        return None
    if not _is_strict_int(updated_at) or updated_at <= 0 or updated_at > READING_ANCHOR_UPDATED_AT_MAX:
        return None
    return parsed


def validate_reading_anchor(raw: Any) -> str | None:
    """Return ``raw`` verbatim if it is a valid readingAnchor JSON string, else ``None``."""
    if parse_reading_anchor(raw) is None:
        return None
    return raw


def reading_anchor_updated_at(raw: Any) -> int | None:
    """Return the validated positive ``updatedAt`` epoch ms from ``raw``, or ``None``."""
    parsed = parse_reading_anchor(raw)
    if parsed is None:
        return None
    return int(parsed["updatedAt"])


def is_reading_anchor_newer(candidate_raw: Any, current_raw: Any) -> bool:
    """Return True iff validated ``candidate_raw`` strictly beats ``current_raw``.

    Invalid or missing ``current_raw`` loses to any valid candidate. Between two
    valid anchors, higher ``updatedAt`` wins; equal ``updatedAt`` ties break on
    UTF-16-BE code-unit order matching Kotlin ``String.compareTo`` and JS.
    """
    candidate_ts = reading_anchor_updated_at(candidate_raw)
    if candidate_ts is None:
        return False
    current_ts = reading_anchor_updated_at(current_raw)
    if current_ts is None:
        return True
    if candidate_ts != current_ts:
        return candidate_ts > current_ts
    assert isinstance(candidate_raw, str) and isinstance(current_raw, str)
    return compare_reading_anchor_raw(candidate_raw, current_raw) > 0


def merge_reading_anchor(local_raw: str | None, remote_raw: str | None) -> str | None:
    """Symmetrically merge two ``readingAnchor`` JSON strings.

    Valid anchors beat invalid/missing/oversized ones. Between two valid anchors,
    the higher ``updatedAt`` wins (preserving the raw string verbatim); equal
    ``updatedAt`` ties break on the lexicographically greater raw string in
    UTF-16-BE code-unit order (matching Kotlin ``String.compareTo`` and JS).
    """
    local_ts = reading_anchor_updated_at(local_raw)
    remote_ts = reading_anchor_updated_at(remote_raw)
    if local_ts is None and remote_ts is None:
        return None
    if local_ts is None:
        return remote_raw
    if remote_ts is None:
        return local_raw
    if local_ts > remote_ts:
        return local_raw
    if remote_ts > local_ts:
        return remote_raw
    assert local_raw is not None and remote_raw is not None
    return local_raw if compare_reading_anchor_raw(local_raw, remote_raw) >= 0 else remote_raw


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
        "chapterGroupChoice",
        "chapterGroupChoiceUpdatedAt",
        "readingAnchor",
        "activityV1",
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
    # Which translation group's uploads the title shows when several groups upload the same chapter:
    # None while no device has chosen, otherwise "" (the app picks), "__all__" (every upload) or a
    # group's name. It carries a time of its own, so choosing a group never competes with updatedAt.
    chapterGroupChoice: str | None = None
    chapterGroupChoiceUpdatedAt: int = 0
    # Optional JSON string carrying exact reading position:
    # {chapterUrl, page, pageCount, offsetPpm, updatedAt}. Merges independently of manga/chapter clocks.
    readingAnchor: str | None = None
    activityV1: str | None = None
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
            chapterGroupChoice=_as_opt_str(data.get("chapterGroupChoice")),
            chapterGroupChoiceUpdatedAt=_as_int(data.get("chapterGroupChoiceUpdatedAt"), 0),
            readingAnchor=validate_reading_anchor(data.get("readingAnchor")),
            activityV1=merge_activity(data.get("activityV1")),
            extra=_extract_extra(data, _MANGA_KEYS),
        )

    def to_dict(self) -> dict[str, Any]:
        payload = {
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
            "chapterGroupChoice": self.chapterGroupChoice,
            "chapterGroupChoiceUpdatedAt": self.chapterGroupChoiceUpdatedAt,
        }
        valid_anchor = validate_reading_anchor(self.readingAnchor)
        if valid_anchor is not None:
            payload["readingAnchor"] = valid_anchor
        activity = merge_activity(self.activityV1)
        if activity is not None:
            payload["activityV1"] = activity
        return _apply_extra(payload, self.extra)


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
    """Decompress gzip UTF-8 JSON into SyncEnvelopeV1, preserving unknown keys.

    Raises ``UnsupportedSchemaVersionError`` if ``schemaVersion > SCHEMA_VERSION``,
    or ``ValueError`` / ``OSError`` / ``json.JSONDecodeError`` on corrupt payloads.
    """
    if not raw_bytes:
        raise ValueError("Sync envelope payload is empty.")
    if raw_bytes.startswith(b"\x1f\x8b"):
        decoded = gzip.decompress(raw_bytes)
    else:
        decoded = raw_bytes
    data = json.loads(decoded.decode("utf-8"))
    if not isinstance(data, dict):
        raise ValueError("Sync envelope JSON root must be an object.")
    raw_version = data.get("schemaVersion")
    if raw_version is not None:
        if isinstance(raw_version, bool) or not isinstance(raw_version, int):
            raise ValueError(f"Invalid sync envelope schemaVersion: {raw_version!r}")
        if raw_version > SCHEMA_VERSION:
            raise UnsupportedSchemaVersionError(
                f"Sync envelope schemaVersion {raw_version} is newer than supported version {SCHEMA_VERSION}."
            )
    return SyncEnvelopeV1.from_dict(data)


def merge_category(local: SyncCategoryV1, remote: SyncCategoryV1) -> SyncCategoryV1:
    """Symmetrically merge two category records by updatedAt with privacy-wins Vault rule."""
    if local.updatedAt > remote.updatedAt:
        order = local.order
        flags = local.flags
        merged_extra = _merge_extra(remote.extra, local.extra)
    elif remote.updatedAt > local.updatedAt:
        order = remote.order
        flags = remote.flags
        merged_extra = _merge_extra(local.extra, remote.extra)
    else:
        order = min(local.order, remote.order)
        flags = max(local.flags, remote.flags)
        merged_extra = _merge_extra_symmetric(local.extra, remote.extra)

    shelf_kind = _merge_shelf_kind_pair(local.shelfKind, local.updatedAt, remote.shelfKind, remote.updatedAt)
    is_hidden_vault = _merge_hidden_vault_pair(
        local.isHiddenVault,
        local.updatedAt,
        remote.isHiddenVault,
        remote.updatedAt,
    )
    return SyncCategoryV1(
        name=_sym_str(local.name, remote.name),
        order=order,
        flags=flags,
        shelfKind=shelf_kind,
        isHiddenVault=is_hidden_vault,
        updatedAt=max(local.updatedAt, remote.updatedAt),
        extra=merged_extra,
    )


def merge_extension_repo(local: SyncExtensionRepoV1, remote: SyncExtensionRepoV1) -> SyncExtensionRepoV1:
    """Symmetrically merge two extension repo records by updatedAt."""
    if local.updatedAt > remote.updatedAt:
        name = _pick_non_blank(local.name, remote.name) or ""
        signing_key = _pick_non_blank(local.signingKey, remote.signingKey)
        extension_list_url = _pick_non_blank(local.extensionListUrl, remote.extensionListUrl)
        is_legacy = local.isLegacy if local.isLegacy is not None else remote.isLegacy
        merged_extra = _merge_extra(remote.extra, local.extra)
    elif remote.updatedAt > local.updatedAt:
        name = _pick_non_blank(remote.name, local.name) or ""
        signing_key = _pick_non_blank(remote.signingKey, local.signingKey)
        extension_list_url = _pick_non_blank(remote.extensionListUrl, local.extensionListUrl)
        is_legacy = remote.isLegacy if remote.isLegacy is not None else local.isLegacy
        merged_extra = _merge_extra(local.extra, remote.extra)
    else:
        name = _sym_str(local.name, remote.name)
        signing_key = _sym_opt_str(local.signingKey, remote.signingKey)
        extension_list_url = _sym_opt_str(local.extensionListUrl, remote.extensionListUrl)
        is_legacy = _sym_opt_bool(local.isLegacy, remote.isLegacy)
        merged_extra = _merge_extra_symmetric(local.extra, remote.extra)

    return SyncExtensionRepoV1(
        indexUrl=normalize_repo_url(_sym_str(local.indexUrl, remote.indexUrl)),
        name=name,
        signingKey=signing_key,
        isLegacy=is_legacy,
        extensionListUrl=extension_list_url,
        updatedAt=max(local.updatedAt, remote.updatedAt),
        extra=merged_extra,
    )


def merge_extension(local: SyncExtensionV1, remote: SyncExtensionV1) -> SyncExtensionV1:
    """Symmetrically merge two installed extension records by updatedAt."""
    norm_local_repo = (
        normalize_repo_url(local.repoUrl)
        if local.repoUrl is not None and local.repoUrl.strip() != ""
        else local.repoUrl
    )
    norm_remote_repo = (
        normalize_repo_url(remote.repoUrl)
        if remote.repoUrl is not None and remote.repoUrl.strip() != ""
        else remote.repoUrl
    )
    if local.updatedAt > remote.updatedAt:
        version_code = local.versionCode if local.versionCode > 0 else remote.versionCode
        name = _pick_non_blank(local.name, remote.name) or ""
        lang = _pick_non_blank(local.lang, remote.lang) or ""
        raw_repo = _pick_non_blank(norm_local_repo, norm_remote_repo)
        merged_extra = _merge_extra(remote.extra, local.extra)
    elif remote.updatedAt > local.updatedAt:
        version_code = remote.versionCode if remote.versionCode > 0 else local.versionCode
        name = _pick_non_blank(remote.name, local.name) or ""
        lang = _pick_non_blank(remote.lang, local.lang) or ""
        raw_repo = _pick_non_blank(norm_remote_repo, norm_local_repo)
        merged_extra = _merge_extra(local.extra, remote.extra)
    else:
        version_code = max(local.versionCode, remote.versionCode)
        name = _sym_str(local.name, remote.name)
        lang = _sym_str(local.lang, remote.lang)
        raw_repo = _sym_opt_str(norm_local_repo, norm_remote_repo)
        merged_extra = _merge_extra_symmetric(local.extra, remote.extra)

    repo_url = normalize_repo_url(raw_repo) if raw_repo is not None and raw_repo.strip() != "" else raw_repo
    return SyncExtensionV1(
        pkgName=normalize_pkg_name(_sym_str(local.pkgName, remote.pkgName)),
        name=name,
        lang=lang,
        repoUrl=repo_url,
        versionCode=version_code,
        updatedAt=max(local.updatedAt, remote.updatedAt),
        extra=merged_extra,
    )


def merge_chapter(local: SyncChapterV1, remote: SyncChapterV1) -> SyncChapterV1:
    """Symmetrically merge two chapter records using lastModifiedAt or monotonic fallback."""
    if local.lastModifiedAt != remote.lastModifiedAt:
        if local.lastModifiedAt > remote.lastModifiedAt:
            meta_winner, meta_loser = local, remote
        else:
            meta_winner, meta_loser = remote, local
        read = meta_winner.read
        bookmark = meta_winner.bookmark
        last_page_read = meta_winner.lastPageRead
        name = meta_winner.name if meta_winner.name.strip() != "" else meta_loser.name
        scanlator = _pick_non_blank(meta_winner.scanlator, meta_loser.scanlator)
        chapter_number = (
            meta_winner.chapterNumber if meta_winner.chapterNumber != -1.0 else meta_loser.chapterNumber
        )
        source_order = meta_winner.sourceOrder if meta_winner.sourceOrder != 0 else meta_loser.sourceOrder
        merged_extra = _merge_extra(meta_loser.extra, meta_winner.extra)
    else:
        read = local.read or remote.read
        bookmark = local.bookmark or remote.bookmark
        last_page_read = max(local.lastPageRead, remote.lastPageRead)
        name = _sym_str(local.name, remote.name)
        scanlator = _sym_opt_str(local.scanlator, remote.scanlator)
        if local.chapterNumber != -1.0 and remote.chapterNumber != -1.0:
            chapter_number = min(local.chapterNumber, remote.chapterNumber)
        elif local.chapterNumber != -1.0:
            chapter_number = local.chapterNumber
        else:
            chapter_number = remote.chapterNumber
        source_order = _sym_int_nonzero(local.sourceOrder, remote.sourceOrder)
        merged_extra = _merge_extra_symmetric(local.extra, remote.extra)

    return SyncChapterV1(
        url=_sym_str(local.url, remote.url),
        name=name,
        scanlator=scanlator,
        read=read,
        bookmark=bookmark,
        lastPageRead=last_page_read,
        chapterNumber=chapter_number,
        sourceOrder=source_order,
        dateFetch=max(local.dateFetch, remote.dateFetch),
        dateUpload=max(local.dateUpload, remote.dateUpload),
        lastModifiedAt=max(local.lastModifiedAt, remote.lastModifiedAt),
        extra=merged_extra,
    )


def merge_history(local: SyncHistoryV1, remote: SyncHistoryV1) -> SyncHistoryV1:
    return SyncHistoryV1(
        chapterUrl=_sym_str(local.chapterUrl, remote.chapterUrl),
        lastRead=max(local.lastRead, remote.lastRead),
        readDuration=max(local.readDuration, remote.readDuration),
        extra=_merge_extra_symmetric(local.extra, remote.extra),
    )


def _track_tie_key(t: SyncTrackV1) -> tuple[Any, ...]:
    return (
        t.remoteId,
        t.status,
        t.totalChapters,
        t.score,
        t.title,
        t.remoteUrl,
        t.startDate,
        t.finishDate,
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
    if remote.lastChapterRead > local.lastChapterRead:
        merged_extra = _merge_extra(local.extra, remote.extra)
        res = SyncTrackV1.from_dict(remote.to_dict())
        res.extra = merged_extra
        return res
    winner = local if _track_tie_key(local) <= _track_tie_key(remote) else remote
    res = SyncTrackV1.from_dict(winner.to_dict())
    res.extra = _merge_extra_symmetric(local.extra, remote.extra)
    return res


def merge_source(local: SyncSourceV1, remote: SyncSourceV1) -> SyncSourceV1:
    """Symmetrically merge two source entries keyed by sourceId; prefer non-blank name, else lexicographic min."""
    return SyncSourceV1(
        sourceId=local.sourceId if local.sourceId == remote.sourceId else min(local.sourceId, remote.sourceId),
        name=_sym_str(local.name, remote.name),
        extra=_merge_extra_symmetric(local.extra, remote.extra),
    )


def merge_manga(
    local: SyncMangaV1,
    remote: SyncMangaV1,
    preserve_remote_android_fields: bool = False,
) -> SyncMangaV1:
    """Symmetrically merge two manga records keyed by (source, url)."""
    if local.updatedAt > remote.updatedAt:
        title = local.title
        artist = local.artist
        author = local.author
        description = local.description
        genre = list(local.genre)
        status = local.status
        thumbnail_url = local.thumbnailUrl
        viewer_flags = local.viewerFlags
        chapter_flags = local.chapterFlags
        favorite = local.favorite
        categories = list(local.categories)
        notes = local.notes
        excluded_scanlators = list(local.excludedScanlators)
        update_strategy = local.updateStrategy
        initialized = local.initialized
        merged_extra = _merge_extra(remote.extra, local.extra)
    elif remote.updatedAt > local.updatedAt:
        title = remote.title
        artist = remote.artist
        author = remote.author
        description = remote.description
        genre = list(remote.genre)
        status = remote.status
        thumbnail_url = remote.thumbnailUrl
        viewer_flags = remote.viewerFlags
        chapter_flags = remote.chapterFlags
        favorite = remote.favorite
        categories = list(remote.categories)
        notes = remote.notes
        excluded_scanlators = list(remote.excludedScanlators)
        update_strategy = remote.updateStrategy
        initialized = remote.initialized
        merged_extra = _merge_extra(local.extra, remote.extra)
    else:
        title = _sym_str(local.title, remote.title)
        artist = _sym_opt_str(local.artist, remote.artist)
        author = _sym_opt_str(local.author, remote.author)
        description = _sym_opt_str(local.description, remote.description)
        genre = _sym_str_list(local.genre, remote.genre)
        status = _sym_int_nonzero(local.status, remote.status)
        thumbnail_url = _sym_opt_str(local.thumbnailUrl, remote.thumbnailUrl)
        viewer_flags = _sym_int_nonzero(local.viewerFlags, remote.viewerFlags)
        chapter_flags = _sym_int_nonzero(local.chapterFlags, remote.chapterFlags)
        favorite = local.favorite or remote.favorite
        categories = _sym_str_list(sorted(set(local.categories)), sorted(set(remote.categories)))
        notes = _sym_opt_str(local.notes, remote.notes)
        excluded_scanlators = _sym_str_list(
            sorted(set(local.excludedScanlators)),
            sorted(set(remote.excludedScanlators)),
        )
        update_strategy = _sym_int_nonzero(local.updateStrategy, remote.updateStrategy)
        initialized = local.initialized or remote.initialized
        merged_extra = _merge_extra_symmetric(local.extra, remote.extra)

    if preserve_remote_android_fields:
        # Suwayomi does not model Mihon viewerFlags or chapterFlags; preserve Android values verbatim.
        viewer_flags = remote.viewerFlags
        chapter_flags = remote.chapterFlags
        notes = notes if (notes is not None and notes.strip() != "") else remote.notes
        excluded_scanlators = excluded_scanlators if excluded_scanlators else list(remote.excludedScanlators)

    # The translation group chosen last wins, whichever side has the newer title details. Chosen at the
    # same moment, both sides settle on the same one.
    if local.chapterGroupChoiceUpdatedAt > remote.chapterGroupChoiceUpdatedAt:
        chapter_group_choice = local.chapterGroupChoice
    elif remote.chapterGroupChoiceUpdatedAt > local.chapterGroupChoiceUpdatedAt:
        chapter_group_choice = remote.chapterGroupChoice
    else:
        chapter_group_choice = _sym_opt_str(local.chapterGroupChoice, remote.chapterGroupChoice)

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

    # Exact reading position merges symmetrically and independently of manga.updatedAt and chapter clocks.
    reading_anchor = merge_reading_anchor(local.readingAnchor, remote.readingAnchor)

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
        chapters=sorted(chapter_map.values(), key=lambda c: (c.sourceOrder, c.url)),
        history=sorted(history_map.values(), key=lambda h: h.chapterUrl),
        tracks=sorted(track_map.values(), key=lambda t: t.trackerId),
        notes=notes,
        excludedScanlators=excluded_scanlators,
        updateStrategy=update_strategy,
        initialized=initialized,
        chapterGroupChoice=chapter_group_choice,
        chapterGroupChoiceUpdatedAt=max(local.chapterGroupChoiceUpdatedAt, remote.chapterGroupChoiceUpdatedAt),
        readingAnchor=reading_anchor,
        activityV1=merge_activity(local.activityV1, remote.activityV1),
        extra=merged_extra,
    )


def _fill_missing_source_titles(winner: list[SyncWorkSourceV1], other: list[SyncWorkSourceV1]) -> None:
    """Give the winning links a title only the other side knows; the links stay the winner's.

    A linked title's name travels with the link so a device that never opened it can add it by name.
    """
    known = {
        (s.source, s.url): s.extra.get("title")
        for s in other
        if str(s.extra.get("title") or "").strip()
    }
    for src in winner:
        if not str(src.extra.get("title") or "").strip() and (src.source, src.url) in known:
            src.extra = {**src.extra, "title": known[(src.source, src.url)]}


def merge_unified_work(local: SyncUnifiedWorkV1, remote: SyncUnifiedWorkV1) -> SyncUnifiedWorkV1:
    """Symmetrically merge two SyncUnifiedWorkV1 records by updatedAt with lexicographic tie-break."""
    if local.updatedAt > remote.updatedAt:
        res = SyncUnifiedWorkV1.from_dict(local.to_dict())
        res.sources = sorted(res.sources, key=lambda s: (s.priority, s.source, s.url))
        _fill_missing_source_titles(res.sources, remote.sources)
        res.extra = _merge_extra(remote.extra, local.extra)
        return res
    if remote.updatedAt > local.updatedAt:
        res = SyncUnifiedWorkV1.from_dict(remote.to_dict())
        res.sources = sorted(res.sources, key=lambda s: (s.priority, s.source, s.url))
        _fill_missing_source_titles(res.sources, local.sources)
        res.extra = _merge_extra(local.extra, remote.extra)
        return res

    src_map: dict[tuple[int, str], SyncWorkSourceV1] = {}
    for ws in list(local.sources) + list(remote.sources):
        k = (ws.source, ws.url)
        existing = src_map.get(k)
        if existing is None:
            src_map[k] = SyncWorkSourceV1.from_dict(ws.to_dict())
        else:
            src_map[k] = SyncWorkSourceV1(
                source=ws.source,
                url=ws.url,
                priority=min(existing.priority, ws.priority),
                extra=_merge_extra_symmetric(existing.extra, ws.extra),
            )
    return SyncUnifiedWorkV1(
        primarySource=local.primarySource,
        primaryUrl=local.primaryUrl,
        downloadMode=_sym_str(local.downloadMode, remote.downloadMode),
        checkAllSources=local.checkAllSources or remote.checkAllSources,
        updatedAt=max(local.updatedAt, remote.updatedAt),
        sources=sorted(src_map.values(), key=lambda s: (s.priority, s.source, s.url)),
        extra=_merge_extra_symmetric(local.extra, remote.extra),
    )


def merge_panel_bookmark(local: SyncPanelBookmarkV1, remote: SyncPanelBookmarkV1) -> SyncPanelBookmarkV1:
    """Symmetrically merge two SyncPanelBookmarkV1 records keyed by bookmarkKey."""
    if local.createdAt > remote.createdAt:
        winner, loser = local, remote
        merged_extra = _merge_extra(loser.extra, winner.extra)
        return SyncPanelBookmarkV1(
            bookmarkKey=winner.bookmarkKey,
            source=winner.source,
            mangaUrl=winner.mangaUrl,
            chapterUrl=winner.chapterUrl,
            pageIndex=winner.pageIndex,
            note=_pick_non_blank(winner.note, loser.note),
            mangaTitle=_pick_non_blank(winner.mangaTitle, loser.mangaTitle),
            chapterTitle=_pick_non_blank(winner.chapterTitle, loser.chapterTitle),
            createdAt=winner.createdAt,
            snapshotFileName=_pick_non_blank(winner.snapshotFileName, loser.snapshotFileName),
            snapshotSha256=_pick_non_blank(winner.snapshotSha256, loser.snapshotSha256),
            extra=merged_extra,
        )
    if remote.createdAt > local.createdAt:
        winner, loser = remote, local
        merged_extra = _merge_extra(loser.extra, winner.extra)
        return SyncPanelBookmarkV1(
            bookmarkKey=winner.bookmarkKey,
            source=winner.source,
            mangaUrl=winner.mangaUrl,
            chapterUrl=winner.chapterUrl,
            pageIndex=winner.pageIndex,
            note=_pick_non_blank(winner.note, loser.note),
            mangaTitle=_pick_non_blank(winner.mangaTitle, loser.mangaTitle),
            chapterTitle=_pick_non_blank(winner.chapterTitle, loser.chapterTitle),
            createdAt=winner.createdAt,
            snapshotFileName=_pick_non_blank(winner.snapshotFileName, loser.snapshotFileName),
            snapshotSha256=_pick_non_blank(winner.snapshotSha256, loser.snapshotSha256),
            extra=merged_extra,
        )
    return SyncPanelBookmarkV1(
        bookmarkKey=_sym_str(local.bookmarkKey, remote.bookmarkKey),
        source=min(local.source, remote.source),
        mangaUrl=_sym_str(local.mangaUrl, remote.mangaUrl),
        chapterUrl=_sym_str(local.chapterUrl, remote.chapterUrl),
        pageIndex=min(local.pageIndex, remote.pageIndex),
        note=_sym_opt_str(local.note, remote.note),
        mangaTitle=_sym_opt_str(local.mangaTitle, remote.mangaTitle),
        chapterTitle=_sym_opt_str(local.chapterTitle, remote.chapterTitle),
        createdAt=local.createdAt,
        snapshotFileName=_sym_opt_str(local.snapshotFileName, remote.snapshotFileName),
        snapshotSha256=_sym_opt_str(local.snapshotSha256, remote.snapshotSha256),
        extra=_merge_extra_symmetric(local.extra, remote.extra),
    )


def _merge_tombstone_entry(
    tombstones: dict[Any, int],
    extras: dict[Any, dict[str, Any]],
    key: Any,
    deleted_at: int,
    extra: dict[str, Any],
) -> None:
    prev = tombstones.get(key)
    if prev is None or deleted_at > prev:
        tombstones[key] = deleted_at
        extras[key] = _merge_extra(extras.get(key, {}), extra)
    elif deleted_at == prev:
        extras[key] = _merge_extra_symmetric(extras.get(key, {}), extra)


def _merge_unified_works(
    local: SyncEnvelopeV1,
    remote: SyncEnvelopeV1,
) -> tuple[list[SyncUnifiedWorkV1], list[SyncWorkTombstoneV1]]:
    """Merge both sides' linked sources: the later change to a title wins, and so does a later removal."""
    work_tombstones: dict[tuple[int, str], int] = {}
    work_tb_extra: dict[tuple[int, str], dict[str, Any]] = {}
    for tb in list(local.deletedUnifiedWorks) + list(remote.deletedUnifiedWorks):
        key = (tb.primarySource, tb.primaryUrl)
        _merge_tombstone_entry(work_tombstones, work_tb_extra, key, tb.deletedAt, tb.extra)

    work_map: dict[tuple[int, str], SyncUnifiedWorkV1] = {}
    for w in list(local.unifiedWorks) + list(remote.unifiedWorks):
        key = (w.primarySource, w.primaryUrl)
        existing = work_map.get(key)
        if existing:
            work_map[key] = merge_unified_work(existing, w)
        else:
            copied = SyncUnifiedWorkV1.from_dict(w.to_dict())
            copied.sources.sort(key=lambda s: (s.priority, s.source, s.url))
            work_map[key] = copied

    surviving_works: list[SyncUnifiedWorkV1] = []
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
    return surviving_works, surviving_work_tombstones_list


def canonicalize_envelope(envelope: SyncEnvelopeV1) -> SyncEnvelopeV1:
    """Return a deep copy of ``envelope`` with all arrays in canonical deterministic order."""
    res = SyncEnvelopeV1.from_dict(envelope.to_dict())
    res.categories.sort(key=lambda c: c.name)
    res.deletedCategories.sort(key=lambda tb: tb.name)
    for m in res.manga:
        m.chapters.sort(key=lambda c: (c.sourceOrder, c.url))
        m.history.sort(key=lambda h: h.chapterUrl)
        m.tracks.sort(key=lambda t: t.trackerId)
    res.manga.sort(key=lambda m: (m.source, m.url))
    res.deletedManga.sort(key=lambda tb: (tb.source, tb.url))
    for w in res.unifiedWorks:
        w.sources.sort(key=lambda s: (s.priority, s.source, s.url))
    res.unifiedWorks.sort(key=lambda w: (w.primarySource, w.primaryUrl))
    res.deletedUnifiedWorks.sort(key=lambda tb: (tb.primarySource, tb.primaryUrl))
    res.panelBookmarks.sort(key=lambda b: b.bookmarkKey)
    res.deletedPanelBookmarks.sort(key=lambda tb: tb.bookmarkKey)
    res.extensionRepos.sort(key=lambda r: normalize_repo_url(r.indexUrl))
    res.deletedExtensionRepos.sort(key=lambda tb: normalize_repo_url(tb.indexUrl))
    res.extensions.sort(key=lambda e: normalize_pkg_name(e.pkgName))
    res.deletedExtensions.sort(key=lambda tb: normalize_pkg_name(tb.pkgName))
    res.sources.sort(key=lambda s: s.sourceId)
    return res


def merge_envelopes(
    local: SyncEnvelopeV1,
    remote: SyncEnvelopeV1,
    *,
    now_ms: int | None = None,
    device_id: str | None = None,
    platform: str = "windows",
    preserve_remote_android_only: bool = False,
    merge_unified_works: bool = False,
) -> SyncEnvelopeV1:
    """Deterministically and symmetrically merge local and remote SyncEnvelopeV1 payloads.

    With ``preserve_remote_android_only`` the structures only the phone keeps are copied from
    ``remote`` as they are. ``merge_unified_works`` takes linked sources out of that set: the desktop
    app keeps them too, so they are merged like everything else both sides can change.
    """
    # Extension repos & tombstones (keyed by normalized indexUrl)
    repo_tombstones: dict[str, int] = {}
    repo_tb_extra: dict[str, dict[str, Any]] = {}
    for tb in list(local.deletedExtensionRepos) + list(remote.deletedExtensionRepos):
        key = normalize_repo_url(tb.indexUrl)
        if not key:
            continue
        _merge_tombstone_entry(repo_tombstones, repo_tb_extra, key, tb.deletedAt, tb.extra)

    repo_map: dict[str, SyncExtensionRepoV1] = {}
    for repo in list(local.extensionRepos) + list(remote.extensionRepos):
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
    for tb in list(local.deletedExtensions) + list(remote.deletedExtensions):
        key = normalize_pkg_name(tb.pkgName)
        if not key:
            continue
        _merge_tombstone_entry(ext_tombstones, ext_tb_extra, key, tb.deletedAt, tb.extra)

    ext_map: dict[str, SyncExtensionV1] = {}
    for ext in list(local.extensions) + list(remote.extensions):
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
        merged_priority = _sym_str_list(local.extensionStorePriority, remote.extensionStorePriority)
        merged_priority_updated_at = max(
            local.extensionStorePriorityUpdatedAt,
            remote.extensionStorePriorityUpdatedAt,
        )

    # Categories & tombstones
    cat_tombstones: dict[str, int] = {}
    cat_tb_extra: dict[str, dict[str, Any]] = {}
    for tb in list(local.deletedCategories) + list(remote.deletedCategories):
        _merge_tombstone_entry(cat_tombstones, cat_tb_extra, tb.name, tb.deletedAt, tb.extra)

    cat_map: dict[str, SyncCategoryV1] = {}
    for cat in list(local.categories) + list(remote.categories):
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
    for tb in list(local.deletedManga) + list(remote.deletedManga):
        key = (tb.source, tb.url)
        _merge_tombstone_entry(manga_tombstones, manga_tb_extra, key, tb.deletedAt, tb.extra)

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
        manga.chapters.sort(key=lambda c: (c.sourceOrder, c.url))
        manga.history.sort(key=lambda h: h.chapterUrl)
        manga.tracks.sort(key=lambda t: t.trackerId)
        deleted_at = surviving_manga_tombstones.get(key)
        if deleted_at is not None and deleted_at > manga.updatedAt:
            continue
        surviving_manga_tombstones.pop(key, None)
        surviving_manga.append(manga)

    # Unified works & Panel bookmarks
    if preserve_remote_android_only and not merge_unified_works:
        # Kept verbatim: this side has no linked sources of its own to merge in.
        surviving_works = sorted(
            [SyncUnifiedWorkV1.from_dict(w.to_dict()) for w in remote.unifiedWorks],
            key=lambda w: (w.primarySource, w.primaryUrl),
        )
        for w in surviving_works:
            w.sources.sort(key=lambda s: (s.priority, s.source, s.url))
        surviving_work_tombstones_list = sorted(
            [SyncWorkTombstoneV1.from_dict(tb.to_dict()) for tb in remote.deletedUnifiedWorks],
            key=lambda tb: (tb.primarySource, tb.primaryUrl),
        )
    else:
        surviving_works, surviving_work_tombstones_list = _merge_unified_works(local, remote)

    if preserve_remote_android_only:
        # Windows Sync Bridge preserves Android-only structures verbatim.
        surviving_bookmarks = sorted(
            [SyncPanelBookmarkV1.from_dict(b.to_dict()) for b in remote.panelBookmarks],
            key=lambda b: b.bookmarkKey,
        )
        surviving_bookmark_tombstones_list = sorted(
            [SyncBookmarkTombstoneV1.from_dict(tb.to_dict()) for tb in remote.deletedPanelBookmarks],
            key=lambda tb: tb.bookmarkKey,
        )
    else:
        bm_tombstones: dict[str, int] = {}
        bm_tb_extra: dict[str, dict[str, Any]] = {}
        for tb in list(local.deletedPanelBookmarks) + list(remote.deletedPanelBookmarks):
            _merge_tombstone_entry(bm_tombstones, bm_tb_extra, tb.bookmarkKey, tb.deletedAt, tb.extra)

        bm_map: dict[str, SyncPanelBookmarkV1] = {}
        for bm in list(local.panelBookmarks) + list(remote.panelBookmarks):
            existing = bm_map.get(bm.bookmarkKey)
            bm_map[bm.bookmarkKey] = (
                merge_panel_bookmark(existing, bm)
                if existing
                else SyncPanelBookmarkV1.from_dict(bm.to_dict())
            )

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

    # Sources (union keyed by sourceId; prefer non-blank name, else lexicographic min)
    source_map: dict[int, SyncSourceV1] = {}
    for src in list(local.sources) + list(remote.sources):
        existing = source_map.get(src.sourceId)
        source_map[src.sourceId] = (
            merge_source(existing, src) if existing else SyncSourceV1.from_dict(src.to_dict())
        )
    merged_sources = sorted(source_map.values(), key=lambda s: s.sourceId)

    resolved_now = _now_ms() if now_ms is None else now_ms
    resolved_device_id = local.lastWriterDeviceId if device_id is None else device_id

    if preserve_remote_android_only:
        merged_extra = _merge_extra(local.extra, remote.extra)
    elif local.updatedAt > remote.updatedAt:
        merged_extra = _merge_extra(remote.extra, local.extra)
    elif remote.updatedAt > local.updatedAt:
        merged_extra = _merge_extra(local.extra, remote.extra)
    else:
        merged_extra = _merge_extra_symmetric(local.extra, remote.extra)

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


def reduce_envelopes(
    envelopes: list[SyncEnvelopeV1],
    *,
    now_ms: int | None = None,
    device_id: str = "",
    platform: str = "windows",
) -> SyncEnvelopeV1:
    """Commutative, associative, idempotent N-way reduction of remote SyncEnvelopeV1 payloads.

    NEVER uses ``preserve_remote_android_only`` chaining across remote files so that
    categories, manga, unifiedWorks, panelBookmarks, and all tombstones converge to the
    exact same state regardless of input ordering.
    """
    if not envelopes:
        return SyncEnvelopeV1(
            schemaVersion=SCHEMA_VERSION,
            updatedAt=0 if now_ms is None else now_ms,
            lastWriterDeviceId=device_id,
            lastWriterPlatform=platform,
        )

    # Track exact per-category privacy/shelfKind timestamps across all inputs so
    # 3-way mixtures of True / False / None remain strictly associative.
    max_true_ts: dict[str, int] = {}
    max_false_ts: dict[str, int] = {}
    best_shelf: dict[str, tuple[int, str]] = {}
    for env in envelopes:
        for cat in env.categories:
            if cat.isHiddenVault is True:
                prev_t = max_true_ts.get(cat.name)
                if prev_t is None or cat.updatedAt > prev_t:
                    max_true_ts[cat.name] = cat.updatedAt
            elif cat.isHiddenVault is False:
                prev_f = max_false_ts.get(cat.name)
                if prev_f is None or cat.updatedAt > prev_f:
                    max_false_ts[cat.name] = cat.updatedAt
            if cat.shelfKind is not None and cat.shelfKind.strip() != "":
                prev_sk = best_shelf.get(cat.name)
                if prev_sk is None or cat.updatedAt > prev_sk[0] or (
                    cat.updatedAt == prev_sk[0] and cat.shelfKind < prev_sk[1]
                ):
                    best_shelf[cat.name] = (cat.updatedAt, cat.shelfKind)

    acc = canonicalize_envelope(envelopes[0])
    # Resolve single-envelope self-tombstones & duplicate keys cleanly via idempotent merge.
    acc = merge_envelopes(
        acc,
        acc,
        now_ms=0,
        device_id=device_id,
        platform=platform,
        preserve_remote_android_only=False,
    )
    for env in envelopes[1:]:
        acc = merge_envelopes(
            acc,
            env,
            now_ms=0,
            device_id=device_id,
            platform=platform,
            preserve_remote_android_only=False,
        )

    for cat in acc.categories:
        t_ts = max_true_ts.get(cat.name)
        f_ts = max_false_ts.get(cat.name)
        if t_ts is not None:
            cat.isHiddenVault = False if (f_ts is not None and f_ts > t_ts) else True
        elif f_ts is not None:
            cat.isHiddenVault = False
        else:
            cat.isHiddenVault = None
        if cat.name in best_shelf:
            cat.shelfKind = best_shelf[cat.name][1]
        else:
            cat.shelfKind = None

    if now_ms is not None:
        acc.updatedAt = max(acc.updatedAt, now_ms)
    acc.lastWriterDeviceId = device_id
    acc.lastWriterPlatform = platform
    return canonicalize_envelope(acc)


def manga_key_str(source: int, url: str) -> str:
    return f"{source}|{url}"


def classify_vault_entities(
    merged: SyncEnvelopeV1,
    prior_vault: dict[str, Any] | None = None,
) -> tuple[set[str], set[str]]:
    """Classify Vault categories and Vault/mixed-privacy/ambiguous manga keys under privacy-wins.

    - ANY category with ``isHiddenVault == True`` is a Vault category.
    - ANY category previously recorded as hidden whose ``isHiddenVault`` is ``None`` (ambiguous)
      remains hidden.
    - ANY manga belonging to >= 1 Vault category (including mixed public + Vault) OR flagged
      ambiguous/hidden is treated as Vault.
    """
    prior_hidden_cats = {
        str(c).strip()
        for c in ((prior_vault or {}).get("hiddenCategoryNames") or [])
        if isinstance(c, str) and str(c).strip()
    }
    prior_hidden_manga = {
        str(k).strip()
        for k in ((prior_vault or {}).get("hiddenMangaKeys") or [])
        if isinstance(k, str) and str(k).strip()
    }

    cats_by_name = {c.name: c for c in merged.categories if c.name}
    hidden_categories: set[str] = set()
    for cat in merged.categories:
        if not cat.name:
            continue
        if cat.isHiddenVault is True:
            hidden_categories.add(cat.name)
        elif cat.isHiddenVault is None and cat.name in prior_hidden_cats:
            hidden_categories.add(cat.name)

    hidden_manga_keys: set[str] = set()
    for m in merged.manga:
        mkey = manga_key_str(m.source, m.url)
        extra = m.extra or {}
        flagged_ambiguous = bool(
            extra.get("isHiddenVault") is True
            or extra.get("vaultAmbiguous") is True
            or extra.get("isVault") is True
        )
        in_vault_cat = any(cat_name in hidden_categories for cat_name in m.categories)
        has_unknown_cat_and_was_hidden = (
            mkey in prior_hidden_manga
            and any(
                (cat_name not in cats_by_name) or (cats_by_name[cat_name].isHiddenVault is None)
                for cat_name in m.categories
            )
        )
        if flagged_ambiguous or in_vault_cat or has_unknown_cat_and_was_hidden:
            hidden_manga_keys.add(mkey)

    return hidden_categories, hidden_manga_keys


def merge_windows_with_remote(
    local: SyncEnvelopeV1,
    remote: SyncEnvelopeV1,
    *,
    now_ms: int | None = None,
    device_id: str | None = None,
    prior_vault: dict[str, Any] | None = None,
) -> SyncEnvelopeV1:
    """Merge a Suwayomi-derived Windows envelope with a Drive envelope.

    Preserves Android-only structures verbatim: panelBookmarks,
    deletedPanelBookmarks, category shelfKind/isHiddenVault, manga
    viewerFlags/chapterFlags, extensionStorePriority, and unknown extra keys.

    Linked sources (unifiedWorks, deletedUnifiedWorks) are merged, not copied: the desktop app links
    sources too, and reports its own links and removals in ``local``.
    """
    merged = merge_envelopes(
        local,
        remote,
        now_ms=now_ms,
        device_id=device_id,
        platform="windows",
        preserve_remote_android_only=True,
        merge_unified_works=True,
    )
    # Remote activity can reappear even when local export omitted it. Strip only
    # the ledger after resolving membership and Vault flags, before Drive upload.
    _, hidden_manga = classify_vault_entities(merged, prior_vault)
    for manga in merged.manga:
        if not manga.favorite or manga_key_str(manga.source, manga.url) in hidden_manga:
            manga.activityV1 = None
    return merged


def envelopes_content_equal(a: SyncEnvelopeV1, b: SyncEnvelopeV1) -> bool:
    """Return True if two envelopes have identical synced content ignoring envelope metadata."""
    da = canonicalize_envelope(a).to_dict()
    db = canonicalize_envelope(b).to_dict()
    for meta_key in ("updatedAt", "lastWriterDeviceId", "lastWriterPlatform"):
        da.pop(meta_key, None)
        db.pop(meta_key, None)
    return json.dumps(da, sort_keys=True, separators=(",", ":")) == json.dumps(
        db, sort_keys=True, separators=(",", ":")
    )
