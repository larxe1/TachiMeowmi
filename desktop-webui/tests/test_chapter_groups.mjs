import test from 'node:test';
import assert from 'node:assert/strict';
import {
    BEST_AVAILABLE,
    CHOICE_AT_META_KEY,
    CHOICE_META_KEY,
    SHOW_EVERY_UPLOAD,
    arrangeChapters,
    choiceFromMeta,
    choiceLabel,
    foldedCounts,
    hiddenUploadIds,
    otherUploadsOfSameChapter,
    unreadUploadsOfReadChapters,
} from '../js/chapter-groups.js';
import { api } from '../js/graphql.js';
import { store } from '../js/state.js';
import * as reader from '../js/views/reader.js';

// The same cases run against the Android rules in
// app/src/test/java/app/tachimeowmi/chapters/MeowmiChapterGroupsTest.kt.

const upload = (id, chapterNumber, scanlator, extra = {}) => ({ id, chapterNumber, scanlator, ...extra });
const ids = (chapters) => chapters.map((ch) => ch.id);
const shownIds = (chapters, choice, pinnedId) => ids(arrangeChapters(chapters, choice, pinnedId).shown);
const withFlags = (chapters, changes) => chapters.map((ch) => ({ ...ch, ...(changes[ch.id] || {}) }));

// Three chapters. "Alpha" uploaded all three, "Beta" two, "Gamma" one. Newest first, as a source lists them.
const title = [
    upload(1, 3, 'Alpha'),
    upload(2, 3, 'Beta'),
    upload(3, 2, 'Beta'),
    upload(4, 2, 'Alpha'),
    upload(5, 2, 'Gamma'),
    upload(6, 1, 'Alpha'),
];

// Regression: a 29-chapter title with ten groups was listed and counted as 293 chapters.
test('every chapter is listed once however many groups uploaded it', () => {
    const uploads = [];
    for (let chapter = 1; chapter <= 29; chapter += 1) {
        for (let group = 1; group <= 10; group += 1) uploads.push(upload(chapter * 100 + group, chapter, `G${group}`));
    }
    const result = arrangeChapters(uploads, BEST_AVAILABLE);
    assert.equal(result.shown.length, 29);
    assert.equal(result.uploadCount, 290);
    assert.equal(result.groups.length, 10);
    assert.equal(result.folded, true);
});

test('the app picks the group with the most chapters', () => {
    const result = arrangeChapters(title, BEST_AVAILABLE);
    assert.deepEqual(ids(result.shown), [1, 4, 6]);
    assert.deepEqual([...result.uploadsByShownId].map(([id, list]) => [id, ids(list)]), [[1, [1, 2]], [4, [4, 3, 5]]]);
    assert.deepEqual(result.groups, [
        { name: 'Alpha', chapters: 3 },
        { name: 'Beta', chapters: 2 },
        { name: 'Gamma', chapters: 1 },
    ]);
    assert.equal(result.hasGroupDuplicates, true);
});

test('a chosen group is shown where it has the chapter and another group fills the gaps', () => {
    assert.deepEqual(shownIds(title, 'Beta'), [2, 3, 6]);
    assert.deepEqual(shownIds(title, 'Gamma'), [1, 5, 6]);
    assert.deepEqual(shownIds(title, ' Gamma '), [1, 5, 6]);
});

test('an upload that was read or started stays on the row over the chosen group', () => {
    assert.deepEqual(shownIds(withFlags(title, { 5: { isRead: true } }), 'Beta'), [2, 5, 6]);
    assert.deepEqual(shownIds(withFlags(title, { 5: { lastPageRead: 4 } }), 'Beta'), [2, 5, 6]);

    // Read beats started; the chosen group decides between two read uploads.
    const both = withFlags(title, { 3: { isRead: true }, 4: { isRead: true }, 5: { lastPageRead: 4 } });
    assert.deepEqual(shownIds(both, 'Beta'), [2, 3, 6]);
    assert.deepEqual(shownIds(both, BEST_AVAILABLE), [1, 4, 6]);
});

test('a downloaded or bookmarked upload is preferred only when no group was chosen for it', () => {
    const downloaded = withFlags(title, { 5: { isDownloaded: true } });
    assert.deepEqual(shownIds(downloaded, BEST_AVAILABLE), [1, 5, 6]);
    assert.deepEqual(shownIds(downloaded, 'Beta'), [2, 3, 6]);
    assert.deepEqual(shownIds(withFlags(title, { 3: { isBookmarked: true } }), BEST_AVAILABLE), [1, 3, 6]);
});

