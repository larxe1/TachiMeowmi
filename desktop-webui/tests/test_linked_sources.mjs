import test from 'node:test';
import assert from 'node:assert/strict';

import { arrangeChapters } from '../js/chapter-groups.js';
import {
    DOWNLOAD_MODE_PRIORITY,
    DOWNLOAD_MODE_SPREAD,
    LINKED_SOURCES_META_KEY,
    MAX_LINKED_SOURCES,
    clearedWork,
    hasSource,
    isLinked,
    linkSource,
    mergeLinkedChapters,
    migrateWork,
    migrationProgressPlan,
    moveSource,
    parseWork,
    pickDownloadCopies,
    progressMirrorPlan,
    serializeWork,
    setCheckAllSources,
    setDownloadMode,
    sourceKey,
    unlinkSource,
    workFromMeta,
} from '../js/linked-sources.js';

// Invented titles and sources. Source ids are as long as real ones: too long for a JavaScript number.
const INK = { sourceId: '7311264915123456789', url: '/title/versus', title: 'Versus' };
const PAPER = { sourceId: '2499283573021220255', url: '/series/versus-en', title: 'Versus (Paperlane)' };
const QUILL = { sourceId: '1024', url: '/q/versus', title: 'VERSUS' };

const ch = (id, number, extra = {}) => ({
    id, chapterNumber: number, sourceOrder: id, name: `Chapter ${number}`, isRead: false, isBookmarked: false,
    isDownloaded: false, lastPageRead: 0, scanlator: '', ...extra,
});
const ids = (list) => list.map((c) => c.id);

test('source ids survive a save and a read as text, never as a rounded number', () => {
    const work = linkSource(null, INK, PAPER, 1000);
    const saved = serializeWork(work);
    assert.match(saved, /"s":"7311264915123456789"/);
    const back = parseWork(saved);
    assert.deepEqual(back.sources.map((s) => s.sourceId), [INK.sourceId, PAPER.sourceId]);
    assert.equal(sourceKey(back.sources[0].sourceId, back.sources[0].url), `${INK.sourceId}|${INK.url}`);
});

test('a note is read back as it was saved, and anything unreadable is treated as no links', () => {
    let work = linkSource(null, INK, PAPER, 1000);
    work = setDownloadMode(work, DOWNLOAD_MODE_SPREAD, 2000);
    work = setCheckAllSources(work, true, 3000);
    assert.deepEqual(parseWork(serializeWork(work)), work);
    assert.deepEqual(workFromMeta([{ key: 'other', value: 'x' }, { key: LINKED_SOURCES_META_KEY, value: serializeWork(work) }]), work);

    for (const bad of [undefined, null, '', 'not json', '[]', '42', '"text"']) {
        assert.equal(parseWork(bad), null, `parseWork(${JSON.stringify(bad)})`);
    }
    assert.equal(workFromMeta(null), null);
    assert.equal(workFromMeta([]), null);

    // Entries without a usable source id or address are dropped, and a source is listed once.
    const messy = parseWork(JSON.stringify({ v: 1, at: 5, src: [
        { s: INK.sourceId, u: INK.url }, { s: 'abc', u: '/x' }, { s: '7', u: '' }, null, { s: INK.sourceId, u: INK.url },
    ] }));
    assert.deepEqual(messy.sources, [{ sourceId: INK.sourceId, url: INK.url, title: '' }]);
    assert.equal(messy.downloadMode, DOWNLOAD_MODE_PRIORITY);
    assert.equal(messy.checkAllSources, false);
});

test('linking adds a backup after the title own entry, once', () => {
    const first = linkSource(null, INK, PAPER, 1000);
    assert.equal(isLinked(first), true);
    assert.deepEqual(first.sources.map((s) => s.sourceId), [INK.sourceId, PAPER.sourceId]);
    assert.equal(first.updatedAt, 1000);
    assert.equal(hasSource(first, PAPER), true);
    assert.equal(hasSource(first, QUILL), false);

    assert.equal(linkSource(first, INK, PAPER, 2000), first, 'linking the same source again changes nothing');
    assert.equal(linkSource(first, INK, INK, 2000), first, 'the title cannot be its own backup');

    const second = linkSource(first, INK, QUILL, 2000);
    assert.deepEqual(second.sources.map((s) => s.title), ['Versus', 'Versus (Paperlane)', 'VERSUS']);
    assert.equal(second.updatedAt, 2000);

    let full = null;
    for (let i = 0; i < MAX_LINKED_SOURCES + 3; i += 1) {
        full = linkSource(full, INK, { sourceId: String(500 + i), url: `/b/${i}`, title: '' }, 3000 + i);
    }
    assert.equal(full.sources.length, MAX_LINKED_SOURCES);
});

