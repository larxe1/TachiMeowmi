import test from 'node:test';
import assert from 'node:assert/strict';

import { api, driveBridge, syncBridge, vaultBridge } from '../js/graphql.js';
import {
    DOWNLOAD_MODE_SPREAD,
    LINKED_SOURCES_META_KEY,
    parseWork,
    serializeWork,
} from '../js/linked-sources.js';
import { store } from '../js/state.js';
import { renderMangaView } from '../js/views/manga.js';
import * as reader from '../js/views/reader.js';

// The title page and the reader are exercised on an isolated fake stage with a stand-in engine, never
// a running server. Every source and title name here is invented.

const SOURCES = [
    { id: '11', name: 'Lanternfish', lang: 'en' },
    { id: '12', name: 'Quillpaper', lang: 'en' },
    { id: '13', name: 'Marrowind', lang: 'ja' },
    { id: '14', name: 'Saltglass', lang: 'en' },
    { id: '0', name: 'Local source', lang: 'localsourcelang' },
];

const chapter = (id, number, extra = {}) => ({
    id,
    name: `Ch ${number}`,
    chapterNumber: number,
    sourceOrder: number,
    url: `/c${id}`,
    isRead: false,
    isBookmarked: false,
    isDownloaded: false,
    lastPageRead: 0,
    ...extra,
});

const title = (id, sourceId, url, chapters, extra = {}) => ({
    id,
    title: 'Clockwork Orchard',
    description: 'A story.',
    sourceId: String(sourceId),
    url,
    inLibrary: false,
    meta: [],
    source: { id: String(sourceId), name: SOURCES.find((s) => s.id === String(sourceId))?.name || '' },
    chapters: { nodes: chapters },
    categories: { nodes: [] },
    trackRecords: { nodes: [] },
    ...extra,
});

const entry = (sourceId, url) => ({ sourceId: String(sourceId), url, title: 'Clockwork Orchard' });
const note = (sources, extra = {}) => [{
    key: LINKED_SOURCES_META_KEY,
    value: serializeWork({ updatedAt: 1000, sources, ...extra }),
}];
const keys = (list) => list.map((s) => `${s.sourceId}|${s.url}`);

async function until(check, what) {
    for (let i = 0; i < 500; i += 1) {
        if (check()) return;
        await new Promise((resolve) => setImmediate(resolve));
    }
    assert.fail(`timed out waiting for ${what}`);
}

const click = (node) => node.dispatchEvent(new Event('click'));

// An element stand-in. Looking an element up by selector gives the same one until its parent is drawn
// again; looking up "[data-x]" gives one element per tag that carries the attribute, with its data.
function fakeNode() {
    let html = '';
    let children = new Map();
    const node = Object.assign(new EventTarget(), {
        value: '', textContent: '', disabled: false, hidden: false, checked: false, style: {}, dataset: {},
        found: new Map(),
        classList: { toggle() {}, add() {}, remove() {} },
        setAttribute() {}, focus() {}, setSelectionRange() {}, scrollIntoView() {},
        closest: () => null,
    });
    Object.defineProperty(node, 'innerHTML', {
        get: () => html,
        set: (value) => {
            html = String(value);
            children = new Map();
            node.found = new Map();
        },
    });
    node.querySelector = (selector) => {
        if (!children.has(selector)) children.set(selector, fakeNode());
        return children.get(selector);
    };
    node.querySelectorAll = (selector) => {
        const attr = /^\[(data-[a-z-]+)\]$/.exec(selector)?.[1];
        if (!attr) return [];
        const tags = html.match(new RegExp(`<[a-zA-Z][^>]*\\s${attr}="[^"]*"[^>]*>`, 'g')) || [];
        const list = tags.map((tag) => {
            const child = fakeNode();
            for (const [, name, value] of tag.matchAll(/\sdata-([a-z-]+)="([^"]*)"/g)) {
                child.dataset[name.replace(/-([a-z])/g, (_, c) => c.toUpperCase())] = value;
            }
            return child;
        });
        node.found.set(selector, list);
        return list;
    };
    return node;
}

