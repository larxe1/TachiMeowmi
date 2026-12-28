"""Offline unit tests for the TachiMeowmi Windows Suwayomi Sync Bridge."""

from __future__ import annotations

import gzip
import json
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest import mock

BRIDGE_DIR = Path(__file__).resolve().parent.parent
if str(BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(BRIDGE_DIR))

from drive_client import (
    CBZ_MIME_TYPE,
    DRIVE_APPDATA_SCOPE,
    DRIVE_FILE_SCOPE,
    DRIVE_LIBRARY_ROOT_NAME,
    DriveError,
    DriveNotFoundError,
    DriveTrashDeniedError,
    ETagConflictError,
    GoogleDriveClient,
    HttpResponse,
    IncompatibleRemoteSyncError,
    StateDirLock,
    SyncLockError,
    _extract_google_error_detail,
    build_chapter_app_properties,
    build_pkce_pair,
    compute_chapter_hash,
    compute_manga_key_prop,
    format_chapter_cbz_name,
    load_or_create_device_identity,
    sanitize_drive_name,
)
from suwayomi_client import (
    BACKUP_UPLOAD_FIELD,
    BACKUP_UPLOAD_FILENAME,
    ExistingMangaLookup,
    MangaPresenceStatus,
    SuwayomiChapter,
    SuwayomiClient,
    SuwayomiError,
    SuwayomiExtension,
    SuwayomiExtensionStore,
    SuwayomiLibraryData,
    SuwayomiManga,
    SuwayomiTrackRecord,
    build_local_envelope,
    build_snapshot_from_envelope,
    build_snapshot_from_library,
    encode_mihon_backup_gz,
    parse_library_response,
    plan_suwayomi_updates,
)
from sync_merger import (
    DEVICE_SYNC_PREFIX,
    SYNC_FILENAME,
    SyncBookmarkTombstoneV1,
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
    SyncPanelBookmarkV1,
    SyncSourceV1,
    SyncTrackV1,
    SyncUnifiedWorkV1,
    SyncWorkSourceV1,
    SyncWorkTombstoneV1,
    UnsupportedSchemaVersionError,
    decode_gzip_json,
    device_sync_filename,
    encode_gzip_json,
    envelopes_content_equal,
    merge_envelopes,
    merge_windows_with_remote,
    normalize_repo_url,
    reduce_envelopes,
)
import tachimeowmi_sync_bridge as bridge


def _make_fake_appdata_transport(initial_files: dict[str, tuple[str, bytes, str, str]] | None = None):
    """Build an in-memory Drive appDataFolder fake transport supporting multipart POST, PATCH, GET, and pagination.

    ``initial_files`` maps ``file_id -> (name, raw_bytes, etag, modifiedTime)``.
    """
    store: dict[str, dict[str, object]] = {}
    for fid, (name, raw, etag, mtime) in (initial_files or {}).items():
        store[fid] = {"id": fid, "name": name, "bytes": raw, "etag": etag, "modifiedTime": mtime, "md5Checksum": f"md5-{fid}-{len(raw)}"}
    counter = [0]
    log: list[tuple[str, str]] = []

    def _extract_multipart_parts(body: bytes) -> tuple[dict[str, object], bytes]:
        first_line_end = body.index(b"\r\n")
        boundary = body[:first_line_end]
        parts = body.split(boundary)[1:-1]
        meta_raw = parts[0].split(b"\r\n\r\n", 1)[1].rstrip(b"\r\n")
        payload_raw = parts[1].split(b"\r\n\r\n", 1)[1].rstrip(b"\r\n")
        return json.loads(meta_raw.decode("utf-8")), payload_raw

    def transport(
        method: str,
        url: str,
        headers: dict[str, str],
        body: bytes | None,
        timeout: int,
    ) -> HttpResponse:
        log.append((method, url))
        if method == "GET" and "/files?" in url and "spaces=appDataFolder" in url:
            files_list = [
                {
                    "id": rec["id"],
                    "name": rec["name"],
                    "modifiedTime": rec["modifiedTime"],
                    "md5Checksum": rec["md5Checksum"],
                    "size": str(len(rec["bytes"])),  # type: ignore[arg-type]
                }
                for rec in store.values()
            ]
            return HttpResponse(200, {}, json.dumps({"files": files_list}).encode("utf-8"))
        if method == "GET" and "alt=media" in url:
            fid = url.split("/files/", 1)[1].split("?", 1)[0]
            rec = store.get(fid)
            if rec is None:
                return HttpResponse(404, {}, b"")
            return HttpResponse(200, {"ETag": str(rec["etag"])}, rec["bytes"])  # type: ignore[arg-type]
        if method == "POST" and "uploadType=multipart" in url:
            meta, payload = _extract_multipart_parts(body or b"")
            counter[0] += 1
            fid = f"dev-file-{counter[0]}"
            etag = f'"etag-{fid}-1"'
            store[fid] = {
                "id": fid,
                "name": str(meta.get("name") or ""),
                "bytes": payload,
                "etag": etag,
                "modifiedTime": f"2026-01-01T00:00:{counter[0]:02d}Z",
                "md5Checksum": f"md5-{fid}-{len(payload)}",
            }
            return HttpResponse(200, {"ETag": etag}, json.dumps({"id": fid, "name": meta.get("name")}).encode("utf-8"))
        if method == "PATCH" and "uploadType=media" in url:
            fid = url.split("/files/", 1)[1].split("?", 1)[0]
            rec = store.get(fid)
            if rec is None:
                return HttpResponse(404, {}, b"")
            if_match = headers.get("If-Match", "")
            if if_match and if_match != str(rec["etag"]):
                return HttpResponse(412, {}, b"")
            counter[0] += 1
            new_etag = f'"etag-{fid}-{counter[0]}"'
            rec["bytes"] = body or b""
            rec["etag"] = new_etag
            rec["md5Checksum"] = f"md5-{fid}-{len(body or b'')}-{counter[0]}"
            return HttpResponse(200, {"ETag": new_etag}, json.dumps({"id": fid}).encode("utf-8"))
        raise AssertionError(f"Unexpected Drive request: {method} {url}")

    return transport, store, log


def _complete_collection(nodes: list[dict[str, object]]) -> dict[str, object]:
    return {
        "totalCount": len(nodes),
        "pageInfo": {"hasNextPage": False, "endCursor": None},
        "nodes": nodes,
    }


def _decode_pb_fields(buf: bytes) -> list[tuple[int, int, int | bytes]]:
    """Minimal protobuf wire decoder for unit-test verification."""
    pos = 0
    fields: list[tuple[int, int, int | bytes]] = []

    def _read_varint() -> int:
        nonlocal pos
        shift = 0
        val = 0
        while True:
            b = buf[pos]
            pos += 1
            val |= (b & 0x7F) << shift
            if not (b & 0x80):
                return val
            shift += 7

    while pos < len(buf):
        tag = _read_varint()
        field_num = tag >> 3
        wire_type = tag & 0x07
        if wire_type == 0:
            fields.append((field_num, wire_type, _read_varint()))
        elif wire_type == 2:
            length = _read_varint()
            data = buf[pos : pos + length]
            pos += length
            fields.append((field_num, wire_type, data))
        elif wire_type == 5:
            data = buf[pos : pos + 4]
            pos += 4
            fields.append((field_num, wire_type, data))
        else:
            raise AssertionError(f"Unexpected wire type {wire_type}")
    return fields


def _to_signed_int64(val: int) -> int:
    return val - (1 << 64) if val >= (1 << 63) else val


class TestSyncMerger(unittest.TestCase):
    def test_gzip_round_trip_and_unknown_keys(self) -> None:
        raw_dict = {
            "schemaVersion": 1,
            "updatedAt": 5000,
            "lastWriterDeviceId": "pixel-9",
            "lastWriterPlatform": "android",
            "unknownFutureRootKey": {"nested": True},
            "categories": [
                {
                    "name": "Reading",
                    "shelfKind": "READING",
                    "isHiddenVault": False,
                    "futureCatField": 123,
                }
            ],
            "manga": [
                {
                    "source": 2499283573021220255,
                    "url": "/manga/alpha",
                    "title": "Alpha",
                    "extraMangaKey": "ignored",
                    "chapters": [{"url": "/ch/1", "unknownChapterKey": 9}],
                }
            ],
            "panelBookmarks": [
                {
                    "source": 100,
                    "mangaUrl": "/manga/alpha",
                    "chapterUrl": "/ch/1",
                    "pageIndex": 7,
                    "createdAt": 1234,
                    "note": "great frame",
                }
            ],
        }
        gz = gzip.compress(json.dumps(raw_dict).encode("utf-8"))
        decoded = decode_gzip_json(gz)
        self.assertEqual(decoded.schemaVersion, 1)
        self.assertEqual(decoded.categories[0].shelfKind, "READING")
        self.assertEqual(decoded.categories[0].isHiddenVault, False)
        self.assertEqual(decoded.manga[0].source, 2499283573021220255)
        self.assertEqual(decoded.manga[0].favorite, True)
        self.assertEqual(decoded.manga[0].chapters[0].chapterNumber, -1.0)
        self.assertEqual(
            decoded.panelBookmarks[0].bookmarkKey,
            "100|/manga/alpha|/ch/1|7|1234",
        )

        re_encoded = encode_gzip_json(decoded)
        round_tripped = decode_gzip_json(re_encoded)
        rt_dict = round_tripped.to_dict()
        self.assertEqual(rt_dict, decoded.to_dict())
        # Unknown extra keys must be preserved on root and child models.
        self.assertEqual(rt_dict["unknownFutureRootKey"], {"nested": True})
        self.assertEqual(rt_dict["categories"][0]["futureCatField"], 123)
        self.assertEqual(rt_dict["manga"][0]["extraMangaKey"], "ignored")
        self.assertEqual(rt_dict["manga"][0]["chapters"][0]["unknownChapterKey"], 9)

    def test_default_last_writer_platform_consistency(self) -> None:
        self.assertEqual(SyncEnvelopeV1().lastWriterPlatform, SyncEnvelopeV1.from_dict({}).lastWriterPlatform)

    def test_extension_repos_extensions_merge_normalize_and_tombstones(self) -> None:
        self.assertEqual(
            normalize_repo_url("  https://example.org/Repo/index.min.json///  "),
            "https://example.org/Repo/index.min.json",
        )
        local = SyncEnvelopeV1(
            lastWriterPlatform="windows",
            extensionRepos=[
                SyncExtensionRepoV1(
                    indexUrl="https://repo.example/index.min.json/",
                    name="",
                    signingKey=None,
                    updatedAt=1000,
                ),
                SyncExtensionRepoV1(
                    indexUrl="https://stale-repo.example/index.min.json",
                    name="Stale",
                    updatedAt=100,
                ),
                SyncExtensionRepoV1(
                    indexUrl="https://revived-repo.example/index.min.json",
                    name="Revived",
                    updatedAt=500,
                ),
            ],
            extensions=[
                SyncExtensionV1(
                    pkgName=" eu.kanade.tachiyomi.extension.en.alpha ",
                    name="Alpha",
                    lang="en",
                    repoUrl="https://repo.example/index.min.json/",
                    versionCode=12,
                    updatedAt=1000,
                ),
                SyncExtensionV1(
                    pkgName="eu.kanade.tachiyomi.extension.en.stale",
                    versionCode=1,
                    updatedAt=100,
                ),
                SyncExtensionV1(
                    pkgName="eu.kanade.tachiyomi.extension.en.revived",
                    versionCode=3,
                    updatedAt=600,
                ),
            ],
            extensionStorePriority=["aaa"],
            extensionStorePriorityUpdatedAt=100,
        )
        remote = SyncEnvelopeV1(
            lastWriterPlatform="android",
            extensionRepos=[
                SyncExtensionRepoV1(
                    indexUrl="https://repo.example/index.min.json",
                    name="Main Repo",
                    signingKey="abc123",
                    isLegacy=False,
                    extensionListUrl="https://repo.example/list.json",
                    updatedAt=1000,
                ),
            ],
            deletedExtensionRepos=[
                SyncExtensionRepoTombstoneV1(
                    indexUrl="https://stale-repo.example/index.min.json/",
                    deletedAt=200,
                ),
                SyncExtensionRepoTombstoneV1(
                    indexUrl="https://revived-repo.example/index.min.json",
                    deletedAt=500,  # tie -> updatedAt >= deletedAt revives
                ),
            ],
            extensions=[
                SyncExtensionV1(
                    pkgName="eu.kanade.tachiyomi.extension.en.alpha",
                    name="",
                    lang="",
                    repoUrl=None,
                    versionCode=15,
                    updatedAt=1000,
                ),
            ],
            deletedExtensions=[
                SyncExtensionTombstoneV1(pkgName="eu.kanade.tachiyomi.extension.en.stale", deletedAt=200),
                SyncExtensionTombstoneV1(pkgName="eu.kanade.tachiyomi.extension.en.revived", deletedAt=600),
            ],
            extensionStorePriority=["sig-1", "sig-2"],
            extensionStorePriorityUpdatedAt=900,
            extra={"futureRootFlag": "keep-me"},
        )
        merged = merge_windows_with_remote(local, remote, now_ms=2000, device_id="pc-1")
        repos_by_url = {r.indexUrl: r for r in merged.extensionRepos}
        self.assertEqual(
            sorted(repos_by_url.keys()),
            [
                "https://repo.example/index.min.json",
                "https://revived-repo.example/index.min.json",
            ],
        )
        main_repo = repos_by_url["https://repo.example/index.min.json"]
        self.assertEqual(main_repo.name, "Main Repo")
        self.assertEqual(main_repo.signingKey, "abc123")
        self.assertEqual(main_repo.isLegacy, False)
        self.assertEqual(main_repo.extensionListUrl, "https://repo.example/list.json")
        self.assertEqual(
            [tb.indexUrl for tb in merged.deletedExtensionRepos],
            ["https://stale-repo.example/index.min.json"],
        )

        exts_by_pkg = {e.pkgName: e for e in merged.extensions}
        self.assertEqual(
            sorted(exts_by_pkg.keys()),
            [
                "eu.kanade.tachiyomi.extension.en.alpha",
                "eu.kanade.tachiyomi.extension.en.revived",
            ],
        )
        alpha = exts_by_pkg["eu.kanade.tachiyomi.extension.en.alpha"]
        self.assertEqual(alpha.versionCode, 15)
        self.assertEqual(alpha.name, "Alpha")
        self.assertEqual(alpha.lang, "en")
        self.assertEqual(alpha.repoUrl, "https://repo.example/index.min.json")
        self.assertEqual(
            [tb.pkgName for tb in merged.deletedExtensions],
            ["eu.kanade.tachiyomi.extension.en.stale"],
        )
        # Windows preserves Android store priority and extra keys verbatim.
        self.assertEqual(merged.extensionStorePriority, ["sig-1", "sig-2"])
        self.assertEqual(merged.extensionStorePriorityUpdatedAt, 900)
        self.assertEqual(merged.extra, {"futureRootFlag": "keep-me"})

    def test_merge_extension_equal_updated_at_picks_higher_version_code_metadata(self) -> None:
        local = SyncEnvelopeV1(
            extensions=[
                SyncExtensionV1(
                    pkgName="eu.kanade.tachiyomi.extension.en.beta",
                    name="Beta New",
                    lang="en",
                    repoUrl="https://new-repo.example/index.min.json/",
                    versionCode=20,
                    updatedAt=1000,
                )
            ]
        )
        remote = SyncEnvelopeV1(
            extensions=[
                SyncExtensionV1(
                    pkgName="eu.kanade.tachiyomi.extension.en.beta",
                    name="Beta Old",
                    lang="ja",
                    repoUrl="https://old-repo.example/index.min.json",
                    versionCode=15,
                    updatedAt=1000,
                )
            ]
        )
        merged = merge_envelopes(local, remote, now_ms=2000)
        ext = merged.extensions[0]
        self.assertEqual(ext.versionCode, 20)
        self.assertEqual(ext.name, "Beta New")
        self.assertEqual(ext.lang, "en")
        self.assertEqual(ext.repoUrl, "https://new-repo.example/index.min.json")

    def test_manga_metadata_vs_chapter_reads_both_survive(self) -> None:
        local = SyncEnvelopeV1(
            lastWriterPlatform="android",
            manga=[
                SyncMangaV1(
                    source=1,
                    url="/m/1",
                    title="Updated Title",
                    categories=["Completed"],
                    dateAdded=2000,
                    updatedAt=9000,
                    chapters=[
                        SyncChapterV1(
                            url="/c/1",
                            name="Ch 1",
                            read=False,
                            bookmark=False,
                            lastPageRead=2,
                            lastModifiedAt=1000,
                        )
                    ],
                    history=[SyncHistoryV1(chapterUrl="/c/1", lastRead=1000, readDuration=30)],
                )
            ],
        )
        remote = SyncEnvelopeV1(
            lastWriterPlatform="windows",
            manga=[
                SyncMangaV1(
                    source=1,
                    url="/m/1",
                    title="Old Title",
                    categories=["Reading"],
                    dateAdded=1500,
                    updatedAt=3000,
                    chapters=[
                        SyncChapterV1(
                            url="/c/1",
                            name="Ch 1",
                            read=True,
                            bookmark=True,
                            lastPageRead=18,
                            lastModifiedAt=8000,
                        )
                    ],
                    history=[SyncHistoryV1(chapterUrl="/c/1", lastRead=8000, readDuration=120)],
                )
            ],
        )
        merged = merge_envelopes(local, remote, now_ms=10000, platform="windows")
        self.assertEqual(len(merged.manga), 1)
        m = merged.manga[0]
        self.assertEqual(m.title, "Updated Title")
        self.assertEqual(m.categories, ["Completed"])
        self.assertEqual(m.dateAdded, 1500)
        self.assertEqual(m.chapters[0].read, True)
        self.assertEqual(m.chapters[0].bookmark, True)
        self.assertEqual(m.chapters[0].lastPageRead, 18)
        self.assertEqual(m.history[0].lastRead, 8000)
        self.assertEqual(m.history[0].readDuration, 120)

    def test_date_added_handles_zero(self) -> None:
        a = SyncEnvelopeV1(manga=[SyncMangaV1(source=1, url="/m/1", dateAdded=0, updatedAt=10)])
        b = SyncEnvelopeV1(manga=[SyncMangaV1(source=1, url="/m/1", dateAdded=4200, updatedAt=10)])
        merged = merge_envelopes(a, b, now_ms=5000)
        self.assertEqual(merged.manga[0].dateAdded, 4200)

    def test_tombstone_delete_vs_revive(self) -> None:
        local = SyncEnvelopeV1(
            categories=[
                SyncCategoryV1(name="StaleCat", updatedAt=100),
                SyncCategoryV1(name="RevivedCat", updatedAt=500),
            ],
            manga=[
                SyncMangaV1(source=1, url="/stale", title="Gone", updatedAt=100),
                SyncMangaV1(source=1, url="/revived", title="Back", updatedAt=600),
            ],
            unifiedWorks=[
                SyncUnifiedWorkV1(primarySource=1, primaryUrl="/w-stale", updatedAt=100),
                SyncUnifiedWorkV1(primarySource=1, primaryUrl="/w-revived", updatedAt=700),
            ],
            panelBookmarks=[
                SyncPanelBookmarkV1(
                    bookmarkKey="k-stale",
                    source=1,
                    mangaUrl="/m",
                    chapterUrl="/c",
                    createdAt=100,
                ),
                SyncPanelBookmarkV1(
                    bookmarkKey="k-revived",
                    source=1,
                    mangaUrl="/m",
                    chapterUrl="/c",
                    createdAt=800,
                ),
            ],
        )
        remote = SyncEnvelopeV1(
            deletedCategories=[
                SyncCategoryTombstoneV1(name="StaleCat", deletedAt=200),
                SyncCategoryTombstoneV1(name="RevivedCat", deletedAt=500),
            ],
            deletedManga=[
                SyncMangaTombstoneV1(source=1, url="/stale", deletedAt=200),
                SyncMangaTombstoneV1(source=1, url="/revived", deletedAt=600),
            ],
            deletedUnifiedWorks=[
                SyncWorkTombstoneV1(primarySource=1, primaryUrl="/w-stale", deletedAt=200),
                SyncWorkTombstoneV1(primarySource=1, primaryUrl="/w-revived", deletedAt=700),
            ],
            deletedPanelBookmarks=[
                SyncBookmarkTombstoneV1(bookmarkKey="k-stale", deletedAt=200),
                SyncBookmarkTombstoneV1(bookmarkKey="k-revived", deletedAt=800),
            ],
        )
        merged = merge_envelopes(local, remote, now_ms=1000, preserve_remote_android_only=False)
        self.assertEqual([c.name for c in merged.categories], ["RevivedCat"])
        self.assertEqual([tb.name for tb in merged.deletedCategories], ["StaleCat"])
        self.assertEqual([m.url for m in merged.manga], ["/revived"])
        self.assertEqual([tb.url for tb in merged.deletedManga], ["/stale"])
        self.assertEqual([w.primaryUrl for w in merged.unifiedWorks], ["/w-revived"])
        self.assertEqual([tb.primaryUrl for tb in merged.deletedUnifiedWorks], ["/w-stale"])
        self.assertEqual([b.bookmarkKey for b in merged.panelBookmarks], ["k-revived"])
        self.assertEqual([tb.bookmarkKey for tb in merged.deletedPanelBookmarks], ["k-stale"])

    def test_chapter_merge_monotonic_and_timestamp_rules(self) -> None:
        local = SyncEnvelopeV1(
            manga=[
                SyncMangaV1(
                    source=1,
                    url="/m",
                    chapters=[
                        # Both lastModifiedAt == 0 -> monotonic OR/max
                        SyncChapterV1(url="/c-mono", read=True, bookmark=False, lastPageRead=5, lastModifiedAt=0),
                        # Equal positive lastModifiedAt -> monotonic OR/max
                        SyncChapterV1(url="/c-tie", read=False, bookmark=True, lastPageRead=3, lastModifiedAt=500),
                        # Newer local lastModifiedAt wins even if unreading (read=False)
                        SyncChapterV1(url="/c-unread", read=False, bookmark=False, lastPageRead=0, lastModifiedAt=900),
                    ],
                )
            ]
        )
        remote = SyncEnvelopeV1(
            manga=[
                SyncMangaV1(
                    source=1,
                    url="/m",
                    chapters=[
                        SyncChapterV1(url="/c-mono", read=False, bookmark=True, lastPageRead=12, lastModifiedAt=0),
                        SyncChapterV1(url="/c-tie", read=True, bookmark=False, lastPageRead=9, lastModifiedAt=500),
                        SyncChapterV1(url="/c-unread", read=True, bookmark=True, lastPageRead=20, lastModifiedAt=400),
                    ],
                )
            ]
        )
        merged = merge_envelopes(local, remote, now_ms=1000)
        by_url = {c.url: c for c in merged.manga[0].chapters}
        self.assertEqual((by_url["/c-mono"].read, by_url["/c-mono"].bookmark, by_url["/c-mono"].lastPageRead), (True, True, 12))
        self.assertEqual((by_url["/c-tie"].read, by_url["/c-tie"].bookmark, by_url["/c-tie"].lastPageRead), (True, True, 9))
        self.assertEqual((by_url["/c-unread"].read, by_url["/c-unread"].bookmark, by_url["/c-unread"].lastPageRead), (False, False, 0))

    def test_tracks_merge_by_updated_at_then_last_chapter_read(self) -> None:
        local = SyncEnvelopeV1(
            manga=[
                SyncMangaV1(
                    source=1,
                    url="/m",
                    tracks=[
                        SyncTrackV1(trackerId=1, lastChapterRead=12.0, updatedAt=500),
                        SyncTrackV1(trackerId=2, lastChapterRead=30.0, updatedAt=800),
                    ],
                )
            ]
        )
        remote = SyncEnvelopeV1(
            manga=[
                SyncMangaV1(
                    source=1,
                    url="/m",
                    tracks=[
                        SyncTrackV1(trackerId=1, lastChapterRead=15.0, updatedAt=500),
                        SyncTrackV1(trackerId=2, lastChapterRead=25.0, updatedAt=1000),
                        SyncTrackV1(trackerId=3, lastChapterRead=5.0, updatedAt=100),
                    ],
                )
            ]
        )
        merged = merge_envelopes(local, remote, now_ms=1200)
        by_id = {t.trackerId: t for t in merged.manga[0].tracks}
        self.assertEqual(by_id[1].lastChapterRead, 15.0)
        self.assertEqual(by_id[2].lastChapterRead, 25.0)
        self.assertEqual(by_id[3].lastChapterRead, 5.0)

    def test_windows_merge_preserves_android_only_fields_verbatim(self) -> None:
        local_windows = SyncEnvelopeV1(
            lastWriterPlatform="windows",
            categories=[
                SyncCategoryV1(
                    name="Vault",
                    order=2,
                    shelfKind=None,
                    isHiddenVault=None,
                    updatedAt=9000,
                )
            ],
            manga=[
                SyncMangaV1(
                    source=1,
                    url="/m/1",
                    title="Title From PC",
                    viewerFlags=0,
                    chapterFlags=0,
                    categories=["Vault"],
                    updatedAt=9000,
                    chapters=[SyncChapterV1(url="/c/1", read=True, lastPageRead=10, lastModifiedAt=9500)],
                    tracks=[],
                )
            ],
            unifiedWorks=[],
            deletedUnifiedWorks=[],
            panelBookmarks=[],
            deletedPanelBookmarks=[],
        )
        remote_android = SyncEnvelopeV1(
            lastWriterPlatform="android",
            categories=[
                SyncCategoryV1(
                    name="Vault",
                    order=1,
                    shelfKind="CUSTOM",
                    isHiddenVault=True,
                    updatedAt=5000,
                )
            ],
            manga=[
                SyncMangaV1(
                    source=1,
                    url="/m/1",
                    title="Title From Phone",
                    viewerFlags=33,
                    chapterFlags=7,
                    categories=["Vault"],
                    updatedAt=5000,
                    chapters=[SyncChapterV1(url="/c/1", read=False, lastPageRead=1, lastModifiedAt=1000)],
                    tracks=[SyncTrackV1(trackerId=1, remoteId=999, lastChapterRead=5.0, updatedAt=5000)],
                )
            ],
            unifiedWorks=[
                SyncUnifiedWorkV1(
                    primarySource=1,
                    primaryUrl="/m/1",
                    downloadMode="SPREAD_ANTI_THROTTLE",
                    checkAllSources=True,
                    updatedAt=4000,
                    sources=[SyncWorkSourceV1(source=1, url="/m/1", priority=1)],
                )
            ],
            deletedUnifiedWorks=[SyncWorkTombstoneV1(primarySource=2, primaryUrl="/old", deletedAt=3000)],
            panelBookmarks=[
                SyncPanelBookmarkV1(
                    bookmarkKey="1|/m/1|/c/1|4|4000",
                    source=1,
                    mangaUrl="/m/1",
                    chapterUrl="/c/1",
                    pageIndex=4,
                    note="saved panel",
                    createdAt=4000,
                )
            ],
            deletedPanelBookmarks=[SyncBookmarkTombstoneV1(bookmarkKey="old-key", deletedAt=2000)],
        )

        merged = merge_windows_with_remote(local_windows, remote_android, now_ms=10000, device_id="pc-1")
        self.assertEqual(merged.lastWriterPlatform, "windows")
        self.assertEqual(merged.categories[0].order, 2)
        self.assertEqual(merged.categories[0].shelfKind, "CUSTOM")
        self.assertEqual(merged.categories[0].isHiddenVault, True)
        self.assertEqual(merged.manga[0].viewerFlags, 33)
        self.assertEqual(merged.manga[0].chapterFlags, 7)
        self.assertEqual(len(merged.manga[0].tracks), 1)
        self.assertEqual(merged.manga[0].tracks[0].remoteId, 999)
        self.assertEqual(merged.manga[0].chapters[0].read, True)
        self.assertEqual(len(merged.unifiedWorks), 1)
        self.assertEqual(merged.unifiedWorks[0].downloadMode, "SPREAD_ANTI_THROTTLE")
        self.assertEqual(len(merged.deletedUnifiedWorks), 1)
        self.assertEqual(len(merged.panelBookmarks), 1)
        self.assertEqual(merged.panelBookmarks[0].note, "saved panel")
        self.assertEqual(len(merged.deletedPanelBookmarks), 1)

    def test_sync_sources_union_and_manga_tachibk_fields_merge(self) -> None:
        # Backward compatibility: older envelopes without new keys decode cleanly with defaults.
        legacy = decode_gzip_json(
            gzip.compress(
                json.dumps(
                    {
                        "schemaVersion": 1,
                        "manga": [{"source": 1, "url": "/legacy", "title": "Legacy"}],
                    }
                ).encode("utf-8")
            )
        )
        self.assertEqual(legacy.sources, [])
        self.assertIsNone(legacy.manga[0].notes)
        self.assertEqual(legacy.manga[0].excludedScanlators, [])
        self.assertEqual(legacy.manga[0].updateStrategy, 0)
        self.assertFalse(legacy.manga[0].initialized)

        # Sources union keyed by sourceId; prefer non-blank name, then remote.
        local = SyncEnvelopeV1(
            sources=[
                SyncSourceV1(sourceId=1, name="Local One"),
                SyncSourceV1(sourceId=2, name=""),
                SyncSourceV1(sourceId=3, name="Local Only"),
            ],
            manga=[
                # Local newer -> local wins all 4 fields.
                SyncMangaV1(
                    source=1,
                    url="/local-wins",
                    updatedAt=5000,
                    notes="local note",
                    excludedScanlators=["BadScan"],
                    updateStrategy=1,
                    initialized=True,
                ),
                # Tie on updatedAt -> non-blank notes (remote preferred), non-empty excludedScanlators,
                # updateStrategy non-zero fallback, initialized OR.
                SyncMangaV1(
                    source=1,
                    url="/tie",
                    updatedAt=3000,
                    notes="local tie note",
                    excludedScanlators=["LocalScan"],
                    updateStrategy=1,
                    initialized=True,
                ),
                # Tie with blank remote notes & empty remote excludedScanlators -> fall back to local.
                SyncMangaV1(
                    source=1,
                    url="/tie-fallback",
                    updatedAt=3000,
                    notes="kept local note",
                    excludedScanlators=["OnlyLocal"],
                    updateStrategy=0,
                    initialized=False,
                ),
            ],
        )
        remote = SyncEnvelopeV1(
            sources=[
                SyncSourceV1(sourceId=1, name="Remote One"),
                SyncSourceV1(sourceId=2, name="Remote Two"),
                SyncSourceV1(sourceId=4, name="Remote Only"),
            ],
            manga=[
                SyncMangaV1(
                    source=1,
                    url="/local-wins",
                    updatedAt=2000,
                    notes="older remote note",
                    excludedScanlators=["OldScan"],
                    updateStrategy=0,
                    initialized=False,
                ),
                SyncMangaV1(
                    source=1,
                    url="/tie",
                    updatedAt=3000,
                    notes="remote tie note",
                    excludedScanlators=["RemoteScan"],
                    updateStrategy=0,
                    initialized=False,
                ),
                SyncMangaV1(
                    source=1,
                    url="/tie-fallback",
                    updatedAt=3000,
                    notes="   ",
                    excludedScanlators=[],
                    updateStrategy=1,
                    initialized=True,
                ),
            ],
        )
        merged = merge_envelopes(local, remote, now_ms=6000)
        # Symmetric tie-breakers use lexicographic min on equal timestamps ("Local One" < "Remote One").
        self.assertEqual(
            [(s.sourceId, s.name) for s in merged.sources],
            [(1, "Local One"), (2, "Remote Two"), (3, "Local Only"), (4, "Remote Only")],
        )
        by_url = {m.url: m for m in merged.manga}
        self.assertEqual(by_url["/local-wins"].notes, "local note")
        self.assertEqual(by_url["/local-wins"].excludedScanlators, ["BadScan"])
        self.assertEqual(by_url["/local-wins"].updateStrategy, 1)
        self.assertTrue(by_url["/local-wins"].initialized)

        self.assertEqual(by_url["/tie"].notes, "local tie note")
        self.assertEqual(by_url["/tie"].excludedScanlators, ["LocalScan"])
        self.assertEqual(by_url["/tie"].updateStrategy, 1)
        self.assertTrue(by_url["/tie"].initialized)

        self.assertEqual(by_url["/tie-fallback"].notes, "kept local note")
        self.assertEqual(by_url["/tie-fallback"].excludedScanlators, ["OnlyLocal"])
        self.assertEqual(by_url["/tie-fallback"].updateStrategy, 1)
        self.assertTrue(by_url["/tie-fallback"].initialized)

        # Windows merge preserves Android notes & excludedScanlators when Suwayomi has none.
        win_local = SyncEnvelopeV1(
            lastWriterPlatform="windows",
            manga=[SyncMangaV1(source=1, url="/win-preserve", updatedAt=9000, notes=None, excludedScanlators=[])],
        )
        android_remote = SyncEnvelopeV1(
            lastWriterPlatform="android",
            manga=[
                SyncMangaV1(
                    source=1,
                    url="/win-preserve",
                    updatedAt=1000,
                    notes="Android personal note",
                    excludedScanlators=["Watermarked"],
                )
            ],
        )
        win_merged = merge_windows_with_remote(win_local, android_remote, now_ms=10000, device_id="pc-1")
        self.assertEqual(win_merged.manga[0].notes, "Android personal note")
        self.assertEqual(win_merged.manga[0].excludedScanlators, ["Watermarked"])

        # Round-trip gzip JSON retains sources and all 4 manga fields.
        rt = decode_gzip_json(encode_gzip_json(merged))
        self.assertEqual(rt.to_dict()["sources"], merged.to_dict()["sources"])
        rt_by_url = {m.url: m for m in rt.manga}
        self.assertEqual(rt_by_url["/local-wins"].notes, "local note")
        self.assertEqual(rt_by_url["/local-wins"].excludedScanlators, ["BadScan"])
        self.assertEqual(rt_by_url["/local-wins"].updateStrategy, 1)
        self.assertTrue(rt_by_url["/local-wins"].initialized)