test('every change carries a later stamp than the one it replaces, even with a clock that is behind', () => {
    const fromPhone = parseWork(JSON.stringify({ v: 1, at: 9_000, src: [
        { s: INK.sourceId, u: INK.url }, { s: PAPER.sourceId, u: PAPER.url },
    ] }));
    assert.equal(linkSource(fromPhone, INK, QUILL, 5_000).updatedAt, 9_001);
    assert.equal(setCheckAllSources(fromPhone, true, 5_000).updatedAt, 9_001);
    assert.equal(setCheckAllSources(fromPhone, false, 5_000), fromPhone, 'no change, no new stamp');
    assert.equal(setDownloadMode(fromPhone, DOWNLOAD_MODE_PRIORITY, 5_000), fromPhone);
});

test('unlinking the last backup records when the links ended instead of leaving nothing', () => {
    const three = linkSource(linkSource(null, INK, PAPER, 1000), INK, QUILL, 2000);
    const two = unlinkSource(three, PAPER, 3000);
    assert.deepEqual(two.sources.map((s) => s.sourceId), [INK.sourceId, QUILL.sourceId]);

    const none = unlinkSource(two, QUILL, 4000);
    assert.equal(isLinked(none), false);
    assert.deepEqual(none.sources, []);
    assert.equal(none.updatedAt, 4000);
    // The saved note still exists, with its stamp: that is what sync turns into a deletion.
    assert.deepEqual(JSON.parse(serializeWork(none)), { v: 1, at: 4000, mode: DOWNLOAD_MODE_PRIORITY, all: false, src: [], gone: [] });

    assert.equal(unlinkSource(two, { sourceId: '1', url: '/nowhere' }, 5000), two);
    // Linking again after that starts a new list with a later stamp.
    assert.deepEqual(linkSource(none, INK, PAPER, 6000).sources.map((s) => s.sourceId), [INK.sourceId, PAPER.sourceId]);
});

test('moving a backup to the top makes it the title own entry and retires the old one', () => {
    const work = linkSource(linkSource(null, INK, PAPER, 1000), INK, QUILL, 2000);

    const swappedBackups = moveSource(work, 2, -1, 3000);
    assert.deepEqual(swappedBackups.sources.map((s) => s.sourceId), [INK.sourceId, QUILL.sourceId, PAPER.sourceId]);
    assert.deepEqual(swappedBackups.retired, [], 'the own entry did not change');

    const promoted = moveSource(work, 1, -1, 3000);
    assert.deepEqual(promoted.sources.map((s) => s.sourceId), [PAPER.sourceId, INK.sourceId, QUILL.sourceId]);
    assert.deepEqual(promoted.retired, [{ sourceId: INK.sourceId, url: INK.url, at: 3000 }]);

    assert.equal(moveSource(work, 0, -1, 3000), work, 'the first cannot move up');
    assert.equal(moveSource(work, 2, 1, 3000), work, 'the last cannot move down');
    assert.equal(moveSource(null, 0, 1, 3000), null);
});

test('migrating replaces the old source entirely and keeps the other backups', () => {
    const work = linkSource(linkSource(null, INK, PAPER, 1000), INK, QUILL, 2000);

    // To one of the backups: it becomes the entry, the old source is gone from the list.
    const toBackup = migrateWork(work, INK, PAPER, 3000);
    assert.deepEqual(toBackup.sources.map((s) => s.sourceId), [PAPER.sourceId, QUILL.sourceId]);
    assert.deepEqual(toBackup.retired, [{ sourceId: INK.sourceId, url: INK.url, at: 3000 }]);

    // With one backup, migrating to it leaves an unlinked title, but still retires the old entry.
    const pair = linkSource(null, INK, PAPER, 1000);
    const alone = migrateWork(pair, INK, PAPER, 3000);
    assert.deepEqual(alone.sources, []);
    assert.deepEqual(alone.retired, [{ sourceId: INK.sourceId, url: INK.url, at: 3000 }]);

    // A title that was never linked has nothing to carry over or retire.
    assert.equal(migrateWork(null, INK, PAPER, 3000), null);

    // The old entry is left with a note saying it has no links any more.
    const cleared = clearedWork(work, 3000);
    assert.deepEqual(cleared.sources, []);
    assert.deepEqual(cleared.retired, []);
    assert.equal(cleared.updatedAt, 3000);
});