function stage(t, titles, { vault = null } = {}) {
    const originals = new Map();
    for (const [name, value] of Object.entries({
        window: new EventTarget(),
        document: Object.assign(new EventTarget(), { hidden: false, getElementById: () => null }),
        localStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    })) {
        originals.set(name, Object.getOwnPropertyDescriptor(globalThis, name));
        Object.defineProperty(globalThis, name, { configurable: true, value });
    }
    const cleanups = [];
    t.after(() => {
        for (const cleanup of cleanups) cleanup?.();
        for (const [name, desc] of originals) {
            if (desc) Object.defineProperty(globalThis, name, desc);
            else delete globalThis[name];
        }
    });

    const s = { calls: [], routes: [], toasts: [], modal: null, root: fakeNode() };
    const byId = new Map(titles.map((m) => [Number(m.id), m]));
    const log = (...call) => s.calls.push(call);
    const summary = ({ id, title: name, sourceId, url, inLibrary }) => ({ id, title: name, sourceId, url, inLibrary });

    t.mock.method(store, 'navigate', (hash) => { s.routes.push(hash); });
    t.mock.method(store, 'showToast', (message, tone) => { s.toasts.push([tone, message]); });
    t.mock.method(store, 'openModal', (html, onBind) => {
        s.modal = fakeNode();
        s.modal.innerHTML = html;
        onBind?.(s.modal, () => { s.modal = null; });
    });
    t.mock.method(store, 'closeModal', () => { s.modal = null; });
    t.mock.method(vaultBridge, 'getStatus', async () => (vault ? { vault } : { ok: false }));
    t.mock.method(syncBridge, 'getStatus', async () => ({ available: false }));
    t.mock.method(driveBridge, 'getMangaBackups', async () => ({ ok: false }));

    t.mock.method(api, 'getManga', async (id) => byId.get(Number(id)) || null);
    t.mock.method(api, 'refreshManga', async (id) => { log('refresh', Number(id)); return byId.get(Number(id)) || null; });
    // A title the engine has not seen yet (`unseen`) is only found once its source has been searched.
    t.mock.method(api, 'findMangaBySource', async (sourceId, url) => {
        const found = titles.find((m) => m.sourceId === String(sourceId) && m.url === url && !m.unseen);
        return found ? summary(found) : null;
    });
    t.mock.method(api, 'fetchSourceManga', async (sourceId, type, page, query) => {
        log('search', String(sourceId), query);
        const found = titles.filter((m) => m.sourceId === String(sourceId));
        for (const m of found) m.unseen = false;
        return { mangas: found.map(summary) };
    });
    t.mock.method(api, 'getSources', async () => SOURCES);
    t.mock.method(api, 'getCategories', async () => []);
    t.mock.method(api, 'getTrackers', async () => []);
    t.mock.method(api, 'setLinkedSources', async (id, value) => {
        log('note', Number(id), parseWork(value));
        const m = byId.get(Number(id));
        m.meta = [...m.meta.filter((item) => item.key !== LINKED_SOURCES_META_KEY), { key: LINKED_SOURCES_META_KEY, value }];
        return true;
    });
    t.mock.method(api, 'updateManga', async (id, patch) => {
        log('manga', Number(id), patch);
        Object.assign(byId.get(Number(id)), patch);
    });
    t.mock.method(api, 'updateChapter', async (id, patch) => { log('chapter', Number(id), patch); });
    t.mock.method(api, 'updateChapters', async (ids, patch) => { log('chapters', [...ids].sort((a, b) => a - b), patch); });
    t.mock.method(api, 'setMangaCategories', async (id, ids) => { log('shelves', Number(id), ids); return null; });
    t.mock.method(api, 'bindTrack', async (id, trackerId, remoteId) => { log('track', Number(id), Number(trackerId), String(remoteId)); return null; });
    t.mock.method(api, 'enqueueDownloads', async (ids) => { log('download', ids); });

    s.track = (cleanup) => { cleanups.push(cleanup); return cleanup; };
    s.only = (...names) => s.calls.filter((call) => names.includes(call[0]));
    s.sources = () => s.root.querySelector('#manga-sources-section');
    s.list = () => s.root.querySelector('#manga-chapter-list');
    s.rows = () => [...s.list().innerHTML.matchAll(/data-chapter-row="(\d+)"/g)].map((m) => Number(m[1]));
    s.all = (node, selector) => node.found.get(selector) || [];
    return s;
}