class TestDriveClient(unittest.TestCase):
    def test_pkce_pair_format(self) -> None:
        verifier, challenge = build_pkce_pair()
        self.assertGreaterEqual(len(verifier), 43)
        self.assertNotIn("=", challenge)
        self.assertIn("drive.appdata", DRIVE_APPDATA_SCOPE)

    def test_etag_retry_recovers_from_412(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            remote_v1 = SyncEnvelopeV1(
                lastWriterPlatform="android",
                manga=[SyncMangaV1(source=1, url="/a", title="Remote V1", updatedAt=100)],
            )
            remote_v2 = SyncEnvelopeV1(
                lastWriterPlatform="android",
                manga=[
                    SyncMangaV1(source=1, url="/a", title="Remote V1", updatedAt=100),
                    SyncMangaV1(source=2, url="/b", title="Concurrent Phone Add", updatedAt=200),
                ],
            )
            calls: list[tuple[str, str, str]] = []
            get_count = 0
            patch_count = 0

            def fake_transport(
                method: str,
                url: str,
                headers: dict[str, str],
                body: bytes | None,
                timeout: int,
            ) -> HttpResponse:
                nonlocal get_count, patch_count
                calls.append((method, url, headers.get("If-Match", "")))
                if method == "GET" and "/files?" in url:
                    payload = json.dumps({"files": [{"id": "file-123", "name": SYNC_FILENAME}]}).encode("utf-8")
                    return HttpResponse(200, {}, payload)
                if method == "GET" and "alt=media" in url:
                    get_count += 1
                    if get_count == 1:
                        return HttpResponse(200, {"ETag": '"etag-1"'}, encode_gzip_json(remote_v1))
                    return HttpResponse(200, {"ETag": '"etag-2"'}, encode_gzip_json(remote_v2))
                if method == "PATCH":
                    patch_count += 1
                    if patch_count == 1:
                        self.assertEqual(headers.get("If-Match"), '"etag-1"')
                        return HttpResponse(412, {}, b"")
                    self.assertEqual(headers.get("If-Match"), '"etag-2"')
                    return HttpResponse(200, {"ETag": '"etag-3"'}, b"{}")
                raise AssertionError(f"Unexpected request: {method} {url}")

            client = GoogleDriveClient(
                client_id="client-id",
                state_dir=state_dir,
                transport=fake_transport,
                clock=lambda: 1000.0,
            )
            client.save_tokens(
                {
                    "access_token": "tok-1",
                    "refresh_token": "ref-1",
                    "expires_at": 5000,
                }
            )

            local_add = SyncMangaV1(source=3, url="/c", title="PC Add", updatedAt=300)

            def merge_fn(remote: SyncEnvelopeV1 | None) -> SyncEnvelopeV1:
                local_env = SyncEnvelopeV1(lastWriterPlatform="windows", manga=[local_add])
                return merge_windows_with_remote(
                    local_env,
                    remote or SyncEnvelopeV1(),
                    now_ms=400,
                    device_id="pc-test",
                )

            result = client.sync_with_etag_retry(merge_fn, max_retries=3)
            self.assertFalse(result.created)
            self.assertFalse(result.skipped)
            self.assertEqual(result.retries, 1)
            self.assertEqual(result.etag, '"etag-3"')
            self.assertEqual(sorted(m.url for m in result.envelope.manga), ["/a", "/b", "/c"])

    def test_etag_retry_raises_after_max_retries(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            remote_env = SyncEnvelopeV1(
                lastWriterPlatform="android",
                manga=[SyncMangaV1(source=1, url="/a", title="A", updatedAt=100)],
            )

            def always_412(
                method: str,
                url: str,
                headers: dict[str, str],
                body: bytes | None,
                timeout: int,
            ) -> HttpResponse:
                if method == "GET" and "/files?" in url:
                    return HttpResponse(200, {}, json.dumps({"files": [{"id": "file-1"}]}).encode("utf-8"))
                if method == "GET" and "alt=media" in url:
                    return HttpResponse(200, {"ETag": '"etag-x"'}, encode_gzip_json(remote_env))
                if method == "PATCH":
                    return HttpResponse(412, {}, b"")
                raise AssertionError(f"Unexpected {method} {url}")

            client = GoogleDriveClient(
                client_id="client-id",
                state_dir=Path(tmp),
                transport=always_412,
                clock=lambda: 1000.0,
            )
            client.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000})

            with self.assertRaises(ETagConflictError):
                client.sync_with_etag_retry(
                    lambda remote: merge_windows_with_remote(
                        SyncEnvelopeV1(manga=[SyncMangaV1(source=2, url="/b", updatedAt=200)]),
                        remote or SyncEnvelopeV1(),
                        now_ms=300,
                    ),
                    max_retries=2,
                )

    def test_etag_retry_refinds_recreated_file_on_404_and_412(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            remote_old = SyncEnvelopeV1(
                lastWriterPlatform="android",
                manga=[SyncMangaV1(source=1, url="/old", title="Old", updatedAt=100)],
            )
            remote_recreated = SyncEnvelopeV1(
                lastWriterPlatform="android",
                manga=[SyncMangaV1(source=2, url="/new-file", title="New File", updatedAt=200)],
            )
            find_calls = 0

            def fake_transport(
                method: str,
                url: str,
                headers: dict[str, str],
                body: bytes | None,
                timeout: int,
            ) -> HttpResponse:
                nonlocal find_calls
                if method == "GET" and "/files?" in url:
                    find_calls += 1
                    fid = "file-old" if find_calls == 1 else "file-new"
                    return HttpResponse(200, {}, json.dumps({"files": [{"id": fid}]}).encode("utf-8"))
                if method == "GET" and "alt=media" in url:
                    if "file-old" in url:
                        return HttpResponse(200, {"ETag": '"etag-old"'}, encode_gzip_json(remote_old))
                    return HttpResponse(200, {"ETag": '"etag-new"'}, encode_gzip_json(remote_recreated))
                if method == "PATCH":
                    if "file-old" in url:
                        return HttpResponse(404, {}, b"")
                    self.assertIn("file-new", url)
                    self.assertEqual(headers.get("If-Match"), '"etag-new"')
                    return HttpResponse(200, {"ETag": '"etag-final"'}, b"{}")
                raise AssertionError(f"Unexpected {method} {url}")

            client = GoogleDriveClient(
                client_id="client-id",
                state_dir=Path(tmp),
                transport=fake_transport,
                clock=lambda: 1000.0,
            )
            client.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000})

            result = client.sync_with_etag_retry(
                lambda remote: merge_windows_with_remote(
                    SyncEnvelopeV1(manga=[SyncMangaV1(source=3, url="/pc", updatedAt=300)]),
                    remote or SyncEnvelopeV1(),
                    now_ms=400,
                ),
                max_retries=3,
            )
            self.assertEqual(find_calls, 2)
            self.assertEqual(result.file_id, "file-new")
            self.assertEqual(result.retries, 1)
            self.assertEqual(result.etag, '"etag-final"')
            self.assertEqual(sorted(m.url for m in result.envelope.manga), ["/new-file", "/pc"])

    def test_refresh_token_flow(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            def fake_transport(
                method: str,
                url: str,
                headers: dict[str, str],
                body: bytes | None,
                timeout: int,
            ) -> HttpResponse:
                self.assertEqual(method, "POST")
                decoded = (body or b"").decode("utf-8")
                self.assertIn("grant_type=refresh_token", decoded)
                self.assertIn("client_secret=sec-1", decoded)
                return HttpResponse(
                    200,
                    {},
                    json.dumps({"access_token": "fresh-token", "expires_in": 3600}).encode("utf-8"),
                )

            client = GoogleDriveClient(
                client_id="cid",
                client_secret="sec-1",
                state_dir=Path(tmp),
                transport=fake_transport,
                clock=lambda: 2000.0,
            )
            client.save_tokens({"access_token": "old", "refresh_token": "ref-1", "expires_at": 1000})
            self.assertEqual(client.get_access_token(), "fresh-token")

    def test_google_drive_403_access_not_configured_surfaces_verbatim_message(self) -> None:
        enable_url = "https://console.developers.google.com/apis/api/drive.googleapis.com/overview?project=123456789"
        google_msg = (
            "Google Drive API has not been used in project 123456789 before or it is disabled. "
            f"Enable it by visiting {enable_url} then retry. If you enabled this API recently, "
            "wait a few minutes for the action to propagate to our systems and retry."
        )
        error_body = json.dumps(
            {
                "error": {
                    "code": 403,
                    "message": google_msg,
                    "status": "PERMISSION_DENIED",
                    "errors": [
                        {
                            "message": google_msg,
                            "domain": "usageLimits",
                            "reason": "accessNotConfigured",
                        }
                    ],
                }
            }
        ).encode("utf-8")

        self.assertEqual(_extract_google_error_detail(HttpResponse(403, {}, error_body)), google_msg)
        self.assertEqual(_extract_google_error_detail(HttpResponse(403, {}, b"<html>not json</html>")), "")
        self.assertEqual(
            _extract_google_error_detail(
                HttpResponse(403, {}, json.dumps({"error": {"errors": [{"reason": "accessNotConfigured"}]}}).encode())
            ),
            "accessNotConfigured",
        )

        with tempfile.TemporaryDirectory() as tmp:
            def return_403(
                method: str,
                url: str,
                headers: dict[str, str],
                body: bytes | None,
                timeout: int,
            ) -> HttpResponse:
                return HttpResponse(403, {}, error_body)

            client = GoogleDriveClient(
                client_id="cid",
                state_dir=Path(tmp),
                transport=return_403,
                clock=lambda: 1000.0,
            )
            client.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000})

            calls = [
                lambda: client.fetch_user_profile(),
                lambda: client.find_app_data_file(),
                lambda: client.download_with_etag("file-1"),
                lambda: client.create_app_data_file(SYNC_FILENAME, b"payload"),
                lambda: client.update_app_data_file_if_match("file-1", b"payload", '"etag-1"'),
            ]
            for fn in calls:
                with self.assertRaises(DriveError) as ctx:
                    fn()
                err_text = str(ctx.exception)
                self.assertIn(google_msg, err_text)
                self.assertIn(enable_url, err_text)

            # Non-JSON 404 still raises DriveNotFoundError cleanly with fallback text.
            def return_plain_404(
                method: str,
                url: str,
                headers: dict[str, str],
                body: bytes | None,
                timeout: int,
            ) -> HttpResponse:
                return HttpResponse(404, {}, b"")

            client_404 = GoogleDriveClient(
                client_id="cid",
                state_dir=Path(tmp),
                transport=return_plain_404,
                clock=lambda: 1000.0,
            )
            client_404.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000})
            with self.assertRaises(DriveNotFoundError) as ctx404:
                client_404.download_with_etag("missing-id")
            self.assertIn("missing-id", str(ctx404.exception))


