import test from 'node:test';
import assert from 'node:assert/strict';
import {
    api,
    hasRequiredCategorySelection,
    shouldCountChapterRead,
    similarBridge,
    syncBridge,
    vaultBridge,
} from '../js/graphql.js';
import { store } from '../js/state.js';
import { renderHomeView } from '../js/views/home.js';
import {
    formatSimilarChapterBadge,
    formatSimilarRating,
    formatSimilarRelationLabel,
    matchSimilarWithLibrary,
    renderMangaView,
    safeSimilarCoverUrl,
    selectResumeAndNextChapters,
} from '../js/views/manga.js';
import { renderReaderView } from '../js/views/reader.js';

const settle = () => new Promise((resolve) => setImmediate(resolve));

function setupGlobals(t, { storage = new Map() } = {}) {
    const win = new EventTarget();
    const doc = Object.assign(new EventTarget(), {
        hidden: false,
        body: { appendChild() {} },
        createElement: () => makeEl('div'),
    });
    const ls = {
        getItem: (k) => (storage.has(k) ? storage.get(k) : null),
        setItem: (k, v) => storage.set(k, String(v)),
        removeItem: (k) => storage.delete(k),
    };
    const originals = new Map();
    for (const [key, val] of [['window', win], ['document', doc], ['localStorage', ls]]) {
        originals.set(key, Object.getOwnPropertyDescriptor(globalThis, key));
        Object.defineProperty(globalThis, key, { configurable: true, value: val });
    }
    t.after(() => {
        for (const [key, desc] of originals) {
            if (desc) Object.defineProperty(globalThis, key, desc);
            else delete globalThis[key];
        }
    });
    return { win, doc, storage };
}

function makeEl(tag = 'div') {
    const listeners = new Map();
    const attrs = new Map();
    const classes = new Set();
    let html = '';
    const el = {
        tagName: tag.toUpperCase(),
        style: {},
        dataset: {},
        value: '',
        hidden: false,
        disabled: false,
        children: [],
        classList: {
            add: (...c) => c.forEach((x) => classes.add(x)),
            remove: (...c) => c.forEach((x) => classes.delete(x)),
            toggle: (c, force) => {
                if (force === true) classes.add(c);
                else if (force === false) classes.delete(c);
                else if (classes.has(c)) classes.delete(c);
                else classes.add(c);
            },
            contains: (c) => classes.has(c),
        },
        set innerHTML(v) { html = String(v ?? ''); },
        get innerHTML() { return html; },
        addEventListener: (type, fn) => {
            if (!listeners.has(type)) listeners.set(type, []);
            listeners.get(type).push(fn);
        },
        removeEventListener: (type, fn) => {
            const arr = listeners.get(type);
            if (!arr) return;
            const i = arr.indexOf(fn);
            if (i >= 0) arr.splice(i, 1);
        },
        dispatch: (type, ev = {}) => {
            const event = { target: el, currentTarget: el, preventDefault() {}, stopPropagation() {}, ...ev };
            for (const fn of [...(listeners.get(type) || [])]) fn(event);
        },
        setAttribute: (k, v) => attrs.set(k, String(v)),
        getAttribute: (k) => (attrs.has(k) ? attrs.get(k) : null),
        querySelector: () => null,
        querySelectorAll: () => [],
        appendChild: (child) => { el.children.push(child); return child; },
        remove: () => {},
        focus: () => {},
        contains: () => false,
        getBoundingClientRect: () => ({ left: 20, top: 20, right: 160, bottom: 230, width: 140, height: 210 }),
    };
    return el;
}

function makeStage() {
    const bySelector = new Map();
    const get = (sel) => {
        if (!bySelector.has(sel)) bySelector.set(sel, makeEl());
        return bySelector.get(sel);
    };
    const root = makeEl('div');
    root.querySelector = (sel) => get(sel);
    root.querySelectorAll = () => [];
    return { root, get };
}