async function openTitle(t, titles, id, options = {}) {
    const s = stage(t, titles, options);
    s.track(await renderMangaView(s.root, { id }));
    await until(() => s.list().innerHTML !== '', 'the chapter list');
    return s;
}

/** Opens the Add Source or Migrate dialog and waits for the search across the sources to finish. */
async function openFind(s, buttonId) {
    click(s.sources().querySelector(buttonId));
    const box = () => s.modal?.querySelector('#source-find-results');
    await until(() => box() && box().innerHTML !== '' && !/Searching/.test(box().innerHTML), 'the source search');
    return box();
}

const linkedPair = () => [
    title(1, 11, '/a', [chapter(101, 1, { isRead: true }), chapter(102, 2), chapter(103, 3)], {
        inLibrary: true,
        meta: note([entry(11, '/a'), entry(12, '/b')]),
        categories: { nodes: [{ id: 4, name: 'Reading' }] },
        trackRecords: { nodes: [{ id: 9, trackerId: 2, remoteId: '555' }] },
    }),
    title(2, 12, '/b', [chapter(203, 3), chapter(204, 4), chapter(205, 5)]),
];

test('a library title offers Add Source and Migrate', async (t) => {
    const s = await openTitle(t, [title(1, 11, '/a', [chapter(101, 1)], { inLibrary: true })], 1);
    assert.match(s.sources().innerHTML, /id="sources-add-btn"/);
    assert.match(s.sources().innerHTML, /id="sources-migrate-btn"/);
    assert.doesNotMatch(s.sources().innerHTML, /sources-manage-btn/);
    assert.match(s.sources().innerHTML, /Lanternfish/);
});

// Links are saved and synced with a library title, so a title that is only being browsed has none.
test('a title outside the library has no Sources section', async (t) => {
    const s = await openTitle(t, [title(1, 11, '/a', [chapter(101, 1)])], 1);
    assert.equal(s.sources().innerHTML, '');
    assert.equal(s.sources().hidden, true);
});

test('linking a search result saves the link, merges the chapters and takes the copy out of the library', async (t) => {
    const s = await openTitle(t, [
        title(1, 11, '/a', [chapter(101, 1, { isRead: true }), chapter(102, 2), chapter(103, 3)], { inLibrary: true }),
        title(2, 12, '/b', [chapter(202, 2, { isRead: true }), chapter(203, 3), chapter(204, 4), chapter(205, 5)], { inLibrary: true }),
    ], 1);
    assert.deepEqual(s.rows(), [103, 102, 101]);

    const box = await openFind(s, '#sources-add-btn');
    // The title is searched on the English sources, not on its own source, another language or local files.
    assert.deepEqual(s.only('search'), [['search', '12', 'Clockwork Orchard'], ['search', '14', 'Clockwork Orchard']]);
    assert.match(box.innerHTML, /Quillpaper/);
    assert.match(box.innerHTML, /No match on Saltglass\./);
    assert.match(box.innerHTML, />Link<\/button>/);

    click(s.all(box, '[data-pick-source]')[0]);
    await until(() => s.modal === null, 'the link to be saved');

    const [[, savedOn, work]] = s.only('note');
    assert.equal(savedOn, 1);
    assert.deepEqual(keys(work.sources), ['11|/a', '12|/b']);
    assert.ok(work.updatedAt > 0);
    assert.deepEqual(s.only('manga'), [['manga', 2, { inLibrary: false }]]);
    // Chapter 2 was read on the linked source, so the first source's copy of it is finished too.
    assert.deepEqual(s.only('chapters'), [['chapters', [102], { isRead: true }]]);

    // One row per chapter, newest first: 4 and 5 exist only on the backup.
    assert.deepEqual(s.rows(), [205, 204, 103, 102, 101]);
    assert.match(s.root.innerHTML, /Chapters <span class="tnum browse-count">5<\/span>/);
    assert.match(s.list().innerHTML, /data-chapter-uploads="103"[^>]*aria-label="1 more copy of this chapter"/);
    assert.match(s.list().innerHTML, /Quillpaper/);
    assert.match(s.sources().innerHTML, /Primary/);
    assert.match(s.sources().innerHTML, /Backup 1/);
    assert.match(s.sources().innerHTML, /id="sources-manage-btn"/);
});

