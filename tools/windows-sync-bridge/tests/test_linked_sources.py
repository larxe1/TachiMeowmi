"""Offline unit tests for linked sources in the TachiMeowmi Windows sync bridge.

A title can be read from several sources. The desktop app keeps a title's links in the entry's notes
on the manga engine; the bridge carries them to and from the sync file. Every source and title name
here is invented.
"""

from __future__ import annotations

import json
from pathlib import Path
import sys
import unittest

BRIDGE_DIR = Path(__file__).resolve().parent.parent
if str(BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(BRIDGE_DIR))

from suwayomi_client import (  # noqa: E402
    LINKED_SOURCES_META_KEY,
    SuwayomiClient,
    SuwayomiLibraryData,
    build_local_envelope,
    parse_library_response,
    plan_linked_source_updates,
)
from sync_merger import (  # noqa: E402
    SyncEnvelopeV1,
    SyncPanelBookmarkV1,
    SyncUnifiedWorkV1,
    SyncWorkSourceV1,
    SyncWorkTombstoneV1,
    merge_windows_with_remote,
)

PRIORITY = "WATERFALL_FAILOVER"
SPREAD = "SPREAD_ANTI_THROTTLE"
# A real source id is a 64-bit number, larger than a JavaScript number can hold exactly.
BIG_SOURCE = 7054823493563310336
OWN = (10, "/m/orchard")
BACKUP = (BIG_SOURCE, "/series/orchard")
THIRD = (30, "/t/orchard")


def _note(
    sources: list[tuple[int, str]],
    at: int = 5000,
    mode: str = PRIORITY,
    check_all: bool = False,
    gone: list[tuple[int, str, int]] | None = None,
) -> str:
    """A note as the desktop app writes it."""
    return json.dumps(
        {
            "v": 1,
            "at": at,
            "mode": mode,
            "all": check_all,
            "src": [{"s": str(s), "u": u, "t": "Clockwork Orchard"} for s, u in sources],
            "gone": [{"s": str(s), "u": u, "at": gone_at} for s, u, gone_at in (gone or [])],
        }
    )


def _library(note: str | None, *, notes_reported: bool = True) -> SuwayomiLibraryData:
    """A library holding the one title, with `note` as its links (None for a title never linked)."""
    node: dict[str, object] = {
        "id": 44,
        "sourceId": str(OWN[0]),
        "url": OWN[1],
        "title": "Clockwork Orchard",
        "inLibrary": True,
        "inLibraryAt": "1700000000",
        "categories": {"nodes": []},
        "chapters": {"totalCount": 0, "pageInfo": {"hasNextPage": False, "endCursor": None}, "nodes": []},
        "trackRecords": {"nodes": []},
    }
    if notes_reported:
        node["meta"] = [{"key": "unrelated", "value": "x"}]
        if note is not None:
            node["meta"].append({"key": LINKED_SOURCES_META_KEY, "value": note})  # type: ignore[union-attr]
    return parse_library_response([], [node])


def _work(
    sources: list[tuple[int, str]],
    at: int,
    mode: str = PRIORITY,
    check_all: bool = False,
    titles: bool = False,
) -> SyncUnifiedWorkV1:
    """A title's links as the sync file carries them, keyed by the title's own entry."""
    return SyncUnifiedWorkV1(
        primarySource=OWN[0],
        primaryUrl=OWN[1],
        downloadMode=mode,
        checkAllSources=check_all,
        updatedAt=at,
        sources=[
            SyncWorkSourceV1(source=s, url=u, priority=i, extra={"title": "Clockwork Orchard"} if titles else {})
            for i, (s, u) in enumerate(sources)
        ],
    )


def _envelope(
    works: list[SyncUnifiedWorkV1] | None = None,
    removed: list[tuple[int, str, int]] | None = None,
) -> SyncEnvelopeV1:
    return SyncEnvelopeV1(
        unifiedWorks=works or [],
        deletedUnifiedWorks=[
            SyncWorkTombstoneV1(primarySource=s, primaryUrl=u, deletedAt=at) for s, u, at in (removed or [])
        ],
    )