test('the upload being read is kept on its row', () => {
    assert.deepEqual(shownIds(title, BEST_AVAILABLE, 5), [1, 5, 6]);
    assert.deepEqual(shownIds(title, BEST_AVAILABLE, '5'), [1, 5, 6]);
});

test('showing every upload lists them all and still reports the duplicates', () => {
    const result = arrangeChapters(title, SHOW_EVERY_UPLOAD);
    assert.deepEqual(ids(result.shown), [1, 2, 3, 4, 5, 6]);
    assert.equal(result.uploadsByShownId.size, 0);
    assert.equal(result.folded, false);
    assert.equal(result.hasGroupDuplicates, true);
});

// Control: titles that are not multi-group must be left exactly as they are.
test('chapters that only share a number are never folded', () => {
    // A numbering that restarts each season, all from one group or with no group at all.
    const seasons = [upload(1, 1, 'Alpha'), upload(2, 1, 'Alpha'), upload(3, 2, null), upload(4, 2, ' ')];
    const result = arrangeChapters(seasons, BEST_AVAILABLE);
    assert.deepEqual(ids(result.shown), [1, 2, 3, 4]);
    assert.equal(result.folded, false);
    assert.equal(result.hasGroupDuplicates, false);

    // One number with a repeat from the same group is left alone; the other number still folds.
    const mixed = [
        upload(1, 1, 'Alpha'),
        upload(2, 1, 'Alpha'),
        upload(3, 1, 'Beta'),
        upload(4, 2, 'Alpha'),
        upload(5, 2, 'Beta'),
    ];
    assert.deepEqual(shownIds(mixed, BEST_AVAILABLE), [1, 2, 3, 4]);
});

test('chapters without a recognized number are never folded', () => {
    const extras = [upload(1, -1, 'Alpha'), upload(2, -1, 'Beta'), upload(3, 0, 'Alpha'), upload(4, 0, 'Beta')];
    assert.deepEqual(shownIds(extras, BEST_AVAILABLE), [1, 2, 3]);
    assert.deepEqual(shownIds([upload(1, undefined, 'Alpha'), upload(2, null, 'Beta')], BEST_AVAILABLE), [1, 2]);
    assert.deepEqual(shownIds([], BEST_AVAILABLE), []);
    assert.deepEqual(shownIds(undefined, BEST_AVAILABLE), []);
});

test("marking a chapter applies to every group's upload of it", () => {
    assert.deepEqual(ids(otherUploadsOfSameChapter(title, 4)), [3, 5]);
    assert.deepEqual(ids(otherUploadsOfSameChapter(title, 6)), []);
    assert.deepEqual(ids(otherUploadsOfSameChapter(title, 99)), []);
});

test('other uploads of a chapter that was read are found for marking read', () => {
    assert.deepEqual(ids(unreadUploadsOfReadChapters(withFlags(title, { 5: { isRead: true } }))), [3, 4]);
    assert.deepEqual(ids(unreadUploadsOfReadChapters(title)), []);
});

test('the uploads folded away are the ones a list of many titles leaves out', () => {
    assert.deepEqual([...hiddenUploadIds(title, BEST_AVAILABLE)].sort((a, b) => a - b), [2, 3, 5]);
    assert.deepEqual([...hiddenUploadIds(title, 'Beta')].sort((a, b) => a - b), [1, 4, 5]);
    assert.equal(hiddenUploadIds(title, SHOW_EVERY_UPLOAD).size, 0);
    assert.equal(hiddenUploadIds([upload(1, 1, 'Alpha'), upload(2, 2, 'Alpha')], BEST_AVAILABLE).size, 0);
});

// Regression: the library badge counted every group's upload, so 29 unread chapters showed as 293.
test('a title is counted per chapter, and a chapter is read once any upload of it is', () => {
    assert.deepEqual(foldedCounts(title, BEST_AVAILABLE), { chapters: 3, unread: 3, bookmarked: 0 });
    // Chapter 2 was read in Gamma's upload and chapter 3 is bookmarked in Beta's, neither the upload shown.
    const partlyRead = withFlags(title, { 5: { isRead: true }, 2: { isBookmarked: true } });
    assert.deepEqual(foldedCounts(partlyRead, BEST_AVAILABLE), { chapters: 3, unread: 2, bookmarked: 1 });
    assert.deepEqual(foldedCounts(partlyRead, 'Alpha'), { chapters: 3, unread: 2, bookmarked: 1 });
});