test('a chapter held by a backup opens that copy as part of the title', async (t) => {
    const s = await openTitle(t, linkedPair(), 1);
    assert.deepEqual(s.rows(), [205, 204, 103, 102, 101]);
    const rows = s.all(s.list(), '[data-chapter-row]');
    click(rows[1]);
    click(rows[2]);
    assert.deepEqual(s.routes, ['#reader/2/204?work=1', '#reader/1/103?work=1']);
});

test('marking a merged chapter read or bookmarked applies to every copy of it', async (t) => {
    const s = await openTitle(t, linkedPair(), 1);
    click(s.all(s.list(), '[data-toggle-read]').find((btn) => btn.dataset.toggleRead === '103'));
    await until(() => s.only('chapters').length === 1, 'the read mark');
    click(s.all(s.list(), '[data-toggle-bookmark]').find((btn) => btn.dataset.toggleBookmark === '103'));
    await until(() => s.only('chapters').length === 2, 'the bookmark');
    assert.deepEqual(s.only('chapters'), [
        ['chapters', [103, 203], { isRead: true }],
        ['chapters', [103, 203], { isBookmarked: true }],
    ]);
});

test('a title linked on the phone is found on this PC by searching its source', async (t) => {
    const titles = linkedPair();
    titles[1].unseen = true;
    const s = await openTitle(t, titles, 1);
    // The page opens with what the engine has; the source is asked for the missing title after that.
    await until(() => s.rows().length === 5, 'the backup to be found');
    assert.deepEqual(s.only('search'), [['search', '12', 'Clockwork Orchard']]);
    assert.deepEqual(s.rows(), [205, 204, 103, 102, 101]);
    assert.match(s.sources().innerHTML, /Quillpaper/);
});

test('a linked source that has no chapters on this PC yet has them fetched', async (t) => {
    const titles = linkedPair();
    const fetched = titles[1].chapters.nodes;
    titles[1].chapters = { nodes: [] };
    const s = stage(t, titles);
    t.mock.method(api, 'refreshManga', async (id) => {
        s.calls.push(['refresh', Number(id)]);
        titles[1].chapters = { nodes: fetched };
        return titles[1];
    });
    s.track(await renderMangaView(s.root, { id: 1 }));
    await until(() => s.rows().length === 5, 'the chapters to be fetched');
    assert.deepEqual(s.only('refresh'), [['refresh', 2]]);
    assert.deepEqual(s.only('search'), []);
});

test('a backup that cannot be loaded is shown with Retry, and the title still reads from the rest', async (t) => {
    const [primary] = linkedPair();
    const s = await openTitle(t, [primary], 1);
    await until(() => /Not found on this PC yet\./.test(s.sources().innerHTML), 'the search to give up');
    assert.deepEqual(s.rows(), [103, 102, 101]);
    assert.match(s.sources().innerHTML, /Not found on this PC yet\./);
    assert.match(s.sources().innerHTML, /data-retry-source="1"/);
    click(s.all(s.list(), '[data-chapter-row]')[0]);
    assert.deepEqual(s.routes, ['#reader/1/103']);
});