class TestSuwayomiClient(unittest.TestCase):
    def test_graphql_mapping_snapshot_diff_and_reverse_plan(self) -> None:
        categories_nodes = [
            {"id": 1, "name": "Default", "order": 0, "default": True},
            {"id": 2, "name": "Reading", "order": 1, "default": False},
            {"id": 3, "name": "OldShelf", "order": 2, "default": False},
        ]
        mangas_nodes = [
            {
                "id": 10,
                "sourceId": "2499283573021220255",
                "url": "/manga/one",
                "title": "One",
                "author": "Author A",
                "status": "ONGOING",
                "inLibrary": True,
                "inLibraryAt": "1700000000",
                "genre": ["Action", "Adventure"],
                "categories": {"nodes": [{"name": "Reading"}]},
                "chapters": {
                    "nodes": [
                        {
                            "id": 100,
                            "url": "/ch/1",
                            "name": "Chapter 1",
                            "isRead": False,
                            "isBookmarked": False,
                            "lastPageRead": 0,
                            "chapterNumber": 1.0,
                            "sourceOrder": 1,
                            "fetchedAt": "1700000100",
                            "uploadDate": "1700000050",
                            "lastReadAt": "1700000200",
                        }
                    ]
                },
            }
        ]
        library = parse_library_response(categories_nodes, mangas_nodes)
        self.assertEqual(library.mangas[0].status, 1)
        self.assertEqual(library.mangas[0].in_library_at_ms, 1700000000000)

        # Build snapshot that previously had a deleted manga and a deleted category.
        prev_env = SyncEnvelopeV1(
            categories=[
                SyncCategoryV1(name="Reading", order=1, updatedAt=1000),
                SyncCategoryV1(name="RemovedCat", order=3, updatedAt=1000),
            ],
            manga=[
                SyncMangaV1(
                    source=2499283573021220255,
                    url="/manga/one",
                    title="One",
                    author="Author A",
                    status=1,
                    genre=["Action", "Adventure"],
                    categories=["Reading"],
                    updatedAt=1000,
                    chapters=[SyncChapterV1(url="/ch/1", read=False, bookmark=False, lastPageRead=0, lastModifiedAt=0)],
                ),
                SyncMangaV1(
                    source=55,
                    url="/manga/removed",
                    title="Removed",
                    updatedAt=1000,
                ),
            ],
        )
        snapshot = build_snapshot_from_envelope(prev_env, synced_at_ms=2000)

        # Simulate user reading Chapter 1 locally without changing metadata.
        library.mangas[0].chapters[0].is_read = True
        local_env = build_local_envelope(library, snapshot=snapshot, now_ms=5000, device_id="pc")
        self.assertEqual([tb.name for tb in local_env.deletedCategories], ["RemovedCat"])
        self.assertEqual([(tb.source, tb.url) for tb in local_env.deletedManga], [(55, "/manga/removed")])
        self.assertEqual(local_env.manga[0].updatedAt, 1000)  # Reading chapter did NOT bump updatedAt!
        self.assertEqual(local_env.manga[0].chapters[0].lastModifiedAt, 5000)
        self.assertEqual(local_env.manga[0].history[0].lastRead, 1700000200000)

        # Reverse apply plan from merged remote state.
        merged_remote = SyncEnvelopeV1(
            categories=[
                SyncCategoryV1(name="Reading", order=1, updatedAt=1000),
                SyncCategoryV1(name="Completed", order=2, updatedAt=6000),
            ],
            deletedCategories=[SyncCategoryTombstoneV1(name="OldShelf", deletedAt=6000)],
            manga=[
                SyncMangaV1(
                    source=2499283573021220255,
                    url="/manga/one",
                    title="One",
                    favorite=True,
                    categories=["Completed"],
                    chapters=[SyncChapterV1(url="/ch/1", read=True, bookmark=True, lastPageRead=14)],
                )
            ],
        )
        plan = plan_suwayomi_updates(library, merged_remote)
        self.assertEqual(plan.categories_to_create, ["Completed"])
        self.assertEqual(plan.category_ids_to_delete, [3])
        self.assertEqual(plan.manga_category_updates, [(10, ["Completed"], ["Reading"])])
        self.assertEqual(
            plan.chapter_updates,
            [{"id": 100, "isRead": True, "isBookmarked": True, "lastPageRead": 14}],
        )

    def test_unreachable_suwayomi_gives_plain_english_error(self) -> None:
        client = SuwayomiClient(base_url="http://127.0.0.1:1", timeout=1)
        with self.assertRaises(SuwayomiError) as ctx:
            client.check_health()
        self.assertIn("Suwayomi-Server", str(ctx.exception))

    def test_first_sync_local_entities_receive_non_zero_timestamps(self) -> None:
        lib = SuwayomiLibraryData(
            extension_repos=[SuwayomiExtensionStore(index_url="https://repo.example/index.min.json", name="Repo")],
            extensions=[
                SuwayomiExtension(
                    pkg_name="eu.kanade.tachiyomi.extension.en.installed",
                    name="Installed",
                    lang="en",
                    version_code=5,
                    is_installed=True,
                ),
                SuwayomiExtension(
                    pkg_name="eu.kanade.tachiyomi.extension.en.notinstalled",
                    name="Not Installed",
                    is_installed=False,
                ),
            ],
            categories=parse_library_response([{"id": 2, "name": "Reading", "order": 1, "default": False}], []).categories,
            mangas=parse_library_response(
                [],
                [
                    {
                        "id": 10,
                        "sourceId": "-9223372036854775000",
                        "url": "/m/1",
                        "title": "First",
                        "inLibrary": True,
                        "inLibraryAt": "0",
                        "chapters": {
                            "nodes": [
                                {"id": 1, "url": "/c/1", "isRead": True, "isBookmarked": False, "lastPageRead": 0},
                                {"id": 2, "url": "/c/2", "isRead": False, "isBookmarked": False, "lastPageRead": 0},
                            ]
                        },
                        "trackRecords": {
                            "nodes": [
                                {
                                    "id": 50,
                                    "mangaId": 10,
                                    "trackerId": 1,
                                    "remoteId": 999,
                                    "title": "First",
                                    "lastChapterRead": 1.0,
                                    "totalChapters": 10,
                                    "status": 1,
                                    "score": 8.5,
                                }
                            ]
                        },
                    }
                ],
            ).mangas,
        )
        env = build_local_envelope(lib, snapshot=None, now_ms=77777, device_id="pc")
        self.assertEqual(env.extensionRepos[0].updatedAt, 77777)
        self.assertEqual([e.pkgName for e in env.extensions], ["eu.kanade.tachiyomi.extension.en.installed"])
        self.assertEqual(env.extensions[0].updatedAt, 77777)
        self.assertEqual(env.categories[0].updatedAt, 77777)
        self.assertEqual(env.manga[0].source, -9223372036854775000)
        self.assertEqual(env.manga[0].updatedAt, 77777)
        by_ch = {c.url: c for c in env.manga[0].chapters}
        self.assertEqual(by_ch["/c/1"].lastModifiedAt, 77777)
        self.assertEqual(by_ch["/c/2"].lastModifiedAt, 0)
        self.assertEqual(len(env.manga[0].tracks), 1)
        self.assertEqual(env.manga[0].tracks[0].updatedAt, 77777)

    def test_mihon_protobuf_backup_encoding_and_multipart_upload(self) -> None:
        neg_source = -1234567890123456789
        manga = SyncMangaV1(
            source=neg_source,
            url="/manga/neg",
            title="Neg Source",
            author="Writer",
            genre=["Seinen"],
            status=1,
            favorite=True,
            dateAdded=1700000000000,
            categories=["Reading"],
            notes="Keep volume 3 extras",
            excludedScanlators=["BadTL", "SlowScan"],
            updateStrategy=1,
            initialized=True,
            chapters=[
                SyncChapterV1(
                    url="/ch/1",
                    name="Chapter 1.5",
                    scanlator="Scan",
                    read=True,
                    bookmark=True,
                    lastPageRead=11,
                    chapterNumber=1.5,
                    sourceOrder=2,
                    dateFetch=1700000001000,
                    dateUpload=1700000000500,
                )
            ],
            history=[SyncHistoryV1(chapterUrl="/ch/1", lastRead=1700000002000, readDuration=45000)],
            tracks=[
                SyncTrackV1(
                    trackerId=2,
                    remoteId=8888,
                    title="Neg Source",
                    lastChapterRead=1.5,
                    totalChapters=20,
                    status=1,
                    score=8.25,
                    remoteUrl="https://anilist.co/manga/8888",
                    startDate=1700000000000,
                    finishDate=0,
                )
            ],
        )
        sources = [SyncSourceV1(sourceId=neg_source, name="Neg Source EN")]
        repos = [
            SyncExtensionRepoV1(
                indexUrl="https://repo.example/index.min.json/",
                name="Example Store",
                signingKey="deadbeef",
                isLegacy=False,
                extensionListUrl="https://repo.example/list.json",
                extra={"badgeLabel": "Verified", "contactWebsite": "https://repo.example", "contactDiscord": "discord.gg/ex"},
            )
        ]
        gz = encode_mihon_backup_gz(
            [manga],
            [SyncCategoryV1(name="Reading", order=1, flags=64)],
            sources=sources,
            extension_repos=repos,
        )
        pb = gzip.decompress(gz)
        root = _decode_pb_fields(pb)
        manga_msgs = [v for f, w, v in root if f == 1 and w == 2]
        cat_msgs = [v for f, w, v in root if f == 2 and w == 2]
        src_msgs = [v for f, w, v in root if f == 101 and w == 2]
        store_msgs = [v for f, w, v in root if f == 106 and w == 2]
        self.assertEqual(len(manga_msgs), 1)
        self.assertEqual(len(cat_msgs), 1)
        self.assertEqual(len(src_msgs), 1)
        self.assertEqual(len(store_msgs), 1)

        src_fields = _decode_pb_fields(src_msgs[0])  # type: ignore[arg-type]
        self.assertEqual(next(v for f, w, v in src_fields if f == 1), b"Neg Source EN")
        self.assertEqual(_to_signed_int64(next(v for f, w, v in src_fields if f == 2)), neg_source)  # type: ignore[arg-type]

        store_fields = _decode_pb_fields(store_msgs[0])  # type: ignore[arg-type]
        self.assertEqual(next(v for f, w, v in store_fields if f == 1), b"https://repo.example/index.min.json")
        self.assertEqual(next(v for f, w, v in store_fields if f == 2), b"Example Store")
        self.assertEqual(next(v for f, w, v in store_fields if f == 3), b"Verified")
        self.assertEqual(next(v for f, w, v in store_fields if f == 4), b"https://repo.example")
        self.assertEqual(next(v for f, w, v in store_fields if f == 5), b"deadbeef")
        self.assertEqual(next(v for f, w, v in store_fields if f == 6), b"discord.gg/ex")
        self.assertEqual(next(v for f, w, v in store_fields if f == 7), 0)
        self.assertEqual(next(v for f, w, v in store_fields if f == 8), b"https://repo.example/list.json")

        m_fields = _decode_pb_fields(manga_msgs[0])  # type: ignore[arg-type]
        raw_src = next(v for f, w, v in m_fields if f == 1 and w == 0)
        self.assertEqual(_to_signed_int64(raw_src), neg_source)  # type: ignore[arg-type]
        self.assertEqual(next(v for f, w, v in m_fields if f == 2), b"/manga/neg")
        self.assertEqual(next(v for f, w, v in m_fields if f == 17), 0)
        self.assertEqual(next(v for f, w, v in m_fields if f == 100), 1)
        self.assertEqual(next(v for f, w, v in m_fields if f == 105), 1)
        self.assertEqual([v for f, w, v in m_fields if f == 108 and w == 2], [b"BadTL", b"SlowScan"])
        self.assertEqual(next(v for f, w, v in m_fields if f == 110), b"Keep volume 3 extras")
        self.assertEqual(next(v for f, w, v in m_fields if f == 111), 1)

        ch_bytes = next(v for f, w, v in m_fields if f == 16)
        ch_fields = _decode_pb_fields(ch_bytes)  # type: ignore[arg-type]
        ch_num = struct.unpack("<f", next(v for f, w, v in ch_fields if f == 9))[0]  # type: ignore[arg-type]
        self.assertAlmostEqual(ch_num, 1.5, places=5)

        tr_bytes = next(v for f, w, v in m_fields if f == 18)
        tr_fields = _decode_pb_fields(tr_bytes)  # type: ignore[arg-type]
        last_ch = struct.unpack("<f", next(v for f, w, v in tr_fields if f == 6))[0]  # type: ignore[arg-type]
        score = struct.unpack("<f", next(v for f, w, v in tr_fields if f == 8))[0]  # type: ignore[arg-type]
        self.assertAlmostEqual(last_ch, 1.5, places=5)
        self.assertAlmostEqual(score, 8.25, places=5)
        self.assertEqual(next(v for f, w, v in tr_fields if f == 100), 8888)

        h_bytes = next(v for f, w, v in m_fields if f == 104)
        h_fields = _decode_pb_fields(h_bytes)  # type: ignore[arg-type]
        self.assertEqual(next(v for f, w, v in h_fields if f == 1), b"/ch/1")
        self.assertEqual(next(v for f, w, v in h_fields if f == 3), 45000)

        captured: dict[str, object] = {}

        def fake_multipart(url: str, headers: dict[str, str], body: bytes, timeout: int) -> tuple[int, bytes]:
            captured["url"] = url
            captured["headers"] = headers
            captured["body"] = body
            return 200, b"{}"

        client = SuwayomiClient(base_url="http://127.0.0.1:4567", multipart_caller=fake_multipart)
        client.import_backup_gz(gz)
        self.assertEqual(captured["url"], "http://127.0.0.1:4567/api/v1/backup/import/file")
        body_bytes = captured["body"]
        self.assertIsInstance(body_bytes, bytes)
        self.assertIn(f'name="{BACKUP_UPLOAD_FIELD}"; filename="{BACKUP_UPLOAD_FILENAME}"'.encode("utf-8"), body_bytes)
        self.assertIn(gz, body_bytes)

    def test_add_extension_repo_falls_back_to_settings_on_legacy_error(self) -> None:
        calls: list[tuple[str, dict[str, object] | None]] = []

        def caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            calls.append((query, variables))
            if "addExtensionStore" in query:
                raise SuwayomiError("Legacy repo rejected")
            if "setSettings" in query:
                return {"setSettings": {"settings": {"extensionRepos": ["https://legacy.example/index.min.json"]}}}
            return {}

        client = SuwayomiClient(graphql_caller=caller)
        ok, warn = client.add_extension_repo("https://legacy.example/index.min.json/", current_settings_repos=[])
        self.assertTrue(ok)
        self.assertIsNotNone(warn)
        self.assertEqual(len(calls), 2)
        set_vars = calls[1][1]
        self.assertEqual(
            set_vars,
            {"input": {"settings": {"extensionRepos": ["https://legacy.example/index.min.json"]}}},
        )

    def test_snapshot_poisoning_regression_and_last_sync_summary(self) -> None:
        """Unimported remote manga and missing extensions MUST NOT be snapshotted or tombstoned."""
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            remote_env = SyncEnvelopeV1(
                lastWriterPlatform="android",
                extensionRepos=[
                    SyncExtensionRepoV1(indexUrl="https://repo.example/index.min.json", name="Repo", updatedAt=5000)
                ],
                extensions=[
                    SyncExtensionV1(pkgName="eu.missing.ext", name="Missing Ext", lang="en", updatedAt=5000)
                ],
                categories=[SyncCategoryV1(name="Reading", order=1, updatedAt=5000)],
                manga=[
                    SyncMangaV1(source=1, url="/local-manga", title="Local", favorite=True, updatedAt=5000),
                    SyncMangaV1(source=99, url="/unimported-remote", title="Android Only", favorite=True, updatedAt=5000),
                ],
            )
            drive_transport, drive_store, _ = _make_fake_appdata_transport(
                {"sync-1": (SYNC_FILENAME, encode_gzip_json(remote_env), '"etag-1"', "2026-01-01T00:00:00Z")}
            )

            drive = GoogleDriveClient(
                client_id="cid",
                state_dir=state_dir,
                transport=drive_transport,
                clock=lambda: 1000.0,
            )
            drive.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000})

            def gql_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    return {
                        "categories": _complete_collection(
                            [
                                {"id": 1, "name": "Default", "order": 0, "default": True},
                                {"id": 2, "name": "Reading", "order": 1, "default": False},
                            ]
                        ),
                        "mangas": _complete_collection(
                            [
                                {
                                    "id": 10,
                                    "sourceId": "1",
                                    "url": "/local-manga",
                                    "title": "Local",
                                    "inLibrary": True,
                                    "inLibraryAt": "1700000000",
                                    "categories": {"nodes": []},
                                    "chapters": _complete_collection([]),
                                    "trackRecords": {"nodes": []},
                                }
                            ]
                        ),
                    }
                if "TachiMeowmiExtensionRepos" in query:
                    return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}}
                if "TachiMeowmiExtensions" in query:
                    return {"extensions": {"nodes": []}}
                if "FindManga" in query:
                    return {"mangas": {"nodes": []}}
                if "addExtensionStore" in query:
                    raise SuwayomiError("repo blocked")
                if "setSettings" in query:
                    raise SuwayomiError("settings blocked")
                return {}

            def fail_multipart(url: str, headers: dict[str, str], body: bytes, timeout: int) -> tuple[int, bytes]:
                return 500, b"import failed"

            suwayomi = SuwayomiClient(graphql_caller=gql_caller, multipart_caller=fail_multipart)

            # Sync 1: remote manga/ext/repo fail to apply locally.
            res1 = bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=10000)
            summary_path = state_dir / "last_sync_summary.json"
            self.assertTrue(summary_path.is_file())
            summary_data = json.loads(summary_path.read_text(encoding="utf-8"))
            self.assertEqual(summary_data["manga"], 1)
            self.assertEqual(summary_data["mangaImported"], 0)
            self.assertEqual(summary_data["extensions"], 0)
            self.assertEqual(summary_data["extensionsInstalled"], 0)
            self.assertEqual(summary_data["extensionRepos"], 0)
            self.assertEqual(summary_data["extensionReposAdded"], 0)
            self.assertEqual(summary_data["categories"], 1)
            self.assertTrue(len(summary_data["warnings"]) >= 2)
            self.assertEqual(res1["summary"], summary_data)

            # Snapshot MUST only contain entities actually present in Suwayomi.
            snap = json.loads((state_dir / "sync_snapshot.json").read_text(encoding="utf-8"))
            self.assertEqual(list(snap["manga"].keys()), ["1|/local-manga"])
            self.assertEqual(snap["extensions"], {})
            self.assertEqual(snap["extensionRepos"], {})

            # Sync 2: Android-only manga, extension, and repo MUST survive with ZERO tombstones!
            bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=20000)
            device_records = [r for r in drive_store.values() if str(r["name"]).startswith(DEVICE_SYNC_PREFIX)]
            self.assertEqual(len(device_records), 1)
            final_env = decode_gzip_json(device_records[0]["bytes"])  # type: ignore[arg-type]
            self.assertEqual(sorted(m.url for m in final_env.manga), ["/local-manga", "/unimported-remote"])
            self.assertEqual(final_env.deletedManga, [])
            self.assertEqual([e.pkgName for e in final_env.extensions], ["eu.missing.ext"])
            self.assertEqual(final_env.deletedExtensions, [])
            self.assertEqual([r.indexUrl for r in final_env.extensionRepos], ["https://repo.example/index.min.json"])
            self.assertEqual(final_env.deletedExtensionRepos, [])

            # Verify logout clears tokens, snapshot, and summary.
            (state_dir / "tokens.json").write_text("{}", encoding="utf-8")
            with mock.patch.object(bridge, "get_state_dir", return_value=state_dir):
                exit_code = bridge.main(["logout"])
            self.assertEqual(exit_code, 0)
            self.assertFalse((state_dir / "tokens.json").exists())
            self.assertFalse((state_dir / "sync_snapshot.json").exists())
            self.assertFalse((state_dir / "last_sync_summary.json").exists())

    def test_transient_repo_and_extension_fetch_errors_do_not_emit_tombstones(self) -> None:
        prev_snapshot = {
            "schemaVersion": 1,
            "lastSyncedAtMs": 1000,
            "extensionRepos": {
                "https://repo.example/index.min.json": {
                    "sig": {"name": "Repo", "signingKey": "k", "isLegacy": False, "extensionListUrl": None},
                    "updatedAt": 1000,
                }
            },
            "extensions": {
                "eu.kanade.tachiyomi.extension.en.one": {
                    "sig": {"name": "One", "lang": "en", "repoUrl": "https://repo.example/index.min.json", "versionCode": 5},
                    "updatedAt": 1000,
                }
            },
            "categories": {},
            "manga": {},
        }

        def failing_subfetch_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            if "TachiMeowmiLibrary" in query:
                return {"categories": {"nodes": []}, "mangas": {"nodes": []}}
            if "TachiMeowmiExtensionRepos" in query or "TachiMeowmiSettingsRepos" in query:
                raise SuwayomiError("transient repos error")
            if "TachiMeowmiExtensions" in query:
                raise SuwayomiError("transient extensions error")
            return {}

        client = SuwayomiClient(graphql_caller=failing_subfetch_caller)
        library = client.fetch_library()
        self.assertFalse(library.extension_repos_fetched)
        self.assertFalse(library.extensions_fetched)

        local_env = build_local_envelope(library, snapshot=prev_snapshot, now_ms=5000, device_id="pc")
        self.assertEqual(local_env.deletedExtensionRepos, [])
        self.assertEqual(local_env.deletedExtensions, [])

        # Planning must not try to add/remove repos or install/uninstall extensions when unfetched.
        merged = SyncEnvelopeV1(
            extensionRepos=[SyncExtensionRepoV1(indexUrl="https://remote-repo.example/index.min.json", updatedAt=5000)],
            extensions=[SyncExtensionV1(pkgName="eu.kanade.tachiyomi.extension.en.remote", updatedAt=5000)],
        )
        plan = plan_suwayomi_updates(library, merged)
        self.assertEqual(plan.repos_to_add, [])
        self.assertEqual(plan.repos_to_remove, [])
        self.assertEqual(plan.extensions_to_install, [])
        self.assertEqual(plan.extensions_to_uninstall, [])

        # Post-sync snapshot must preserve previous repos & extensions verbatim.
        next_snap = build_snapshot_from_library(
            library,
            synced_at_ms=5000,
            merged_envelope=merged,
            prev_snapshot=prev_snapshot,
        )
        self.assertEqual(next_snap["extensionRepos"], prev_snapshot["extensionRepos"])
        self.assertEqual(next_snap["extensions"], prev_snapshot["extensions"])

    def test_library_exports_sources_update_strategy_and_initialized(self) -> None:
        lib = parse_library_response(
            [],
            [
                {
                    "id": 1,
                    "sourceId": "100",
                    "source": {"id": "100", "name": ""},
                    "url": "/m/a",
                    "title": "A",
                    "updateStrategy": "ALWAYS_UPDATE",
                    "initialized": False,
                    "chapters": {"nodes": []},
                },
                {
                    "id": 2,
                    "sourceId": "100",
                    "source": {"id": "100", "name": "MangaDex"},
                    "url": "/m/b",
                    "title": "B",
                    "updateStrategy": "ONLY_FETCH_ONCE",
                    "initialized": True,
                    "chapters": {"nodes": []},
                },
                {
                    "id": 3,
                    "sourceId": "-55",
                    "source": {"id": "-55", "name": "Local Archive"},
                    "url": "/m/c",
                    "title": "C",
                    "updateStrategy": "ONLY_FETCH_ONCE",
                    "initialized": True,
                    "chapters": {"nodes": []},
                },
            ],
        )
        env = build_local_envelope(lib, snapshot=None, now_ms=12345, device_id="pc")
        self.assertEqual(
            [(s.sourceId, s.name) for s in env.sources],
            [(-55, "Local Archive"), (100, "MangaDex")],
        )
        by_url = {m.url: m for m in env.manga}
        self.assertEqual(by_url["/m/a"].updateStrategy, 0)
        self.assertFalse(by_url["/m/a"].initialized)
        self.assertEqual(by_url["/m/b"].updateStrategy, 1)
        self.assertTrue(by_url["/m/b"].initialized)
        self.assertEqual(by_url["/m/c"].updateStrategy, 1)
        self.assertTrue(by_url["/m/c"].initialized)

    def test_run_sync_once_passes_sources_and_repos_into_backup_import(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            remote_env = SyncEnvelopeV1(
                lastWriterPlatform="android",
                sources=[SyncSourceV1(sourceId=42, name="Remote Source")],
                extensionRepos=[
                    SyncExtensionRepoV1(
                        indexUrl="https://repo.example/index.min.json",
                        name="Repo One",
                        signingKey="abc",
                        updatedAt=5000,
                    )
                ],
                manga=[
                    SyncMangaV1(
                        source=42,
                        url="/new-manga",
                        title="New Manga",
                        favorite=True,
                        notes="Imported note",
                        excludedScanlators=["SkipMe"],
                        updateStrategy=1,
                        initialized=True,
                        updatedAt=5000,
                    )
                ],
            )
            drive_transport, _, _ = _make_fake_appdata_transport(
                {"sync-1": (SYNC_FILENAME, encode_gzip_json(remote_env), '"etag-1"', "2026-01-01T00:00:00Z")}
            )

            drive = GoogleDriveClient(
                client_id="cid",
                state_dir=state_dir,
                transport=drive_transport,
                clock=lambda: 1000.0,
            )
            drive.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000})

            def gql_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    return {
                        "categories": _complete_collection([]),
                        "mangas": _complete_collection([]),
                    }
                if "TachiMeowmiExtensionRepos" in query:
                    return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}}
                if "TachiMeowmiExtensions" in query:
                    return {"extensions": {"nodes": []}}
                if "FindManga" in query:
                    return {"mangas": {"nodes": []}}
                return {}

            imported_gz: list[bytes] = []

            def capture_multipart(url: str, headers: dict[str, str], body: bytes, timeout: int) -> tuple[int, bytes]:
                marker = b"Content-Type: application/gzip\r\n\r\n"
                start = body.index(marker) + len(marker)
                end = body.rindex(b"\r\n--")
                imported_gz.append(body[start:end])
                return 200, b"{}"

            suwayomi = SuwayomiClient(graphql_caller=gql_caller, multipart_caller=capture_multipart)
            bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=10000)

            self.assertEqual(len(imported_gz), 1)
            root = _decode_pb_fields(gzip.decompress(imported_gz[0]))
            self.assertEqual(len([v for f, w, v in root if f == 101 and w == 2]), 1)
            self.assertEqual(len([v for f, w, v in root if f == 106 and w == 2]), 1)
            m_bytes = next(v for f, w, v in root if f == 1 and w == 2)
            m_fields = _decode_pb_fields(m_bytes)  # type: ignore[arg-type]
            self.assertEqual(next(v for f, w, v in m_fields if f == 105), 1)
            self.assertEqual([v for f, w, v in m_fields if f == 108 and w == 2], [b"SkipMe"])
            self.assertEqual(next(v for f, w, v in m_fields if f == 110), b"Imported note")
            self.assertEqual(next(v for f, w, v in m_fields if f == 111), 1)