test('counts are left to the engine when nothing is folded', () => {
    assert.equal(foldedCounts(title, SHOW_EVERY_UPLOAD), null);
    assert.equal(foldedCounts([upload(1, 1, 'Alpha'), upload(2, 2, 'Alpha')], BEST_AVAILABLE), null);
    assert.equal(foldedCounts([], BEST_AVAILABLE), null);
});

test("the choice is read from the title's notes and falls back to best available", () => {
    const meta = (value) => [{ key: 'other', value: 'x' }, { key: CHOICE_META_KEY, value }];
    assert.equal(choiceFromMeta(meta('Beta')), 'Beta');
    assert.equal(choiceFromMeta(meta(SHOW_EVERY_UPLOAD)), SHOW_EVERY_UPLOAD);
    assert.equal(choiceFromMeta(meta('')), BEST_AVAILABLE);
    assert.equal(choiceFromMeta([{ key: CHOICE_AT_META_KEY, value: '5' }]), BEST_AVAILABLE);
    assert.equal(choiceFromMeta([]), BEST_AVAILABLE);
    assert.equal(choiceFromMeta(undefined), BEST_AVAILABLE);

    assert.equal(choiceLabel(BEST_AVAILABLE), 'Best available');
    assert.equal(choiceLabel(SHOW_EVERY_UPLOAD), 'Every upload');
    assert.equal(choiceLabel('Beta'), 'Beta');
});

// The engine is replaced by a stand-in that answers each query by its name and records what was asked.
function fakeEngine(t, answers) {
    const asked = [];
    const original = globalThis.fetch;
    globalThis.fetch = async (url, init) => {
        const { query, variables } = JSON.parse(init.body);
        const name = /(?:query|mutation)\s+(\w+)/.exec(query)[1];
        asked.push({ name, variables });
        if (!answers[name]) throw new Error(`unexpected request ${name}`);
        return { ok: true, json: async () => ({ data: answers[name](variables) }) };
    };
    t.after(() => { globalThis.fetch = original; });
    return asked;
}

const choiceMeta = (choice) => [{ key: CHOICE_META_KEY, value: choice }];
const uploadsOf = (mangaId, chapters) => chapters.map((ch) => ({ ...ch, mangaId }));

test('the library counts unread chapters, not uploads, on titles several groups translate', async (t) => {
    const library = [
        { id: 1, title: 'Plain', unreadCount: 12, bookmarkCount: 2, hasDuplicateChapters: false, meta: [] },
        { id: 2, title: 'Groups', unreadCount: 6, bookmarkCount: 0, hasDuplicateChapters: true, meta: [] },
        { id: 3, title: 'Listed', unreadCount: 6, hasDuplicateChapters: true, meta: choiceMeta(SHOW_EVERY_UPLOAD) },
        { id: 4, title: 'Seasons', unreadCount: 2, bookmarkCount: 0, hasDuplicateChapters: true, meta: [] },
    ];
    const uploads = [
        ...uploadsOf(2, withFlags(title, { 5: { isRead: true } })),
        // Two uploads of one number by the same group are different chapters and stay two.
        ...uploadsOf(4, [upload(41, 1, 'Alpha'), upload(42, 1, 'Alpha')]),
    ];
    const asked = fakeEngine(t, {
        LibraryMangas: () => ({ mangas: { nodes: library } }),
        UploadsForGroupFolding: ({ ids }) => ({
            chapters: { nodes: uploads.filter((ch) => ids.includes(ch.mangaId)) },
        }),
    });

    const result = await api.getLibrary();

    assert.deepEqual(result.map((m) => [m.id, m.unreadCount]), [[1, 12], [2, 2], [3, 6], [4, 2]]);
    assert.equal(result[1].uploadUnreadCount, 6);
    assert.equal(result[0].bookmarkCount, 2);
    // Only the titles that fold are looked up, in one request.
    assert.deepEqual(asked.map((a) => a.name), ['LibraryMangas', 'UploadsForGroupFolding']);
    assert.deepEqual(asked[1].variables, { ids: [2, 4] });
});

test('a library without repeated chapter numbers asks the engine for nothing more', async (t) => {
    const asked = fakeEngine(t, {
        LibraryMangas: () => ({ mangas: { nodes: [{ id: 1, unreadCount: 3, hasDuplicateChapters: false }] } }),
    });
    assert.deepEqual((await api.getLibrary()).map((m) => m.unreadCount), [3]);
    assert.equal(asked.length, 1);
});