test('a note too long for the engine is saved without titles, never cut short', () => {
    let work = null;
    for (let i = 0; i < MAX_LINKED_SOURCES - 1; i += 1) {
        work = linkSource(work, { ...INK, title: 'T'.repeat(600) }, { sourceId: String(900 + i), url: `/b/${i}`, title: 'B'.repeat(600) }, 1000 + i);
    }
    const saved = serializeWork(work);
    assert.ok(saved.length <= 3500, `note is ${saved.length} characters`);
    assert.equal(parseWork(saved).sources.length, MAX_LINKED_SOURCES);
    assert.doesNotMatch(saved, /"t":/);
});

test('chapters of linked sources merge by number: first source wins, a downloaded copy wins over it', () => {
    const ink = [ch(11, 1), ch(12, 2), ch(13, 3)];
    const paper = [ch(21, 2), ch(22, 3, { isDownloaded: true }), ch(23, 4), ch(24, 5)];
    const { shown, copiesByShownId, orderById } = mergeLinkedChapters([{ chapters: ink }, { chapters: paper }]);

    const inOrder = [...shown].sort((a, b) => orderById.get(a.id) - orderById.get(b.id));
    // 1 and 2 from the first source, 3 from the backup because that copy is downloaded, 4 and 5 only exist there.
    assert.deepEqual(ids(inOrder), [11, 12, 22, 23, 24]);
    assert.deepEqual(ids(copiesByShownId.get(12)), [12, 21]);
    assert.deepEqual(ids(copiesByShownId.get(22)), [22, 13]);
    assert.equal(copiesByShownId.has(11), false, 'a chapter one source has is not a set of copies');
    assert.equal(copiesByShownId.has(23), false);
});

test('the copy being read stays listed for its chapter', () => {
    const ink = [ch(11, 1), ch(12, 2)];
    const paper = [ch(21, 1), ch(22, 2)];
    const { shown, copiesByShownId } = mergeLinkedChapters([{ chapters: ink }, { chapters: paper }], 22);
    assert.deepEqual(ids(shown).sort(), [11, 22]);
    assert.deepEqual(ids(copiesByShownId.get(22)), [22, 12]);
});

test('chapters without a number, and numbers a source repeats, are listed as they are', () => {
    const ink = [ch(11, 1), ch(12, -1, { name: 'Extra' }), ch(13, 5), ch(14, 5, { name: 'Season 2 chapter 5' })];
    const paper = [ch(21, 1), ch(22, 5), ch(23, -1, { name: 'Omake' })];
    const { shown, copiesByShownId, orderById } = mergeLinkedChapters([{ chapters: ink }, { chapters: paper }]);
    const inOrder = [...shown].sort((a, b) => orderById.get(a.id) - orderById.get(b.id));
    // Unnumbered and unmatched ones first (the end of a newest-first list), by source then source order.
    assert.deepEqual(ids(inOrder), [12, 13, 14, 22, 23, 11]);
    assert.deepEqual(ids(copiesByShownId.get(11)), [11, 21]);
    assert.equal(copiesByShownId.size, 1, 'nothing is merged under the repeated number');
});

test('uploads folded inside one source stay copies of the merged chapter', () => {
    // The first source lists two translation groups for chapter 2; its own folding shows one of them.
    const ink = [ch(11, 1, { scanlator: 'Alpha' }), ch(12, 2, { scanlator: 'Alpha' }), ch(13, 2, { scanlator: 'Beta' })];
    const paper = [ch(21, 2)];
    const folded = arrangeChapters(ink, 'Beta');
    assert.deepEqual(ids(folded.shown), [11, 13]);

    const { shown, copiesByShownId } = mergeLinkedChapters([
        { chapters: folded.shown, uploadsByShownId: folded.uploadsByShownId },
        { chapters: paper },
    ]);
    assert.deepEqual(ids(shown).sort(), [11, 13]);
    assert.deepEqual(ids(copiesByShownId.get(13)), [13, 12, 21]);

    // A download in the folded-away upload still makes the first source the one listed.
    ink[1].isDownloaded = true;
    const refolded = arrangeChapters(ink, 'Beta');
    const again = mergeLinkedChapters([
        { chapters: refolded.shown, uploadsByShownId: refolded.uploadsByShownId },
        { chapters: [ch(21, 2, { isDownloaded: true })] },
    ]);
    assert.equal(again.shown.find((c) => c.chapterNumber === 2).id, 13);
});