test('shouldCountChapterRead covers 0, 1, multi-page, and advancingToNext rules', () => {
    assert.equal(shouldCountChapterRead(0, 0, false), false);
    assert.equal(shouldCountChapterRead(0, 0, true), false);
    assert.equal(shouldCountChapterRead(0, -3, true), false);
    assert.equal(shouldCountChapterRead(NaN, 10, false), false);

    assert.equal(shouldCountChapterRead(0, 1, false), true);
    assert.equal(shouldCountChapterRead(0, 1, true), true);
    assert.equal(shouldCountChapterRead(-1, 1, false), false);

    assert.equal(shouldCountChapterRead(0, 20, false), false);
    assert.equal(shouldCountChapterRead(0, 20, true), true);
    assert.equal(shouldCountChapterRead(1, 20, false), true);
    assert.equal(shouldCountChapterRead(13, 20, false), true);
    assert.equal(shouldCountChapterRead(19, 20, false), true);
    assert.equal(shouldCountChapterRead(-1, 20, true), false);
});

test('hasRequiredCategorySelection requires at least one numeric id > 0', () => {
    assert.equal(hasRequiredCategorySelection([]), false);
    assert.equal(hasRequiredCategorySelection(null), false);
    assert.equal(hasRequiredCategorySelection(undefined), false);
    assert.equal(hasRequiredCategorySelection([0]), false);
    assert.equal(hasRequiredCategorySelection(['0']), false);
    assert.equal(hasRequiredCategorySelection([-2]), false);
    assert.equal(hasRequiredCategorySelection([NaN]), false);
    assert.equal(hasRequiredCategorySelection([1]), true);
    assert.equal(hasRequiredCategorySelection([0, 3]), true);
    assert.equal(hasRequiredCategorySelection(['7']), true);
});

test('showContinueReading defaults to true and persists false toggle', (t) => {
    setupGlobals(t);
    assert.equal(store.getAppSettings().showContinueReading, true);
    const updated = store.setAppSettings({ showContinueReading: false });
    assert.equal(updated.showContinueReading, false);
    assert.equal(store.getAppSettings().showContinueReading, false);
});

test('Home continue hero shows exact Ch./Page copy, honors showContinueReading, and excludes locked Vault items', async (t) => {
    setupGlobals(t);
    const lib = [
        {
            id: 1,
            title: 'Public Series',
            sourceId: '5',
            url: '/pub',
            categories: { nodes: [{ id: 2, name: 'Reading' }] },
            lastReadChapter: { id: 10, chapterNumber: 47, lastPageRead: 13, pageCount: 32, lastReadAt: 1700000000 },
        },
        {
            id: 2,
            title: 'Secret Vault Title',
            sourceId: '5',
            url: '/secret',
            categories: { nodes: [{ id: 9, name: 'Private' }] },
            lastReadChapter: { id: 20, chapterNumber: 9, lastPageRead: 4, pageCount: 20, lastReadAt: 1900000000 },
        },
    ];
    t.mock.method(api, 'getLibrary', async () => lib);
    t.mock.method(api, 'getCategories', async () => [
        { id: 2, name: 'Reading', order: 1 },
        { id: 9, name: 'Private', order: 2 },
    ]);
    t.mock.method(vaultBridge, 'getStatus', async () => ({
        ok: true,
        vault: { enabled: true, isUnlocked: false, hiddenCategoryNames: ['Private'], hiddenMangaKeys: [] },
    }));

    store.setAppSettings({ showContinueReading: true });
    const s1 = makeStage();
    const cleanup1 = await renderHomeView(s1.root);
    t.after(cleanup1);
    assert.match(s1.root.innerHTML, /Continue where I left off/);
    assert.match(s1.root.innerHTML, /Ch\. 47 · Page 14 \/ 32/);
    assert.doesNotMatch(s1.root.innerHTML, /Secret Vault Title/);

    store.setAppSettings({ showContinueReading: false });
    assert.doesNotMatch(s1.root.innerHTML, /Continue where I left off/);
});

