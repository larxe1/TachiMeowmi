"""Offline activity sync tests. All GraphQL calls use injected fakes."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import unittest

BRIDGE_DIR = Path(__file__).resolve().parent.parent
if str(BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(BRIDGE_DIR))

from suwayomi_client import (  # noqa: E402
    ACTIVITY_META_KEY,
    SuwayomiApplyPlan,
    SuwayomiClient,
    SuwayomiError,
    build_local_envelope,
    build_snapshot_from_library,
    parse_library_response,
    plan_suwayomi_updates,
)
from sync_merger import (  # noqa: E402
    SyncCategoryV1,
    SyncEnvelopeV1,
    SyncMangaTombstoneV1,
    SyncMangaV1,
    decode_gzip_json,
    encode_gzip_json,
    envelopes_content_equal,
    merge_activity,
    merge_windows_with_remote,
    reduce_envelopes,
)

DAY = "2024-02-29"
A = "a" * 32
B = "b" * 32


def ledger(*rows):
    return json.dumps(rows, separators=(",", ":"))


def node(*values):
    return {
        "id": 44, "sourceId": "10", "url": "/work", "inLibrary": True,
        "categories": {"nodes": []},
        "meta": [{"key": "tachimeowmi.activityV1", "value": val} for val in values],
        "chapters": {"nodes": [{"id": 11, "url": "/chapter", "lastPageRead": 4}]},
    }


def envelope(activity, **kwargs):
    return SyncEnvelopeV1(manga=[SyncMangaV1(source=10, url="/work", activityV1=activity, **kwargs)])


class TestActivityWire(unittest.TestCase):
    def test_optional_strict_and_row_local_validation(self):
        old = SyncMangaV1.from_dict({"source": 10, "url": "/work", "future": 9})
        self.assertNotIn("activityV1", old.to_dict())
        self.assertEqual(old.to_dict()["future"], 9)
        for invalid in (None, 1, [], {}, "", "[", "{}", "[]", "[NaN]", "\ud800", "[" * 4000 + "]" * 4000):
            parsed = SyncMangaV1.from_dict({"source": 10, "url": "/work", "activityV1": invalid})
            self.assertNotIn("activityV1", parsed.to_dict())
            self.assertNotIn("activityV1", envelope(invalid).manga[0].to_dict())
        good = [["0001-01-01", A, 0, 0], [DAY, A, 10, 1], ["9999-12-31", B, 86_400_000, 100_000]]
        bad = [
            None, {}, [DAY, A, 1], [DAY, A, 123, 2, "/title"],
            ["2023-02-29", A, 99, 1], ["0000-01-01", A, 99, 1], ["2024-W02-1", A, 99, 1],
            ["20240229", A, 99, 1], [DAY, A.upper(), 99, 1], [DAY, "f" * 31, 99, 1],
            [DAY, "/title", 99, 1], [DAY, "z" * 32, 99, 1],
            [DAY, B, -1, 1], [DAY, B, 86_400_001, 1], [DAY, B, 1, 100_001], [DAY, B, 1, -1],
            [DAY, B, True, 1], [DAY, B, 1, False], [DAY, B, 1.0, 1], [DAY, B, 1, "1"],
        ]
        self.assertEqual(merge_activity(json.dumps(bad + good)), ledger(*good))

    def test_utf8_budget_and_latest_keys(self):
        one = ledger([DAY, A, 20, 2])
        exact = one.ljust(262_144)
        self.assertEqual(merge_activity(exact), one)
        self.assertIsNone(merge_activity(exact + " "))
        self.assertIsNone(merge_activity(one[:-1] + ',"' + "\u00e9" * 131_072 + '"]'))
        rows = [[DAY, f"{i:032x}", i, 0] for i in range(2050)]
        later = ["2024-03-01", "0" * 32, 1, 0]
        self.assertEqual(merge_activity(ledger(*reversed(rows)), ledger(later)), ledger(*rows[3:], later))

    def test_replay_symmetry_and_android_only_data(self):
        pc = envelope(ledger([DAY, A, 500, 1], [DAY, A, 400, 2]), updatedAt=1000)
        phone = envelope(
            ledger([DAY, B, 555, 0], [DAY, A, 50, 7]), updatedAt=10,
            viewerFlags=7, chapterFlags=11, notes="private note", extra={"future": [42]},
        )
        expected = ledger([DAY, A, 500, 7], [DAY, B, 555, 0])
        merged = merge_windows_with_remote(pc, phone, now_ms=2000)
        m = decode_gzip_json(encode_gzip_json(merged)).manga[0]
        self.assertEqual(m.activityV1, expected)
        self.assertEqual((m.updatedAt, m.viewerFlags, m.chapterFlags, m.notes), (1000, 7, 11, "private note"))
        self.assertEqual(m.extra, {"future": [42]})
        self.assertEqual(reduce_envelopes([phone, pc, phone, merged]).manga[0].activityV1, expected)
        self.assertEqual(merge_windows_with_remote(envelope(None), merged).manga[0].activityV1, expected)
        tomb = SyncEnvelopeV1(deletedManga=[SyncMangaTombstoneV1(source=10, url="/work", deletedAt=1001)])
        self.assertEqual(merge_windows_with_remote(merged, tomb).manga, [])


class TestActivityBridge(unittest.TestCase):
    def test_no_migration_or_clock_change(self):
        before = parse_library_response([], [node()])
        initial = build_local_envelope(before, snapshot=None, now_ms=1000)
        self.assertNotIn("activityV1", initial.manga[0].to_dict())
        snapshot = build_snapshot_from_library(before, synced_at_ms=1000, merged_envelope=initial)
        after = parse_library_response([], [node("bad", ledger([DAY, A, 100, 1]), ledger([DAY, A, 50, 2]))])
        current = build_local_envelope(after, snapshot=snapshot, now_ms=9000)
        self.assertEqual(current.manga[0].activityV1, ledger([DAY, A, 100, 2]))
        self.assertFalse(envelopes_content_equal(initial, current))
        current.manga[0].activityV1 = None
        self.assertTrue(envelopes_content_equal(initial, current))

    def test_no_plan_for_unknown_deleted_nonlibrary_or_vault(self):
        value = ledger([DAY, A, 123, 1])
        remote = envelope(value)
        for n in (node() | {"meta": None}, node() | {"meta": [{}]}, node() | {"inLibrary": False}):
            self.assertFalse(plan_suwayomi_updates(parse_library_response([], [n]), remote).activity_updates)
        local = parse_library_response([], [node()])
        remote.deletedManga = [SyncMangaTombstoneV1(source=10, url="/work", deletedAt=1)]
        self.assertFalse(plan_suwayomi_updates(local, remote).activity_updates)
        remote.deletedManga = []
        remote.categories = [SyncCategoryV1(name="Hidden", isHiddenVault=True)]
        remote.manga[0].categories = ["Public", "Hidden"]
        self.assertFalse(plan_suwayomi_updates(local, remote).activity_updates)
        enabled = plan_suwayomi_updates(local, remote, windows_vault_enabled=True)
        self.assertFalse(enabled.activity_updates)
        self.assertEqual(enabled.activity_withheld_categories, {"Hidden"})
        self.assertTrue(enabled.manga_category_updates)
        missing = plan_suwayomi_updates(parse_library_response([], []), remote, windows_vault_enabled=True)
        self.assertIsNone(missing.missing_manga_to_import[0].activityV1)
        self.assertEqual(remote.manga[0].activityV1, value)
        hidden = parse_library_response([], [node(value)])
        export = build_local_envelope(hidden, snapshot=None, now_ms=1000, hidden_manga_keys={"10|/work"})
        self.assertIsNone(export.manga[0].activityV1)

    def test_vault_activity_never_exported_or_imported_even_when_enabled(self):
        value = ledger([DAY, A, 100, 3])
        n = node(value) | {"categories": {"nodes": [{"name": "Public"}, {"name": "Hidden"}]}}
        local = parse_library_response([], [n])
        for enabled in (False, True):
            for guard in ({"hidden_category_names": {"Hidden"}}, {"hidden_manga_keys": {"10|/work"}}):
                export = build_local_envelope(local, snapshot=None, windows_vault_enabled=enabled, **guard)
                self.assertIsNone(export.manga[0].activityV1)
                self.assertEqual(export.manga[0].categories, ["Public", "Hidden"])
                fresh = envelope(ledger([DAY, B, 50, 1]))
                plan = plan_suwayomi_updates(local, fresh, windows_vault_enabled=enabled, **guard)
                self.assertFalse(plan.activity_updates)

    def test_windows_upload_strips_only_activity_after_remote_visibility_change(self):
        pc = envelope(ledger([DAY, A, 100, 3]), updatedAt=1)
        remote_value = ledger([DAY, B, 50, 1])
        for hidden, prior, favorite, extra in (
            (True, None, True, {}),
            (None, {"hiddenCategoryNames": ["Private"]}, True, {}),
            (None, {"hiddenMangaKeys": ["10|/work"]}, True, {}),
            (False, None, True, {"vaultAmbiguous": True}),
            (False, None, False, {}),
        ):
            phone = envelope(
                remote_value, updatedAt=2, favorite=favorite, categories=["Public", "Private"],
                viewerFlags=5, notes="retained", extra=extra,
            )
            phone.categories = [SyncCategoryV1(name="Private", isHiddenVault=hidden)]
            output = merge_windows_with_remote(pc, phone, prior_vault=prior)
            record = decode_gzip_json(encode_gzip_json(output)).manga[0]
            self.assertNotIn("activityV1", record.to_dict())
            self.assertEqual((record.favorite, record.viewerFlags, record.notes), (favorite, 5, "retained"))
            self.assertEqual(record.extra, extra)
            self.assertEqual(record.updatedAt, 2)
            self.assertEqual(phone.manga[0].activityV1, remote_value)
        self.assertIsNotNone(pc.manga[0].activityV1)

    def test_mid_sync_increases_are_joined_not_overwritten_and_replay_is_a_noop(self):
        local = parse_library_response([], [node(ledger([DAY, A, 100, 1]))])
        remote = envelope(ledger([DAY, A, 25, 3]))
        plan = plan_suwayomi_updates(local, remote)
        self.assertEqual(plan.activity_updates, [(44, ledger([DAY, A, 100, 3]))])
        live = node(ledger([DAY, A, 500, 2], [DAY, B, 10, 0])) | {"id": "44"}
        writes = []

        def caller(query, variables):
            if "setMangaMeta" in query:
                meta = variables["input"]["meta"]
                writes.append(meta)
                live["meta"] = [meta]
                return {}
            self.assertIn("TachiMeowmiMangaActivity", query)
            self.assertEqual(variables, {"id": 44})
            return {"manga": live}

        client = SuwayomiClient(graphql_caller=caller)
        self.assertEqual(client.apply_plan(local, plan)["activityUpdated"], 1)
        self.assertEqual(client.apply_plan(local, plan)["activitySkipped"], 1)
        expected = ledger([DAY, A, 500, 3], [DAY, B, 10, 0])
        self.assertEqual(writes, [{"mangaId": 44, "key": ACTIVITY_META_KEY, "value": expected}])
        self.assertFalse(plan_suwayomi_updates(parse_library_response([], [live]), remote).activity_updates)

    def test_fresh_unknown_removed_or_newly_locked_skip_and_failures_are_isolated(self):
        local = parse_library_response([], [node()])
        value = ledger([DAY, A, 100, 3])
        plan = SuwayomiApplyPlan(activity_updates=[(44, value)], activity_withheld_categories={"Hidden"})
        for response in (
            None, node() | {"meta": None}, node() | {"inLibrary": False}, node() | {"id": 45},
            node() | {"id": None}, node() | {"id": 44.0},
            node() | {"categories": None}, node() | {"categories": {"nodes": [{"name": "Hidden"}]}},
        ):
            def caller(query, variables):
                self.assertNotIn("setMangaMeta", query)
                return {"manga": response}

            self.assertEqual(SuwayomiClient(graphql_caller=caller).apply_plan(local, plan)["activitySkipped"], 1)

        def fail(query, variables):
            raise SuwayomiError("offline")

        plan.activity_updates.append((44, "not-json"))
        self.assertEqual(SuwayomiClient(graphql_caller=fail).apply_plan(local, plan)["activityFailed"], 2)


if __name__ == "__main__":
    unittest.main()
