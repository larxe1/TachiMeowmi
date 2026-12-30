"""Offline unit tests for exact readingAnchor sync in the TachiMeowmi Windows sync bridge."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import unittest

BRIDGE_DIR = Path(__file__).resolve().parent.parent
if str(BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(BRIDGE_DIR))

from suwayomi_client import (  # noqa: E402
    READING_ANCHOR_META_KEY,
    SuwayomiClient,
    SuwayomiError,
    SuwayomiLibraryData,
    SuwayomiApplyPlan,
    build_local_envelope,
    build_snapshot_from_library,
    parse_library_response,
    parse_reading_anchor_meta,
    plan_reading_anchor_updates,
    plan_suwayomi_updates,
)
from sync_merger import (  # noqa: E402
    READING_ANCHOR_MAX_LENGTH,
    READING_ANCHOR_PAGE_COUNT_MAX,
    READING_ANCHOR_UPDATED_AT_MAX,
    SyncCategoryV1,
    SyncChapterV1,
    SyncEnvelopeV1,
    SyncMangaTombstoneV1,
    SyncMangaV1,
    compare_reading_anchor_raw,
    decode_gzip_json,
    encode_gzip_json,
    envelopes_content_equal,
    is_reading_anchor_newer,
    merge_envelopes,
    merge_reading_anchor,
    merge_windows_with_remote,
    parse_reading_anchor,
    reading_anchor_updated_at,
    reduce_envelopes,
    validate_reading_anchor,
)


def _anchor(
    chapter_url: str = "/ch/1",
    page: int = 2,
    page_count: int = 10,
    offset_ppm: int = 500_000,
    updated_at: int = 1_766_900_000_000,
    **extra: object,
) -> str:
    payload: dict[str, object] = {
        "chapterUrl": chapter_url,
        "page": page,
        "pageCount": page_count,
        "offsetPpm": offset_ppm,
        "updatedAt": updated_at,
    }
    payload.update(extra)
    return json.dumps(payload, separators=(",", ":"))


def _manga_node(
    anchor: str | None = None,
    *,
    manga_id: int = 44,
    source_id: int = 10,
    url: str = "/m/orchard",
    title: str = "Clockwork Orchard",
    in_library: bool = True,
    categories: list[str] | None = None,
    last_page_read: int = 2,
    meta_reported: bool = True,
    extra_meta: list[dict[str, str]] | None = None,
) -> dict[str, object]:
    node: dict[str, object] = {
        "id": manga_id,
        "sourceId": str(source_id),
        "url": url,
        "title": title,
        "inLibrary": in_library,
        "inLibraryAt": "1700000000",
        "categories": {"nodes": [{"name": c} for c in (categories or [])]},
        "chapters": {
            "totalCount": 1,
            "pageInfo": {"hasNextPage": False, "endCursor": None},
            "nodes": [
                {
                    "id": 1001,
                    "url": "/ch/1",
                    "name": "Chapter 1",
                    "isRead": False,
                    "isBookmarked": False,
                    "isDownloaded": False,
                    "lastPageRead": last_page_read,
                    "chapterNumber": 1.0,
                    "sourceOrder": 1,
                    "fetchedAt": "1700000000",
                    "uploadDate": "1700000000",
                    "lastReadAt": "1700000100",
                }
            ],
        },
        "trackRecords": {"nodes": []},
    }
    if meta_reported:
        meta = [{"key": "unrelated", "value": "ok"}]
        if extra_meta:
            meta.extend(extra_meta)
        if anchor is not None:
            meta.append({"key": READING_ANCHOR_META_KEY, "value": anchor})
        node["meta"] = meta
    return node


def _library(*nodes: dict[str, object]) -> SuwayomiLibraryData:
    return parse_library_response([], list(nodes))


class TestReadingAnchorValidation(unittest.TestCase):
    def test_accepts_valid_boundary_values_and_preserves_raw_string(self) -> None:
        minimal = '{"chapterUrl":"/ch/0","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1}'
        self.assertEqual(validate_reading_anchor(minimal), minimal)
        self.assertEqual(reading_anchor_updated_at(minimal), 1)

        with_spacing_and_extra = (
            '  { "chapterUrl": "/ch/9", "page": 9, "pageCount": 10, '
            '"offsetPpm": 1000000, "updatedAt": 5555, "futureField": {"a": 1} }  '
        )
        self.assertEqual(validate_reading_anchor(with_spacing_and_extra), with_spacing_and_extra)
        self.assertEqual(parse_reading_anchor(with_spacing_and_extra)["futureField"], {"a": 1})  # type: ignore[index]

    def test_rejects_malformed_types_and_out_of_range_values(self) -> None:
        bad_values: list[object] = [
            None,
            123,
            True,
            {"chapterUrl": "/ch/1", "page": 0, "pageCount": 1, "offsetPpm": 0, "updatedAt": 1},
            "",
            "   ",
            "not json",
            "[]",
            '"just a string"',
            '{"chapterUrl":"","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"   ","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":1,"page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1}',
            '{"page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","pageCount":1,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":0}',
            '{"chapterUrl":"/ch/1","page":-1,"pageCount":1,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":1,"pageCount":1,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":0,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":-2,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":-1,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":1000001,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":0}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":-50}',
            '{"chapterUrl":"/ch/1","page":true,"pageCount":2,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":true,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":false,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":true}',
            '{"chapterUrl":"/ch/1","page":0.0,"pageCount":1,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1.0,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":1.5,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1.0}',
            '{"chapterUrl":"/ch/1","page":"0","pageCount":1,"offsetPpm":0,"updatedAt":1}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1,"extra":NaN}',
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1,"extra":Infinity}',
        ]
        for bad in bad_values:
            with self.subTest(bad=bad):
                self.assertIsNone(validate_reading_anchor(bad))
                self.assertIsNone(reading_anchor_updated_at(bad))

    def test_enforces_8192_char_and_utf8_byte_limit(self) -> None:
        base_prefix = '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1,"pad":"'
        base_suffix = '"}'
        exact_pad_len = READING_ANCHOR_MAX_LENGTH - len(base_prefix) - len(base_suffix)
        exact = base_prefix + ("a" * exact_pad_len) + base_suffix
        self.assertEqual(len(exact), READING_ANCHOR_MAX_LENGTH)
        self.assertEqual(validate_reading_anchor(exact), exact)

        too_long = base_prefix + ("a" * (exact_pad_len + 1)) + base_suffix
        self.assertEqual(len(too_long), READING_ANCHOR_MAX_LENGTH + 1)
        self.assertIsNone(validate_reading_anchor(too_long))

        # Fewer than 8192 chars, but exceeds 8192 UTF-8 bytes.
        utf8_pad = "\u00e9" * (exact_pad_len // 2 + 10)
        utf8_too_many_bytes = base_prefix + utf8_pad + base_suffix
        self.assertLessEqual(len(utf8_too_many_bytes), READING_ANCHOR_MAX_LENGTH)
        self.assertGreater(len(utf8_too_many_bytes.encode("utf-8")), READING_ANCHOR_MAX_LENGTH)
        self.assertIsNone(validate_reading_anchor(utf8_too_many_bytes))

    def test_enforces_kotlin_js_numeric_limits_and_guards_surrogate_and_recursion(self) -> None:
        max_valid = _anchor(
            page=READING_ANCHOR_PAGE_COUNT_MAX - 1,
            page_count=READING_ANCHOR_PAGE_COUNT_MAX,
            offset_ppm=1_000_000,
            updated_at=READING_ANCHOR_UPDATED_AT_MAX,
        )
        self.assertEqual(validate_reading_anchor(max_valid), max_valid)
        self.assertEqual(reading_anchor_updated_at(max_valid), READING_ANCHOR_UPDATED_AT_MAX)

        page_count_overflow = _anchor(page=0, page_count=READING_ANCHOR_PAGE_COUNT_MAX + 1, updated_at=1)
        updated_at_overflow = _anchor(page=0, page_count=1, updated_at=READING_ANCHOR_UPDATED_AT_MAX + 1)
        lone_surrogate = '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1,"x":"\ud800"}'
        deep_nested = (
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1,"d":'
            + ("[" * 4000)
            + ("]" * 4000)
            + "}"
        )
        depth_33 = (
            '{"chapterUrl":"/ch/1","page":0,"pageCount":1,"offsetPpm":0,"updatedAt":1,"d":'
            + ("[" * 33)
            + ("]" * 33)
            + "}"
        )
        self.assertLessEqual(len(deep_nested), READING_ANCHOR_MAX_LENGTH)

        for bad in (page_count_overflow, updated_at_overflow, lone_surrogate, deep_nested, depth_33):
            with self.subTest(bad=bad[:80]):
                self.assertIsNone(validate_reading_anchor(bad))
                self.assertIsNone(reading_anchor_updated_at(bad))

        valid_depth_4 = _anchor(extra={"a": [1, {"b": [2]}]})
        self.assertEqual(validate_reading_anchor(valid_depth_4), valid_depth_4)
        self.assertEqual(parse_reading_anchor(valid_depth_4)["extra"], {"a": [1, {"b": [2]}]})  # type: ignore[index]

        quoted_brackets = _anchor(note="[" * 50)
        self.assertEqual(validate_reading_anchor(quoted_brackets), quoted_brackets)
        self.assertEqual(parse_reading_anchor(quoted_brackets)["note"], "[" * 50)  # type: ignore[index]


class TestReadingAnchorMergeAndWire(unittest.TestCase):
    def test_old_payload_without_reading_anchor_is_preserved(self) -> None:
        old_dict = {
            "source": 10,
            "url": "/m/old",
            "title": "Legacy",
            "updatedAt": 1234,
            "unknownFutureField": "kept",
        }
        parsed = SyncMangaV1.from_dict(old_dict)
        self.assertIsNone(parsed.readingAnchor)
        exported = parsed.to_dict()
        self.assertNotIn("readingAnchor", exported)
        self.assertEqual(exported["unknownFutureField"], "kept")

    def test_roundtrip_gzip_and_rejection_on_from_dict_and_to_dict(self) -> None:
        raw = _anchor(chapter_url="/ch/7", page=3, page_count=12, offset_ppm=250_000, updated_at=9999, src="android")
        env = SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/1", title="One", updatedAt=100, readingAnchor=raw)])
        rt = decode_gzip_json(encode_gzip_json(env))
        self.assertEqual(rt.manga[0].readingAnchor, raw)
        self.assertEqual(rt.to_dict()["manga"][0]["readingAnchor"], raw)

        bad_parsed = SyncMangaV1.from_dict({"source": 10, "url": "/m/1", "title": "One", "readingAnchor": "{bad"})
        self.assertIsNone(bad_parsed.readingAnchor)
        self.assertNotIn("readingAnchor", bad_parsed.to_dict())

        direct_bad = SyncMangaV1(source=10, url="/m/1", readingAnchor="x" * (READING_ANCHOR_MAX_LENGTH + 5))
        self.assertNotIn("readingAnchor", direct_bad.to_dict())

    def test_merge_prefers_max_updated_at_and_lexical_max_raw_on_tie(self) -> None:
        older = _anchor(page=1, offset_ppm=100, updated_at=1000)
        newer = _anchor(page=2, offset_ppm=200, updated_at=2000)
        self.assertEqual(merge_reading_anchor(older, newer), newer)
        self.assertEqual(merge_reading_anchor(newer, older), newer)

        tie_a = '{"chapterUrl":"/ch/1","page":2,"pageCount":10,"offsetPpm":100,"updatedAt":2000,"z":"a"}'
        tie_b = '{"chapterUrl":"/ch/1","page":2,"pageCount":10,"offsetPpm":100,"updatedAt":2000,"z":"b"}'
        self.assertEqual(merge_reading_anchor(tie_a, tie_b), tie_b)
        self.assertEqual(merge_reading_anchor(tie_b, tie_a), tie_b)
        self.assertEqual(merge_reading_anchor(tie_a, tie_a), tie_a)

        self.assertEqual(merge_reading_anchor("bad-json", older), older)
        self.assertEqual(merge_reading_anchor(older, "bad-json"), older)
        self.assertIsNone(merge_reading_anchor("bad-json", None))

        # UTF-16-BE tie-break matches Kotlin/JS: U+E000 (0xE000) beats U+1F600 (0xD83D 0xDE00),
        # which reverses Python's default Unicode code-point comparison.
        emoji_tie = '{"chapterUrl":"/ch/1","page":2,"pageCount":10,"offsetPpm":100,"updatedAt":2000,"z":"\U0001f600"}'
        pua_tie = '{"chapterUrl":"/ch/1","page":2,"pageCount":10,"offsetPpm":100,"updatedAt":2000,"z":"\ue000"}'
        self.assertGreater(emoji_tie, pua_tie)  # sanity check: Python str order differs
        self.assertGreater(compare_reading_anchor_raw(pua_tie, emoji_tie), 0)
        self.assertTrue(is_reading_anchor_newer(pua_tie, emoji_tie))
        self.assertFalse(is_reading_anchor_newer(emoji_tie, pua_tie))
        self.assertEqual(merge_reading_anchor(emoji_tie, pua_tie), pua_tie)
        self.assertEqual(merge_reading_anchor(pua_tie, emoji_tie), pua_tie)

    def test_merge_windows_with_remote_is_independent_of_manga_and_chapter_clocks(self) -> None:
        pc_newer_anchor = _anchor(page=4, offset_ppm=750_000, updated_at=9000)
        android_older_anchor = _anchor(page=1, offset_ppm=100_000, updated_at=5000)
        pc_env = SyncEnvelopeV1(
            manga=[
                SyncMangaV1(
                    source=10,
                    url="/m/1",
                    title="Old Title",
                    updatedAt=100,
                    chapters=[SyncChapterV1(url="/ch/1", lastPageRead=1, lastModifiedAt=100)],
                    readingAnchor=pc_newer_anchor,
                )
            ]
        )
        android_env = SyncEnvelopeV1(
            manga=[
                SyncMangaV1(
                    source=10,
                    url="/m/1",
                    title="New Title",
                    updatedAt=50_000,
                    chapters=[SyncChapterV1(url="/ch/1", lastPageRead=4, lastModifiedAt=50_000)],
                    readingAnchor=android_older_anchor,
                )
            ]
        )
        merged = merge_windows_with_remote(pc_env, android_env, now_ms=60_000)
        m = merged.manga[0]
        # PC's newer readingAnchor survives even though Android has newer manga & chapter clocks.
        self.assertEqual(m.readingAnchor, pc_newer_anchor)
        self.assertEqual(m.title, "New Title")
        self.assertEqual(m.updatedAt, 50_000)
        self.assertEqual(m.chapters[0].lastModifiedAt, 50_000)

        # Reverse: Android's newer anchor wins even when PC has newer manga/chapter clocks.
        pc_old = SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/1", updatedAt=99_000, readingAnchor=android_older_anchor)])
        android_new = SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/1", updatedAt=100, readingAnchor=pc_newer_anchor)])
        self.assertEqual(merge_windows_with_remote(pc_old, android_new, now_ms=100_000).manga[0].readingAnchor, pc_newer_anchor)

        # Symmetric across 3-way reduce_envelopes.
        third_anchor = _anchor(page=5, offset_ppm=10_000, updated_at=9000, note="z")
        e1 = SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/1", readingAnchor=android_older_anchor)])
        e2 = SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/1", readingAnchor=pc_newer_anchor)])
        e3 = SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/1", readingAnchor=third_anchor)])
        self.assertEqual(reduce_envelopes([e1, e2, e3]).manga[0].readingAnchor, third_anchor)
        self.assertEqual(reduce_envelopes([e3, e1, e2]).manga[0].readingAnchor, third_anchor)
        self.assertEqual(merge_envelopes(e1, e2, now_ms=10_000).manga[0].readingAnchor, pc_newer_anchor)


class TestReadingAnchorSuwayomiBridge(unittest.TestCase):
    def test_parse_meta_picks_best_valid_and_tracks_known_flag(self) -> None:
        older = _anchor(offset_ppm=100, updated_at=1000)
        newer = _anchor(offset_ppm=200, updated_at=2000)
        node = _manga_node(
            newer,
            extra_meta=[
                {"key": READING_ANCHOR_META_KEY, "value": "corrupt"},
                {"key": READING_ANCHOR_META_KEY, "value": older},
            ],
        )
        raw, ts, known = parse_reading_anchor_meta(node)
        self.assertEqual((raw, ts, known), (newer, 2000, True))

        # Corrupt-only value is ignored, but known stays True so remote can repair it.
        corrupt_node = _manga_node("not-json")
        self.assertEqual(parse_reading_anchor_meta(corrupt_node), (None, 0, True))

        # UTF-16-BE tie-break in meta parsing and planning matches Kotlin/JS.
        emoji_tie = '{"chapterUrl":"/ch/1","page":2,"pageCount":10,"offsetPpm":100,"updatedAt":2000,"z":"\U0001f600"}'
        pua_tie = '{"chapterUrl":"/ch/1","page":2,"pageCount":10,"offsetPpm":100,"updatedAt":2000,"z":"\ue000"}'
        self.assertEqual(
            parse_reading_anchor_meta(
                _manga_node(emoji_tie, extra_meta=[{"key": READING_ANCHOR_META_KEY, "value": pua_tie}])
            ),
            (pua_tie, 2000, True),
        )
        self.assertEqual(
            plan_reading_anchor_updates(
                _library(_manga_node(emoji_tie)),
                SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/orchard", readingAnchor=pua_tie)]),
            ),
            [(44, pua_tie)],
        )
        self.assertEqual(
            plan_reading_anchor_updates(
                _library(_manga_node(pua_tie)),
                SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/orchard", readingAnchor=emoji_tie)]),
            ),
            [],
        )

        # Absent meta list -> known=False.
        no_meta_node = _manga_node(None, meta_reported=False)
        self.assertEqual(parse_reading_anchor_meta(no_meta_node), (None, 0, False))

    def test_export_does_not_bump_manga_or_chapter_clocks_on_offset_change_alone(self) -> None:
        first_anchor = _anchor(page=2, offset_ppm=100_000, updated_at=5000)
        lib1 = _library(_manga_node(first_anchor, last_page_read=2))
        env1 = build_local_envelope(lib1, snapshot=None, now_ms=10_000, device_id="pc")
        snap1 = build_snapshot_from_library(lib1, synced_at_ms=10_000, merged_envelope=env1)

        # Only offsetPpm and anchor updatedAt change; manga metadata & chapter read state stay identical.
        second_anchor = _anchor(page=2, offset_ppm=820_000, updated_at=20_000)
        lib2 = _library(_manga_node(second_anchor, last_page_read=2))
        env2 = build_local_envelope(lib2, snapshot=snap1, now_ms=30_000, device_id="pc")

        self.assertEqual(env2.manga[0].readingAnchor, second_anchor)
        self.assertEqual(env2.manga[0].updatedAt, env1.manga[0].updatedAt)
        self.assertEqual(env2.manga[0].chapters[0].lastModifiedAt, env1.manga[0].chapters[0].lastModifiedAt)
        self.assertFalse(envelopes_content_equal(env1, env2))

        # Corrupt local meta is never exported.
        bad_env = build_local_envelope(_library(_manga_node("invalid")), snapshot=None, now_ms=10_000)
        self.assertIsNone(bad_env.manga[0].readingAnchor)

    def test_plan_guards_writebacks_and_skips_unknown_deleted_or_vault(self) -> None:
        old_a = _anchor(offset_ppm=100, updated_at=1000)
        new_a = _anchor(offset_ppm=200, updated_at=2000)
        tie_low = '{"chapterUrl":"/ch/1","page":2,"pageCount":10,"offsetPpm":200,"updatedAt":2000,"k":"a"}'
        tie_high = '{"chapterUrl":"/ch/1","page":2,"pageCount":10,"offsetPpm":200,"updatedAt":2000,"k":"b"}'

        # Older remote must NOT overwrite newer local.
        self.assertEqual(
            plan_reading_anchor_updates(_library(_manga_node(new_a)), SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/orchard", readingAnchor=old_a)])),
            [],
        )
        # Equal anchor -> no write.
        self.assertEqual(
            plan_reading_anchor_updates(_library(_manga_node(new_a)), SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/orchard", readingAnchor=new_a)])),
            [],
        )
        # Tie -> only lexicographically greater raw string writes.
        self.assertEqual(
            plan_reading_anchor_updates(_library(_manga_node(tie_low)), SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/orchard", readingAnchor=tie_high)])),
            [(44, tie_high)],
        )
        self.assertEqual(
            plan_reading_anchor_updates(_library(_manga_node(tie_high)), SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/orchard", readingAnchor=tie_low)])),
            [],
        )
        # Corrupt local anchor gets repaired by valid remote.
        self.assertEqual(
            plan_reading_anchor_updates(_library(_manga_node("{corrupt")), SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/orchard", readingAnchor=old_a)])),
            [(44, old_a)],
        )
        # Missing meta list (unknown) skipped.
        self.assertEqual(
            plan_reading_anchor_updates(_library(_manga_node(None, meta_reported=False)), SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/m/orchard", readingAnchor=new_a)])),
            [],
        )
        # Deleted manga skipped.
        self.assertEqual(
            plan_reading_anchor_updates(
                _library(_manga_node(None)),
                SyncEnvelopeV1(
                    manga=[SyncMangaV1(source=10, url="/m/orchard", readingAnchor=new_a)],
                    deletedManga=[SyncMangaTombstoneV1(source=10, url="/m/orchard", deletedAt=9999)],
                ),
            ),
            [],
        )
        # Vault manga skipped when windows_vault_enabled=False.
        vault_env = SyncEnvelopeV1(
            categories=[SyncCategoryV1(name="Private", isHiddenVault=True, updatedAt=100)],
            manga=[SyncMangaV1(source=10, url="/m/orchard", categories=["Private"], readingAnchor=new_a)],
        )
        self.assertEqual(plan_reading_anchor_updates(_library(_manga_node(None, categories=["Private"])), vault_env), [])
        self.assertEqual(
            plan_reading_anchor_updates(_library(_manga_node(None, categories=["Private"])), vault_env, windows_vault_enabled=True),
            [(44, new_a)],
        )

    def test_apply_plan_writes_anchor_on_unchanged_state_and_first_restore(self) -> None:
        remote_anchor = _anchor(chapter_url="/ch/1", page=6, page_count=10, offset_ppm=444_444, updated_at=7777)
        # Unchanged library (no chapter/category/favorite diffs), only readingAnchor differs.
        lib = _library(_manga_node(None, last_page_read=2))
        merged = SyncEnvelopeV1(
            manga=[
                SyncMangaV1(
                    source=10,
                    url="/m/orchard",
                    title="Clockwork Orchard",
                    favorite=True,
                    chapters=[SyncChapterV1(url="/ch/1", name="Chapter 1", lastPageRead=2, sourceOrder=0)],
                    readingAnchor=remote_anchor,
                )
            ]
        )
        plan = plan_suwayomi_updates(lib, merged)
        self.assertEqual(plan.chapter_updates, [])
        self.assertEqual(plan.manga_in_library_updates, [])
        self.assertEqual(plan.reading_anchor_updates, [(44, remote_anchor)])

        calls: list[tuple[str, dict[str, object] | None]] = []

        def caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            calls.append((query, variables))
            if "TachiMeowmiMangaReadingAnchor" in query:
                return {"manga": {"id": 44, "meta": []}}
            return {}

        client = SuwayomiClient(graphql_caller=caller)
        counts = client.apply_plan(lib, plan)
        self.assertEqual(counts["readingAnchorsUpdated"], 1)
        self.assertEqual(counts["readingAnchorsSkipped"], 0)
        self.assertEqual(counts["readingAnchorsFailed"], 0)
        self.assertEqual(len(calls), 2)
        self.assertIn("TachiMeowmiMangaReadingAnchor", calls[0][0])
        self.assertEqual(calls[0][1], {"id": 44})
        self.assertIn("setMangaMeta", calls[1][0])
        self.assertEqual(
            calls[1][1],
            {"input": {"meta": {"mangaId": 44, "key": READING_ANCHOR_META_KEY, "value": remote_anchor}}},
        )

        # First restore: before import the manga is absent (queued for import, no anchor write yet);
        # after import + refetch the anchor is planned and written immediately.
        empty_lib = _library()
        pre_plan = plan_suwayomi_updates(empty_lib, merged)
        self.assertEqual(len(pre_plan.missing_manga_to_import), 1)
        self.assertEqual(pre_plan.reading_anchor_updates, [])

        restored_lib = _library(_manga_node(None, last_page_read=2))
        post_plan = plan_suwayomi_updates(restored_lib, merged)
        self.assertEqual(post_plan.reading_anchor_updates, [(44, remote_anchor)])

        # Round-trip after write produces zero further updates.
        synced_lib = _library(_manga_node(remote_anchor, last_page_read=2))
        local_env = build_local_envelope(synced_lib, snapshot=None, now_ms=9000, device_id="pc")
        round_merged = merge_windows_with_remote(local_env, merged, now_ms=9500, device_id="pc")
        self.assertEqual(plan_suwayomi_updates(synced_lib, round_merged).reading_anchor_updates, [])

    def test_apply_plan_rereads_meta_and_skips_mid_sync_newer_or_unknown(self) -> None:
        pre_anchor = _anchor(page=1, offset_ppm=100_000, updated_at=1000)
        planned_anchor = _anchor(page=3, offset_ppm=300_000, updated_at=5000)
        mid_sync_newer = _anchor(page=4, offset_ppm=800_000, updated_at=9000)
        emoji_tie = '{"chapterUrl":"/ch/1","page":2,"pageCount":10,"offsetPpm":100,"updatedAt":5000,"z":"\U0001f600"}'
        pua_tie = '{"chapterUrl":"/ch/1","page":2,"pageCount":10,"offsetPpm":100,"updatedAt":5000,"z":"\ue000"}'

        # Pre-apply snapshot has old anchor, so planner queues planned_anchor.
        lib = _library(_manga_node(pre_anchor, last_page_read=1))
        plan = SuwayomiApplyPlan(
            chapter_updates=[{"id": 1001, "isRead": False, "isBookmarked": False, "lastPageRead": 3}],
            reading_anchor_updates=[
                (44, planned_anchor),
                (45, planned_anchor),
                (46, emoji_tie),
                (47, pua_tie),
            ],
        )

        # Simulate reader scrolling further while chapter_updates executes, plus unknown/tie states.
        fresh_responses: dict[int, dict[str, object]] = {
            44: {"manga": {"id": 44, "meta": [{"key": READING_ANCHOR_META_KEY, "value": mid_sync_newer}]}},
            45: {"manga": {"id": 45}},  # missing meta list -> unknown
            46: {"manga": {"id": 46, "meta": [{"key": READING_ANCHOR_META_KEY, "value": pua_tie}]}},  # loses UTF-16 tie
            47: {"manga": {"id": 47, "meta": [{"key": READING_ANCHOR_META_KEY, "value": emoji_tie}]}},  # wins UTF-16 tie
        }
        calls: list[tuple[str, dict[str, object] | None]] = []

        def caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            calls.append((query, variables))
            if "TachiMeowmiMangaReadingAnchor" in query and isinstance(variables, dict):
                return fresh_responses[int(variables["id"])]
            return {}

        client = SuwayomiClient(graphql_caller=caller)
        counts = client.apply_plan(lib, plan)
        self.assertEqual(counts["chaptersUpdated"], 1)
        self.assertEqual(counts["readingAnchorsUpdated"], 1)
        self.assertEqual(counts["readingAnchorsSkipped"], 3)
        self.assertEqual(counts["readingAnchorsFailed"], 0)
        set_calls = [v for q, v in calls if "setMangaMeta" in q]
        self.assertEqual(
            set_calls,
            [{"input": {"meta": {"mangaId": 47, "key": READING_ANCHOR_META_KEY, "value": pua_tie}}}],
        )
        # Re-read happens after updateChapters and before setMangaMeta.
        op_order = [
            "updateChapters" if "updateChapters" in q else ("reread" if "TachiMeowmiMangaReadingAnchor" in q else "set")
            for q, _ in calls
        ]
        self.assertEqual(op_order, ["updateChapters", "reread", "reread", "reread", "reread", "set"])

    def test_set_reading_anchor_validation_and_apply_plan_error_resilience(self) -> None:
        calls: list[tuple[str, dict[str, object] | None]] = []

        def ok_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            calls.append((query, variables))
            return {}

        client = SuwayomiClient(graphql_caller=ok_caller)
        with self.assertRaises(ValueError):
            client.set_reading_anchor(44, "not-json")
        with self.assertRaises(ValueError):
            client.set_reading_anchor(44, "x" * (READING_ANCHOR_MAX_LENGTH + 1))
        self.assertEqual(calls, [])

        def failing_caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            if "TachiMeowmiMangaReadingAnchor" in query and isinstance(variables, dict):
                if variables["id"] == 46:
                    return {"manga": {"id": 46, "meta": []}}
                raise SuwayomiError("reread boom")
            raise SuwayomiError("write boom")

        fail_client = SuwayomiClient(graphql_caller=failing_caller)
        counts = fail_client.apply_plan(
            _library(_manga_node(None)),
            SuwayomiApplyPlan(reading_anchor_updates=[(44, _anchor()), (45, "bad"), (46, _anchor())]),
        )
        self.assertEqual(counts["readingAnchorsUpdated"], 0)
        self.assertEqual(counts["readingAnchorsSkipped"], 0)
        self.assertEqual(counts["readingAnchorsFailed"], 3)


if __name__ == "__main__":
    unittest.main()