class TestDriveChapterBackup(unittest.TestCase):
    def test_sanitize_drive_name_and_format_chapter_cbz_name(self) -> None:
        self.assertEqual(sanitize_drive_name('  .My: <Manga>? / Title\\*|"  \x07\x1f  .'), "My_ _Manga__ _ Title____")
        self.assertEqual(sanitize_drive_name("   ...   "), "Untitled")
        self.assertEqual(sanitize_drive_name("A" * 130, 100), "A" * 100)
        self.assertEqual(sanitize_drive_name("  Hello   \t  World  "), "Hello World")
        self.assertEqual(sanitize_drive_name("A" * 99 + ".B", 100), "A" * 99)

        self.assertEqual(format_chapter_cbz_name(1.0, "Chapter 1: Dawn"), "Ch. 001.cbz")
        self.assertEqual(format_chapter_cbz_name(1.0, "Ch. 1"), "Ch. 001.cbz")
        self.assertEqual(format_chapter_cbz_name(1.5, "Side Story"), "Ch. 001.5 - Side Story.cbz")
        self.assertEqual(format_chapter_cbz_name(42.0, "The Truth"), "Ch. 042 - The Truth.cbz")
        self.assertEqual(format_chapter_cbz_name(1000.0, ""), "Ch. 1000.cbz")
        self.assertEqual(format_chapter_cbz_name(5.0, "Chaos Theory"), "Ch. 005 - Chaos Theory.cbz")
        self.assertEqual(format_chapter_cbz_name(-1.0, "Prologue / Oneshot"), "Prologue _ Oneshot.cbz")
        long_cbz = format_chapter_cbz_name(12.0, "B" * 150)
        self.assertTrue(long_cbz.endswith(".cbz"))
        self.assertEqual(len(long_cbz) - 4, 115)

    def test_chapter_hash_and_manga_key_prop(self) -> None:
        h = compute_chapter_hash(123, "/manga/abc", "/ch/1")
        self.assertEqual(len(h), 32)
        self.assertEqual(h, h.lower())
        import hashlib

        self.assertEqual(
            h,
            hashlib.sha256(b"123|/manga/abc|/ch/1").hexdigest()[:32],
        )

        short_key = compute_manga_key_prop(42, "/m/short")
        self.assertEqual(short_key, "42|/m/short")
        long_url = "/m/" + ("x" * 100)
        long_key = compute_manga_key_prop(42, long_url)
        self.assertEqual(len(long_key), 32)
        self.assertEqual(long_key, hashlib.sha256(f"42|{long_url}".encode("utf-8")).hexdigest()[:32])

        # Multi-byte UTF-8 boundary check (> 90 bytes even if < 90 chars).
        utf8_url = "/m/" + ("é" * 45)
        self.assertLess(len(f"1|{utf8_url}"), 90)
        self.assertGreater(len(f"1|{utf8_url}".encode("utf-8")), 90)
        self.assertEqual(len(compute_manga_key_prop(1, utf8_url)), 32)

        props = build_chapter_app_properties(42, "/m/short", "/c/1", 12.5)
        self.assertEqual(props["tachimeowmiRole"], "chapter_cbz")
        self.assertEqual(props["tachimeowmiMangaKey"], "42|/m/short")
        self.assertEqual(props["tachimeowmiChapterHash"], compute_chapter_hash(42, "/m/short", "/c/1"))
        self.assertEqual(props["tachimeowmiChapterNum"], "12.5")
        for k, v in props.items():
            self.assertLess(len((k + v).encode("utf-8")), 124)

    def test_has_drive_file_scope(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, clock=lambda: 1000.0)
            self.assertFalse(drive.has_drive_file_scope())
            drive.save_tokens({"access_token": "t", "refresh_token": "r", "expires_at": 9000, "scope": DRIVE_APPDATA_SCOPE})
            self.assertFalse(drive.has_drive_file_scope())
            drive.save_tokens(
                {
                    "access_token": "t",
                    "refresh_token": "r",
                    "expires_at": 9000,
                    "scope": f"{DRIVE_APPDATA_SCOPE} {DRIVE_FILE_SCOPE}",
                }
            )
            self.assertTrue(drive.has_drive_file_scope())

    def test_upload_cbz_resumable_create_and_update(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            calls: list[tuple[str, str, dict[str, str], bytes | None]] = []

            def transport(
                method: str,
                url: str,
                headers: dict[str, str],
                body: bytes | None,
                timeout: int,
            ) -> HttpResponse:
                calls.append((method, url, dict(headers), body))
                if method == "POST" and "uploadType=resumable" in url:
                    return HttpResponse(200, {"Location": "https://upload.example/session-1"}, b"")
                if method == "PATCH" and "uploadType=resumable" in url:
                    return HttpResponse(200, {"Location": "https://upload.example/session-2"}, b"")
                if method == "PUT" and url == "https://upload.example/session-1":
                    return HttpResponse(200, {}, json.dumps({"id": "drv-1", "name": "Ch. 001.cbz", "size": "8"}).encode())
                if method == "PUT" and url == "https://upload.example/session-2":
                    return HttpResponse(200, {}, json.dumps({"id": "drv-1", "name": "Ch. 001.cbz", "size": "10"}).encode())
                raise AssertionError(f"Unexpected {method} {url}")

            drive = GoogleDriveClient(
                client_id="cid",
                state_dir=Path(tmp),
                transport=transport,
                clock=lambda: 1000.0,
            )
            drive.save_tokens(
                {
                    "access_token": "tok",
                    "refresh_token": "ref",
                    "expires_at": 9000,
                    "scope": f"{DRIVE_APPDATA_SCOPE} {DRIVE_FILE_SCOPE}",
                }
            )
            props = build_chapter_app_properties(1, "/m/1", "/c/1", 1.0)
            payload = b"PK\x03\x04test"
            created = drive.upload_cbz_resumable("folder-1", "Ch. 001.cbz", payload, props)
            self.assertEqual(created["id"], "drv-1")
            self.assertEqual(calls[0][0], "POST")
            init_meta = json.loads((calls[0][3] or b"{}").decode("utf-8"))
            self.assertEqual(init_meta["mimeType"], CBZ_MIME_TYPE)
            self.assertEqual(init_meta["parents"], ["folder-1"])
            self.assertEqual(init_meta["appProperties"], props)
            self.assertEqual(calls[0][2]["X-Upload-Content-Type"], CBZ_MIME_TYPE)
            self.assertEqual(calls[0][2]["X-Upload-Content-Length"], str(len(payload)))
            self.assertEqual(calls[1][0], "PUT")
            self.assertEqual(calls[1][3], payload)

            updated = drive.upload_cbz_resumable("folder-1", "Ch. 001.cbz", b"PK\x03\x04update", props, existing_file_id="drv-1")
            self.assertEqual(updated["id"], "drv-1")
            self.assertEqual(calls[2][0], "PATCH")
            self.assertIn("/files/drv-1?uploadType=resumable", calls[2][1])

    def test_download_chapter_cbz_validates_magic_header(self) -> None:
        good_cbz = b"PK\x03\x04abc"
        suwayomi_ok = SuwayomiClient(
            base_url="http://127.0.0.1:4567",
            binary_get_caller=lambda url, _hdrs, _t: (200, good_cbz) if url.endswith("/api/v1/chapter/7/download") else (404, b""),
        )
        self.assertEqual(suwayomi_ok.download_chapter_cbz(7), good_cbz)

        suwayomi_bad = SuwayomiClient(
            base_url="http://127.0.0.1:4567",
            binary_get_caller=lambda _url, _hdrs, _t: (200, b"not-a-zip"),
        )
        with self.assertRaises(SuwayomiError):
            suwayomi_bad.download_chapter_cbz(7)

    def test_sync_default_backup_off_is_noop_and_missing_scope_warns(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            drive_transport, _, drive_log = _make_fake_appdata_transport(
                {
                    "sync-1": (
                        SYNC_FILENAME,
                        encode_gzip_json(SyncEnvelopeV1(lastWriterPlatform="android")),
                        '"e1"',
                        "2026-01-01T00:00:00Z",
                    )
                }
            )

            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, transport=drive_transport, clock=lambda: 1000.0)
            drive.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000, "scope": DRIVE_APPDATA_SCOPE})

            def gql_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    return {
                        "categories": _complete_collection([]),
                        "mangas": _complete_collection(
                            [
                                {
                                    "id": 1,
                                    "sourceId": "10",
                                    "url": "/m/1",
                                    "title": "Demo",
                                    "inLibrary": True,
                                    "chapters": _complete_collection(
                                        [
                                            {"id": 100, "url": "/c/1", "name": "Ch 1", "chapterNumber": 1.0, "isDownloaded": True}
                                        ]
                                    ),
                                }
                            ]
                        ),
                    }
                if "TachiMeowmiExtensionRepos" in query:
                    return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}}
                if "TachiMeowmiExtensions" in query:
                    return {"extensions": {"nodes": []}}
                return {}

            dl_called = False

            def bin_caller(_url: str, _hdrs: dict[str, str], _t: int) -> tuple[int, bytes]:
                nonlocal dl_called
                dl_called = True
                return 200, b"PK\x03\x04zip"

            suwayomi = SuwayomiClient(graphql_caller=gql_caller, binary_get_caller=bin_caller)

            # Default config (backupDownloadedChapters=False): zero drive.file calls, zero warnings.
            res_off = bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=1000)
            self.assertFalse(dl_called)
            self.assertEqual(res_off["summary"]["warnings"], [])
            self.assertFalse(any("spaces=drive" in u for _, u in drive_log))

            # Enabled without drive.file scope: warns cleanly and does not fail sync.
            res_no_scope = bridge.run_sync_once(
                drive,
                suwayomi,
                state_dir=state_dir,
                now_ms=2000,
                config={"backupDownloadedChapters": True},
            )
            self.assertFalse(dl_called)
            self.assertIn(
                "Drive Library permission not granted yet. Reconnect Google to enable chapter backup.",
                res_no_scope["summary"]["warnings"],
            )

    def test_sync_dedupes_android_upload_uploads_new_and_never_auto_deletes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            ch1_hash = compute_chapter_hash(10, "/m/1", "/c/1")
            ch2_hash = compute_chapter_hash(10, "/m/1", "/c/2")
            deleted_files: list[str] = []
            uploaded_names: list[str] = []
            created_folders: list[str] = []

            def drive_transport(method: str, url: str, headers: dict[str, str], body: bytes | None, timeout: int) -> HttpResponse:
                if method == "GET" and "spaces=drive" in url:
                    decoded = urllib.parse.unquote(url)
                    if ch1_hash in decoded:
                        return HttpResponse(
                            200,
                            {},
                            json.dumps(
                                {
                                    "files": [
                                        {
                                            "id": "android-file-1",
                                            "name": "Ch. 001.cbz",
                                            "size": "555",
                                            "parents": ["manga-folder-1"],
                                        }
                                    ]
                                }
                            ).encode(),
                        )
                    return HttpResponse(200, {}, json.dumps({"files": []}).encode())
                if method == "POST" and f"{DRIVE_API_BASE_URL}/files?fields=id,name" == url:
                    meta = json.loads((body or b"{}").decode("utf-8"))
                    created_folders.append(meta["name"])
                    fid = "root-folder-1" if meta["name"] == DRIVE_LIBRARY_ROOT_NAME else "manga-folder-1"
                    return HttpResponse(200, {}, json.dumps({"id": fid, "name": meta["name"]}).encode())
                if method == "POST" and "uploadType=resumable" in url:
                    meta = json.loads((body or b"{}").decode("utf-8"))
                    uploaded_names.append(meta["name"])
                    return HttpResponse(200, {"Location": "https://upload.example/s1"}, b"")
                if method == "PUT" and url == "https://upload.example/s1":
                    return HttpResponse(200, {}, json.dumps({"id": "pc-file-2", "name": "Ch. 002 - Second.cbz"}).encode())
                if method in {"DELETE", "PATCH"}:
                    deleted_files.append(f"{method}:{url.rsplit('/', 1)[-1]}")
                    return HttpResponse(204, {}, b"")
                raise AssertionError(f"Unexpected {method} {url}")

            import urllib.parse
            from drive_client import DRIVE_API_BASE as DRIVE_API_BASE_URL

            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, transport=drive_transport, clock=lambda: 1000.0)
            drive.save_tokens(
                {
                    "access_token": "tok",
                    "refresh_token": "ref",
                    "expires_at": 9000,
                    "scope": f"{DRIVE_APPDATA_SCOPE} {DRIVE_FILE_SCOPE}",
                }
            )
            downloaded_ids: list[str] = []

            def bin_caller(url: str, _hdrs: dict[str, str], _t: int) -> tuple[int, bytes]:
                downloaded_ids.append(url)
                return 200, b"PK\x03\x04cbzdata"

            suwayomi = SuwayomiClient(binary_get_caller=bin_caller)
            lib = SuwayomiLibraryData(
                mangas=[
                    SuwayomiManga(
                        id=1,
                        source_id=10,
                        url="/m/1",
                        title="Cool: Manga",
                        chapters=[
                            SuwayomiChapter(id=101, url="/c/1", name="Ch 1", chapter_number=1.0, is_downloaded=True),
                            SuwayomiChapter(id=102, url="/c/2", name="Second", chapter_number=2.0, is_downloaded=True),
                        ],
                    )
                ]
            )
            # First run: ch1 linked (NOT re-uploaded), ch2 uploaded.
            r1 = bridge.sync_downloaded_chapters_to_drive(
                drive,
                suwayomi,
                lib,
                {"backupDownloadedChapters": True, "deleteDriveBackupOnLocalDelete": True},
                state_dir,
                now_ms=1000,
            )
            self.assertEqual(r1["linkedExisting"], 1)
            self.assertEqual(r1["uploaded"], 1)
            self.assertEqual(r1["deleted"], 0)
            self.assertEqual(created_folders, [DRIVE_LIBRARY_ROOT_NAME, "Cool_ Manga"])
            self.assertEqual(uploaded_names, ["Ch. 002 - Second.cbz"])
            self.assertEqual(len(downloaded_ids), 1)
            self.assertTrue(downloaded_ids[0].endswith("/api/v1/chapter/102/download"))

            backups = json.loads((state_dir / bridge.DRIVE_CHAPTER_BACKUPS_FILENAME).read_text(encoding="utf-8"))
            self.assertEqual(backups[ch1_hash]["driveFileId"], "android-file-1")
            self.assertEqual(backups[ch2_hash]["driveFileId"], "pc-file-2")

            # Mark ch2 as deleted locally (is_downloaded=False): Phase 1A NEVER auto-deletes even if flag=True!
            lib_after_delete = SuwayomiLibraryData(
                mangas=[
                    SuwayomiManga(
                        id=1,
                        source_id=10,
                        url="/m/1",
                        title="Cool: Manga",
                        chapters=[
                            SuwayomiChapter(id=101, url="/c/1", name="Ch 1", chapter_number=1.0, is_downloaded=True),
                            SuwayomiChapter(id=102, url="/c/2", name="Second", chapter_number=2.0, is_downloaded=False),
                        ],
                    )
                ]
            )
            r_no_del = bridge.sync_downloaded_chapters_to_drive(
                drive,
                suwayomi,
                lib_after_delete,
                {"backupDownloadedChapters": True, "deleteDriveBackupOnLocalDelete": True},
                state_dir,
                now_ms=3000,
            )
            self.assertEqual(r_no_del["deleted"], 0)
            self.assertEqual(deleted_files, [])
            backups_final = json.loads((state_dir / bridge.DRIVE_CHAPTER_BACKUPS_FILENAME).read_text(encoding="utf-8"))
            self.assertIn(ch1_hash, backups_final)
            self.assertIn(ch2_hash, backups_final)