def _sources(work: SyncUnifiedWorkV1) -> list[tuple[int, str]]:
    return [(s.source, s.url) for s in sorted(work.sources, key=lambda s: s.priority)]


def _written(update: tuple[int, str]) -> dict[str, object]:
    manga_id, note = update
    return {"manga": manga_id, **json.loads(note)}


class TestLinkedSourcesFromThePc(unittest.TestCase):
    """What this PC reports: its own links, and the removals it wrote down."""

    def test_the_pc_reads_its_links_from_the_note_and_uploads_them(self) -> None:
        library = _library(_note([OWN, BACKUP], at=5000, mode=SPREAD, check_all=True))
        manga = library.mangas[0]
        self.assertTrue(manga.linked_sources_known)
        self.assertEqual(manga.linked_sources.sources[1], (BIG_SOURCE, "/series/orchard", "Clockwork Orchard"))

        env = build_local_envelope(library, snapshot=None, now_ms=9000, device_id="pc")
        self.assertEqual(len(env.unifiedWorks), 1)
        work = env.unifiedWorks[0]
        self.assertEqual((work.primarySource, work.primaryUrl), OWN)
        # When the links last changed, not when this sync ran.
        self.assertEqual(work.updatedAt, 5000)
        self.assertEqual((work.downloadMode, work.checkAllSources), (SPREAD, True))
        # The title's own entry comes first; the 64-bit source id is carried exactly.
        self.assertEqual([(s.source, s.url, s.priority) for s in work.sources], [(*OWN, 0), (*BACKUP, 1)])
        # The title travels with each source, so a device that never saw it can search for it.
        self.assertEqual(work.sources[1].to_dict()["title"], "Clockwork Orchard")
        self.assertEqual(env.deletedUnifiedWorks, [])

    def test_a_title_that_was_never_linked_reports_nothing(self) -> None:
        for library in (_library(None), _library("not json"), _library(None, notes_reported=False)):
            env = build_local_envelope(library, snapshot=None, now_ms=9000, device_id="pc")
            self.assertEqual((env.unifiedWorks, env.deletedUnifiedWorks), ([], []))
        self.assertTrue(_library(None).mangas[0].linked_sources_known)
        self.assertTrue(_library("not json").mangas[0].linked_sources_known)
        # The engine did not report the entry's notes at all: unknown, not "no links".
        self.assertFalse(_library(None, notes_reported=False).mangas[0].linked_sources_known)

    def test_a_note_written_for_another_entry_is_not_this_titles_links(self) -> None:
        env = build_local_envelope(_library(_note([BACKUP, THIRD])), snapshot=None, now_ms=9000, device_id="pc")
        self.assertEqual((env.unifiedWorks, env.deletedUnifiedWorks), ([], []))

    def test_ended_links_and_a_retired_entry_are_sent_as_removals(self) -> None:
        # The title was unlinked at 7000. Before that, at 6500, it took over from an older entry.
        library = _library(_note([], at=7000, gone=[(10, "/m/old-entry", 6500)]))
        env = build_local_envelope(library, snapshot=None, now_ms=9000, device_id="pc")
        self.assertEqual(env.unifiedWorks, [])
        self.assertEqual(
            [(tb.primarySource, tb.primaryUrl, tb.deletedAt) for tb in env.deletedUnifiedWorks],
            [(10, "/m/old-entry", 6500), (*OWN, 7000)],
        )

    def test_a_linked_title_still_retires_the_entry_it_took_over_from(self) -> None:
        library = _library(_note([OWN, BACKUP], at=7000, gone=[(10, "/m/old-entry", 7000)]))
        env = build_local_envelope(library, snapshot=None, now_ms=9000, device_id="pc")
        self.assertEqual(_sources(env.unifiedWorks[0]), [OWN, BACKUP])
        self.assertEqual(
            [(tb.primarySource, tb.primaryUrl, tb.deletedAt) for tb in env.deletedUnifiedWorks],
            [(10, "/m/old-entry", 7000)],
        )