test('selectResumeAndNextChapters separates Continue Ch. X (p. Y) from Next Unread', () => {
    const chapters = [
        { id: 1, chapterNumber: 1, isRead: true, lastPageRead: 19, pageCount: 20, lastReadAt: 1000 },
        { id: 2, chapterNumber: 2, isRead: true, lastPageRead: 13, pageCount: 32, lastReadAt: 3000 },
        { id: 3, chapterNumber: 3, isRead: false, lastPageRead: 0, pageCount: 28, lastReadAt: 0 },
        { id: 4, chapterNumber: 4, isRead: false, lastPageRead: 4, pageCount: 25, lastReadAt: 2000 },
    ];
    const picked = selectResumeAndNextChapters(chapters);
    assert.equal(picked.resumeChapter?.id, 2);
    assert.equal(picked.nextUnreadChapter?.id, 3);
    assert.equal(picked.startChapter?.id, 3);

    const noResume = selectResumeAndNextChapters([
        { id: 10, chapterNumber: 1, isRead: true, lastPageRead: 0, pageCount: 20 },
        { id: 11, chapterNumber: 2, isRead: false, lastPageRead: 0, pageCount: 20 },
    ]);
    assert.equal(noResume.resumeChapter, null);
    assert.equal(noResume.nextUnreadChapter?.id, 11);
});

test('Similar Works pure helpers format ratings, chapter/status badges, relations, covers, and library matches', () => {
    assert.equal(formatSimilarRating(86), '★ 8.6');
    assert.equal(formatSimilarRating(0), '');
    assert.equal(formatSimilarRating(null), '');

    assert.equal(formatSimilarChapterBadge({ chapters: 200, status: 'FINISHED' }), '200 ch');
    assert.equal(formatSimilarChapterBadge({ chapters: null, status: 'RELEASING' }), 'Ongoing');
    assert.equal(formatSimilarChapterBadge({ chapters: 0, status: 'HIATUS' }), 'Hiatus');
    assert.equal(formatSimilarChapterBadge({ chapters: null, status: 'FINISHED' }), 'Finished');

    assert.equal(formatSimilarRelationLabel('RECOMMENDATION'), 'Similar');
    assert.equal(formatSimilarRelationLabel('SEQUEL'), 'Sequel');
    assert.equal(formatSimilarRelationLabel('SPIN_OFF'), 'Spin-off');
    assert.equal(formatSimilarRelationLabel('SIDE_STORY'), 'Side story');

    assert.equal(safeSimilarCoverUrl('https://s4.anilist.co/file/cover.jpg'), 'https://s4.anilist.co/file/cover.jpg');
    assert.equal(safeSimilarCoverUrl('http://insecure.example/a.jpg'), '');
    assert.equal(safeSimilarCoverUrl('javascript:alert(1)'), '');
    assert.equal(safeSimilarCoverUrl('data:image/png;base64,abc'), '');

    const matched = matchSimilarWithLibrary(
        [
            { title: 'Berserk!' },
            { title: 'Vagabond' },
        ],
        [
            { id: 42, title: 'berserk' },
        ],
    );
    assert.equal(matched[0].libraryMangaId, 42);
    assert.equal(matched[1].libraryMangaId, null);
});