test('moving a backup to the top makes it the library entry and keeps the old one as a backup', async (t) => {
    const s = await openTitle(t, linkedPair(), 1);
    click(s.sources().querySelector('#sources-manage-btn'));
    const up = s.all(s.modal, '[data-move-source]').find((btn) => btn.dataset.moveSource === '1' && btn.dataset.moveDelta === '-1');
    click(up);
    await until(() => s.routes.length === 1, 'the move');

    assert.deepEqual(s.routes, ['#manga/2']);
    const steps = s.only('manga', 'shelves', 'track', 'note');
    assert.deepEqual(steps.map((call) => call.slice(0, 2)), [
        ['manga', 2], ['shelves', 2], ['track', 2], ['note', 2], ['note', 1], ['manga', 1],
    ]);
    assert.deepEqual(steps[0][2], { inLibrary: true });
    assert.deepEqual(steps[1][2], [4]);
    assert.deepEqual(steps[2].slice(2), [2, '555']);
    assert.deepEqual(keys(steps[3][2].sources), ['12|/b', '11|/a']);
    // The old first source is recorded as retired, which is what ends the old link on the phone.
    assert.deepEqual(keys(steps[3][2].retired), ['11|/a']);
    assert.deepEqual(steps[4][2].sources, []);
    assert.deepEqual(steps[5][2], { inLibrary: false });
});

test('a title hidden in the Vault on its own is not moved to an entry that would show', async (t) => {
    const vault = { enabled: true, hasPin: true, isUnlocked: true, hiddenCategoryNames: [], hiddenMangaKeys: ['11|/a'] };
    const s = await openTitle(t, linkedPair(), 1, { vault });
    click(s.sources().querySelector('#sources-manage-btn'));
    click(s.all(s.modal, '[data-move-source]').find((btn) => btn.dataset.moveSource === '1' && btn.dataset.moveDelta === '-1'));
    await until(() => s.toasts.length === 1, 'the refusal');
    assert.match(s.toasts[0][1], /Vault/);
    assert.deepEqual(s.only('manga', 'note'), []);
    assert.deepEqual(s.routes, []);
});

test('moving one backup above another only reorders them', async (t) => {
    const [primary, second] = linkedPair();
    primary.meta = note([entry(11, '/a'), entry(12, '/b'), entry(14, '/c')]);
    const third = title(3, 14, '/c', [chapter(303, 3), chapter(306, 6)]);
    const s = await openTitle(t, [primary, second, third], 1);
    click(s.sources().querySelector('#sources-manage-btn'));
    click(s.all(s.modal, '[data-move-source]').find((btn) => btn.dataset.moveSource === '2' && btn.dataset.moveDelta === '-1'));
    await until(() => s.only('note').length === 1, 'the new order');

    const [[, savedOn, work]] = s.only('note');
    assert.equal(savedOn, 1);
    assert.deepEqual(keys(work.sources), ['11|/a', '14|/c', '12|/b']);
    assert.deepEqual(work.retired, []);
    assert.deepEqual(s.only('manga'), []);
    assert.deepEqual(s.routes, []);
    // Chapter 3 is on all three: after the first source, the copy offered is now the third source's.
    await until(() => /Saltglass[\s\S]*Quillpaper/.test(s.sources().innerHTML), 'the page to redraw');
    assert.notEqual(s.modal, null);
});

test('unlinking the last backup records that the links ended', async (t) => {
    const s = await openTitle(t, linkedPair(), 1);
    click(s.sources().querySelector('#sources-manage-btn'));
    click(s.all(s.modal, '[data-unlink-source]')[0]);
    await until(() => s.modal === null, 'the unlink');

    const [[, savedOn, work]] = s.only('note');
    assert.equal(savedOn, 1);
    assert.deepEqual(work.sources, []);
    assert.ok(work.updatedAt > 1000);
    assert.deepEqual(s.rows(), [103, 102, 101]);
    assert.doesNotMatch(s.sources().innerHTML, /sources-manage-btn/);
    assert.match(s.sources().innerHTML, /id="sources-add-btn"/);
});