class TestPhase1ACloudDeletePolicy(unittest.TestCase):
    def test_legacy_true_config_migrates_to_policy_v2_and_persists(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            cfg_path = state_dir / "config.json"
            cfg_path.write_text(
                json.dumps(
                    {
                        "googleClientId": "cid-1",
                        "deleteDriveBackupOnLocalDelete": True,
                        "backupDownloadedChapters": True,
                    }
                ),
                encoding="utf-8",
            )
            loaded = bridge._load_config(state_dir)
            self.assertEqual(loaded["cloudDeletePolicyVersion"], 2)
            self.assertFalse(loaded["deleteDriveBackupOnLocalDelete"])
            self.assertFalse(loaded["windowsVaultEnabled"])
            persisted = json.loads(cfg_path.read_text(encoding="utf-8"))
            self.assertEqual(persisted["cloudDeletePolicyVersion"], 2)
            self.assertFalse(persisted["deleteDriveBackupOnLocalDelete"])

            # Also verify cloudDeletePolicyVersion = 1 triggers migration.
            cfg_path.write_text(
                json.dumps({"cloudDeletePolicyVersion": 1, "deleteDriveBackupOnLocalDelete": True}),
                encoding="utf-8",
            )
            loaded_v1 = bridge._load_config(state_dir)
            self.assertEqual(loaded_v1["cloudDeletePolicyVersion"], 2)
            self.assertFalse(loaded_v1["deleteDriveBackupOnLocalDelete"])

    def test_missing_chapter_not_downloaded_and_incomplete_scan_cause_zero_drive_mutations(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            ch_hash = compute_chapter_hash(10, "/m/1", "/c/1")
            backups = {
                ch_hash: {
                    "driveFileId": "drv-cbz-1",
                    "folderId": "folder-1",
                    "mangaKey": "10|/m/1",
                    "chapterUrl": "/c/1",
                    "fileName": "Ch. 001.cbz",
                    "sizeBytes": 100,
                    "uploadedAtMs": 1000,
                }
            }
            (state_dir / bridge.DRIVE_CHAPTER_BACKUPS_FILENAME).write_text(
                json.dumps(backups), encoding="utf-8"
            )

            mutations: list[tuple[str, str]] = []

            def strict_transport(method: str, url: str, headers: dict[str, str], body: bytes | None, timeout: int) -> HttpResponse:
                mutations.append((method, url))
                raise AssertionError(f"Zero Drive mutations allowed, got {method} {url}")

            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, transport=strict_transport, clock=lambda: 1000.0)
            drive.save_tokens(
                {
                    "access_token": "tok",
                    "refresh_token": "ref",
                    "expires_at": 9000,
                    "email": "user@example.com",
                    "scope": f"{DRIVE_APPDATA_SCOPE} {DRIVE_FILE_SCOPE}",
                }
            )
            suwayomi = SuwayomiClient()

            # 1) Missing chapter row in Suwayomi
            lib_missing_ch = SuwayomiLibraryData(
                mangas=[SuwayomiManga(id=1, source_id=10, url="/m/1", title="M1", chapters=[])]
            )
            r1 = bridge.sync_downloaded_chapters_to_drive(
                drive, suwayomi, lib_missing_ch, {"deleteDriveBackupOnLocalDelete": True}, state_dir, now_ms=2000
            )
            self.assertEqual(r1["deleted"], 0)
            self.assertEqual(mutations, [])

            # 2) Present but not downloaded
            lib_not_dl = SuwayomiLibraryData(
                mangas=[
                    SuwayomiManga(
                        id=1,
                        source_id=10,
                        url="/m/1",
                        title="M1",
                        chapters=[SuwayomiChapter(id=11, url="/c/1", name="Ch 1", is_downloaded=False)],
                    )
                ]
            )
            r2 = bridge.sync_downloaded_chapters_to_drive(
                drive, suwayomi, lib_not_dl, {"deleteDriveBackupOnLocalDelete": True}, state_dir, now_ms=3000
            )
            self.assertEqual(r2["deleted"], 0)
            self.assertEqual(mutations, [])

            # 3) Incomplete scan (mangas_complete=False) with a new downloaded chapter -> zero Drive mutations
            lib_incomplete = SuwayomiLibraryData(
                mangas=[
                    SuwayomiManga(
                        id=1,
                        source_id=10,
                        url="/m/1",
                        title="M1",
                        chapters=[SuwayomiChapter(id=12, url="/c/2", name="Ch 2", is_downloaded=True)],
                    )
                ],
                mangas_complete=False,
            )
            r3 = bridge.sync_downloaded_chapters_to_drive(
                drive, suwayomi, lib_incomplete, {"backupDownloadedChapters": True}, state_dir, now_ms=4000
            )
            self.assertEqual((r3["uploaded"], r3["deleted"]), (0, 0))
            self.assertEqual(mutations, [])

            # Local backup record remains intact.
            stored = json.loads((state_dir / bridge.DRIVE_CHAPTER_BACKUPS_FILENAME).read_text(encoding="utf-8"))
            self.assertIn(ch_hash, stored)

    def test_trash_drive_file_revalidates_all_guards_uses_patch_never_delete(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            ch_hash = compute_chapter_hash(10, "/m/1", "/c/1")
            manga_key = compute_manga_key_prop(10, "/m/1")
            local_backups = {
                ch_hash: {
                    "driveFileId": "drv-cbz-1",
                    "folderId": "folder-1",
                    "mangaKey": manga_key,
                    "chapterUrl": "/c/1",
                    "fileName": "Ch. 001.cbz",
                    "sizeBytes": 123,
                    "uploadedAtMs": 1000,
                }
            }
            (state_dir / bridge.DRIVE_CHAPTER_BACKUPS_FILENAME).write_text(
                json.dumps(local_backups), encoding="utf-8"
            )

            file_meta: dict[str, object] = {
                "id": "drv-cbz-1",
                "name": "Ch. 001.cbz",
                "trashed": False,
                "capabilities": {"canTrash": True},
                "appProperties": {
                    "tachimeowmiRole": "chapter_cbz",
                    "tachimeowmiMangaKey": manga_key,
                    "tachimeowmiChapterHash": ch_hash,
                },
            }
            requests_seen: list[tuple[str, str, bytes | None]] = []

            def transport(method: str, url: str, headers: dict[str, str], body: bytes | None, timeout: int) -> HttpResponse:
                requests_seen.append((method, url, body))
                self.assertNotEqual(method, "DELETE", "HTTP DELETE must NEVER be called!")
                if method == "GET" and "/files/drv-cbz-1" in url:
                    self.assertIn("capabilities%28canTrash%29", url)
                    self.assertIn("appProperties", url)
                    return HttpResponse(200, {}, json.dumps(file_meta).encode("utf-8"))
                if method == "PATCH" and "/files/drv-cbz-1" in url:
                    payload = json.loads((body or b"{}").decode("utf-8"))
                    self.assertEqual(payload, {"trashed": True})
                    return HttpResponse(200, {}, json.dumps({"id": "drv-cbz-1", "name": "Ch. 001.cbz", "trashed": True}).encode("utf-8"))
                raise AssertionError(f"Unexpected {method} {url}")

            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, transport=transport, clock=lambda: 1000.0)
            drive.save_tokens(
                {
                    "access_token": "tok",
                    "refresh_token": "ref",
                    "expires_at": 9000,
                    "email": "owner@example.com",
                    "scope": f"{DRIVE_APPDATA_SCOPE} {DRIVE_FILE_SCOPE}",
                }
            )

            # Guard 1: account mismatch -> zero HTTP calls, local backup preserved.
            with self.assertRaises(DriveTrashDeniedError):
                bridge.trash_chapter_backup(drive, state_dir, ch_hash, expected_account_email="other@example.com")
            self.assertEqual(requests_seen, [])
            self.assertIn(ch_hash, json.loads((state_dir / bridge.DRIVE_CHAPTER_BACKUPS_FILENAME).read_text(encoding="utf-8")))

            # Guard 2: appDataFolder forbidden -> zero HTTP calls.
            with self.assertRaises(DriveTrashDeniedError):
                drive.trash_drive_file("appDataFolder", "owner@example.com", manga_key, ch_hash)
            self.assertEqual(requests_seen, [])

            # Guard 3: canTrash=False -> zero PATCH, local backup preserved intact!
            file_meta["capabilities"] = {"canTrash": False}
            with self.assertRaises(DriveTrashDeniedError):
                bridge.trash_chapter_backup(drive, state_dir, ch_hash, expected_account_email="owner@example.com")
            self.assertEqual([m for m, _, _ in requests_seen], ["GET"])
            self.assertIn(ch_hash, json.loads((state_dir / bridge.DRIVE_CHAPTER_BACKUPS_FILENAME).read_text(encoding="utf-8")))

            # Guard 4: wrong role -> denied, no PATCH.
            requests_seen.clear()
            file_meta["capabilities"] = {"canTrash": True}
            file_meta["appProperties"] = {
                "tachimeowmiRole": "sync_envelope",
                "tachimeowmiMangaKey": manga_key,
                "tachimeowmiChapterHash": ch_hash,
            }
            with self.assertRaises(DriveTrashDeniedError):
                drive.trash_drive_file("drv-cbz-1", "owner@example.com", manga_key, ch_hash)
            self.assertEqual([m for m, _, _ in requests_seen], ["GET"])

            # Guard 5: wrong hash or mangaKey -> denied, no PATCH.
            requests_seen.clear()
            file_meta["appProperties"] = {
                "tachimeowmiRole": "chapter_cbz",
                "tachimeowmiMangaKey": manga_key,
                "tachimeowmiChapterHash": "deadbeef",
            }
            with self.assertRaises(DriveTrashDeniedError):
                drive.trash_drive_file("drv-cbz-1", "owner@example.com", manga_key, ch_hash)
            self.assertEqual([m for m, _, _ in requests_seen], ["GET"])

            # Guard 6: already trashed -> denied, no PATCH.
            requests_seen.clear()
            file_meta["trashed"] = True
            file_meta["appProperties"] = {
                "tachimeowmiRole": "chapter_cbz",
                "tachimeowmiMangaKey": manga_key,
                "tachimeowmiChapterHash": ch_hash,
            }
            with self.assertRaises(DriveTrashDeniedError):
                drive.trash_drive_file("drv-cbz-1", "owner@example.com", manga_key, ch_hash)
            self.assertEqual([m for m, _, _ in requests_seen], ["GET"])

            # Valid explicit trash: GET + PATCH {"trashed": true}, NEVER DELETE, local record removed.
            requests_seen.clear()
            file_meta["trashed"] = False
            res = bridge.trash_chapter_backup(drive, state_dir, ch_hash, expected_account_email="owner@example.com")
            self.assertTrue(res["trashed"])
            self.assertEqual([m for m, _, _ in requests_seen], ["GET", "PATCH"])
            self.assertEqual(
                json.loads((state_dir / bridge.DRIVE_CHAPTER_BACKUPS_FILENAME).read_text(encoding="utf-8")),
                {},
            )
            # Legacy delete_drive_file must not exist on GoogleDriveClient.
            self.assertFalse(hasattr(drive, "delete_drive_file"))


class TestPhase1BStrictValidationAndCollapseBrake(unittest.TestCase):
    @staticmethod
    def _make_manga_node(i: int, *, categories: list[str] | None = None) -> dict[str, object]:
        return {
            "id": 1000 + i,
            "sourceId": "10",
            "url": f"/m/{i:04d}",
            "title": f"Manga {i:04d}",
            "inLibrary": True,
            "inLibraryAt": "1700000000",
            "categories": {"nodes": [{"name": c} for c in (categories or [])]},
            "chapters": _complete_collection([]),
            "trackRecords": {"nodes": []},
        }

    @staticmethod
    def _make_snapshot(count: int, *, ts: int = 5000, vault_indices: set[int] | None = None, identity: str = "http://127.0.0.1:4567") -> dict[str, object]:
        mangas: dict[str, object] = {}
        vault_set = vault_indices or set()
        for i in range(count):
            cats = ["SecretVault"] if i in vault_set else ["Reading"]
            title = f"Vault Secret {i:04d}" if i in vault_set else f"Public Title {i:04d}"
            mangas[f"10|/m/{i:04d}"] = {
                "metaSig": {
                    "title": title,
                    "artist": None,
                    "author": None,
                    "description": None,
                    "genre": [],
                    "status": 0,
                    "thumbnailUrl": None,
                    "favorite": True,
                    "categories": sorted(cats),
                    "updateStrategy": 0,
                },
                "updatedAt": ts,
                "chapters": {},
                "tracks": {},
            }
        return {
            "schemaVersion": 1,
            "lastSyncedAtMs": ts,
            "libraryIdentity": identity,
            "extensionRepos": {},
            "extensions": {},
            "categories": {"Reading": {"order": 1, "updatedAt": ts}},
            "manga": mangas,
        }

    def test_complete_500_vs_incomplete_499_vs_malformed_and_schema_fallback(self) -> None:
        all_500 = [self._make_manga_node(i) for i in range(500)]
        snapshot = self._make_snapshot(500)

        # 1) 500/500 complete -> 0 removals
        def gql_500(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            if "TachiMeowmiLibrary" in query:
                return {"categories": _complete_collection([]), "mangas": _complete_collection(all_500)}
            return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}, "extensions": {"nodes": []}}

        lib_500 = SuwayomiClient(graphql_caller=gql_500).fetch_library()
        self.assertTrue(lib_500.mangas_complete)
        self.assertTrue(lib_500.categories_complete)
        env_500 = build_local_envelope(lib_500, snapshot=snapshot, now_ms=10000)
        self.assertEqual(env_500.deletedManga, [])

        # 2) 499/500 count mismatch (totalCount=500, len=499) -> mangas_complete=False -> 0 removals
        def gql_499_mismatch(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            if "TachiMeowmiLibrary" in query:
                return {
                    "categories": _complete_collection([]),
                    "mangas": {
                        "totalCount": 500,
                        "pageInfo": {"hasNextPage": False, "endCursor": None},
                        "nodes": all_500[:499],
                    },
                }
            return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}, "extensions": {"nodes": []}}

        lib_499 = SuwayomiClient(graphql_caller=gql_499_mismatch).fetch_library()
        self.assertFalse(lib_499.mangas_complete)
        self.assertEqual(build_local_envelope(lib_499, snapshot=snapshot, now_ms=10000).deletedManga, [])

        # 3) 499/500 with unretrieved hasNextPage=True (missing endCursor) -> mangas_complete=False -> 0 removals
        def gql_499_has_next(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            if "TachiMeowmiLibrary" in query:
                return {
                    "categories": _complete_collection([]),
                    "mangas": {
                        "totalCount": 500,
                        "pageInfo": {"hasNextPage": True, "endCursor": None},
                        "nodes": all_500[:499],
                    },
                }
            return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}, "extensions": {"nodes": []}}

        lib_has_next = SuwayomiClient(graphql_caller=gql_499_has_next).fetch_library()
        self.assertFalse(lib_has_next.mangas_complete)
        self.assertEqual(build_local_envelope(lib_has_next, snapshot=snapshot, now_ms=10000).deletedManga, [])

        # 4) Null / malformed node (zero silent skipping!) -> mangas_complete=False -> 0 removals
        bad_nodes: list[object] = list(all_500[:499]) + [None]
        def gql_null_node(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            if "TachiMeowmiLibrary" in query:
                return {
                    "categories": _complete_collection([]),
                    "mangas": {
                        "totalCount": 500,
                        "pageInfo": {"hasNextPage": False, "endCursor": None},
                        "nodes": bad_nodes,
                    },
                }
            return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}, "extensions": {"nodes": []}}

        lib_null = SuwayomiClient(graphql_caller=gql_null_node).fetch_library()
        self.assertFalse(lib_null.mangas_complete)
        self.assertEqual(build_local_envelope(lib_null, snapshot=snapshot, now_ms=10000).deletedManga, [])

        # 5) Schema fallback when server rejects totalCount/pageInfo -> marks incomplete cleanly
        def gql_legacy_schema(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            if "pageInfo" in query:
                raise SuwayomiError("Suwayomi GraphQL error: Cannot query field 'pageInfo' on type 'MangaNodeList'.")
            if "TachiMeowmiLibraryLegacy" in query:
                return {"categories": {"nodes": []}, "mangas": {"nodes": all_500[:10]}}
            return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}, "extensions": {"nodes": []}}

        lib_legacy = SuwayomiClient(graphql_caller=gql_legacy_schema).fetch_library()
        self.assertFalse(lib_legacy.mangas_complete)
        self.assertFalse(lib_legacy.categories_complete)
        self.assertEqual(len(lib_legacy.incomplete_chapter_manga_keys), 10)

        # 6) Successful multi-page pagination (mangas + nested chapters) -> complete=True
        def gql_paginated(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            if "TachiMeowmiLibrary" in query:
                m0 = self._make_manga_node(0)
                m0["chapters"] = {
                    "totalCount": 2,
                    "pageInfo": {"hasNextPage": True, "endCursor": "ch-cur-1"},
                    "nodes": [{"id": 1, "url": "/c/1", "name": "Ch 1"}],
                }
                return {
                    "categories": _complete_collection([{"id": 1, "name": "Reading", "order": 1, "default": False}]),
                    "mangas": {
                        "totalCount": 2,
                        "pageInfo": {"hasNextPage": True, "endCursor": "m-cur-1"},
                        "nodes": [m0],
                    },
                }
            if "TachiMeowmiMangasPage" in query:
                self.assertEqual((variables or {}).get("after"), "m-cur-1")
                return {
                    "mangas": {
                        "totalCount": 2,
                        "pageInfo": {"hasNextPage": False, "endCursor": None},
                        "nodes": [self._make_manga_node(1)],
                    }
                }
            if "TachiMeowmiChaptersPage" in query:
                self.assertEqual((variables or {}).get("after"), "ch-cur-1")
                return {
                    "chapters": {
                        "totalCount": 2,
                        "pageInfo": {"hasNextPage": False, "endCursor": None},
                        "nodes": [{"id": 2, "url": "/c/2", "name": "Ch 2"}],
                    }
                }
            return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}, "extensions": {"nodes": []}}

        lib_paged = SuwayomiClient(graphql_caller=gql_paginated).fetch_library()
        self.assertTrue(lib_paged.mangas_complete)
        self.assertTrue(lib_paged.categories_complete)
        self.assertEqual(lib_paged.incomplete_chapter_manga_keys, set())
        self.assertEqual(len(lib_paged.mangas), 2)
        self.assertEqual([c.url for c in lib_paged.mangas[0].chapters], ["/c/1", "/c/2"])

    def test_find_existing_mangas_tristate_and_real_single_removal(self) -> None:
        responses: dict[str, object] = {
            "/absent": {"mangas": {"nodes": [{"id": 1, "sourceId": "10", "url": "/absent", "title": "A"}]}},
            "/null": {"mangas": {"nodes": [{"id": 2, "sourceId": "10", "url": "/null", "title": "N", "inLibrary": None}]}},
            "/nonbool": {"mangas": {"nodes": [{"id": 3, "sourceId": "10", "url": "/nonbool", "title": "NB", "inLibrary": 0}]}},
            "/true": {"mangas": {"nodes": [{"id": 4, "sourceId": "10", "url": "/true", "title": "T", "inLibrary": True}]}},
            "/conflict": {
                "mangas": {
                    "nodes": [
                        {"id": 5, "sourceId": "10", "url": "/conflict", "title": "C1", "inLibrary": False},
                        {"id": 6, "sourceId": "10", "url": "/conflict", "title": "C2", "inLibrary": True},
                    ]
                }
            },
            "/empty": {"mangas": {"nodes": []}},
            "/false": {"mangas": {"nodes": [{"id": 7, "sourceId": "10", "url": "/false", "title": "F", "inLibrary": False}]}},
        }

        def caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            url = str((variables or {}).get("url") or "")
            if url == "/error":
                raise SuwayomiError("boom")
            return responses[url]  # type: ignore[return-value]

        client = SuwayomiClient(graphql_caller=caller)
        keys = [
            (10, "/absent"),
            (10, "/null"),
            (10, "/nonbool"),
            (10, "/true"),
            (10, "/conflict"),
            (10, "/error"),
            (10, "/empty"),
            (10, "/false"),
        ]
        res = client.find_existing_mangas(keys)
        self.assertEqual(res[(10, "/absent")].status, MangaPresenceStatus.UNKNOWN)
        self.assertEqual(res[(10, "/null")].status, MangaPresenceStatus.UNKNOWN)
        self.assertEqual(res[(10, "/nonbool")].status, MangaPresenceStatus.UNKNOWN)
        self.assertEqual(res[(10, "/true")].status, MangaPresenceStatus.IN_LIBRARY_TRUE)
        self.assertEqual(res[(10, "/conflict")].status, MangaPresenceStatus.UNKNOWN)
        self.assertEqual(res[(10, "/error")].status, MangaPresenceStatus.UNKNOWN)
        self.assertEqual(res[(10, "/empty")].status, MangaPresenceStatus.NOT_FOUND)
        self.assertEqual(res[(10, "/false")].status, MangaPresenceStatus.EXPLICIT_FALSE)

        # End-to-end: 10 titles in snapshot -> 2 missing from complete scan:
        # /m/0008 has UNKNOWN -> kept untouched (zero removal tombstone AND zero re-import!)
        # /m/0009 has EXPLICIT_FALSE -> exactly 1 removal tombstone!
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            snap = self._make_snapshot(10, ts=5000)
            (state_dir / "sync_snapshot.json").write_text(json.dumps(snap), encoding="utf-8")

            remote_env = SyncEnvelopeV1(
                lastWriterPlatform="android",
                manga=[SyncMangaV1(source=10, url=f"/m/{i:04d}", title=f"Manga {i:04d}", updatedAt=5000) for i in range(10)],
            )
            drive_transport, drive_store, _ = _make_fake_appdata_transport(
                {"rem-1": (device_sync_filename("11111111-1111-4111-8111-111111111111"), encode_gzip_json(remote_env), '"e1"', "2026-01-01T00:00:00Z")}
            )
            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, transport=drive_transport, clock=lambda: 1000.0)
            drive.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000, "email": "user@example.com"})

            import_calls: list[bytes] = []
            present_8 = [self._make_manga_node(i) for i in range(8)]

            def e2e_gql(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    return {"categories": _complete_collection([]), "mangas": _complete_collection(present_8)}
                if "FindManga" in query:
                    u = str((variables or {}).get("url") or "")
                    if u == "/m/0008":
                        return {"mangas": {"nodes": [{"id": 1008, "sourceId": "10", "url": "/m/0008", "title": "M8", "inLibrary": None}]}}
                    if u == "/m/0009":
                        return {"mangas": {"nodes": [{"id": 1009, "sourceId": "10", "url": "/m/0009", "title": "M9", "inLibrary": False}]}}
                    return {"mangas": {"nodes": []}}
                return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}, "extensions": {"nodes": []}}

            suwayomi = SuwayomiClient(
                graphql_caller=e2e_gql,
                multipart_caller=lambda u, h, b, t: (import_calls.append(b) or (200, b"{}")),
            )
            res_sync = bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=10000)
            self.assertFalse(res_sync["paused"])
            self.assertEqual(import_calls, [])  # /m/0008 (UNKNOWN) was NOT re-imported!

            pc_file = next(r for r in drive_store.values() if r["id"] != "rem-1")
            written_env = decode_gzip_json(pc_file["bytes"])  # type: ignore[arg-type]
            self.assertEqual([(tb.source, tb.url) for tb in written_env.deletedManga], [(10, "/m/0009")])
            self.assertIn("/m/0008", {m.url for m in written_env.manga})

    def test_collapse_brake_500_to_0_500_to_1_wrong_library_vault_samples_and_token_binding(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            # 500 titles in snapshot where indices 0..4 are Vault titles.
            snap = self._make_snapshot(500, ts=5000, vault_indices={0, 1, 2, 3, 4})
            (state_dir / "sync_snapshot.json").write_text(json.dumps(snap), encoding="utf-8")
            (state_dir / bridge.VAULT_HIDDEN_CATEGORIES_FILENAME).write_text(
                json.dumps(
                    {
                        "hiddenCategoryNames": ["SecretVault"],
                        "hiddenMangaKeys": [f"10|/m/{i:04d}" for i in range(5)],
                    }
                ),
                encoding="utf-8",
            )

            drive_transport, drive_store, drive_log = _make_fake_appdata_transport(
                {"rem-1": (SYNC_FILENAME, encode_gzip_json(SyncEnvelopeV1()), '"e1"', "2026-01-01T00:00:00Z")}
            )
            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, transport=drive_transport, clock=lambda: 1000.0)
            drive.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000, "email": "Reader@Example.com"})

            current_nodes: list[dict[str, object]] = []

            def gql_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    return {"categories": _complete_collection([]), "mangas": _complete_collection(current_nodes)}
                return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}, "extensions": {"nodes": []}}

            suwayomi = SuwayomiClient(graphql_caller=gql_caller)

            # 1) 500 -> 0 zero-out pauses with pending_removal_review.json & ZERO Vault titles in samples!
            r_zero1 = bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=10000)
            self.assertTrue(r_zero1["paused"])
            self.assertEqual(r_zero1["pauseReason"], "zero_out")
            self.assertEqual(drive_log, [])  # Zero Drive writes while paused!

            review_path = state_dir / bridge.PENDING_REMOVAL_REVIEW_FILENAME
            self.assertTrue(review_path.is_file())
            review1 = json.loads(review_path.read_text(encoding="utf-8"))
            self.assertEqual(review1["accountEmail"], "reader@example.com")
            self.assertEqual(review1["snapshotTimestamp"], 5000)
            self.assertEqual(review1["currentCount"], 0)
            self.assertEqual(len(review1["sampleNonVaultTitles"]), 5)
            for title in review1["sampleNonVaultTitles"]:
                self.assertNotIn("Vault", title)
                self.assertTrue(title.startswith("Public Title"))

            # 2) Second empty scan is NEVER treated as consent!
            r_zero2 = bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=11000)
            self.assertTrue(r_zero2["paused"])
            self.assertEqual(r_zero2["pauseReason"], "zero_out")
            self.assertEqual(drive_log, [])

            # 3) 500 -> 1 triggers large_drop AND changes candidate set, invalidating the old token!
            current_nodes = [self._make_manga_node(5)]
            r_mismatch = bridge.run_sync_once(
                drive,
                suwayomi,
                state_dir=state_dir,
                now_ms=12000,
                confirm_removal_token=review1["token"],
            )
            self.assertTrue(r_mismatch["paused"])
            self.assertEqual(r_mismatch["pauseReason"], "large_drop")
            self.assertEqual(drive_log, [])
            review2 = json.loads(review_path.read_text(encoding="utf-8"))
            self.assertNotEqual(review2["token"], review1["token"])

            # 4) Wrong library (5 completely different titles -> 0 overlap) pauses with wrong_library!
            current_nodes = [self._make_manga_node(900 + i) for i in range(5)]
            r_wrong = bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=13000)
            self.assertTrue(r_wrong["paused"])
            self.assertEqual(r_wrong["pauseReason"], "wrong_library")
            self.assertEqual(drive_log, [])

            # 5) Explicit confirm with matching token executes pending removals and clears review file!
            current_nodes = [self._make_manga_node(5)]
            r_refresh = bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=14000)
            valid_token = r_refresh["pendingRemovalReview"]["token"]
            r_confirmed = bridge.run_sync_once(
                drive,
                suwayomi,
                state_dir=state_dir,
                now_ms=15000,
                confirm_removal_token=valid_token,
            )
            self.assertFalse(r_confirmed["paused"])
            self.assertFalse(review_path.exists())
            pc_file = next(r for r in drive_store.values() if r["id"] != "rem-1")
            written_env = decode_gzip_json(pc_file["bytes"])  # type: ignore[arg-type]
            # 494 non-vault missing titles removed (500 - 5 withheld vault - 1 remaining present).
            self.assertEqual(len(written_env.deletedManga), 494)

    def test_incomplete_scan2_preserves_prior_trusted_snapshot_and_skips_backup(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            prior_snap = self._make_snapshot(2, ts=5000)
            (state_dir / "sync_snapshot.json").write_text(json.dumps(prior_snap), encoding="utf-8")

            drive_transport, _, drive_log = _make_fake_appdata_transport(
                {"rem-1": (SYNC_FILENAME, encode_gzip_json(SyncEnvelopeV1()), '"e1"', "2026-01-01T00:00:00Z")}
            )
            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, transport=drive_transport, clock=lambda: 1000.0)
            drive.save_tokens(
                {
                    "access_token": "tok",
                    "refresh_token": "ref",
                    "expires_at": 9000,
                    "scope": f"{DRIVE_APPDATA_SCOPE} {DRIVE_FILE_SCOPE}",
                }
            )

            lib_calls = [0]
            two_nodes = [self._make_manga_node(0), self._make_manga_node(1)]

            def gql_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    lib_calls[0] += 1
                    # Scan 1 and mid-sync fetch are complete; Scan 2 (3rd call) is incomplete (1/2)!
                    if lib_calls[0] <= 2:
                        return {
                            "categories": _complete_collection([{"id": 1, "name": "Reading", "order": 1, "default": False}]),
                            "mangas": _complete_collection(two_nodes),
                        }
                    return {
                        "categories": {"totalCount": 1, "pageInfo": {"hasNextPage": True, "endCursor": None}, "nodes": []},
                        "mangas": {"totalCount": 2, "pageInfo": {"hasNextPage": False, "endCursor": None}, "nodes": [two_nodes[0]]},
                    }
                return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}, "extensions": {"nodes": []}}

            suwayomi = SuwayomiClient(graphql_caller=gql_caller)
            bridge.run_sync_once(
                drive,
                suwayomi,
                state_dir=state_dir,
                now_ms=10000,
                config={"backupDownloadedChapters": True},
            )
            saved_snap = json.loads((state_dir / "sync_snapshot.json").read_text(encoding="utf-8"))
            self.assertEqual(saved_snap["manga"], prior_snap["manga"])
            self.assertEqual(saved_snap["categories"], prior_snap["categories"])
            self.assertFalse(any("spaces=drive" in u for _, u in drive_log))