test('the library still opens with the engine counts when the uploads cannot be read', async (t) => {
    fakeEngine(t, {
        LibraryMangas: () => ({ mangas: { nodes: [{ id: 2, unreadCount: 6, hasDuplicateChapters: true }] } }),
        UploadsForGroupFolding: () => { throw new Error('engine busy'); },
    });
    assert.deepEqual((await api.getLibrary()).map((m) => m.unreadCount), [6]);
});

// Regression: a new chapter appeared in Updates once for every group that uploaded it.
test('updates list a chapter once, as the upload its title page shows', async (t) => {
    const groups = { id: 2, inLibrary: true, hasDuplicateChapters: true, meta: choiceMeta('Beta') };
    const plain = { id: 1, inLibrary: true, hasDuplicateChapters: false, meta: [] };
    const recent = [
        ...title.map((ch) => ({ ...ch, manga: groups })),
        { id: 90, chapterNumber: 5, scanlator: 'Solo', manga: plain },
        { id: 91, chapterNumber: 1, scanlator: 'Solo', manga: { id: 9, inLibrary: false } },
    ];
    const asked = fakeEngine(t, {
        RecentChapters: ({ first }) => ({ chapters: { nodes: recent.slice(0, first) } }),
        UploadsForGroupFolding: () => ({ chapters: { nodes: uploadsOf(2, title) } }),
    });

    const result = await api.getRecentUpdates(80);

    // Beta's uploads of chapters 3 and 2, Alpha's of chapter 1 (Beta has none), then the other title.
    assert.deepEqual(ids(result), [2, 3, 6, 90]);
    assert.deepEqual(asked.map((a) => a.name), ['RecentChapters', 'UploadsForGroupFolding']);
});

test('updates are topped up after folding so the list is not left short', async (t) => {
    const groups = { id: 2, inLibrary: true, hasDuplicateChapters: true, meta: [] };
    const plain = { id: 1, inLibrary: true, hasDuplicateChapters: false, meta: [] };
    // Ten chapters by three groups each arrive first, then older single uploads of another title.
    const many = [];
    for (let chapter = 10; chapter >= 1; chapter -= 1) {
        for (const group of ['Alpha', 'Beta', 'Gamma']) many.push(upload(many.length + 1, chapter, group));
    }
    const recent = [
        ...many.map((ch) => ({ ...ch, manga: groups })),
        ...Array.from({ length: 40 }, (_, i) => ({ id: 500 + i, chapterNumber: 40 - i, scanlator: 'Solo', manga: plain })),
    ];
    const asked = fakeEngine(t, {
        RecentChapters: ({ first }) => ({ chapters: { nodes: recent.slice(0, first) } }),
        UploadsForGroupFolding: () => ({ chapters: { nodes: uploadsOf(2, many) } }),
    });

    const result = await api.getRecentUpdates(20);

    assert.equal(result.length, 20);
    assert.deepEqual(ids(result).slice(0, 12), [1, 4, 7, 10, 13, 16, 19, 22, 25, 28, 500, 501]);
    // The uploads are read once, however many times the list is topped up.
    assert.deepEqual(asked.map((a) => [a.name, a.variables.first ?? null]), [
        ['RecentChapters', 20], ['UploadsForGroupFolding', null], ['RecentChapters', 80],
    ]);
});

