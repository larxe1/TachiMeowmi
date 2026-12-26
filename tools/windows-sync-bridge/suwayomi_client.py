"""Local Suwayomi-Server GraphQL client and SyncEnvelopeV1 mapper.

Supports authMode values ``NONE``, ``SIMPLE_LOGIN``, and ``UI_LOGIN``.
Uses only the Python 3.12 standard library.
"""

from __future__ import annotations

import base64
from dataclasses import dataclass, field
import json
import time
from typing import Any, Callable
import urllib.error
import urllib.request

from sync_merger import (
    SyncCategoryTombstoneV1,
    SyncCategoryV1,
    SyncChapterV1,
    SyncEnvelopeV1,
    SyncHistoryV1,
    SyncMangaTombstoneV1,
    SyncMangaV1,
)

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


class SuwayomiError(RuntimeError):
    """Raised when Suwayomi-Server cannot be reached or returns GraphQL errors."""


def normalize_graphql_url(base_url: str) -> str:
    cleaned = base_url.strip().rstrip("/")
    if not cleaned:
        cleaned = "http://127.0.0.1:4567"
    if cleaned.endswith("/api/graphql"):
        return cleaned
    return f"{cleaned}/api/graphql"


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


def _status_to_int(value: Any) -> int:
    if isinstance(value, int):
        return value
    if isinstance(value, str):
        return STATUS_STR_TO_INT.get(value.strip().upper(), 0)
    return 0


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


@dataclass
class SuwayomiLibraryData:
    categories: list[SuwayomiCategory] = field(default_factory=list)
    mangas: list[SuwayomiManga] = field(default_factory=list)


@dataclass
class SuwayomiApplyPlan:
    categories_to_create: list[str] = field(default_factory=list)
    category_ids_to_delete: list[int] = field(default_factory=list)
    manga_in_library_updates: list[tuple[int, bool]] = field(default_factory=list)
    manga_category_updates: list[tuple[int, list[str], list[str]]] = field(default_factory=list)
    chapter_updates: list[dict[str, Any]] = field(default_factory=list)


GraphQLCaller = Callable[[str, dict[str, Any] | None], dict[str, Any]]


def _manga_key_str(source: int, url: str) -> str:
    return f"{source}|{url}"


def _chapter_sig(read: bool, bookmark: bool, last_page_read: int) -> list[Any]:
    return [bool(read), bool(bookmark), int(last_page_read)]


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
    }


def parse_library_response(
    categories_nodes: list[dict[str, Any]],
    mangas_nodes: list[dict[str, Any]],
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
                    last_page_read=_to_int64(ch.get("lastPageRead")),
                    chapter_number=float(ch.get("chapterNumber", -1.0)),
                    source_order=_to_int64(ch.get("sourceOrder")),
                    fetched_at_ms=to_epoch_ms(ch.get("fetchedAt")),
                    upload_date_ms=to_epoch_ms(ch.get("uploadDate")),
                    last_read_at_ms=to_epoch_ms(ch.get("lastReadAt")),
                )
            )

        raw_genre = node.get("genre")
        genres = [str(g) for g in raw_genre if g is not None] if isinstance(raw_genre, list) else []

        mangas.append(
            SuwayomiManga(
                id=_to_int64(node.get("id")),
                source_id=_to_int64(node.get("sourceId")),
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
            )
        )

    return SuwayomiLibraryData(categories=categories, mangas=mangas)


def build_local_envelope(
    library: SuwayomiLibraryData,
    snapshot: dict[str, Any] | None = None,
    *,
    now_ms: int | None = None,
    device_id: str = "windows-suwayomi",
) -> SyncEnvelopeV1:
    """Convert Suwayomi library state + previous snapshot into a SyncEnvelopeV1.

    Uses snapshot diffing to detect deletions (tombstones) and to avoid bumping
    ``manga.updatedAt`` on chapter reads.
    """
    ts = int(time.time() * 1000) if now_ms is None else now_ms
    prev_cats = (snapshot or {}).get("categories") or {}
    prev_manga = (snapshot or {}).get("manga") or {}

    sync_categories: list[SyncCategoryV1] = []
    seen_cats: set[str] = set()
    for cat in library.categories:
        if cat.is_default:
            continue
        seen_cats.add(cat.name)
        prev_cat = prev_cats.get(cat.name)
        if isinstance(prev_cat, dict) and prev_cat.get("order") == cat.order:
            updated_at = _to_int64(prev_cat.get("updatedAt"), 0)
        else:
            updated_at = ts if prev_cats else 0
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

    sync_manga: list[SyncMangaV1] = []
    seen_manga: set[str] = set()
    for m in library.mangas:
        mkey = _manga_key_str(m.source_id, m.url)
        seen_manga.add(mkey)
        prev_entry = prev_manga.get(mkey) if isinstance(prev_manga.get(mkey), dict) else None
        prev_chapters = (prev_entry or {}).get("chapters") or {}

        chapters: list[SyncChapterV1] = []
        history: list[SyncHistoryV1] = []
        for ch in m.chapters:
            prev_ch = prev_chapters.get(ch.url)
            cur_sig = _chapter_sig(ch.is_read, ch.is_bookmarked, ch.last_page_read)
            if isinstance(prev_ch, dict):
                prev_sig = prev_ch.get("sig")
                if prev_sig == cur_sig:
                    last_mod = _to_int64(prev_ch.get("lastModifiedAt"), 0)
                else:
                    last_mod = ts
            else:
                # Brand new chapter since last snapshot: use monotonic 0 unless already interacted with.
                last_mod = 0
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
            tracks=[],
        )
        cur_meta_sig = _manga_meta_sig(candidate)
        if prev_entry is not None and prev_entry.get("metaSig") == cur_meta_sig:
            candidate.updatedAt = _to_int64(prev_entry.get("updatedAt"), 0)
        elif prev_entry is not None:
            # Only metadata/category changes bump manga.updatedAt; chapter reads never do.
            candidate.updatedAt = ts
        else:
            candidate.updatedAt = m.in_library_at_ms if snapshot is not None else 0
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
    )


