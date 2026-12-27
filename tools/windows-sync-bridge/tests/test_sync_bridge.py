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
    ETagConflictError,
    GoogleDriveClient,
    HttpResponse,
    _extract_google_error_detail,
    build_chapter_app_properties,
    build_pkce_pair,
    compute_chapter_hash,
    compute_manga_key_prop,
    format_chapter_cbz_name,
    sanitize_drive_name,
)
from suwayomi_client import (
    BACKUP_UPLOAD_FIELD,
    BACKUP_UPLOAD_FILENAME,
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
    decode_gzip_json,
    encode_gzip_json,
    merge_envelopes,
    merge_windows_with_remote,
    normalize_repo_url,
)
import tachimeowmi_sync_bridge as bridge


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
        self.assertEqual(
            [(s.sourceId, s.name) for s in merged.sources],
            [(1, "Remote One"), (2, "Remote Two"), (3, "Local Only"), (4, "Remote Only")],
        )
        by_url = {m.url: m for m in merged.manga}
        self.assertEqual(by_url["/local-wins"].notes, "local note")
        self.assertEqual(by_url["/local-wins"].excludedScanlators, ["BadScan"])
        self.assertEqual(by_url["/local-wins"].updateStrategy, 1)
        self.assertTrue(by_url["/local-wins"].initialized)

        self.assertEqual(by_url["/tie"].notes, "remote tie note")
        self.assertEqual(by_url["/tie"].excludedScanlators, ["RemoteScan"])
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
            stored_payload: dict[str, bytes] = {"gz": encode_gzip_json(remote_env)}

            def drive_transport(
                method: str,
                url: str,
                headers: dict[str, str],
                body: bytes | None,
                timeout: int,
            ) -> HttpResponse:
                if method == "GET" and "/files?" in url:
                    return HttpResponse(200, {}, json.dumps({"files": [{"id": "sync-1"}]}).encode("utf-8"))
                if method == "GET" and "alt=media" in url:
                    return HttpResponse(200, {"ETag": '"etag-1"'}, stored_payload["gz"])
                if method == "PATCH":
                    stored_payload["gz"] = body or b""
                    return HttpResponse(200, {"ETag": '"etag-2"'}, b"{}")
                raise AssertionError(f"Unexpected {method} {url}")

            drive = GoogleDriveClient(
                client_id="cid",
                state_dir=state_dir,
                transport=drive_transport,
                clock=lambda: 1000.0,
            )
            drive.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000})

            local_library = parse_library_response(
                categories_nodes=[
                    {"id": 1, "name": "Default", "order": 0, "default": True},
                    {"id": 2, "name": "Reading", "order": 1, "default": False},
                ],
                mangas_nodes=[
                    {
                        "id": 10,
                        "sourceId": "1",
                        "url": "/local-manga",
                        "title": "Local",
                        "inLibrary": True,
                        "inLibraryAt": "1700000000",
                        "chapters": {"nodes": []},
                    }
                ],
            )

            def gql_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    return {
                        "categories": {"nodes": [{"id": 1, "name": "Default", "order": 0, "default": True}, {"id": 2, "name": "Reading", "order": 1, "default": False}]},
                        "mangas": {"nodes": [{"id": 10, "sourceId": "1", "url": "/local-manga", "title": "Local", "inLibrary": True, "inLibraryAt": "1700000000", "categories": {"nodes": []}, "chapters": {"nodes": []}, "trackRecords": {"nodes": []}}]},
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
            final_env = decode_gzip_json(stored_payload["gz"])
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
            stored_payload = {"gz": encode_gzip_json(remote_env)}

            def drive_transport(
                method: str,
                url: str,
                headers: dict[str, str],
                body: bytes | None,
                timeout: int,
            ) -> HttpResponse:
                if method == "GET" and "/files?" in url:
                    return HttpResponse(200, {}, json.dumps({"files": [{"id": "sync-1"}]}).encode("utf-8"))
                if method == "GET" and "alt=media" in url:
                    return HttpResponse(200, {"ETag": '"etag-1"'}, stored_payload["gz"])
                if method == "PATCH":
                    stored_payload["gz"] = body or b""
                    return HttpResponse(200, {"ETag": '"etag-2"'}, b"{}")
                raise AssertionError(f"Unexpected {method} {url}")

            drive = GoogleDriveClient(
                client_id="cid",
                state_dir=state_dir,
                transport=drive_transport,
                clock=lambda: 1000.0,
            )
            drive.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000})

            def gql_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    return {"categories": {"nodes": []}, "mangas": {"nodes": []}}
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
            stored_payload = {"gz": encode_gzip_json(SyncEnvelopeV1(lastWriterPlatform="android"))}
            drive_requests: list[str] = []

            def drive_transport(method: str, url: str, headers: dict[str, str], body: bytes | None, timeout: int) -> HttpResponse:
                drive_requests.append(f"{method} {url}")
                if method == "GET" and "spaces=appDataFolder" in url:
                    return HttpResponse(200, {}, json.dumps({"files": [{"id": "sync-1"}]}).encode())
                if method == "GET" and "alt=media" in url:
                    return HttpResponse(200, {"ETag": '"e1"'}, stored_payload["gz"])
                if method == "PATCH":
                    stored_payload["gz"] = body or b""
                    return HttpResponse(200, {"ETag": '"e2"'}, b"{}")
                raise AssertionError(f"Unexpected Drive request: {method} {url}")

            drive = GoogleDriveClient(client_id="cid", state_dir=state_dir, transport=drive_transport, clock=lambda: 1000.0)
            drive.save_tokens({"access_token": "tok", "refresh_token": "ref", "expires_at": 9000, "scope": DRIVE_APPDATA_SCOPE})

            def gql_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
                if "TachiMeowmiLibrary" in query:
                    return {
                        "categories": {"nodes": []},
                        "mangas": {
                            "nodes": [
                                {
                                    "id": 1,
                                    "sourceId": "10",
                                    "url": "/m/1",
                                    "title": "Demo",
                                    "inLibrary": True,
                                    "chapters": {
                                        "nodes": [
                                            {"id": 100, "url": "/c/1", "name": "Ch 1", "chapterNumber": 1.0, "isDownloaded": True}
                                        ]
                                    },
                                }
                            ]
                        },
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
            self.assertFalse(any("spaces=drive" in r for r in drive_requests))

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

    def test_sync_dedupes_android_upload_uploads_new_and_delete_toggle(self) -> None:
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
                if method == "DELETE":
                    deleted_files.append(url.rsplit("/", 1)[-1])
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

            # Add an unrelated manga entry in backups (NOT present in lib.mangas) — must NOT be deleted!
            other_hash = compute_chapter_hash(99, "/other", "/c/99")
            backups[other_hash] = {
                "driveFileId": "other-file-99",
                "folderId": "other-folder",
                "mangaKey": "99|/other",
                "chapterUrl": "/c/99",
                "fileName": "Ch. 099.cbz",
                "sizeBytes": 123,
                "uploadedAtMs": 500,
            }
            (state_dir / bridge.DRIVE_CHAPTER_BACKUPS_FILENAME).write_text(json.dumps(backups), encoding="utf-8")

            # Mark ch2 as deleted locally (is_downloaded=False) and ch1 still downloaded.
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

            # With deleteDriveBackupOnLocalDelete=False -> nothing deleted!
            r_keep = bridge.sync_downloaded_chapters_to_drive(
                drive,
                suwayomi,
                lib_after_delete,
                {"backupDownloadedChapters": True, "deleteDriveBackupOnLocalDelete": False},
                state_dir,
                now_ms=2000,
            )
            self.assertEqual(r_keep["deleted"], 0)
            self.assertEqual(deleted_files, [])

            # With deleteDriveBackupOnLocalDelete=True -> ONLY ch2 deleted; ch1 & other manga kept!
            r_del = bridge.sync_downloaded_chapters_to_drive(
                drive,
                suwayomi,
                lib_after_delete,
                {"backupDownloadedChapters": True, "deleteDriveBackupOnLocalDelete": True},
                state_dir,
                now_ms=3000,
            )
            self.assertEqual(r_del["deleted"], 1)
            self.assertEqual(deleted_files, ["pc-file-2"])
            backups_final = json.loads((state_dir / bridge.DRIVE_CHAPTER_BACKUPS_FILENAME).read_text(encoding="utf-8"))
            self.assertIn(ch1_hash, backups_final)
            self.assertNotIn(ch2_hash, backups_final)
            self.assertIn(other_hash, backups_final)


if __name__ == "__main__":
    unittest.main()