test('choosing a group saves the choice and when it was made, for sync to carry', async (t) => {
    const asked = fakeEngine(t, { SetChapterGroupChoice: () => ({}) });
    const before = Date.now();

    await api.setChapterGroupChoice('7', 'Beta');
    await api.setChapterGroupChoice(7, BEST_AVAILABLE);

    const [{ variables: first }, { variables: cleared }] = asked;
    assert.deepEqual(first.choice, { meta: { mangaId: 7, key: CHOICE_META_KEY, value: 'Beta' } });
    assert.equal(first.chosenAt.meta.key, CHOICE_AT_META_KEY);
    assert.match(first.chosenAt.meta.value, /^\d{13}$/);
    assert.ok(Number(first.chosenAt.meta.value) >= before);
    // Going back to "Best available" is saved as a choice too, so it reaches the other devices.
    assert.equal(cleared.choice.meta.value, '');
    assert.match(cleared.chosenAt.meta.value, /^\d{13}$/);
});
// The reader and the series page are exercised with an isolated fake stage, never a running server.
async function readerFixture(t, chapters, { mode = 'paged-ltr', choice = null } = {}) {
    const calls = [], routes = [], elements = new Map();
    let cleanup;
    const pages = Array(10).fill('/fixture.png');
    const originals = new Map();
    for (const [name, value] of Object.entries({
        window: new EventTarget(), document: Object.assign(new EventTarget(), { hidden: false }),
        localStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    })) {
        originals.set(name, Object.getOwnPropertyDescriptor(globalThis, name));
        Object.defineProperty(globalThis, name, { configurable: true, value });
    }
    t.after(() => {
        cleanup?.();
        for (const [name, desc] of originals) {
            if (desc) Object.defineProperty(globalThis, name, desc);
            else delete globalThis[name];
        }
    });
    t.mock.method(store, 'getReaderPrefs', () => ({ mode }));
    t.mock.method(store, 'getAppSettings', () => ({ incognitoMode: false }));
    t.mock.method(store, 'navigate', (hash) => { routes.push(hash); cleanup(); });
    const meta = choice === null ? [] : [{ key: CHOICE_META_KEY, value: choice }];
    t.mock.method(api, 'getManga', async () => ({ title: 'Test', chapters, meta }));
    t.mock.method(api, 'fetchChapterPages', async () => ({ pages }));
    t.mock.method(api, 'updateChapter', async (id, patch) => { calls.push([id, patch]); });
    t.mock.method(api, 'updateChapters', async (idList, patch) => { calls.push([idList, patch]); });
    const el = (key) => {
        if (!elements.has(key)) {
            elements.set(key, Object.assign(new EventTarget(), {
                style: {}, dataset: {}, classList: { toggle() {}, add() {}, remove() {} },
                querySelector: el, querySelectorAll: () => [], setAttribute() {},
            }));
        }
        return elements.get(key);
    };
    cleanup = await reader.renderReaderView(el('root'), { mangaId: 1, chapterId: 7 });
    const scrub = (page) => {
        el('#reader-scrubber').value = String(page);
        el('#reader-scrubber').dispatchEvent(new Event('input'));
    };
    const click = (key) => el(key).dispatchEvent(new Event('click'));
    return { calls, routes, scrub, click, cleanup: () => cleanup() };
}

// Chapter 2 is open in Alpha's upload (id 7). In source order the entry after it is Beta's upload of the
// same chapter (id 70), then Beta's and Alpha's uploads of chapter 3 (ids 8 and 80).
const readerChapters = () => [
    { id: 6, name: 'Ch 1', chapterNumber: 1, scanlator: 'Alpha', sourceOrder: 1, isDownloaded: true },
    { id: 7, name: 'Ch 2', chapterNumber: 2, scanlator: 'Alpha', sourceOrder: 2, isDownloaded: true },
    { id: 70, name: 'Ch 2', chapterNumber: 2, scanlator: 'Beta', sourceOrder: 3, isDownloaded: true },
    { id: 8, name: 'Ch 3', chapterNumber: 3, scanlator: 'Beta', sourceOrder: 4, isDownloaded: true },
    { id: 80, name: 'Ch 3', chapterNumber: 3, scanlator: 'Alpha', sourceOrder: 5, isDownloaded: true },
];

// Regression: "next chapter" opened another group's upload of the chapter that was just read.
test('the reader goes to the next chapter in the same group, not to another upload of this one', async (t) => {
    const f = await readerFixture(t, readerChapters());
    f.click('#reader-next-ch');
    assert.deepEqual(f.routes, ['#reader/1/80']);
});

test('the reader follows the group chosen for the title', async (t) => {
    const f = await readerFixture(t, readerChapters(), { choice: 'Beta' });
    f.click('#reader-next-ch');
    assert.deepEqual(f.routes, ['#reader/1/8']);
});

// Control: with every upload listed, the reader walks the list entry by entry as before.
test('the reader steps through every upload when the title lists them all', async (t) => {
    const f = await readerFixture(t, readerChapters(), { choice: SHOW_EVERY_UPLOAD });
    f.click('#reader-next-ch');
    assert.deepEqual(f.routes, ['#reader/1/70']);
});

test("finishing a chapter marks the other groups' uploads of it read", async (t) => {
    const f = await readerFixture(t, readerChapters(), { mode: 'double' });
    f.scrub(9);
    await new Promise((resolve) => setTimeout(resolve, 525));
    f.cleanup();
    assert.deepEqual(f.calls, [[[70], { isRead: true }], [7, { lastPageRead: 9, isRead: true }]]);
});

test('finishing a chapter leaves other uploads alone when the title lists them all', async (t) => {
    const f = await readerFixture(t, readerChapters(), { mode: 'double', choice: SHOW_EVERY_UPLOAD });
    f.scrub(9);
    await new Promise((resolve) => setTimeout(resolve, 525));
    f.cleanup();
    assert.deepEqual(f.calls, [[7, { lastPageRead: 9, isRead: true }]]);
});