test('manga.js Add to Library requires category selection, sets categories before inLibrary, and escapes Similar Works', async (t) => {
    setupGlobals(t);
    const ops = [];
    let modalBind = null;
    let modalHtml = '';
    const checkedBoxes = [];
    const modalEl = makeEl('div');
    modalEl.querySelectorAll = (sel) => (sel === 'input[name="catIds"]:checked' ? checkedBoxes : []);
    const modalQueryMap = new Map();
    modalEl.querySelector = (sel) => {
        if (!modalQueryMap.has(sel)) modalQueryMap.set(sel, makeEl());
        return modalQueryMap.get(sel);
    };

    t.mock.method(store, 'openModal', (html, onBind) => {
        modalHtml = html;
        modalBind = onBind;
        onBind?.(modalEl);
    });
    t.mock.method(store, 'closeModal', () => {});
    t.mock.method(store, 'showToast', () => {});
    t.mock.method(store, 'getAppSettings', () => ({ incognitoMode: false, downloadedOnly: false }));

    const manga = {
        id: 1,
        title: 'Seed Title',
        description: 'Existing synopsis',
        initialized: true,
        inLibrary: false,
        sourceId: '5',
        url: '/seed',
        meta: [],
        categories: { nodes: [] },
        chapters: { nodes: [
            { id: 101, chapterNumber: 1, isRead: true, lastPageRead: 13, pageCount: 32, lastReadAt: 5000, sourceOrder: 1 },
            { id: 102, chapterNumber: 2, isRead: false, lastPageRead: 0, pageCount: 24, lastReadAt: 0, sourceOrder: 2 },
        ] },
    };
    t.mock.method(api, 'getManga', async () => manga);
    t.mock.method(api, 'getCategories', async () => [
        { id: 0, name: 'Default' },
        { id: 3, name: 'Favorites' },
    ]);
    t.mock.method(api, 'getTrackers', async () => []);
    t.mock.method(api, 'getLibrary', async () => [
        { id: 99, title: 'Evil <script>alert(1)</script>', sourceId: '5', url: '/evil', categories: { nodes: [] } },
        { id: 77, title: 'Hidden Vault Match', sourceId: '5', url: '/hidden', categories: { nodes: [{ id: 8, name: 'Private' }] } },
    ]);
    t.mock.method(api, 'setMangaCategories', async (id, ids) => {
        ops.push(['categories', id, ids]);
        return { categories: { nodes: ids.map((cid) => ({ id: cid, name: 'Favorites' })) } };
    });
    t.mock.method(api, 'updateManga', async (id, patch) => {
        ops.push(['updateManga', id, patch]);
        return { id, ...patch };
    });
    t.mock.method(vaultBridge, 'getStatus', async () => ({
        ok: true,
        vault: { enabled: true, isUnlocked: false, hiddenCategoryNames: ['Private'], hiddenMangaKeys: [] },
    }));
    t.mock.method(syncBridge, 'getStatus', async () => ({ available: false }));
    t.mock.method(similarBridge, 'lookup', async () => ({
        ok: true,
        found: true,
        items: [
            {
                anilistId: 10,
                title: 'Evil <script>alert(1)</script>',
                coverUrl: 'https://s4.anilist.co/cover.jpg',
                averageScore: 86,
                chapters: 200,
                status: 'FINISHED',
                relation: 'SIMILAR',
                synopsis: '<b>Safe</b>',
                tags: ['Action'],
            },
            {
                anilistId: 11,
                title: 'Hidden Vault Match',
                coverUrl: 'http://insecure.example/x.jpg',
                averageScore: 70,
                chapters: null,
                status: 'RELEASING',
                relation: 'SEQUEL',
                synopsis: '',
                tags: [],
            },
        ],
    }));

    const s = makeStage();
    const cleanup = await renderMangaView(s.root, { id: 1 });
    t.after(cleanup);
    await settle();
    await settle();

    // Continue Ch. 1 (p. 14) rendered alongside Next Unread (Ch. 2)
    assert.match(s.root.innerHTML, /Continue Ch\. 1 \(p\. 14\)/);
    assert.match(s.root.innerHTML, /Next Unread \(Ch\. 2\)/);

    // Similar Works rendered & escaped, http:// cover rejected, Vault library match suppressed
    const simHtml = s.get('#manga-similar-section').innerHTML;
    assert.match(simHtml, /★ 8\.6/);
    assert.match(simHtml, /200 ch/);
    assert.match(simHtml, /Ongoing/);
    assert.match(simHtml, /In Library/);
    assert.doesNotMatch(simHtml, /<script>/);
    assert.doesNotMatch(simHtml, /http:\/\/insecure\.example/);
    assert.doesNotMatch(simHtml, /#manga\/77/);

    // Clicking Add to Library opens picker modal instead of calling updateManga directly
    s.get('#manga-library-btn').dispatch('click');
    assert.equal(ops.length, 0);
    assert.ok(modalBind);
    assert.match(modalHtml, /Choose Category to Add to Library/);
    assert.match(modalHtml, /Select at least one category to add to library/);
    assert.match(modalHtml, /\+ Create new category/);
    assert.doesNotMatch(modalHtml, /value="0"/);
    assert.match(modalHtml, /id="cat-modal-submit"[^>]*disabled/);

    // Submitting with 0 selected does nothing
    modalEl.querySelector('#cat-assign-form').dispatch('submit');
    await settle();
    assert.equal(ops.length, 0);

    // Selecting category 3 submits categories FIRST, then inLibrary: true
    checkedBoxes.push({ value: '3' });
    modalEl.querySelector('#cat-assign-form').dispatch('submit');
    await settle();
    assert.deepEqual(ops, [
        ['categories', 1, [3]],
        ['updateManga', 1, { inLibrary: true }],
    ]);
});

test('manga.js does not call similarBridge.lookup in incognito mode or for Vault titles', async (t) => {
    setupGlobals(t);
    let lookupCalls = 0;
    t.mock.method(similarBridge, 'lookup', async () => {
        lookupCalls += 1;
        return { ok: true, found: true, items: [] };
    });
    t.mock.method(api, 'getCategories', async () => []);
    t.mock.method(api, 'getTrackers', async () => []);
    t.mock.method(syncBridge, 'getStatus', async () => ({ available: false }));

    // Incognito case
    t.mock.method(store, 'getAppSettings', () => ({ incognitoMode: true, downloadedOnly: false }));
    t.mock.method(api, 'getManga', async () => ({
        id: 1, title: 'Private Reading', description: 'ok', initialized: true, inLibrary: true, sourceId: '5', url: '/p',
        meta: [], categories: { nodes: [] }, chapters: { nodes: [] },
    }));
    t.mock.method(vaultBridge, 'getStatus', async () => ({
        ok: true, vault: { enabled: false, isUnlocked: false, hiddenCategoryNames: [], hiddenMangaKeys: [] },
    }));
    const s1 = makeStage();
    const c1 = await renderMangaView(s1.root, { id: 1 });
    await settle();
    c1();
    assert.equal(lookupCalls, 0);

    // Vault-hidden case (even when unlocked, never send Vault titles to AniList!)
    store.getAppSettings.mock.mockImplementation(() => ({ incognitoMode: false, downloadedOnly: false }));
    api.getManga.mock.mockImplementation(async () => ({
        id: 2, title: 'Vault Series', description: 'ok', initialized: true, inLibrary: true, sourceId: '5', url: '/v',
        meta: [], categories: { nodes: [{ id: 9, name: 'Private' }] }, chapters: { nodes: [] },
    }));
    vaultBridge.getStatus.mock.mockImplementation(async () => ({
        ok: true, vault: { enabled: true, isUnlocked: true, hiddenCategoryNames: ['Private'], hiddenMangaKeys: [] },
    }));
    const s2 = makeStage();
    const c2 = await renderMangaView(s2.root, { id: 2 });
    await settle();
    c2();
    assert.equal(lookupCalls, 0);
});

test('reader.js Next Chapter from page 0 marks current chapter read while keeping lastPageRead: 0', async (t) => {
    setupGlobals(t);
    const writes = [];
    const elements = new Map();
    const el = (k) => {
        if (!elements.has(k)) {
            elements.set(k, Object.assign(new EventTarget(), {
                style: {}, dataset: {}, classList: { toggle() {}, add() {}, remove() {} },
                querySelector: el, querySelectorAll: () => [], setAttribute() {},
            }));
        }
        return elements.get(k);
    };
    t.mock.method(store, 'getReaderPrefs', () => ({ mode: 'paged-ltr' }));
    t.mock.method(store, 'getAppSettings', () => ({ incognitoMode: false }));
    t.mock.method(store, 'navigate', () => {});
    t.mock.method(api, 'getManga', async () => ({
        id: 1, title: 'Test', chapters: [
            { id: 10, name: 'Ch 10', sourceOrder: 1, isDownloaded: true, isRead: false, lastPageRead: 0 },
            { id: 11, name: 'Ch 11', sourceOrder: 2, isDownloaded: true, isRead: false, lastPageRead: 0 },
        ],
    }));
    t.mock.method(api, 'fetchChapterPages', async () => ({ pages: ['/a.png', '/b.png', '/c.png'] }));
    t.mock.method(api, 'updateChapter', async (id, patch) => { writes.push([id, patch]); });

    const cleanup = await renderReaderView(el('root'), { mangaId: 1, chapterId: 10 });
    el('#reader-next-ch').dispatchEvent(new Event('click'));
    cleanup();
    await settle();
    assert.deepEqual(writes, [[10, { lastPageRead: 0, isRead: true }]]);
});