test('a single source merges to its own list, and no sources merge to nothing', () => {
    const ink = [ch(11, 1), ch(12, 2)];
    const single = mergeLinkedChapters([{ chapters: ink }]);
    assert.deepEqual(ids(single.shown), [11, 12]);
    assert.equal(single.copiesByShownId.size, 0);
    assert.deepEqual(mergeLinkedChapters([]).shown, []);
    assert.deepEqual(mergeLinkedChapters(null).shown, []);
});

test('progress is mirrored: read when any copy is read, bookmarked when any is, furthest page while unread', () => {
    const a = ch(11, 1, { isRead: true });
    const b = ch(21, 1);
    const c = ch(12, 2, { isBookmarked: true, lastPageRead: 3 });
    const d = ch(22, 2, { lastPageRead: 9 });
    const e = ch(13, 3, { isRead: true, lastPageRead: 4 });
    const f = ch(23, 3, { isRead: true, lastPageRead: 0 });
    const plan = progressMirrorPlan([[a, b], [c, d], [e, f], [ch(14, 4)]]);
    assert.deepEqual(ids(plan.read), [21]);
    assert.deepEqual(ids(plan.bookmark), [22]);
    assert.deepEqual(plan.pages.map((p) => [p.chapter.id, p.lastPageRead]), [[12, 9]]);

    const quiet = progressMirrorPlan([[ch(11, 1), ch(21, 1)]]);
    assert.deepEqual([quiet.read.length, quiet.bookmark.length, quiet.pages.length], [0, 0, 0]);
    assert.deepEqual(progressMirrorPlan(null), { read: [], bookmark: [], pages: [] });
});

test('a migration carries progress to the new entry by chapter number', () => {
    const from = [ch(11, 1, { isRead: true }), ch(12, 2, { isBookmarked: true, lastPageRead: 6 }), ch(13, -1, { isRead: true }), ch(14, 9, { isRead: true })];
    const to = [ch(21, 1), ch(22, 2), ch(23, 3), ch(24, -1)];
    const plan = migrationProgressPlan(from, to);
    assert.deepEqual(ids(plan.read), [21]);
    assert.deepEqual(ids(plan.bookmark), [22]);
    assert.deepEqual(plan.pages.map((p) => [p.chapter.id, p.lastPageRead]), [[22, 6]]);
    // An unnumbered chapter is never matched, and a chapter the new source lacks is simply not there.
    assert.equal(plan.read.some((c) => c.id === 24), false);
});

test('downloads use the listed copy, or are shared between the sources in spread mode', () => {
    const ink = [ch(11, 1), ch(12, 2), ch(13, 3), ch(14, 4)];
    const paper = [ch(21, 1), ch(22, 2), ch(23, 3), ch(25, 5)];
    const { shown, copiesByShownId, orderById } = mergeLinkedChapters([{ chapters: ink }, { chapters: paper }]);
    const list = [...shown].sort((a, b) => orderById.get(a.id) - orderById.get(b.id));
    const sourceOf = (c) => (c.id < 20 ? 0 : 1);

    assert.deepEqual(ids(pickDownloadCopies(list, copiesByShownId, DOWNLOAD_MODE_PRIORITY, sourceOf)), [11, 12, 13, 14, 25]);
    // Alternates where both have the chapter; 4 and 5 exist on one source only.
    assert.deepEqual(ids(pickDownloadCopies(list, copiesByShownId, DOWNLOAD_MODE_SPREAD, sourceOf)), [11, 22, 13, 14, 25]);
    assert.deepEqual(pickDownloadCopies([], copiesByShownId, DOWNLOAD_MODE_SPREAD, sourceOf), []);
});