class TestPhase1CVaultBoundary(unittest.TestCase):
    def test_vault_and_mixed_manga_withheld_by_default_and_synced_when_enabled(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            remote_env = SyncEnvelopeV1(
                lastWriterPlatform="android",
                categories=[
                    SyncCategoryV1(name="Reading", order=1, isHiddenVault=False, updatedAt=5000),
                    SyncCategoryV1(name="PrivateShelf", order=2, isHiddenVault=True, updatedAt=5000),
                ],
                manga=[
                    SyncMangaV1(source=1, url="/public", title="Public", categories=["Reading"], updatedAt=5000),
                    SyncMangaV1(source=1, url="/vault-only", title="Vault Only", categories=["PrivateShelf"], updatedAt=5000),
                    SyncMangaV1(
                        source=1,
                        url="/mixed",
                        title="Mixed Privacy",
                        categories=["Reading", "PrivateShelf"],
                        updatedAt=5000,
                    ),
                    SyncMangaV1(
                        source=1,
                        url="/prior-vault",
                        title="Prior Local Vault",
                        categories=["PrivateShelf"],
                        updatedAt=5000,
                    ),
                ],
            )
            drive_transport, drive_store, _ = _make_fake_appdata_transport(
                {"rem-1": (SYNC_FILENAME, encode_gzip_json(remote_env), '"e1"', "2026-01-01T00:00:00Z")}
            )
            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, transport=drive_transport, clock=lambda: 1000.0)
            drive.save_tokens(
                {
                    "access_token": "tok",
                    "refresh_token": "ref",
                    "expires_at": 9000,
                    "scope": f"{DRIVE_APPDATA_SCOPE} {DRIVE_FILE_SCOPE}",
                }
            )

            # Suppose /prior-vault was previously imported locally before Vault Option B was off.
            prior_local_nodes = [
                {
                    "id": 20,
                    "sourceId": "1",
                    "url": "/prior-vault",
                    "title": "Prior Local Vault",
                    "inLibrary": True,
                    "categories": {"nodes": [{"name": "PrivateShelf"}]},
                    "chapters": _complete_collection(
                        [{"id": 200, "url": "/c/1", "name": "Ch 1", "chapterNumber": 1.0, "isDownloaded": True}]
                    ),
                    "trackRecords": {"nodes": []},
                }
            ]
            created_cats: list[str] = []
            removed_in_lib: list[tuple[int, bool]] = []
            imported_urls: list[str] = []

            def gql_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    return {
                        "categories": _complete_collection(
                            [{"id": 2, "name": "PrivateShelf", "order": 2, "default": False}]
                        ),
                        "mangas": _complete_collection(prior_local_nodes),
                    }
                if "FindManga" in query:
                    return {"mangas": {"nodes": []}}
                if "createCategory" in query:
                    name = str(((variables or {}).get("input") or {}).get("name") or "")  # type: ignore[union-attr]
                    created_cats.append(name)
                    return {"createCategory": {"category": {"id": 99, "name": name}}}
                if "updateManga(" in query:
                    inp = (variables or {}).get("input") or {}
                    removed_in_lib.append((int(inp["id"]), bool(inp["patch"]["inLibrary"])))  # type: ignore[index]
                    return {}
                return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}, "extensions": {"nodes": []}}

            def capture_import(url: str, headers: dict[str, str], body: bytes, timeout: int) -> tuple[int, bytes]:
                marker = b"Content-Type: application/gzip\r\n\r\n"
                start = body.index(marker) + len(marker)
                end = body.rindex(b"\r\n--")
                root = _decode_pb_fields(gzip.decompress(body[start:end]))
                for f, w, v in root:
                    if f == 1 and w == 2:
                        mf = _decode_pb_fields(v)  # type: ignore[arg-type]
                        imported_urls.append(next(x for fn, _, x in mf if fn == 2).decode("utf-8"))  # type: ignore[union-attr]
                return 200, b"{}"

            suwayomi = SuwayomiClient(
                graphql_caller=gql_caller,
                multipart_caller=capture_import,
                binary_get_caller=lambda u, h, t: (_ for _ in ()).throw(AssertionError("Vault chapter must NOT be backed up!")),
            )

            # Default config (windowsVaultEnabled=False):
            bridge.run_sync_once(
                drive,
                suwayomi,
                state_dir=state_dir,
                now_ms=10000,
                config={"backupDownloadedChapters": True},
            )
            # Vault & mixed manga NOT imported; only /public imported.
            self.assertEqual(imported_urls, ["/public"])
            # Vault category NOT created; only Reading created.
            self.assertEqual(created_cats, ["Reading"])
            # Prior local Vault manga NOT purged!
            self.assertEqual(removed_in_lib, [])
            # ZERO deletion tombstones for withheld Vault entities!
            pc_file = next(r for r in drive_store.values() if r["id"] != "rem-1")
            written_env = decode_gzip_json(pc_file["bytes"])  # type: ignore[arg-type]
            self.assertEqual(written_env.deletedManga, [])
            self.assertEqual(written_env.deletedCategories, [])

            # vault_hidden_categories.json written with sorted deduplicated entries.
            vault_json = json.loads((state_dir / bridge.VAULT_HIDDEN_CATEGORIES_FILENAME).read_text(encoding="utf-8"))
            self.assertEqual(vault_json["hiddenCategoryNames"], ["PrivateShelf"])
            self.assertEqual(
                vault_json["hiddenMangaKeys"],
                ["1|/mixed", "1|/prior-vault", "1|/vault-only"],
            )

            # With windowsVaultEnabled=True: Vault & mixed manga ARE planned for import!
            plan_enabled = plan_suwayomi_updates(
                SuwayomiLibraryData(),
                remote_env,
                windows_vault_enabled=True,
            )
            self.assertEqual(sorted(plan_enabled.categories_to_create), ["PrivateShelf", "Reading"])
            self.assertEqual(
                sorted(m.url for m in plan_enabled.missing_manga_to_import),
                ["/mixed", "/prior-vault", "/public", "/vault-only"],
            )


