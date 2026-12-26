"""Offline unit tests for the TachiMeowmi Windows Suwayomi Sync Bridge."""

from __future__ import annotations

import gzip
import json
from pathlib import Path
import sys
import tempfile
import unittest

BRIDGE_DIR = Path(__file__).resolve().parent.parent
if str(BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(BRIDGE_DIR))

from drive_client import (
    DRIVE_APPDATA_SCOPE,
    ETagConflictError,
    GoogleDriveClient,
    HttpResponse,
    build_pkce_pair,
)
from suwayomi_client import (
    SuwayomiClient,
    SuwayomiError,
    build_local_envelope,
    build_snapshot_from_envelope,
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
    SyncHistoryV1,
    SyncMangaTombstoneV1,
    SyncMangaV1,
    SyncPanelBookmarkV1,
    SyncTrackV1,
    SyncUnifiedWorkV1,
    SyncWorkSourceV1,
    SyncWorkTombstoneV1,
    decode_gzip_json,
    encode_gzip_json,
    merge_envelopes,
    merge_windows_with_remote,
)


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
        self.assertEqual(round_tripped.to_dict(), decoded.to_dict())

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


if __name__ == "__main__":
    unittest.main()