def build_snapshot_from_envelope(envelope: SyncEnvelopeV1, synced_at_ms: int) -> dict[str, Any]:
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
        mangas[_manga_key_str(m.source, m.url)] = {
            "metaSig": _manga_meta_sig(m),
            "updatedAt": m.updatedAt,
            "chapters": chapters,
        }

    return {
        "schemaVersion": 1,
        "lastSyncedAtMs": synced_at_ms,
        "categories": cats,
        "manga": mangas,
    }


def plan_suwayomi_updates(
    library: SuwayomiLibraryData,
    merged: SyncEnvelopeV1,
) -> SuwayomiApplyPlan:
    """Compute idempotent Suwayomi mutations required to reflect merged state."""
    plan = SuwayomiApplyPlan()
    local_cats_by_name = {c.name: c for c in library.categories}
    deleted_cat_names = {tb.name for tb in merged.deletedCategories}

    for cat in merged.categories:
        if cat.name not in local_cats_by_name and cat.name not in deleted_cat_names:
            plan.categories_to_create.append(cat.name)

    for cat in library.categories:
        if not cat.is_default and cat.name in deleted_cat_names:
            plan.category_ids_to_delete.append(cat.id)

    local_manga_by_key = {(m.source_id, m.url): m for m in library.mangas}
    deleted_manga_keys = {(tb.source, tb.url) for tb in merged.deletedManga}

    for key, lm in local_manga_by_key.items():
        if key in deleted_manga_keys and lm.in_library:
            plan.manga_in_library_updates.append((lm.id, False))

    for sm in merged.manga:
        key = (sm.source, sm.url)
        lm = local_manga_by_key.get(key)
        if lm is None:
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
        for sc in sm.chapters:
            lc = local_ch_by_url.get(sc.url)
            if lc is None:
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

    return plan


class SuwayomiClient:
    """GraphQL client for a local Suwayomi-Server instance."""

    def __init__(
        self,
        base_url: str = "http://127.0.0.1:4567",
        auth_mode: str = "NONE",
        username: str = "",
        password: str = "",
        *,
        timeout: int = 30,
        graphql_caller: GraphQLCaller | None = None,
    ) -> None:
        self.graphql_url = normalize_graphql_url(base_url)
        self.auth_mode = (auth_mode or "NONE").strip().upper()
        self.username = username
        self.password = password
        self.timeout = timeout
        self._access_token: str | None = None
        self._refresh_token: str | None = None
        self._custom_caller = graphql_caller

    def _build_headers(self) -> dict[str, str]:
        headers = {"Content-Type": "application/json", "Accept": "application/json"}
        if self.auth_mode == "SIMPLE_LOGIN" and self.username:
            token = base64.b64encode(f"{self.username}:{self.password}".encode("utf-8")).decode("ascii")
            headers["Authorization"] = f"Basic {token}"
        elif self.auth_mode == "UI_LOGIN" and self._access_token:
            headers["Authorization"] = f"Bearer {self._access_token}"
        return headers

    def _post_graphql(self, query: str, variables: dict[str, Any] | None = None, skip_auth: bool = False) -> dict[str, Any]:
        if self._custom_caller is not None:
            return self._custom_caller(query, variables)

        headers = {"Content-Type": "application/json", "Accept": "application/json"} if skip_auth else self._build_headers()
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

    def fetch_library(self) -> SuwayomiLibraryData:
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
                  lastPageRead
                  chapterNumber
                  sourceOrder
                  fetchedAt
                  uploadDate
                  lastReadAt
                }
              }
            }
          }
        }
        """
        data = self._post_graphql(query)
        cat_nodes = ((data.get("categories") or {}).get("nodes")) or []
        manga_nodes = ((data.get("mangas") or {}).get("nodes")) or []
        return parse_library_response(cat_nodes, manga_nodes)

    def apply_plan(self, library: SuwayomiLibraryData, plan: SuwayomiApplyPlan) -> dict[str, int]:
        self._ensure_ui_login()
        counts = {
            "categoriesCreated": 0,
            "categoriesDeleted": 0,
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

        for manga_id, in_library in plan.manga_in_library_updates:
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
                {"input": {"id": manga_id, "patch": {"inLibrary": in_library}}},
            )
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

        return counts