class TestPhase1DPerDeviceAndConvergence(unittest.TestCase):
    def test_distinct_uuid_install_ids_clone_rotation_and_state_dir_lock(self) -> None:
        with tempfile.TemporaryDirectory() as tmp1, tempfile.TemporaryDirectory() as tmp2:
            d1, d2 = Path(tmp1), Path(tmp2)
            # Identical hostnames/machine_id in two fresh state dirs -> distinct UUID v4 installIds!
            id1 = load_or_create_device_identity(d1, machine_id="same-host", now_ms=1000)
            id2 = load_or_create_device_identity(d2, machine_id="same-host", now_ms=1000)
            self.assertNotEqual(id1["installId"], id2["installId"])
            self.assertNotIn("same-host", id1["installId"])
            self.assertTrue(device_sync_filename(id1["installId"]).startswith("tachimeowmi_device_"))

            # Stable reload in same dir keeps identical installId.
            id1_again = load_or_create_device_identity(d1, machine_id="same-host", now_ms=2000)
            self.assertEqual(id1_again["installId"], id1["installId"])
            self.assertFalse(id1_again["rotated"])

            # Cloned state dir (copied device_identity.json to d2) rotates installId automatically!
            (d2 / "device_identity.json").write_text(
                (d1 / "device_identity.json").read_text(encoding="utf-8"), encoding="utf-8"
            )
            rotated = load_or_create_device_identity(d2, machine_id="same-host", now_ms=3000)
            self.assertTrue(rotated["rotated"])
            self.assertNotEqual(rotated["installId"], id1["installId"])

            # Different machine fingerprint on same path also rotates installId!
            rotated_host = load_or_create_device_identity(d1, machine_id="different-host", now_ms=4000)
            self.assertTrue(rotated_host["rotated"])
            self.assertNotEqual(rotated_host["installId"], id1["installId"])

            # Single-writer sync.lock blocks concurrent live writer, and recovers from stale lock.
            with StateDirLock(d1):
                with self.assertRaises(SyncLockError):
                    StateDirLock(d1).acquire()
            # Stale lock (ancient timestamp) is safely recovered.
            (d1 / "sync.lock").write_text(
                json.dumps({"pid": 999999, "host": "other-box", "createdAt": 1.0, "token": "stale"}),
                encoding="utf-8",
            )
            with StateDirLock(d1, stale_after_seconds=60.0, clock=lambda: 1000.0):
                self.assertTrue((d1 / "sync.lock").is_file())
            self.assertFalse((d1 / "sync.lock").exists())

    def test_commutative_associative_idempotent_nway_reduction(self) -> None:
        # Case 1: X hidden @100 vs Y public @99 (plus Z Windows None @200) -> True in ALL 6 permutations & 2nd sync!
        cat_x = SyncEnvelopeV1(
            categories=[SyncCategoryV1(name="Secret", order=6, flags=1, shelfKind="READING", isHiddenVault=True, updatedAt=100)],
            panelBookmarks=[
                SyncPanelBookmarkV1(bookmarkKey="bm-a", source=1, mangaUrl="/m", chapterUrl="/c", createdAt=50),
                SyncPanelBookmarkV1(bookmarkKey="bm-b", source=1, mangaUrl="/m", chapterUrl="/c", createdAt=50),
            ],
            deletedPanelBookmarks=[SyncBookmarkTombstoneV1(bookmarkKey="bm-a", deletedAt=120)],
        )
        cat_y = SyncEnvelopeV1(
            categories=[SyncCategoryV1(name="Secret", order=2, flags=4, shelfKind="CUSTOM", isHiddenVault=False, updatedAt=99)],
            panelBookmarks=[
                SyncPanelBookmarkV1(bookmarkKey="bm-a", source=1, mangaUrl="/m", chapterUrl="/c", createdAt=50),
                SyncPanelBookmarkV1(bookmarkKey="bm-b", source=1, mangaUrl="/m", chapterUrl="/c", createdAt=50),
            ],
            deletedPanelBookmarks=[SyncBookmarkTombstoneV1(bookmarkKey="bm-b", deletedAt=130)],
        )
        cat_z_win = SyncEnvelopeV1(
            categories=[SyncCategoryV1(name="Secret", order=5, flags=0, shelfKind=None, isHiddenVault=None, updatedAt=200)],
        )

        # Pairwise X vs Y in both orders + 2nd idempotent sync
        xy = reduce_envelopes([cat_x, cat_y])
        yx = reduce_envelopes([cat_y, cat_x])
        self.assertTrue(envelopes_content_equal(xy, yx))
        self.assertEqual(xy.categories[0].isHiddenVault, True)
        # Both independent bookmark removals survive in both orders!
        self.assertEqual(xy.panelBookmarks, [])
        self.assertEqual([tb.bookmarkKey for tb in xy.deletedPanelBookmarks], ["bm-a", "bm-b"])
        # 2nd idempotent sync
        xy2 = reduce_envelopes([xy, cat_x, cat_y])
        self.assertTrue(envelopes_content_equal(xy, xy2))

        # 3-way with Windows None @200 across all permutations -> still isHiddenVault=True!
        import itertools

        results_3way = [reduce_envelopes(list(perm)) for perm in itertools.permutations([cat_x, cat_y, cat_z_win])]
        for r in results_3way:
            self.assertEqual(r.categories[0].isHiddenVault, True)
            self.assertTrue(envelopes_content_equal(r, results_3way[0]))

        # Equal-timestamp tie-breakers: category.order 6 vs 2 -> 2; flags 1 vs 4 -> 4; shelfKind "CUSTOM" < "READING"
        eq_a = SyncEnvelopeV1(
            categories=[SyncCategoryV1(name="Shelf", order=6, flags=1, shelfKind="READING", isHiddenVault=True, updatedAt=500)],
            manga=[
                SyncMangaV1(
                    source=1,
                    url="/m",
                    title="Zeta",
                    updatedAt=500,
                    chapters=[
                        SyncChapterV1(url="/c2", sourceOrder=2),
                        SyncChapterV1(url="/c1", sourceOrder=1),
                    ],
                )
            ],
        )
        eq_b = SyncEnvelopeV1(
            categories=[SyncCategoryV1(name="Shelf", order=2, flags=4, shelfKind="CUSTOM", isHiddenVault=False, updatedAt=500)],
            manga=[SyncMangaV1(source=1, url="/m", title="Alpha", updatedAt=500)],
        )
        ab = reduce_envelopes([eq_a, eq_b])
        ba = reduce_envelopes([eq_b, eq_a])
        self.assertTrue(envelopes_content_equal(ab, ba))
        self.assertEqual(ab.categories[0].order, 2)
        self.assertEqual(ab.categories[0].flags, 4)
        self.assertEqual(ab.categories[0].shelfKind, "CUSTOM")
        self.assertEqual(ab.categories[0].isHiddenVault, True)
        self.assertEqual(ab.manga[0].title, "Alpha")
        self.assertEqual([c.url for c in ab.manga[0].chapters], ["/c1", "/c2"])
        self.assertTrue(envelopes_content_equal(ab, reduce_envelopes([ab, eq_a, eq_b])))

        # Kotlin-Python parity checks:
        # 1) Blank/whitespace shelfKind treated as absent (None)
        blank_sk = SyncEnvelopeV1(categories=[SyncCategoryV1(name="S", shelfKind="   ", updatedAt=900)])
        real_sk = SyncEnvelopeV1(categories=[SyncCategoryV1(name="S", shelfKind="READING", updatedAt=100)])
        self.assertEqual(reduce_envelopes([blank_sk, real_sk]).categories[0].shelfKind, "READING")
        self.assertEqual(reduce_envelopes([real_sk, blank_sk]).categories[0].shelfKind, "READING")
        self.assertIsNone(reduce_envelopes([blank_sk]).categories[0].shelfKind)

        # 2) Equal-updatedAt manga categories & excludedScanlators normalized via sorted(set(...))
        m_unsorted_a = SyncEnvelopeV1(
            manga=[SyncMangaV1(source=1, url="/u", categories=["Z", "A", "A"], excludedScanlators=["S2", "S1"], updatedAt=500)]
        )
        m_unsorted_b = SyncEnvelopeV1(
            manga=[SyncMangaV1(source=1, url="/u", categories=["B"], excludedScanlators=["S1", "S3"], updatedAt=500)]
        )
        m_ab = reduce_envelopes([m_unsorted_a, m_unsorted_b])
        m_ba = reduce_envelopes([m_unsorted_b, m_unsorted_a])
        self.assertTrue(envelopes_content_equal(m_ab, m_ba))
        self.assertEqual(m_ab.manga[0].categories, ["A", "Z"])
        self.assertEqual(m_ab.manga[0].excludedScanlators, ["S1", "S2"])

        # 3) Equal-updatedAt extension uses max(versionCode) + symmetric lex min on name/lang/repoUrl
        ext_hi_vc = SyncEnvelopeV1(
            extensions=[SyncExtensionV1(pkgName="ext.x", name="Zeta", lang="ja", repoUrl="https://z.example/", versionCode=20, updatedAt=500)]
        )
        ext_lo_vc = SyncEnvelopeV1(
            extensions=[SyncExtensionV1(pkgName="ext.x", name="Alpha", lang="en", repoUrl="https://a.example", versionCode=10, updatedAt=500)]
        )
        ext_ab = reduce_envelopes([ext_hi_vc, ext_lo_vc])
        ext_ba = reduce_envelopes([ext_lo_vc, ext_hi_vc])
        self.assertTrue(envelopes_content_equal(ext_ab, ext_ba))
        self.assertEqual(ext_ab.extensions[0].versionCode, 20)
        self.assertEqual(ext_ab.extensions[0].name, "Alpha")
        self.assertEqual(ext_ab.extensions[0].lang, "en")
        self.assertEqual(ext_ab.extensions[0].repoUrl, "https://a.example")

        # 4) Chapter dateUpload always takes max(local.dateUpload, remote.dateUpload) even when lastModifiedAt differs
        ch_newer = SyncEnvelopeV1(
            manga=[SyncMangaV1(source=1, url="/c", chapters=[SyncChapterV1(url="/ch1", dateUpload=100, lastModifiedAt=900)])]
        )
        ch_older = SyncEnvelopeV1(
            manga=[SyncMangaV1(source=1, url="/c", chapters=[SyncChapterV1(url="/ch1", dateUpload=500, lastModifiedAt=100)])]
        )
        self.assertEqual(reduce_envelopes([ch_newer, ch_older]).manga[0].chapters[0].dateUpload, 500)
        self.assertEqual(reduce_envelopes([ch_older, ch_newer]).manga[0].chapters[0].dateUpload, 500)

    def test_concurrent_two_devices_converge_and_lost_upload_response_recovers(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            base_m = SyncMangaV1(source=1, url="/base", title="Base", updatedAt=100)
            phone_m = SyncMangaV1(source=2, url="/phone", title="Phone", updatedAt=200)
            phone_env = SyncEnvelopeV1(lastWriterPlatform="android", manga=[base_m, phone_m])
            phone_fname = device_sync_filename("22222222-2222-4222-8222-222222222222")

            base_transport, drive_store, _ = _make_fake_appdata_transport(
                {"phone-file": (phone_fname, encode_gzip_json(phone_env), '"p1"', "2026-01-01T00:00:01Z")}
            )
            fail_first_post = [True]

            def flaky_transport(method: str, url: str, headers: dict[str, str], body: bytes | None, timeout: int) -> HttpResponse:
                resp = base_transport(method, url, headers, body, timeout)
                if method == "POST" and "uploadType=multipart" in url and fail_first_post[0]:
                    # Simulate server actually storing the upload, then network dropping the HTTP response!
                    fail_first_post[0] = False
                    raise DriveError("Simulated lost upload response after commit")
                return resp

            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, transport=flaky_transport, clock=lambda: 1000.0)
            drive.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000, "email": "user@example.com"})

            def gql_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    return {
                        "categories": _complete_collection([]),
                        "mangas": _complete_collection(
                            [
                                {
                                    "id": 1,
                                    "sourceId": "1",
                                    "url": "/base",
                                    "title": "Base",
                                    "inLibrary": True,
                                    "chapters": _complete_collection([]),
                                },
                                {
                                    "id": 3,
                                    "sourceId": "3",
                                    "url": "/pc",
                                    "title": "PC",
                                    "inLibrary": True,
                                    "chapters": _complete_collection([]),
                                },
                            ]
                        ),
                    }
                if "FindManga" in query:
                    return {"mangas": {"nodes": []}}
                return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}, "extensions": {"nodes": []}}

            suwayomi = SuwayomiClient(
                graphql_caller=gql_caller,
                multipart_caller=lambda u, h, b, t: (200, b"{}"),
            )

            # Attempt 1: lost upload response -> raises DriveError, snapshot NOT created/advanced!
            with self.assertRaises(DriveError):
                bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=300)
            self.assertFalse((state_dir / "sync_snapshot.json").exists())

            # Attempt 2: converges to Base + Phone + PC without any If-Match conflict on phone's file!
            res = bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=400)
            self.assertEqual(res["mangaCount"], 3)
            self.assertTrue((state_dir / "sync_snapshot.json").is_file())
            pc_files = [r for r in drive_store.values() if r["id"] != "phone-file"]
            self.assertEqual(len(pc_files), 1)
            merged_env = decode_gzip_json(pc_files[0]["bytes"])  # type: ignore[arg-type]
            self.assertEqual(sorted(m.url for m in merged_env.manga), ["/base", "/pc", "/phone"])
            # Phone's own file was NEVER overwritten by PC.
            self.assertEqual(
                sorted(m.url for m in decode_gzip_json(drive_store["phone-file"]["bytes"]).manga),  # type: ignore[arg-type]
                ["/base", "/phone"],
            )

    def test_duplicate_legacy_files_multipage_enumeration_old_writer_warning_and_corrupt_pause(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp)
            leg1 = SyncEnvelopeV1(manga=[SyncMangaV1(source=1, url="/leg1", title="Leg 1", updatedAt=100)])
            leg2 = SyncEnvelopeV1(manga=[SyncMangaV1(source=2, url="/leg2", title="Leg 2", updatedAt=200)])
            dev_other = SyncEnvelopeV1(manga=[SyncMangaV1(source=3, url="/other", title="Other", updatedAt=300)])

            files_store: dict[str, dict[str, object]] = {
                "leg-1": {"id": "leg-1", "name": SYNC_FILENAME, "bytes": encode_gzip_json(leg1), "etag": '"e1"', "md5Checksum": "md5-1", "modifiedTime": "2026-01-01T00:00:01Z"},
                "leg-2": {"id": "leg-2", "name": SYNC_FILENAME, "bytes": encode_gzip_json(leg2), "etag": '"e2"', "md5Checksum": "md5-2", "modifiedTime": "2026-01-01T00:00:02Z"},
                "dev-other": {"id": "dev-other", "name": device_sync_filename("33333333-3333-4333-8333-333333333333"), "bytes": encode_gzip_json(dev_other), "etag": '"e3"', "md5Checksum": "md5-3", "modifiedTime": "2026-01-01T00:00:03Z"},
            }
            created_counter = [0]

            def paged_transport(method: str, url: str, headers: dict[str, str], body: bytes | None, timeout: int) -> HttpResponse:
                if method == "GET" and "spaces=appDataFolder" in url:
                    all_list = [
                        {k: v for k, v in rec.items() if k in {"id", "name", "modifiedTime", "md5Checksum"}}
                        for rec in files_store.values()
                    ]
                    if "pageToken=page2" in url:
                        return HttpResponse(200, {}, json.dumps({"files": all_list[2:]}).encode("utf-8"))
                    return HttpResponse(
                        200,
                        {},
                        json.dumps({"nextPageToken": "page2", "files": all_list[:2]}).encode("utf-8"),
                    )
                if method == "GET" and "alt=media" in url:
                    fid = url.split("/files/", 1)[1].split("?", 1)[0]
                    rec = files_store[fid]
                    return HttpResponse(200, {"ETag": str(rec["etag"])}, rec["bytes"])  # type: ignore[arg-type]
                if method == "POST" and "uploadType=multipart" in url:
                    first_end = (body or b"").index(b"\r\n")
                    boundary = (body or b"")[:first_end]
                    parts = (body or b"").split(boundary)[1:-1]
                    meta = json.loads(parts[0].split(b"\r\n\r\n", 1)[1].rstrip(b"\r\n").decode("utf-8"))
                    payload = parts[1].split(b"\r\n\r\n", 1)[1].rstrip(b"\r\n")
                    created_counter[0] += 1
                    fid = f"pc-dev-{created_counter[0]}"
                    files_store[fid] = {
                        "id": fid,
                        "name": meta["name"],
                        "bytes": payload,
                        "etag": '"pc-e1"',
                        "md5Checksum": "md5-pc-1",
                        "modifiedTime": "2026-01-01T00:00:10Z",
                    }
                    return HttpResponse(200, {"ETag": '"pc-e1"'}, json.dumps({"id": fid, "name": meta["name"]}).encode("utf-8"))
                if method == "PATCH" and "uploadType=media" in url:
                    fid = url.split("/files/", 1)[1].split("?", 1)[0]
                    self.assertNotIn(fid, {"leg-1", "leg-2"}, "Legacy files MUST NEVER be overwritten!")
                    files_store[fid]["bytes"] = body or b""
                    files_store[fid]["etag"] = '"pc-e2"'
                    return HttpResponse(200, {"ETag": '"pc-e2"'}, json.dumps({"id": fid}).encode("utf-8"))
                raise AssertionError(f"Unexpected {method} {url}")

            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, transport=paged_transport, clock=lambda: 1000.0)
            drive.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000, "email": "user@example.com"})

            def gql_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    return {"categories": _complete_collection([]), "mangas": _complete_collection([])}
                if "FindManga" in query:
                    return {"mangas": {"nodes": []}}
                return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}, "extensions": {"nodes": []}}

            suwayomi = SuwayomiClient(
                graphql_caller=gql_caller,
                multipart_caller=lambda u, h, b, t: (200, b"{}"),
            )

            # Sync 1: enumerates both pages & both duplicate legacy files + other device file.
            r1 = bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=1000)
            self.assertEqual(r1["summary"]["remoteFilesMerged"], 3)
            self.assertIsNone(r1["summary"]["oldWriterWarning"])
            pc_env1 = decode_gzip_json(files_store["pc-dev-1"]["bytes"])  # type: ignore[arg-type]
            self.assertEqual(sorted(m.url for m in pc_env1.manga), ["/leg1", "/leg2", "/other"])

            # Now an older app writes a new manga into legacy leg-1!
            leg1_updated = SyncEnvelopeV1(
                manga=[
                    SyncMangaV1(source=1, url="/leg1", title="Leg 1", updatedAt=100),
                    SyncMangaV1(source=4, url="/from-old-app", title="Old App Add", updatedAt=2000),
                ]
            )
            files_store["leg-1"]["bytes"] = encode_gzip_json(leg1_updated)
            files_store["leg-1"]["md5Checksum"] = "md5-1-changed"
            files_store["leg-1"]["modifiedTime"] = "2026-01-01T00:05:00Z"

            # Sync 2: merges /from-old-app (zero lost data!) AND records oldWriterWarning!
            r2 = bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=3000)
            self.assertIsNotNone(r2["summary"]["oldWriterWarning"])
            self.assertIn("legacy", r2["summary"]["oldWriterWarning"].lower())
            pc_env2 = decode_gzip_json(files_store["pc-dev-1"]["bytes"])  # type: ignore[arg-type]
            self.assertEqual(sorted(m.url for m in pc_env2.manga), ["/from-old-app", "/leg1", "/leg2", "/other"])

            # Corrupt remote file pauses cleanly & preserves all originals untouched.
            snapshot_before = (state_dir / "sync_snapshot.json").read_text(encoding="utf-8")
            pc_bytes_before = files_store["pc-dev-1"]["bytes"]
            files_store["bad-gz"] = {
                "id": "bad-gz",
                "name": device_sync_filename("44444444-4444-4444-8444-444444444444"),
                "bytes": b"\x1f\x8bnot-valid-gzip",
                "etag": '"bad"',
                "md5Checksum": "md5-bad",
                "modifiedTime": "2026-01-01T00:06:00Z",
            }
            with self.assertRaises(IncompatibleRemoteSyncError):
                bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=4000)
            self.assertEqual((state_dir / "sync_snapshot.json").read_text(encoding="utf-8"), snapshot_before)
            self.assertEqual(files_store["pc-dev-1"]["bytes"], pc_bytes_before)

            # schemaVersion=2 remote file also pauses cleanly & preserves all originals untouched.
            files_store["bad-gz"]["bytes"] = gzip.compress(json.dumps({"schemaVersion": 2}).encode("utf-8"))
            with self.assertRaises(IncompatibleRemoteSyncError):
                bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=5000)
            self.assertEqual((state_dir / "sync_snapshot.json").read_text(encoding="utf-8"), snapshot_before)
            self.assertEqual(files_store["pc-dev-1"]["bytes"], pc_bytes_before)


_JPEG_BYTES = b"\xff\xd8\xff\xe0" + b"jpeg-cover-bytes"
_PNG_BYTES = b"\x89PNG\r\n\x1a\n" + b"png-cover-bytes"
_WEBP_BYTES = b"RIFF\x10\x00\x00\x00WEBPVP8 " + b"webp-cover-bytes"


class _FakeCoverDrive:
    """Stands in for GoogleDriveClient: ``blobs`` maps Drive file name -> bytes (or a DriveError)."""

    def __init__(self, blobs: dict[str, object], *, list_error: DriveError | None = None, sizes: dict[str, int] | None = None) -> None:
        self.blobs = blobs
        self.list_error = list_error
        self.sizes = sizes or {}
        self.list_calls: list[str] = []
        self.downloads: list[str] = []

    def list_app_data_files_by_prefix(self, name_prefix: str) -> dict[str, dict[str, object]]:
        self.list_calls.append(name_prefix)
        if self.list_error is not None:
            raise self.list_error
        listed: dict[str, dict[str, object]] = {}
        for name, payload in self.blobs.items():
            size = self.sizes.get(name, len(payload) if isinstance(payload, bytes) else 10)
            listed[name] = {"id": f"id::{name}", "name": name, "size": str(size)}
        return listed

    def download_app_data_file_bytes(self, file_id: str) -> bytes:
        name = file_id.split("::", 1)[1]
        self.downloads.append(name)
        payload = self.blobs[name]
        if isinstance(payload, DriveError):
            raise payload
        assert isinstance(payload, bytes)
        return payload


def _cover_library(*mangas: SuwayomiManga) -> SuwayomiLibraryData:
    return SuwayomiLibraryData(mangas=list(mangas))