test('the download setting and "Check all linked sources" are saved with the title', async (t) => {
    // The page remembers when it last checked a backup, by the backup's id. This backup has an id no
    // other test uses, so it has not been checked yet.
    const s = await openTitle(t, [
        title(1, 11, '/a', [chapter(101, 1)], { inLibrary: true, meta: note([entry(11, '/a'), entry(12, '/b')]) }),
        title(52, 12, '/b', [chapter(5201, 1), chapter(5202, 2)]),
    ], 1);
    click(s.sources().querySelector('#sources-manage-btn'));
    const mode = s.modal.querySelector('#sources-mode-select');
    mode.value = DOWNLOAD_MODE_SPREAD;
    mode.dispatchEvent(new Event('change'));
    await until(() => s.only('note').length === 1, 'the download setting');
    const all = s.modal.querySelector('#sources-check-all');
    all.checked = true;
    all.dispatchEvent(new Event('change'));
    await until(() => s.only('note').length === 2, 'the check-all setting');

    const [first, second] = s.only('note').map((call) => call[2]);
    assert.equal(first.downloadMode, DOWNLOAD_MODE_SPREAD);
    assert.equal(second.downloadMode, DOWNLOAD_MODE_SPREAD);
    assert.equal(second.checkAllSources, true);
    assert.ok(second.updatedAt > first.updatedAt);
    assert.deepEqual(keys(second.sources), ['11|/a', '12|/b']);
    // Turning the setting on checks the backups for new chapters straight away.
    await until(() => s.only('refresh').length === 1, 'the backup to be checked');
    assert.deepEqual(s.only('refresh'), [['refresh', 52]]);
});

// Both sources have chapters 1 to 4, none read or downloaded.
const downloadPair = (extra = {}) => [
    title(1, 11, '/a', [1, 2, 3, 4].map((n) => chapter(100 + n, n)), {
        inLibrary: true,
        meta: note([entry(11, '/a'), entry(12, '/b')], extra),
    }),
    title(2, 12, '/b', [1, 2, 3, 4].map((n) => chapter(200 + n, n))),
];

test('Download Unread takes each chapter from the first source that has it', async (t) => {
    const s = await openTitle(t, downloadPair(), 1);
    click(s.root.querySelector('#manga-dl-unread-btn'));
    await until(() => s.only('download').length === 1, 'the downloads');
    assert.deepEqual(s.only('download'), [['download', [101, 102, 103, 104]]]);
});

test('Download Unread in Spread mode shares the batch between the sources', async (t) => {
    const s = await openTitle(t, downloadPair({ downloadMode: DOWNLOAD_MODE_SPREAD }), 1);
    click(s.root.querySelector('#manga-dl-unread-btn'));
    await until(() => s.only('download').length === 1, 'the downloads');
    assert.deepEqual(s.only('download'), [['download', [101, 202, 103, 204]]]);
});