class TestLinkedSourcesMerge(unittest.TestCase):
    """The PC's links and the phone's are merged; the phone's are no longer simply copied."""

    def test_a_link_made_on_the_pc_reaches_the_sync_file(self) -> None:
        bookmark = SyncPanelBookmarkV1(bookmarkKey="kept", source=10, mangaUrl=OWN[1], chapterUrl="/c/1", createdAt=1)
        phone = SyncEnvelopeV1(panelBookmarks=[bookmark])
        merged = merge_windows_with_remote(_envelope([_work([OWN, BACKUP], at=5000)]), phone, now_ms=9000)
        self.assertEqual([_sources(w) for w in merged.unifiedWorks], [[OWN, BACKUP]])
        # What only the phone keeps is still carried through untouched.
        self.assertEqual([b.bookmarkKey for b in merged.panelBookmarks], ["kept"])

    def test_the_later_change_to_a_titles_links_wins_whichever_side_made_it(self) -> None:
        phone_later = merge_windows_with_remote(
            _envelope([_work([OWN, BACKUP], at=5000)]),
            _envelope([_work([OWN, THIRD, BACKUP], at=6000, mode=SPREAD)]),
            now_ms=9000,
        )
        self.assertEqual(_sources(phone_later.unifiedWorks[0]), [OWN, THIRD, BACKUP])
        self.assertEqual(phone_later.unifiedWorks[0].downloadMode, SPREAD)

        pc_later = merge_windows_with_remote(
            _envelope([_work([OWN, BACKUP], at=7000)]),
            _envelope([_work([OWN, THIRD, BACKUP], at=6000, mode=SPREAD)]),
            now_ms=9000,
        )
        self.assertEqual(_sources(pc_later.unifiedWorks[0]), [OWN, BACKUP])
        self.assertEqual(pc_later.unifiedWorks[0].updatedAt, 7000)

    def test_unlinking_on_the_pc_removes_the_links_everywhere(self) -> None:
        merged = merge_windows_with_remote(
            _envelope(removed=[(*OWN, 7000)]),
            _envelope([_work([OWN, BACKUP], at=5000)]),
            now_ms=9000,
        )
        self.assertEqual(merged.unifiedWorks, [])
        self.assertEqual(
            [(tb.primarySource, tb.primaryUrl, tb.deletedAt) for tb in merged.deletedUnifiedWorks],
            [(*OWN, 7000)],
        )

    # Control: a PC that says nothing about a title must not remove the phone's links.
    def test_a_pc_with_no_links_for_a_title_leaves_the_phones_links_alone(self) -> None:
        merged = merge_windows_with_remote(_envelope(), _envelope([_work([OWN, BACKUP], at=5000)]), now_ms=9000)
        self.assertEqual([_sources(w) for w in merged.unifiedWorks], [[OWN, BACKUP]])
        self.assertEqual(merged.deletedUnifiedWorks, [])

    def test_links_made_again_after_a_removal_survive_it(self) -> None:
        merged = merge_windows_with_remote(
            _envelope([_work([OWN, BACKUP], at=8000)]),
            _envelope(removed=[(*OWN, 6000)]),
            now_ms=9000,
        )
        self.assertEqual([_sources(w) for w in merged.unifiedWorks], [[OWN, BACKUP]])
        self.assertEqual(merged.deletedUnifiedWorks, [])

    def test_a_name_only_the_older_side_knows_is_kept_with_the_newer_links(self) -> None:
        # The PC named its links; the phone changed them later and sent no names.
        merged = merge_windows_with_remote(
            _envelope([_work([OWN, BACKUP], at=5000, titles=True)]),
            _envelope([_work([OWN, THIRD, BACKUP], at=6000)]),
            now_ms=9000,
        )
        work = merged.unifiedWorks[0]
        self.assertEqual(_sources(work), [OWN, THIRD, BACKUP])
        self.assertEqual(
            [s.extra.get("title") for s in sorted(work.sources, key=lambda s: s.priority)],
            ["Clockwork Orchard", None, "Clockwork Orchard"],
        )