class TestCoverSyncFromDrive(unittest.TestCase):
    def test_cover_blob_filename_matches_android_vectors(self) -> None:
        # Same vectors as MeowmiCoverSyncTest.kt; both sides must produce identical names.
        self.assertEqual(
            bridge.cover_blob_filename(6750082404202711318, "/g/123456/"),
            "meowmi_cover_v1_3e03ff5626a6b66bbb61da4d3b75ad3814d6897071208b6238bce791f3fd87bb.bin",
        )
        self.assertEqual(
            bridge.cover_blob_filename(1, "/manga/\u65e5\u672c\u8a9e"),
            "meowmi_cover_v1_076c91d22d43fe510e0d9678ec5b89d55074dcd3dac0789589a1c80204bb735f.bin",
        )

    def test_sniff_image_extension_recognises_images_and_rejects_error_pages(self) -> None:
        self.assertEqual(bridge.sniff_image_extension(_JPEG_BYTES), "jpg")
        self.assertEqual(bridge.sniff_image_extension(_PNG_BYTES), "png")
        self.assertEqual(bridge.sniff_image_extension(b"GIF89a\x01\x00"), "gif")
        self.assertEqual(bridge.sniff_image_extension(_WEBP_BYTES), "webp")
        self.assertEqual(bridge.sniff_image_extension(b"\x00\x00\x00\x1cftypavif\x00\x00\x00\x00avifmif1"), "avif")
        self.assertEqual(bridge.sniff_image_extension(b"\x00\x00\x00\x1cftypmif1\x00\x00\x00\x00mif1avif"), "avif")
        self.assertEqual(bridge.sniff_image_extension(b"\x00\x00\x00\x18ftypheic\x00\x00\x00\x00mif1heic"), "heif")
        self.assertEqual(bridge.sniff_image_extension(b"\xff\x0a\x00\x00"), "jxl")
        self.assertIsNone(bridge.sniff_image_extension(b"<!DOCTYPE html><html>Just a moment...</html>"))
        self.assertIsNone(bridge.sniff_image_extension(b"RIFF\x10\x00\x00\x00WAVEfmt "))
        self.assertIsNone(bridge.sniff_image_extension(b""))

    def test_resolve_thumbnails_dir_uses_override_and_needs_an_existing_data_folder(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            data_dir = Path(tmp) / "data"
            data_dir.mkdir()
            self.assertEqual(
                bridge.resolve_thumbnails_dir({"suwayomiDataDir": str(data_dir)}),
                data_dir / "downloads" / "thumbnails",
            )
            self.assertIsNone(bridge.resolve_thumbnails_dir({"suwayomiDataDir": str(Path(tmp) / "missing")}))

    def test_fills_only_missing_library_covers_and_leaves_everything_else_alone(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            thumbs = Path(tmp) / "downloads" / "thumbnails"
            thumbs.mkdir(parents=True)
            (thumbs / "1.jpg").write_bytes(b"existing-cover")
            (thumbs / "12.png").write_bytes(b"other-title")

            library = _cover_library(
                SuwayomiManga(id=1, source_id=10, url="/m/1"),
                SuwayomiManga(id=2, source_id=10, url="/m/2"),
                SuwayomiManga(id=3, source_id=10, url="/m/3"),
                SuwayomiManga(id=4, source_id=10, url="/m/4"),
                SuwayomiManga(id=5, source_id=10, url="/m/5", in_library=False),
            )
            drive = _FakeCoverDrive(
                {
                    bridge.cover_blob_filename(10, "/m/1"): _PNG_BYTES,
                    bridge.cover_blob_filename(10, "/m/2"): _PNG_BYTES,
                    bridge.cover_blob_filename(10, "/m/4"): b"<html>blocked</html>",
                    bridge.cover_blob_filename(10, "/m/5"): _JPEG_BYTES,
                }
            )

            result = bridge.sync_missing_covers_from_drive(drive, library, thumbs)  # type: ignore[arg-type]

            self.assertEqual(result["missing"], 3)
            self.assertEqual(result["downloaded"], 1)
            self.assertEqual(result["notOnDrive"], 1)
            self.assertEqual(result["skipped"], 1)
            self.assertEqual(result["warnings"], [])
            self.assertEqual((thumbs / "2.png").read_bytes(), _PNG_BYTES)
            self.assertEqual((thumbs / "1.jpg").read_bytes(), b"existing-cover")
            self.assertEqual(sorted(p.name for p in thumbs.iterdir()), ["1.jpg", "12.png", "2.png"])
            # Title 1 already has a cover and title 5 is not in the library: neither is downloaded.
            self.assertEqual(
                sorted(drive.downloads),
                sorted([bridge.cover_blob_filename(10, "/m/2"), bridge.cover_blob_filename(10, "/m/4")]),
            )

            # A second run has nothing new to copy for title 2.
            drive.downloads.clear()
            again = bridge.sync_missing_covers_from_drive(drive, library, thumbs)  # type: ignore[arg-type]
            self.assertEqual(again["downloaded"], 0)
            self.assertNotIn(bridge.cover_blob_filename(10, "/m/2"), drive.downloads)

    def test_does_not_contact_drive_when_no_cover_is_missing(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            thumbs = Path(tmp)
            (thumbs / "1.webp").write_bytes(_WEBP_BYTES)
            drive = _FakeCoverDrive({}, list_error=DriveError("must not be called"))

            result = bridge.sync_missing_covers_from_drive(
                drive,  # type: ignore[arg-type]
                _cover_library(SuwayomiManga(id=1, source_id=10, url="/m/1")),
                thumbs,
            )

            self.assertEqual(result["missing"], 0)
            self.assertEqual(drive.list_calls, [])
            self.assertEqual(result["warnings"], [])

    def test_write_cover_file_never_replaces_an_existing_cover_and_cleans_up(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            thumbs = Path(tmp)
            # Suwayomi counts any "<id>.<anything>" file as the cover, including its own ".tmp" files.
            (thumbs / "7.tmp").write_bytes(b"suwayomi-is-downloading")

            self.assertFalse(bridge._write_cover_file(thumbs, 7, "png", _PNG_BYTES))
            self.assertEqual(sorted(p.name for p in thumbs.iterdir()), ["7.tmp"])

            self.assertTrue(bridge._write_cover_file(thumbs, 70, "png", _PNG_BYTES))
            self.assertEqual(sorted(p.name for p in thumbs.iterdir()), ["7.tmp", "70.png"])

    def test_limits_downloads_and_skips_oversized_covers_without_downloading(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            thumbs = Path(tmp)
            big_name = bridge.cover_blob_filename(10, "/m/3")
            library = _cover_library(
                SuwayomiManga(id=1, source_id=10, url="/m/1"),
                SuwayomiManga(id=2, source_id=10, url="/m/2"),
                SuwayomiManga(id=3, source_id=10, url="/m/3"),
            )
            drive = _FakeCoverDrive(
                {
                    bridge.cover_blob_filename(10, "/m/1"): _JPEG_BYTES,
                    bridge.cover_blob_filename(10, "/m/2"): _JPEG_BYTES,
                    big_name: _JPEG_BYTES,
                },
                sizes={big_name: bridge.MAX_COVER_BLOB_BYTES + 1},
            )

            result = bridge.sync_missing_covers_from_drive(drive, library, thumbs, max_downloads=1)  # type: ignore[arg-type]

            self.assertEqual(result["downloaded"], 1)
            self.assertEqual(result["deferred"], 2)
            self.assertEqual(sorted(p.name for p in thumbs.iterdir()), ["1.jpg"])
            self.assertNotIn(big_name, drive.downloads)

            # With room to spare, the oversized cover is skipped rather than deferred.
            result_all = bridge.sync_missing_covers_from_drive(drive, library, thumbs)  # type: ignore[arg-type]
            self.assertEqual(result_all["downloaded"], 1)
            self.assertEqual(result_all["skipped"], 1)
            self.assertNotIn(big_name, drive.downloads)

    def test_time_budget_defers_remaining_covers(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            thumbs = Path(tmp)
            library = _cover_library(
                SuwayomiManga(id=1, source_id=10, url="/m/1"),
                SuwayomiManga(id=2, source_id=10, url="/m/2"),
            )
            drive = _FakeCoverDrive(
                {
                    bridge.cover_blob_filename(10, "/m/1"): _JPEG_BYTES,
                    bridge.cover_blob_filename(10, "/m/2"): _JPEG_BYTES,
                }
            )
            ticks = iter([0.0, 1.0, 50.0, 60.0])

            result = bridge.sync_missing_covers_from_drive(
                drive,  # type: ignore[arg-type]
                library,
                thumbs,
                time_budget_seconds=20.0,
                clock=lambda: next(ticks),
            )

            self.assertEqual(result["downloaded"], 1)
            self.assertEqual(result["deferred"], 1)

    def test_drive_problems_become_warnings_and_never_raise(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            thumbs = Path(tmp)
            library = _cover_library(
                SuwayomiManga(id=1, source_id=10, url="/m/1"),
                SuwayomiManga(id=2, source_id=10, url="/m/2"),
            )

            listing_down = _FakeCoverDrive({}, list_error=DriveError("Drive is down"))
            listed = bridge.sync_missing_covers_from_drive(listing_down, library, thumbs)  # type: ignore[arg-type]
            self.assertEqual(listed["downloaded"], 0)
            self.assertEqual(listed["warnings"], ["Cover sync skipped: Drive is down"])

            one_bad = _FakeCoverDrive(
                {
                    bridge.cover_blob_filename(10, "/m/1"): DriveError("boom"),
                    bridge.cover_blob_filename(10, "/m/2"): _JPEG_BYTES,
                }
            )
            mixed = bridge.sync_missing_covers_from_drive(one_bad, library, thumbs)  # type: ignore[arg-type]
            self.assertEqual(mixed["downloaded"], 1)
            self.assertEqual(len(mixed["warnings"]), 1)
            self.assertIn("boom", mixed["warnings"][0])
            self.assertEqual(sorted(p.name for p in thumbs.iterdir()), ["2.jpg"])

    def test_list_app_data_files_by_prefix_pages_filters_and_keeps_newest(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            pages = {
                "": {
                    "nextPageToken": "p2",
                    "files": [
                        {"id": "new", "name": "meowmi_cover_v1_aa.bin", "size": "10"},
                        {"id": "sync", "name": "tachimeowmi_device_x.json.gz", "size": "5"},
                        {"id": "", "name": "meowmi_cover_v1_noid.bin", "size": "5"},
                    ],
                },
                "p2": {
                    "files": [
                        {"id": "old", "name": "meowmi_cover_v1_aa.bin", "size": "99"},
                        {"id": "b", "name": "meowmi_cover_v1_bb.bin", "size": "20"},
                    ],
                },
            }
            urls: list[str] = []

            def transport(method: str, url: str, headers: dict[str, str], body: bytes | None, timeout: int) -> HttpResponse:
                urls.append(url)
                self.assertEqual(method, "GET")
                self.assertIn("spaces=appDataFolder", url)
                token = "p2" if "pageToken=p2" in url else ""
                return HttpResponse(200, {}, json.dumps(pages[token]).encode("utf-8"))

            client = GoogleDriveClient(client_id="cid", state_dir=Path(tmp), transport=transport, clock=lambda: 1000.0)
            client.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000, "scope": DRIVE_APPDATA_SCOPE})

            found = client.list_app_data_files_by_prefix("meowmi_cover_v1_")

            self.assertEqual(sorted(found), ["meowmi_cover_v1_aa.bin", "meowmi_cover_v1_bb.bin"])
            self.assertEqual(found["meowmi_cover_v1_aa.bin"]["id"], "new")
            self.assertEqual(len(urls), 2)
            self.assertIn("name+contains+%27meowmi_cover_v1_%27", urls[0])

    def test_run_sync_once_copies_covers_only_when_given_a_thumbnails_folder(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = Path(tmp) / "state"
            state_dir.mkdir()
            thumbs = Path(tmp) / "data" / "downloads" / "thumbnails"
            drive_transport, _, drive_log = _make_fake_appdata_transport(
                {
                    "sync-1": (
                        SYNC_FILENAME,
                        encode_gzip_json(SyncEnvelopeV1(lastWriterPlatform="android")),
                        '"e1"',
                        "2026-01-01T00:00:00Z",
                    ),
                    "cover-1": (
                        bridge.cover_blob_filename(10, "/m/1"),
                        _PNG_BYTES,
                        '"c1"',
                        "2026-01-01T00:00:00Z",
                    ),
                }
            )
            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, transport=drive_transport, clock=lambda: 1000.0)
            drive.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000, "scope": DRIVE_APPDATA_SCOPE})

            def gql_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    return {
                        "categories": _complete_collection([]),
                        "mangas": _complete_collection(
                            [
                                {
                                    "id": 1,
                                    "sourceId": "10",
                                    "url": "/m/1",
                                    "title": "Demo",
                                    "inLibrary": True,
                                    "chapters": _complete_collection([]),
                                }
                            ]
                        ),
                    }
                if "TachiMeowmiExtensionRepos" in query:
                    return {"extensionStores": {"nodes": []}, "settings": {"extensionRepos": [], "extensionStores": []}}
                if "TachiMeowmiExtensions" in query:
                    return {"extensions": {"nodes": []}}
                return {}

            suwayomi = SuwayomiClient(graphql_caller=gql_caller)

            # No folder passed (how every other caller and test runs it): the cover step is skipped.
            res_plain = bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=1000)
            self.assertEqual(res_plain["summary"]["coversDownloaded"], 0)
            self.assertFalse(thumbs.exists())
            self.assertFalse(any("alt=media" in u and "cover-1" in u for _, u in drive_log))

            # Switched off in config: still skipped.
            res_off = bridge.run_sync_once(
                drive, suwayomi, state_dir=state_dir, now_ms=2000, config={"syncCovers": False}, thumbnails_dir=thumbs
            )
            self.assertEqual(res_off["summary"]["coversDownloaded"], 0)
            self.assertFalse(thumbs.exists())

            res_on = bridge.run_sync_once(drive, suwayomi, state_dir=state_dir, now_ms=3000, thumbnails_dir=thumbs)
            self.assertEqual(res_on["summary"]["coversDownloaded"], 1)
            self.assertEqual(res_on["summary"]["warnings"], [])
            self.assertEqual((thumbs / "1.png").read_bytes(), _PNG_BYTES)
            saved = json.loads((state_dir / "last_sync_summary.json").read_text(encoding="utf-8"))
            self.assertEqual(saved["coversDownloaded"], 1)


class TestChapterOrderSentToThePhone(unittest.TestCase):
    """The PC counts chapters from the first one (1, 2, 3...); the phone counts from the latest (0, 1, 2...)."""

    def test_phone_source_order_counts_from_the_latest_chapter(self) -> None:
        import suwayomi_client as sc

        self.assertEqual(sc.phone_source_order(52, 52), 0)
        self.assertEqual(sc.phone_source_order(51, 52), 1)
        self.assertEqual(sc.phone_source_order(1, 52), 51)
        self.assertEqual(sc.phone_source_order(0, 52), 0)
        self.assertEqual(sc.phone_source_order(0, 0), 0)
        self.assertEqual(sc.phone_source_order(60, 52), 0)

    def test_pc_uploads_chapter_order_the_way_the_phone_numbers_it(self) -> None:
        # Regression: the PC's numbers reached the phone unchanged, so one title held both numberings and
        # the phone showed Chapter 1, Chapter 51, "Missing 48 chapters", Chapter 2, Chapter 50...
        library = SuwayomiLibraryData(
            mangas=[
                SuwayomiManga(
                    id=44,
                    source_id=10,
                    url="/m/44",
                    title="Demo",
                    chapters=[
                        SuwayomiChapter(id=1, url="/c1", name="Chapter 1", chapter_number=1.0, source_order=1),
                        SuwayomiChapter(id=2, url="/c2", name="Chapter 2", chapter_number=2.0, source_order=2),
                        SuwayomiChapter(id=3, url="/c3", name="Chapter 3", chapter_number=3.0, source_order=3),
                    ],
                )
            ]
        )

        env = build_local_envelope(library, snapshot=None, now_ms=5000, device_id="pc")
        order_by_url = {c.url: c.sourceOrder for c in env.manga[0].chapters}
        self.assertEqual(order_by_url, {"/c3": 0, "/c2": 1, "/c1": 2})


class TestPortableCoverAddresses(unittest.TestCase):
    """The PC's cover address is a path on its own local server and must never reach another device."""

    PC_ONLY_PATH = "/api/v1/manga/44/thumbnail"
    WEB_ADDRESS = "https://cdn.example/covers/44.jpg"

    def test_portable_cover_url_keeps_only_web_addresses(self) -> None:
        import suwayomi_client as sc

        self.assertEqual(sc.portable_cover_url(self.WEB_ADDRESS), self.WEB_ADDRESS)
        self.assertEqual(sc.portable_cover_url("HTTP://cdn.example/a.png"), "HTTP://cdn.example/a.png")
        self.assertIsNone(sc.portable_cover_url(self.PC_ONLY_PATH))
        self.assertIsNone(sc.portable_cover_url("file:///storage/emulated/0/cover.jpg"))
        self.assertIsNone(sc.portable_cover_url("/storage/emulated/0/cover.jpg"))
        self.assertIsNone(sc.portable_cover_url("content://media/external/1"))
        self.assertIsNone(sc.portable_cover_url("   "))
        self.assertIsNone(sc.portable_cover_url(""))
        self.assertIsNone(sc.portable_cover_url(None))

    def test_pc_uploads_no_cover_address_instead_of_its_own_local_path(self) -> None:
        library = SuwayomiLibraryData(
            mangas=[
                SuwayomiManga(id=44, source_id=10, url="/m/44", title="Local path", thumbnail_url=self.PC_ONLY_PATH),
                SuwayomiManga(id=45, source_id=10, url="/m/45", title="Web address", thumbnail_url=self.WEB_ADDRESS),
            ]
        )

        env = build_local_envelope(library, snapshot=None, now_ms=5000, device_id="pc")
        by_url = {m.url: m for m in env.manga}
        self.assertIsNone(by_url["/m/44"].thumbnailUrl)
        self.assertEqual(by_url["/m/45"].thumbnailUrl, self.WEB_ADDRESS)

        snapshot = build_snapshot_from_library(library, synced_at_ms=6000, merged_envelope=env)
        self.assertIsNone(snapshot["manga"]["10|/m/44"]["metaSig"]["thumbnailUrl"])
        self.assertEqual(snapshot["manga"]["10|/m/45"]["metaSig"]["thumbnailUrl"], self.WEB_ADDRESS)

    def test_snapshot_saved_by_an_older_version_does_not_mark_every_title_as_changed(self) -> None:
        library = SuwayomiLibraryData(
            mangas=[SuwayomiManga(id=44, source_id=10, url="/m/44", title="Demo", thumbnail_url=self.PC_ONLY_PATH)]
        )
        first = build_local_envelope(library, snapshot=None, now_ms=1000, device_id="pc")
        old_snapshot = build_snapshot_from_library(library, synced_at_ms=1111, merged_envelope=first)
        entry = old_snapshot["manga"]["10|/m/44"]
        # What v1.0.16 and earlier stored: the PC-only path inside the saved signature.
        entry["metaSig"]["thumbnailUrl"] = self.PC_ONLY_PATH
        entry["updatedAt"] = 1111

        unchanged = build_local_envelope(library, snapshot=old_snapshot, now_ms=9000, device_id="pc")
        self.assertEqual(unchanged.manga[0].updatedAt, 1111)

        # Control: a real edit on the PC is still noticed.
        library.mangas[0].title = "Demo (renamed)"
        changed = build_local_envelope(library, snapshot=old_snapshot, now_ms=9000, device_id="pc")
        self.assertEqual(changed.manga[0].updatedAt, 9000)

    def test_import_into_the_pc_never_stores_another_devices_local_cover_path(self) -> None:
        import suwayomi_client as sc

        polluted = SyncMangaV1(source=10, url="/m/44", title="Demo", thumbnailUrl=self.PC_ONLY_PATH)
        clean = SyncMangaV1(source=10, url="/m/44", title="Demo", thumbnailUrl=self.WEB_ADDRESS)

        self.assertNotIn(self.PC_ONLY_PATH.encode("utf-8"), sc._encode_backup_manga(polluted, {}))
        self.assertIn(self.WEB_ADDRESS.encode("utf-8"), sc._encode_backup_manga(clean, {}))

class TrackerSkipWarningTests(unittest.TestCase):
    """TRACK-001: say so when phone tracker entries are skipped because the PC is not signed in."""

    def _describe(self, updates, trackers):
        import tachimeowmi_sync_bridge as bridge
        from suwayomi_client import SuwayomiTracker

        return bridge.describe_skipped_tracker_updates(
            updates,
            [SuwayomiTracker(id=i, name=n, is_logged_in=ok) for i, n, ok in trackers],
        )

    def test_names_each_signed_out_tracker_once_and_counts_titles(self) -> None:
        updates = [
            (10, SyncTrackV1(trackerId=1, remoteId=5)),
            (11, SyncTrackV1(trackerId=1, remoteId=6)),
            (11, SyncTrackV1(trackerId=2, remoteId=7)),
            (12, SyncTrackV1(trackerId=7, remoteId=8)),
        ]
        trackers = [(1, "MyAnimeList", False), (2, "AniList", False), (7, "MangaUpdates", True)]

        warning = self._describe(updates, trackers)

        self.assertIsNotNone(warning)
        self.assertIn("3 tracker entries", warning)
        self.assertIn("AniList, MyAnimeList", warning)
        self.assertNotIn("MangaUpdates", warning)
        self.assertIn("Tracking Accounts", warning)

    def test_single_entry_reads_naturally_and_unknown_tracker_gets_a_number(self) -> None:
        warning = self._describe([(10, SyncTrackV1(trackerId=9, remoteId=5))], [(1, "MyAnimeList", True)])

        self.assertIn("1 tracker entry ", warning)
        self.assertIn("tracker #9", warning)

    def test_silent_when_every_tracker_is_signed_in_or_nothing_to_apply(self) -> None:
        self.assertIsNone(self._describe([], [(1, "MyAnimeList", False)]))
        self.assertIsNone(
            self._describe([(10, SyncTrackV1(trackerId=1, remoteId=5))], [(1, "MyAnimeList", True)])
        )


class TestTranslationGroupChoiceSync(unittest.TestCase):
    """The translation group a title shows (one row per chapter) travels between the phone and the PC."""

    @staticmethod
    def _title(details_at: int, choice: str | None, chosen_at: int) -> SyncEnvelopeV1:
        return SyncEnvelopeV1(
            manga=[
                SyncMangaV1(
                    source=1,
                    url="/m/groups",
                    title="Groups",
                    updatedAt=details_at,
                    chapterGroupChoice=choice,
                    chapterGroupChoiceUpdatedAt=chosen_at,
                )
            ]
        )

    def test_the_group_chosen_last_wins_whichever_side_has_newer_title_details(self) -> None:
        phone = self._title(details_at=1000, choice="Thunderscans", chosen_at=5000)
        desktop = self._title(details_at=9000, choice="__all__", chosen_at=4000)
        for merged in (merge_envelopes(phone, desktop, now_ms=9500), merge_envelopes(desktop, phone, now_ms=9500)):
            self.assertEqual(merged.manga[0].updatedAt, 9000)
            self.assertEqual(merged.manga[0].chapterGroupChoice, "Thunderscans")
            self.assertEqual(merged.manga[0].chapterGroupChoiceUpdatedAt, 5000)

        # A side that never chose does not clear the other side's choice.
        never_chose = self._title(details_at=9500, choice=None, chosen_at=0)
        self.assertEqual(merge_envelopes(never_chose, phone, now_ms=9900).manga[0].chapterGroupChoice, "Thunderscans")
        self.assertEqual(merge_envelopes(phone, never_chose, now_ms=9900).manga[0].chapterGroupChoiceUpdatedAt, 5000)

        # Going back to letting the app pick is a choice too, and wins when it is the later one.
        cleared = self._title(details_at=1000, choice="", chosen_at=6000)
        self.assertEqual(merge_envelopes(phone, cleared, now_ms=9900).manga[0].chapterGroupChoice, "")
        self.assertEqual(merge_envelopes(cleared, phone, now_ms=9900).manga[0].chapterGroupChoiceUpdatedAt, 6000)

        # Chosen at the same moment: both sides settle on the same group.
        same_moment = self._title(details_at=1000, choice="Kappa", chosen_at=5000)
        self.assertEqual(merge_envelopes(phone, same_moment, now_ms=9900).manga[0].chapterGroupChoice, "Kappa")
        self.assertEqual(merge_envelopes(same_moment, phone, now_ms=9900).manga[0].chapterGroupChoice, "Kappa")

    def test_the_windows_merge_keeps_the_phones_choice_and_sends_its_own(self) -> None:
        phone = self._title(details_at=1000, choice="tob", chosen_at=5000)
        pc_never_chose = self._title(details_at=2000, choice=None, chosen_at=0)
        merged = merge_windows_with_remote(pc_never_chose, phone, now_ms=9000, device_id="pc-1")
        self.assertEqual(merged.manga[0].chapterGroupChoice, "tob")
        self.assertEqual(merged.manga[0].chapterGroupChoiceUpdatedAt, 5000)

        pc_chose_later = self._title(details_at=2000, choice="Violet Scans", chosen_at=7000)
        merged = merge_windows_with_remote(pc_chose_later, phone, now_ms=9000, device_id="pc-1")
        self.assertEqual(merged.manga[0].chapterGroupChoice, "Violet Scans")
        self.assertEqual(merged.manga[0].chapterGroupChoiceUpdatedAt, 7000)

    def test_a_sync_file_from_before_group_choices_still_reads_and_the_choice_round_trips(self) -> None:
        older = SyncMangaV1.from_dict({"source": 1, "url": "/m/old", "title": "Old", "updatedAt": 5})
        self.assertIsNone(older.chapterGroupChoice)
        self.assertEqual(older.chapterGroupChoiceUpdatedAt, 0)

        chosen = SyncMangaV1(source=1, url="/m/new", chapterGroupChoice="tob", chapterGroupChoiceUpdatedAt=7)
        as_dict = chosen.to_dict()
        self.assertEqual(as_dict["chapterGroupChoice"], "tob")
        self.assertEqual(as_dict["chapterGroupChoiceUpdatedAt"], 7)
        back = SyncMangaV1.from_dict(json.loads(json.dumps(as_dict)))
        self.assertEqual((back.chapterGroupChoice, back.chapterGroupChoiceUpdatedAt), ("tob", 7))
        # The two fields are known ones now, not carried along as unknown extras.
        self.assertEqual(back.extra, {})

    @staticmethod
    def _node(meta: list[dict[str, object]] | None) -> dict[str, object]:
        node: dict[str, object] = {
            "id": 44,
            "sourceId": "10",
            "url": "/m/44",
            "title": "Demo",
            "inLibrary": True,
            "inLibraryAt": "1700000000",
            "categories": {"nodes": []},
            "chapters": _complete_collection([]),
            "trackRecords": {"nodes": []},
        }
        if meta is not None:
            node["meta"] = meta
        return node

    def test_the_pc_reads_the_choice_from_the_engine_and_uploads_it(self) -> None:
        import suwayomi_client as sc

        library = parse_library_response(
            [],
            [
                self._node(
                    [
                        {"key": "unrelated", "value": "x"},
                        {"key": sc.CHAPTER_GROUP_CHOICE_META_KEY, "value": "Thunderscans"},
                        {"key": sc.CHAPTER_GROUP_CHOICE_AT_META_KEY, "value": "1766900000000"},
                    ]
                )
            ],
        )
        manga = library.mangas[0]
        self.assertEqual(manga.chapter_group_choice, "Thunderscans")
        self.assertEqual(manga.chapter_group_choice_at_ms, 1766900000000)
        self.assertTrue(manga.chapter_group_choice_known)

        env = build_local_envelope(library, snapshot=None, now_ms=5000, device_id="pc")
        self.assertEqual(env.manga[0].chapterGroupChoice, "Thunderscans")
        self.assertEqual(env.manga[0].chapterGroupChoiceUpdatedAt, 1766900000000)

        # Nothing chosen on this PC: known, but no choice to upload.
        nothing = parse_library_response([], [self._node([])]).mangas[0]
        self.assertEqual(
            (nothing.chapter_group_choice, nothing.chapter_group_choice_at_ms, nothing.chapter_group_choice_known),
            (None, 0, True),
        )
        # The engine did not report the entry's notes at all: unknown.
        self.assertFalse(parse_library_response([], [self._node(None)]).mangas[0].chapter_group_choice_known)

    def test_only_a_newer_or_tie_settled_choice_is_written_to_the_engine(self) -> None:
        import suwayomi_client as sc

        def local(choice: str | None, at_ms: int, known: bool = True) -> SuwayomiLibraryData:
            return SuwayomiLibraryData(
                mangas=[
                    SuwayomiManga(
                        id=44,
                        source_id=1,
                        url="/m/groups",
                        chapter_group_choice=choice,
                        chapter_group_choice_at_ms=at_ms,
                        chapter_group_choice_known=known,
                    )
                ]
            )

        merged = self._title(details_at=1000, choice="tob", chosen_at=5000)
        plan = sc.plan_chapter_group_choice_updates
        self.assertEqual(plan(local(None, 0), merged), [(44, "tob", 5000)])
        self.assertEqual(plan(local("Kappa", 4000), merged), [(44, "tob", 5000)])
        # A tie the merge settled on another group.
        self.assertEqual(plan(local("zzz", 5000), merged), [(44, "tob", 5000)])
        # Already the same, or this PC's own choice was made after the merge was read.
        self.assertEqual(plan(local("tob", 5000), merged), [])
        self.assertEqual(plan(local("Kappa", 6000), merged), [])
        # The engine did not report notes, so this PC's choice is unknown and is left alone.
        self.assertEqual(plan(local(None, 0, known=False), merged), [])
        # No device has chosen, or the title is not on this PC.
        self.assertEqual(plan(local("Kappa", 4000), self._title(1000, None, 0)), [])
        self.assertEqual(plan(SuwayomiLibraryData(mangas=[]), merged), [])

    def test_writing_a_choice_stores_the_group_and_when_it_was_chosen(self) -> None:
        import suwayomi_client as sc

        calls: list[tuple[str, dict[str, object] | None]] = []

        def caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            calls.append((query, variables))
            return {}

        SuwayomiClient(graphql_caller=caller).set_chapter_group_choice(44, "tob", 5000)
        writes = [(q, v) for q, v in calls if "setMangaMeta" in q]
        self.assertEqual(len(writes), 1)
        self.assertEqual(
            writes[0][1],
            {
                "choice": {"meta": {"mangaId": 44, "key": sc.CHAPTER_GROUP_CHOICE_META_KEY, "value": "tob"}},
                "chosenAt": {"meta": {"mangaId": 44, "key": sc.CHAPTER_GROUP_CHOICE_AT_META_KEY, "value": "5000"}},
            },
        )


if __name__ == "__main__":
    unittest.main()