test('migrating replaces the old source: progress, shelves and tracking move and the old entry leaves', async (t) => {
    const s = await openTitle(t, [
        title(1, 11, '/a', [
            chapter(101, 1, { isRead: true }),
            chapter(102, 2, { lastPageRead: 4 }),
            chapter(103, 3, { isBookmarked: true }),
        ], {
            inLibrary: true,
            categories: { nodes: [{ id: 4, name: 'Reading' }] },
            trackRecords: { nodes: [{ id: 9, trackerId: 2, remoteId: '555' }] },
        }),
        title(2, 12, '/b', [chapter(201, 1), chapter(202, 2), chapter(203, 3), chapter(204, 4)]),
    ], 1);

    const box = await openFind(s, '#sources-migrate-btn');
    assert.match(box.innerHTML, />Migrate<\/button>/);
    click(s.all(box, '[data-pick-source]')[0]);
    // Nothing moves until the migration is confirmed.
    assert.match(s.modal.innerHTML, /Migrate This Title/);
    assert.deepEqual(s.only('manga', 'chapters', 'chapter'), []);
    click(s.modal.querySelector('#migrate-confirm'));
    await until(() => s.routes.length === 1, 'the migration');

    assert.deepEqual(s.routes, ['#manga/2']);
    assert.deepEqual(s.only('chapters', 'chapter', 'manga', 'shelves', 'track', 'note'), [
        ['chapters', [201], { isRead: true }],
        ['chapters', [203], { isBookmarked: true }],
        ['chapter', 202, { lastPageRead: 4 }],
        ['manga', 2, { inLibrary: true }],
        ['shelves', 2, [4]],
        ['track', 2, 2, '555'],
        ['manga', 1, { inLibrary: false }],
    ]);
});

test('migrating a linked title keeps its other backups and retires the old source', async (t) => {
    const s = await openTitle(t, [
        title(1, 11, '/a', [chapter(101, 1, { isRead: true })], {
            inLibrary: true,
            meta: note([entry(11, '/a'), entry(14, '/c')]),
        }),
        title(2, 12, '/b', [chapter(201, 1), chapter(202, 2)]),
        title(3, 14, '/c', [chapter(301, 1), chapter(302, 2)]),
    ], 1);

    const box = await openFind(s, '#sources-migrate-btn');
    // The backup already linked is listed as such, not offered as a place to migrate to.
    assert.match(box.innerHTML, /Saltglass[\s\S]*Linked/);
    assert.equal(s.all(box, '[data-pick-source]').length, 1);
    click(s.all(box, '[data-pick-source]')[0]);
    click(s.modal.querySelector('#migrate-confirm'));
    await until(() => s.routes.length === 1, 'the migration');

    const [onNew, onOld] = s.only('note');
    assert.equal(onNew[1], 2);
    assert.deepEqual(keys(onNew[2].sources), ['12|/b', '14|/c']);
    assert.deepEqual(keys(onNew[2].retired), ['11|/a']);
    assert.equal(onOld[1], 1);
    assert.deepEqual(onOld[2].sources, []);
    assert.deepEqual(s.only('manga'), [['manga', 2, { inLibrary: true }], ['manga', 1, { inLibrary: false }]]);
    assert.deepEqual(s.routes, ['#manga/2']);
});

// ---- Reader ----

async function openReader(t, titles, params, { mode = 'paged-ltr' } = {}) {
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
    t.mock.method(api, 'getManga', async (id) => titles.find((m) => m.id === Number(id)) || null);
    t.mock.method(api, 'findMangaBySource', async (sourceId, url) => (
        titles.find((m) => m.sourceId === String(sourceId) && m.url === url) || null
    ));
    t.mock.method(api, 'fetchChapterPages', async () => ({ pages }));
    t.mock.method(driveBridge, 'getChapterPages', async () => ({ ok: true, found: false }));
    t.mock.method(api, 'updateChapter', async (id, patch) => { calls.push([id, patch]); });
    t.mock.method(api, 'updateChapters', async (ids, patch) => { calls.push([ids, patch]); });
    const el = (key) => {
        if (!elements.has(key)) {
            elements.set(key, Object.assign(new EventTarget(), {
                style: {}, dataset: {}, classList: { toggle() {}, add() {}, remove() {} },
                querySelector: el, querySelectorAll: () => [], setAttribute() {},
            }));
        }
        return elements.get(key);
    };
    cleanup = await reader.renderReaderView(el('root'), params);
    const scrub = (page) => {
        el('#reader-scrubber').value = String(page);
        el('#reader-scrubber').dispatchEvent(new Event('input'));
    };
    return { calls, routes, scrub, click: (key) => click(el(key)), cleanup: () => cleanup() };
}