class TestLinkedSourcesToThePc(unittest.TestCase):
    """What is written to the engine after a merge."""

    def test_a_link_made_on_the_phone_is_written_to_a_title_never_linked_here(self) -> None:
        merged = _envelope([_work([OWN, BACKUP], at=6000, mode=SPREAD, check_all=True, titles=True)])
        updates = plan_linked_source_updates(_library(None), merged)
        self.assertEqual(len(updates), 1)
        self.assertEqual(
            _written(updates[0]),
            {
                "manga": 44,
                "v": 1,
                "at": 6000,
                "mode": SPREAD,
                "all": True,
                "src": [
                    {"s": "10", "u": "/m/orchard", "t": "Clockwork Orchard"},
                    {"s": "7054823493563310336", "u": "/series/orchard", "t": "Clockwork Orchard"},
                ],
                "gone": [],
            },
        )

    def test_a_phone_that_sends_no_titles_still_links_and_the_pc_keeps_the_ones_it_knows(self) -> None:
        # An older phone build sends a link without the linked title's name.
        merged = _envelope([_work([OWN, BACKUP, THIRD], at=6000)])
        fresh = _written(plan_linked_source_updates(_library(None), merged)[0])
        self.assertEqual(
            fresh["src"],
            [
                # The title's own name is known here; the others are searched for under it.
                {"s": "10", "u": "/m/orchard", "t": "Clockwork Orchard"},
                {"s": "7054823493563310336", "u": "/series/orchard"},
                {"s": "30", "u": "/t/orchard"},
            ],
        )
        known = _written(plan_linked_source_updates(_library(_note([OWN, BACKUP], at=5000)), merged)[0])
        self.assertEqual(
            known["src"][1],
            {"s": "7054823493563310336", "u": "/series/orchard", "t": "Clockwork Orchard"},
        )

    def test_links_already_the_same_are_not_written_again(self) -> None:
        merged = _envelope([_work([OWN, BACKUP], at=5000)])
        self.assertEqual(plan_linked_source_updates(_library(_note([OWN, BACKUP], at=5000)), merged), [])

    def test_a_newer_merge_is_written_even_when_only_its_time_differs(self) -> None:
        # The time must follow, so a later change on this PC is stamped after it and is not lost.
        merged = _envelope([_work([OWN, BACKUP], at=6000)])
        updates = plan_linked_source_updates(_library(_note([OWN, BACKUP], at=5000)), merged)
        self.assertEqual(_written(updates[0])["at"], 6000)

    def test_a_reorder_or_setting_settled_at_the_same_moment_is_written(self) -> None:
        local = _library(_note([OWN, BACKUP, THIRD], at=5000))
        reordered = plan_linked_source_updates(local, _envelope([_work([OWN, THIRD, BACKUP], at=5000)]))
        self.assertEqual(
            [s["u"] for s in _written(reordered[0])["src"]],
            ["/m/orchard", "/t/orchard", "/series/orchard"],
        )
        spread = plan_linked_source_updates(local, _envelope([_work([OWN, BACKUP, THIRD], at=5000, mode=SPREAD)]))
        self.assertEqual(_written(spread[0])["mode"], SPREAD)

    def test_the_pcs_own_later_links_are_never_replaced_by_older_ones(self) -> None:
        merged = _envelope([_work([OWN, THIRD], at=5000)])
        self.assertEqual(plan_linked_source_updates(_library(_note([OWN, BACKUP], at=7000)), merged), [])
        # The same holds for links that were ended here after the merged ones were made.
        self.assertEqual(plan_linked_source_updates(_library(_note([], at=7000)), merged), [])

    def test_a_later_removal_ends_the_links_here_and_keeps_what_this_pc_retired(self) -> None:
        local = _library(_note([OWN, BACKUP], at=5000, mode=SPREAD, gone=[(10, "/m/old-entry", 4000)]))
        updates = plan_linked_source_updates(local, _envelope(removed=[(*OWN, 7000)]))
        self.assertEqual(
            _written(updates[0]),
            {
                "manga": 44,
                "v": 1,
                "at": 7000,
                "mode": SPREAD,
                "all": False,
                "src": [],
                "gone": [{"s": "10", "u": "/m/old-entry", "at": 4000}],
            },
        )

    def test_links_are_kept_unless_a_later_removal_says_otherwise(self) -> None:
        local = _library(_note([OWN, BACKUP], at=5000))
        # The other side does not mention the title at all.
        self.assertEqual(plan_linked_source_updates(local, _envelope()), [])
        # A removal from before the links were made.
        self.assertEqual(plan_linked_source_updates(local, _envelope(removed=[(*OWN, 4000)])), [])
        # A removal for a title that has no links here has nothing to end.
        self.assertEqual(plan_linked_source_updates(_library(None), _envelope(removed=[(*OWN, 7000)])), [])

    def test_a_title_whose_notes_were_not_reported_is_left_alone(self) -> None:
        merged = _envelope([_work([OWN, BACKUP], at=6000)])
        self.assertEqual(plan_linked_source_updates(_library(None, notes_reported=False), merged), [])
        # So is a title that is not in this PC's library.
        self.assertEqual(plan_linked_source_updates(SuwayomiLibraryData(mangas=[]), merged), [])

    def test_a_phone_list_without_the_titles_own_entry_still_puts_it_first(self) -> None:
        merged = _envelope([_work([THIRD, BACKUP], at=6000)])
        updates = plan_linked_source_updates(_library(None), merged)
        self.assertEqual(
            [s["u"] for s in _written(updates[0])["src"]],
            ["/m/orchard", "/t/orchard", "/series/orchard"],
        )

    def test_a_list_with_nothing_but_the_titles_own_entry_is_not_a_link(self) -> None:
        self.assertEqual(plan_linked_source_updates(_library(None), _envelope([_work([OWN], at=6000)])), [])

    def test_the_phone_unlinking_its_last_source_ends_the_links_here(self) -> None:
        # The phone keeps the title with nothing linked to it and sends no removal.
        local = _library(_note([OWN, BACKUP], at=5000, mode=SPREAD))
        updates = plan_linked_source_updates(local, _envelope([_work([OWN], at=7000)]))
        self.assertEqual(
            _written(updates[0]),
            {"manga": 44, "v": 1, "at": 7000, "mode": SPREAD, "all": False, "src": [], "gone": []},
        )

        # Control: a copy with nothing linked that is not later than this PC's links ends nothing.
        self.assertEqual(plan_linked_source_updates(local, _envelope([_work([OWN], at=5000)])), [])
        self.assertEqual(plan_linked_source_updates(local, _envelope([_work([OWN], at=4000)])), [])

    def test_links_ended_by_the_phone_stay_ended_on_the_next_sync(self) -> None:
        # The PC now reports the ended links as a removal of the same moment; the phone's copy of the
        # title, with nothing linked, is not older than it and survives. Nothing is written again.
        library = _library(_note([], at=7000))
        local = build_local_envelope(library, snapshot=None, now_ms=9000, device_id="pc")
        merged = merge_windows_with_remote(local, _envelope([_work([OWN], at=7000)]), now_ms=9500, device_id="pc")
        self.assertEqual([_sources(w) for w in merged.unifiedWorks], [[OWN]])
        self.assertEqual(plan_linked_source_updates(library, merged), [])

    def test_writing_links_stores_them_under_the_key_the_desktop_app_reads(self) -> None:
        calls: list[tuple[str, dict[str, object] | None]] = []

        def caller(query: str, variables: dict[str, object] | None) -> dict[str, object]:
            calls.append((query, variables))
            return {}

        SuwayomiClient(graphql_caller=caller).set_linked_sources(44, '{"v":1}')
        writes = [(q, v) for q, v in calls if "setMangaMeta" in q]
        self.assertEqual(len(writes), 1)
        self.assertEqual(
            writes[0][1],
            {"input": {"meta": {"mangaId": 44, "key": "meowmi.linkedSources", "value": '{"v":1}'}}},
        )

    def test_a_round_trip_through_the_sync_file_changes_nothing(self) -> None:
        # PC links -> sync file -> merged with a phone that agrees -> nothing to write back.
        library = _library(_note([OWN, BACKUP, THIRD], at=5000, mode=SPREAD, check_all=True))
        local = build_local_envelope(library, snapshot=None, now_ms=9000, device_id="pc")
        phone = SyncEnvelopeV1.from_dict(json.loads(json.dumps(local.to_dict())))
        merged = merge_windows_with_remote(local, phone, now_ms=9500, device_id="pc")
        self.assertEqual(plan_linked_source_updates(library, merged), [])


if __name__ == "__main__":
    unittest.main()