// Chapters 1 to 3 are on the first source; the backup has chapter 3 again, and chapter 4 only it has.
const readerTitles = () => {
    const downloaded = { isDownloaded: true };
    return [
        title(1, 11, '/a', [chapter(101, 1, downloaded), chapter(102, 2, downloaded), chapter(103, 3, downloaded)], {
            inLibrary: true,
            meta: note([entry(11, '/a'), entry(12, '/b')]),
        }),
        title(2, 12, '/b', [chapter(203, 3, downloaded), chapter(204, 4, downloaded)]),
    ];
};

test('the next chapter can come from another source of the title', async (t) => {
    // Opened without naming the title, as from Updates: the first source's own entry says it is linked.
    const f = await openReader(t, readerTitles(), { mangaId: 1, chapterId: 103 });
    f.click('#reader-next-ch');
    assert.deepEqual(f.routes, ['#reader/2/204?work=1']);
});

test('from a copy on a backup, the previous chapter is the one before it in the title', async (t) => {
    const f = await openReader(t, readerTitles(), { mangaId: 2, chapterId: 204, work: '1' });
    f.click('#reader-prev-ch');
    assert.deepEqual(f.routes, ['#reader/1/103?work=1']);
});

test('from a copy on a backup, Back returns to the title, not to the backup', async (t) => {
    const f = await openReader(t, readerTitles(), { mangaId: 2, chapterId: 204, work: '1' });
    f.click('#reader-back-btn');
    assert.deepEqual(f.routes, ['#manga/1']);
});

test('finishing a chapter finishes its copy on the other source', async (t) => {
    const f = await openReader(t, readerTitles(), { mangaId: 1, chapterId: 103 }, { mode: 'double' });
    f.scrub(9);
    await new Promise((resolve) => setTimeout(resolve, 525));
    f.cleanup();
    assert.deepEqual(f.calls, [[[203], { isRead: true }], [103, { lastPageRead: 9, isRead: true }]]);
});

// Control: a title with no links is read exactly as before.
test('a title without links keeps its own chapter list in the reader', async (t) => {
    const [primary] = readerTitles();
    primary.meta = [];
    const f = await openReader(t, [primary], { mangaId: 1, chapterId: 102 });
    f.click('#reader-next-ch');
    assert.deepEqual(f.routes, ['#reader/1/103']);
});

// ---- Engine calls ----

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

test('the links are saved in the title notes under the key the sync bridge reads', async (t) => {
    const asked = fakeEngine(t, { SetLinkedSources: () => ({}) });
    await api.setLinkedSources('7', '{"v":1}');
    assert.deepEqual(asked[0].variables.input, {
        meta: { mangaId: 7, key: 'meowmi.linkedSources', value: '{"v":1}' },
    });
});

test('a linked title is looked up by source and address, then by searching its source', async (t) => {
    const asked = fakeEngine(t, {
        FindMangaBySource: () => ({ mangas: { nodes: [] } }),
        FetchSourceManga: () => ({ fetchSourceManga: { mangas: [{ id: 5, url: '/other' }, { id: 6, url: '/x' }] } }),
        MangaDetail: ({ id }) => ({ manga: { id } }),
    });
    // A source id is a 64-bit number, so it travels as text.
    const found = await api.resolveLinkedManga({ sourceId: '7054823493563310336', url: '/x' }, { searchTitle: 'Clockwork Orchard' });
    assert.deepEqual(found, { id: 6 });
    assert.deepEqual(asked.map((a) => a.name), ['FindMangaBySource', 'FetchSourceManga', 'MangaDetail']);
    assert.deepEqual(asked[0].variables, { sourceId: '7054823493563310336', url: '/x' });
    assert.equal(asked[1].variables.query, 'Clockwork Orchard');

    // Without a title to search for, an unknown entry is simply not there.
    assert.equal(await api.resolveLinkedManga({ sourceId: '9', url: '/none' }), null);
});
