import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
    REVIEW_SCORES_META_KEY,
    api,
    scoreBridge,
    supabaseBridge,
    syncBridge,
    synopsisBridge,
    vaultBridge,
} from '../js/graphql.js';
import {
    REVIEW_SCORES_CACHE_KEY,
    REVIEW_SCORES_PARTIAL_TTL_MS,
    REVIEW_SCORES_SCHEMA_VERSION,
    REVIEW_SCORES_TTL_MS,
    classifyLibraryScoreCoverage,
    extractMangaDexIdFromManga,
    fetchAndCacheMangaScores,
    formatScoreBadge,
    getMangaReviewScores,
    getReviewScoreValue,
    normalizeReviewScoresData,
    normalizeScoreCacheTitleKey,
    readCachedReviewScores,
    reviewScoresFromMeta,
    sanitizeReviewSummary,
    writeCachedReviewScores,
} from '../js/review-scores.js';
import {
    createNavigationHistory,
    defaultSortDirection,
    normalizeSortDir,
    SORT_OPTIONS,
    store,
    VALID_SORT_KEYS,
} from '../js/state.js';
import { readSmartShelves } from '../js/smart-shelves.js';
import { renderHomeView } from '../js/views/home.js';
import { renderMangaView } from '../js/views/manga.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const webuiRoot = path.resolve(__dirname, '..');
const SMART_SHELVES_KEY = 'tachimeowmi.smartShelves.v1';

function withMockFetch(mockImpl, fn) {
    const originalFetch = globalThis.fetch;
    globalThis.fetch = mockImpl;
    return Promise.resolve()
        .then(fn)
        .finally(() => {
            globalThis.fetch = originalFetch;
        });
}

function makeFakeElement(tag, docRef) {
    const attrs = new Map();
    const classes = new Set();
    const children = [];
    const el = Object.assign(new EventTarget(), {
        tagName: String(tag || 'DIV').toUpperCase(),
        id: '',
        className: '',
        dataset: {},
        style: {},
        value: '',
        hidden: false,
        disabled: false,
        offsetWidth: 380,
        offsetHeight: 300,
        parentNode: null,
        children,
        classList: {
            add: (...names) => names.forEach((n) => classes.add(n)),
            remove: (...names) => names.forEach((n) => classes.delete(n)),
            toggle(name, force) {
                if (force === undefined) {
                    if (classes.has(name)) {
                        classes.delete(name);
                        return false;
                    }
                    classes.add(name);
                    return true;
                }
                if (force) classes.add(name);
                else classes.delete(name);
                return Boolean(force);
            },
            contains: (name) => classes.has(name),
        },
        setAttribute(name, val) {
            const s = String(val);
            attrs.set(name, s);
            if (name === 'id') el.id = s;
        },
        getAttribute: (name) => (attrs.has(name) ? attrs.get(name) : null),
        removeAttribute: (name) => attrs.delete(name),
        appendChild(child) {
            child.parentNode = el;
            children.push(child);
            if (child.id) docRef._byId.set(child.id, child);
            return child;
        },
        remove() {
            if (el.id && docRef._byId.get(el.id) === el) {
                docRef._byId.delete(el.id);
            }
            if (el.parentNode) {
                const idx = el.parentNode.children.indexOf(el);
                if (idx >= 0) el.parentNode.children.splice(idx, 1);
                el.parentNode = null;
            }
        },
        contains: (target) => target === el || children.some((c) => c === target || c.contains?.(target)),
        getBoundingClientRect: () => ({ left: 100, right: 260, top: 100, bottom: 320, width: 160, height: 220 }),
        closest: () => null,
        focus() {},
        querySelector: () => null,
        querySelectorAll: () => [],
    });
    let html = '';
    Object.defineProperty(el, 'innerHTML', {
        get: () => html,
        set: (v) => { html = String(v); },
    });
    return el;
}

function createMemoryStorage() {
    const map = new Map();
    return {
        map,
        api: {
            getItem: (k) => (map.has(k) ? map.get(k) : null),
            setItem: (k, v) => map.set(k, String(v)),
            removeItem: (k) => map.delete(k),
        },
    };
}

async function createHomeStage(t, {
    library,
    categories = [],
    vaultRes = { ok: true, vault: { enabled: false, hasPin: false, isUnlocked: false, hiddenCategoryNames: [], hiddenMangaKeys: [] } },
    syncStatus = { available: false },
    settings = {},
    savedShelves = null,
} = {}) {
    const elements = new Map();
    const routes = [];
    const toasts = [];
    const storage = createMemoryStorage();
    if (savedShelves) {
        storage.map.set(SMART_SHELVES_KEY, JSON.stringify(savedShelves));
    }

    const fakeDoc = Object.assign(new EventTarget(), {
        _byId: new Map(),
        body: null,
        createElement(tag) {
            return makeFakeElement(tag, fakeDoc);
        },
        getElementById(id) {
            return fakeDoc._byId.get(id) ?? null;
        },
    });
    fakeDoc.body = makeFakeElement('body', fakeDoc);

    const prev = {
        window: Object.getOwnPropertyDescriptor(globalThis, 'window'),
        document: Object.getOwnPropertyDescriptor(globalThis, 'document'),
        localStorage: Object.getOwnPropertyDescriptor(globalThis, 'localStorage'),
        innerWidth: Object.getOwnPropertyDescriptor(globalThis, 'innerWidth'),
        innerHeight: Object.getOwnPropertyDescriptor(globalThis, 'innerHeight'),
    };
    const fakeWin = new EventTarget();
    Object.defineProperty(globalThis, 'window', { configurable: true, value: fakeWin });
    Object.defineProperty(globalThis, 'document', { configurable: true, value: fakeDoc });
    Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: storage.api });
    Object.defineProperty(globalThis, 'innerWidth', { configurable: true, value: 1280 });
    Object.defineProperty(globalThis, 'innerHeight', { configurable: true, value: 720 });

    t.after(() => {
        store.clearSessionLibrarySort();
        for (const [k, desc] of Object.entries(prev)) {
            if (desc) Object.defineProperty(globalThis, k, desc);
            else delete globalThis[k];
        }
    });

    let appSettings = {
        downloadedOnly: false,
        libraryGridColumns: 'comfortable',
        libraryDefaultSort: 'lastUpdated',
        showUnreadBadge: true,
        showDownloadBadge: true,
        showContinueReading: true,
        homeHoverPreview: true,
        ...settings,
    };

    t.mock.method(api, 'getLibrary', async () => library);
    t.mock.method(api, 'getCategories', async () => categories);
    t.mock.method(vaultBridge, 'getStatus', async () => vaultRes);
    t.mock.method(syncBridge, 'getStatus', async () => syncStatus);
    t.mock.method(store, 'getAppSettings', () => appSettings);
    t.mock.method(store, 'setAppSettings', (patch) => {
        appSettings = { ...appSettings, ...patch };
        return appSettings;
    });
    t.mock.method(store, 'navigate', (hash) => routes.push(hash));
    t.mock.method(store, 'showToast', (msg, level = 'info') => toasts.push({ msg, level }));

    const el = (selector) => elements.get(selector) ?? null;
    function makeNode(selector) {
        const attrs = new Map();
        const classes = new Set();
        const node = Object.assign(new EventTarget(), {
            dataset: {},
            value: '',
            textContent: '',
            hidden: false,
            disabled: false,
            checked: false,
            focus() {},
            setAttribute(name, val) { attrs.set(name, String(val)); },
            getAttribute: (name) => (attrs.has(name) ? attrs.get(name) : null),
            removeAttribute: (name) => attrs.delete(name),
            classList: {
                toggle(name, force) {
                    if (force === undefined) {
                        if (classes.has(name)) { classes.delete(name); return false; }
                        classes.add(name); return true;
                    }
                    if (force) classes.add(name); else classes.delete(name);
                    return Boolean(force);
                },
                contains: (name) => classes.has(name),
            },
            querySelector: el,
            querySelectorAll(sel) {
                if (sel === '[data-smart-index]') return node.chips || [];
                return [];
            },
        });
        elements.set(selector, node);
        let html = '';
        Object.defineProperty(node, 'innerHTML', {
            configurable: true,
            get: () => html,
            set: (value) => {
                html = String(value);
                for (const [, id] of html.matchAll(/\bid="([a-z][\w-]*)"/g)) {
                    makeNode('#' + id);
                }
                node.chips = [...html.matchAll(/data-smart-index="(\d+)"/g)].map(([, idx]) => {
                    const chip = makeNode(`[data-smart-index="${idx}"]`);
                    chip.dataset.smartIndex = idx;
                    return chip;
                });
            },
        });
        return node;
    }

    const root = makeNode('root');
    const cleanup = await renderHomeView(root);
    t.after(cleanup);

    const ids = () => [...(el('#home-grid-container')?.innerHTML || '').matchAll(/data-manga-id="(\d+)"/g)].map((m) => m[1]);
    const fire = (selector, type = 'click', props = {}) => {
        const target = el(selector);
        assert.ok(target, `Expected ${selector}`);
        target.dispatchEvent(Object.assign(new Event(type), props));
    };
    const settle = () => new Promise((r) => setImmediate(r));
    return { root, el, fire, ids, routes, toasts, storage, fakeDoc, fakeWin, settle, cleanup };
}

test('syncBridge.loadConfig does not cache null forever and recovers when bridge comes online', async () => {
    let online = false;
    await withMockFetch(
        async (url) => {
            if (url.startsWith('/sync-config.json')) {
                if (!online) return new Response('offline', { status: 503 });
                return new Response(JSON.stringify({
                    apiBase: 'http://127.0.0.1:4568',
                    token: 'live-tok-99',
                    version: '1.0.29',
                    build: 34,
                }), { status: 200, headers: { 'Content-Type': 'application/json' } });
            }
            if (url.includes('/sync/handshake')) {
                if (!online) throw new Error('ECONNREFUSED');
                return new Response('Not found', { status: 404 });
            }
            return new Response(JSON.stringify({ ok: true, data: { averageScore: 8.5, sites: {} } }), { status: 200 });
        },
        async () => {
            // Reset any prior cached state first.
            const first = await syncBridge.loadConfig(true);
            assert.equal(first, null);

            // Second call without force must retry instead of returning cached null forever.
            online = true;
            const second = await syncBridge.loadConfig(false);
            assert.ok(second, 'Expected loadConfig() to retry after previous null');
            assert.equal(second.token, 'live-tok-99');
        },
    );
});

test('scoreBridge.lookup and api.saveMangaReviewScores match contract #6', async () => {
    const calls = [];
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url.startsWith('/sync-config.json')) {
                return new Response(JSON.stringify({
                    apiBase: 'http://127.0.0.1:4568',
                    token: 'score-tok',
                    version: '1.0.29',
                    build: 34,
                }), { status: 200, headers: { 'Content-Type': 'application/json' } });
            }
            if (url === '/api/graphql') {
                return new Response(JSON.stringify({
                    data: { setMangaMeta: { meta: { key: REVIEW_SCORES_META_KEY, value: '{}' } } },
                }), { status: 200 });
            }
            return new Response(JSON.stringify({
                ok: true,
                data: {
                    version: 1,
                    updatedAt: 1735550000000,
                    averageScore: 8.55,
                    sites: {
                        anilist: { score: 8.6, rawScore: 86, scale: 100 },
                        mal: { score: 8.72, rawScore: 8.72, scale: 10 },
                        mangaupdates: { score: 8.33, rawScore: 8.33, scale: 10 },
                    },
                    review: null,
                },
            }), { status: 200 });
        },
        async () => {
            await syncBridge.loadConfig(true);
            calls.length = 0;
            const res = await scoreBridge.lookup({
                title: 'Frieren',
                malId: 126287,
                anilistId: 118586,
                mangaUpdatesId: 0,
                includeReview: true,
            });
            assert.equal(res.ok, true);
            assert.equal(calls[0].url, 'http://127.0.0.1:4568/scores/lookup');
            assert.equal(calls[0].init.method, 'POST');
            assert.equal(calls[0].init.headers['X-Meowmi-Token'], 'score-tok');
            assert.deepEqual(JSON.parse(calls[0].init.body), {
                title: 'Frieren',
                malId: 126287,
                anilistId: 118586,
                includeReview: true,
            });

            calls.length = 0;
            await api.saveMangaReviewScores(77, res.data);
            assert.equal(calls[0].url, '/api/graphql');
            const gqlBody = JSON.parse(calls[0].init.body);
            assert.equal(gqlBody.variables.input.meta.mangaId, 77);
            assert.equal(gqlBody.variables.input.meta.key, REVIEW_SCORES_META_KEY);
            assert.equal(JSON.parse(gqlBody.variables.input.meta.value).averageScore, 8.55);
        },
    );
});

test('review-scores normalizes sites, strips spoilers, ignores 0/missing, and formats badges', () => {
    const cleaned = sanitizeReviewSummary('Great ~!secret spoiler!~ <b>story</b> **with** [markdown](https://example.com) ' + 'x'.repeat(280));
    assert.doesNotMatch(cleaned, /secret spoiler/);
    assert.doesNotMatch(cleaned, /<b>|\*\*/);
    assert.equal(cleaned.length <= 260, true);

    const normalized = normalizeReviewScoresData({
        sites: {
            anilist: { score: 86, rawScore: 86, scale: 100 },
            mal: { score: 0 },
            mangaupdates: { score: 8.33, rawScore: 8.33, scale: 10 },
        },
        review: { source: 'AniList', summary: 'Top tier ~!ending!~ fantasy.', rating: 90, author: 'alice' },
    });
    assert.equal(normalized.sites.anilist.score, 8.6);
    assert.equal(normalized.sites.mal, undefined);
    assert.equal(normalized.sites.mangaupdates.score, 8.33);
    assert.equal(normalized.averageScore, 8.47);
    assert.equal(normalized.review.summary, 'Top tier fantasy.');

    const empty = normalizeReviewScoresData({ sites: { anilist: { score: 0 }, mal: { score: -1 } } });
    assert.equal(empty.averageScore, null);

    assert.equal(formatScoreBadge(normalized, 'reviewAvg').text, '\u2605 8.5');
    assert.equal(formatScoreBadge(normalized, 'reviewAnilist').text, 'AL 8.6');
    assert.equal(formatScoreBadge(normalized, 'reviewMal'), null);
    assert.equal(formatScoreBadge(normalized, 'reviewMu').text, 'MU 8.3');
});

test('getReviewScoreValue returns null for missing/expired scores and never 0', (t) => {
    const storage = createMemoryStorage();
    const prev = globalThis.localStorage;
    globalThis.localStorage = storage.api;
    t.after(() => {
        if (prev === undefined) delete globalThis.localStorage;
        else globalThis.localStorage = prev;
    });

    const manga = { id: 10, sourceId: '1', url: '/m/10', title: 'Test', meta: [] };
    storage.map.set(REVIEW_SCORES_CACHE_KEY, JSON.stringify({
        '1|/m/10': {
            version: 2,
            updatedAt: Date.now() - REVIEW_SCORES_TTL_MS - 1000,
            averageScore: 9.0,
            sites: { anilist: { score: 9.0 } },
        },
    }));
    assert.equal(getMangaReviewScores(manga), null);
    assert.equal(getReviewScoreValue(manga, 'average'), null);

    manga.meta = [{
        key: REVIEW_SCORES_META_KEY,
        value: JSON.stringify({
            version: 2,
            updatedAt: Date.now(),
            averageScore: 0,
            sites: { anilist: { score: 0 }, mal: { score: 8.8 } },
        }),
    }];
    assert.equal(getReviewScoreValue(manga, 'anilist'), null);
    assert.equal(getReviewScoreValue(manga, 'mal'), 8.8);
    assert.equal(getReviewScoreValue(manga, 'average'), 8.8);
});

test('Smart Shelves & Random retry on click when vault unverified, recover cleanly, and toast when offline', async (t) => {
    const library = [
        { id: 1, title: 'Public One', categories: [{ id: 1, name: 'Pub' }] },
        { id: 2, title: 'Vault Secret', categories: [{ id: 9, name: 'Vault' }] },
    ];
    let online = false;
    const vault = { enabled: true, hasPin: true, isUnlocked: false, hiddenCategoryNames: ['Vault'], hiddenMangaKeys: [] };

    const s = await createHomeStage(t, {
        library,
        categories: [{ id: 1, name: 'Pub' }, { id: 9, name: 'Vault' }],
        vaultRes: { ok: false, offline: true, vault: { enabled: false, hasPin: false, isUnlocked: false, hiddenCategoryNames: [], hiddenMangaKeys: [] } },
    });

    t.mock.method(syncBridge, 'loadConfig', async () => (online ? { apiBase: 'http://127.0.0.1:4568', token: 't' } : null));
    vaultBridge.getStatus.mock.mockImplementation(async () => (online ? { ok: true, vault } : { ok: false, offline: true, vault }));

    // Buttons must be clickable with data-vault-unverified="true", NOT silently disabled.
    assert.equal(s.el('#smart-shelf-toggle').disabled, false);
    assert.equal(s.el('#smart-shelf-toggle').getAttribute('data-vault-unverified'), 'true');
    assert.equal(s.el('#smart-shelf-random').disabled, false);
    assert.equal(s.el('#smart-shelf-random').getAttribute('data-vault-unverified'), 'true');

    // Offline click shows clear toast explaining why.
    s.fire('#smart-shelf-toggle');
    await s.settle();
    await s.settle();
    assert.match(s.toasts.at(-1)?.msg || '', /Desktop bridge is offline/);
    assert.equal(s.el('#smart-shelf-editor').hidden, true);

    // Bridge comes online: clicking Smart Shelves verifies Vault and opens editor!
    online = true;
    s.fire('#smart-shelf-toggle');
    await s.settle();
    await s.settle();
    assert.equal(s.el('#smart-shelf-toggle').getAttribute('data-vault-unverified'), null);
    assert.equal(s.el('#smart-shelf-editor').hidden, false);

    // Clicking Random now picks ONLY from visible (Public One), never Vault Secret.
    s.fire('#smart-shelf-random');
    await s.settle();
    assert.deepEqual(s.routes, ['#manga/1']);
});

test('sorting supports lastUpdated, review sites, totalChapters, downloaded, asc/desc toggle, and unrated always last', async (t) => {
    const now = Date.now();
    const metaScores = (obj) => [{ key: REVIEW_SCORES_META_KEY, value: JSON.stringify({ version: 2, updatedAt: now, ...obj }) }];
    const library = [
        {
            id: 1,
            title: 'Alpha',
            latestUploadedChapter: { id: 101, chapterNumber: 10, uploadDate: now - 5000 },
            libraryChapters: { totalCount: 10 },
            downloadCount: 2,
            meta: metaScores({ sites: { anilist: { score: 7.0 }, mal: { score: 9.0 }, mangaupdates: { score: 6.5 } } }),
        },
        {
            id: 2,
            title: 'Beta',
            latestUploadedChapter: { id: 102, chapterNumber: 20, uploadDate: now - 1000 },
            libraryChapters: { totalCount: 50 },
            downloadCount: 0,
            meta: metaScores({ sites: { anilist: { score: 9.2 }, mal: { score: 7.5 }, mangaupdates: { score: 8.9 } } }),
        },
        {
            id: 3,
            title: 'Gamma',
            latestUploadedChapter: null,
            libraryChapters: { totalCount: 30 },
            downloadCount: 5,
            meta: [],
        },
    ];

    const s = await createHomeStage(t, { library });

    // Confirm shared sort keys include all required values.
    for (const key of ['lastUpdated', 'lastRead', 'reviewAvg', 'reviewMangadex', 'reviewAnilist', 'reviewMal', 'reviewMu', 'title', 'unread', 'added', 'totalChapters', 'downloaded']) {
        assert.ok(VALID_SORT_KEYS.has(key), key);
    }
    assert.equal(SORT_OPTIONS.length, 12);
    assert.equal(defaultSortDirection('title'), 'asc');
    assert.equal(defaultSortDirection('lastUpdated'), 'desc');
    assert.equal(normalizeSortDir('invalid', 'title'), 'asc');

    const pickSort = (val) => {
        s.el('#home-sort').value = val;
        s.fire('#home-sort', 'change');
    };

    // lastUpdated: missing (id 3) ALWAYS last in both desc and asc!
    pickSort('lastUpdated');
    assert.deepEqual(s.ids(), ['2', '1', '3']);
    s.fire('#home-sort-dir');
    assert.deepEqual(s.ids(), ['1', '2', '3']);

    // reviewAvg: Beta avg=8.53, Alpha avg=7.50, Gamma unrated ALWAYS last!
    pickSort('reviewAvg');
    assert.deepEqual(s.ids(), ['2', '1', '3']);
    assert.match(s.el('#home-grid-container').innerHTML, /class="badge-score tnum"/);
    s.fire('#home-sort-dir');
    assert.deepEqual(s.ids(), ['1', '2', '3']);

    // reviewAnilist: Beta 9.2 > Alpha 7.0, Gamma last
    pickSort('reviewAnilist');
    assert.deepEqual(s.ids(), ['2', '1', '3']);
    // Fetch bar shown because Gamma is missing scores
    assert.equal(s.el('#home-scores-bar').hidden, false);
    assert.match(s.el('#home-scores-bar').innerHTML, /2 \/ 3 scored/);

    // reviewMal: Alpha 9.0 > Beta 7.5, Gamma last
    pickSort('reviewMal');
    assert.deepEqual(s.ids(), ['1', '2', '3']);

    // reviewMu: Beta 8.9 > Alpha 6.5, Gamma last
    pickSort('reviewMu');
    assert.deepEqual(s.ids(), ['2', '1', '3']);

    // totalChapters: desc 50, 30, 10 -> 2, 3, 1; asc -> 1, 3, 2
    pickSort('totalChapters');
    assert.deepEqual(s.ids(), ['2', '3', '1']);
    s.fire('#home-sort-dir');
    assert.deepEqual(s.ids(), ['1', '3', '2']);

    // downloaded: desc 5, 2, 0 -> 3, 1, 2
    pickSort('downloaded');
    assert.deepEqual(s.ids(), ['3', '1', '2']);
});

test('smart shelf saved sort is backward compatible and applies/re-sorts live', async (t) => {
    const library = [
        { id: 1, title: 'Zeta', libraryChapters: { totalCount: 5 }, unreadCount: 1 },
        { id: 2, title: 'Alpha', libraryChapters: { totalCount: 40 }, unreadCount: 8 },
    ];
    const s = await createHomeStage(t, { library });

    // Save WITHOUT custom sort -> omits sortBy/sortDir
    s.fire('#smart-shelf-toggle');
    s.el('#smart-shelf-name').value = 'DefaultSort';
    s.el('#smart-shelf-query').value = 'unread:>=1';
    s.el('#smart-shelf-sort').value = '';
    s.fire('#smart-shelf-form', 'submit');
    assert.deepEqual(readSmartShelves().shelves, [{ name: 'DefaultSort', query: 'unread:>=1' }]);

    // Save WITH custom sort -> persists sortBy/sortDir
    s.fire('#smart-shelf-toggle');
    s.el('#smart-shelf-name').value = 'BigSeries';
    s.el('#smart-shelf-query').value = 'unread:>=1';
    s.el('#smart-shelf-sort').value = 'totalChapters';
    s.el('#smart-shelf-sort-dir').value = 'desc';
    s.fire('#smart-shelf-form', 'submit');
    const saved = readSmartShelves().shelves;
    assert.deepEqual(saved[0], { name: 'BigSeries', query: 'unread:>=1', sortBy: 'totalChapters', sortDir: 'desc' });
    assert.deepEqual(s.ids(), ['2', '1']);

    // Changing #home-sort re-sorts the active Smart Shelf live
    s.el('#home-sort').value = 'title';
    s.fire('#home-sort', 'change');
    s.fire('#home-sort-dir'); // desc
    assert.deepEqual(s.ids(), ['1', '2']);
});

test('Netflix hover preview renders details, lazy-fetches scores/synopsis, respects toggle, and cleans up', async (t) => {
    const library = [
        {
            id: 42,
            title: 'Dungeon Meshi',
            author: 'Ryoko Kui',
            status: 'COMPLETED',
            source: { id: '1', displayName: 'ExampleSource' },
            sourceId: '1',
            url: '/m/42',
            description: '',
            genre: ['Fantasy', 'Comedy', 'Adventure', 'Cooking', 'Seinen'],
            unreadCount: 3,
            latestUploadedChapter: { id: 900, chapterNumber: 97, uploadDate: Date.now() - 86400000 },
            lastReadChapter: { id: 897, chapterNumber: 94, lastReadAt: Date.now() - 3600000 },
            meta: [],
        },
    ];

    t.mock.method(scoreBridge, 'lookup', async () => ({
        ok: true,
        data: {
            version: 1,
            updatedAt: Date.now(),
            averageScore: 8.9,
            sites: {
                anilist: { score: 8.9 },
                mal: { score: 8.85 },
                mangaupdates: { score: 8.95 },
            },
            review: { source: 'AniList', summary: 'Warm worldbuilding and great cast.', rating: 92, author: 'bob' },
        },
    }));
    t.mock.method(synopsisBridge, 'lookup', async () => ({
        ok: true,
        synopsis: 'Adventurers cook monsters to save a sister.',
        source: 'AniList',
    }));

    const s = await createHomeStage(t, { library });
    const fakeCard = {
        dataset: { mangaId: '42' },
        contains: () => false,
        getBoundingClientRect: () => ({ left: 100, right: 260, top: 100, bottom: 320 }),
    };
    const ev = new Event('mouseover');
    Object.defineProperty(ev, 'target', {
        value: { closest: (sel) => (sel === '.manga-card' ? fakeCard : null) },
    });
    s.el('#home-grid-container').dispatchEvent(ev);

    // Wait past 280ms hover-intent delay + lazy fetch promises.
    await new Promise((r) => setTimeout(r, 340));
    await s.settle();
    await s.settle();

    const pop = s.fakeDoc.getElementById('home-hover-preview');
    assert.ok(pop, '#home-hover-preview must open after hover-intent delay');
    assert.match(pop.innerHTML, /Dungeon Meshi/);
    assert.match(pop.innerHTML, /Ryoko Kui/);
    assert.match(pop.innerHTML, /AniList 8\.9/);
    assert.match(pop.innerHTML, /MAL 8\.8|MAL 8\.9/);
    assert.match(pop.innerHTML, /MU 8\.9|MU 9\.0/);
    assert.match(pop.innerHTML, /Warm worldbuilding and great cast\./);
    assert.match(pop.innerHTML, /Adventurers cook monsters to save a sister\./);
    assert.match(pop.innerHTML, /Ch\. 97/);
    assert.match(pop.innerHTML, /Continue/);
    assert.match(pop.innerHTML, /Open Details/);

    // Escape closes popover.
    s.fakeWin.dispatchEvent(Object.assign(new Event('keydown'), { key: 'Escape' }));
    assert.equal(s.fakeDoc.getElementById('home-hover-preview'), null);

    // Toggle off suppresses preview.
    s.fire('#home-hover-preview-toggle');
    assert.equal(s.el('#home-hover-preview-toggle').getAttribute('aria-pressed'), 'false');
    s.el('#home-grid-container').dispatchEvent(ev);
    await new Promise((r) => setTimeout(r, 320));
    assert.equal(s.fakeDoc.getElementById('home-hover-preview'), null);

    // Cleanup removes any open popover cleanly.
    s.fire('#home-hover-preview-toggle');
    s.el('#home-grid-container').dispatchEvent(ev);
    await new Promise((r) => setTimeout(r, 320));
    assert.ok(s.fakeDoc.getElementById('home-hover-preview'));
    s.cleanup();
    assert.equal(s.fakeDoc.getElementById('home-hover-preview'), null);
});

test('createNavigationHistory supports replaceCurrent and popWhile for loop-free Reader back', () => {
    const h = createNavigationHistory(20);
    h.push('#home', 0);
    h.push('#browse', 200);
    h.push('#manga/1', 450);

    // Multi-step back: #manga/1 -> #browse -> #home -> disabled
    assert.deepEqual(h.back(), { hash: '#browse', scrollY: 450 });
    assert.deepEqual(h.back(), { hash: '#home', scrollY: 200 });
    assert.equal(h.back(), null);
    assert.equal(h.canGoBack(), false);

    // Reader chapter-to-chapter navigation replaces current instead of polluting Back stack.
    h.push('#reader/1/10', 300);
    h.replaceCurrent('#reader/1/11', 0);
    h.replaceCurrent('#reader/1/12', 0);
    assert.equal(h.current().hash, '#reader/1/12');
    assert.deepEqual(h.peekBack(), { hash: '#home', scrollY: 300 });

    // Exiting Reader pops all #reader/* entries and lands cleanly on #manga/1 -> #home.
    h.popWhile((hash) => hash.startsWith('#reader/'));
    assert.deepEqual(h.current(), { hash: '#home', scrollY: 300 });
    h.push('#manga/1', 0);
    assert.deepEqual(h.back(), { hash: '#home', scrollY: 0 });
    assert.equal(h.canGoBack(), false);
});

test('hover preview and review score fetch never leak lookups when vault is unverified or locked', async (t) => {
    const library = [
        {
            id: 1,
            title: 'Public Title',
            sourceId: '1',
            url: '/m/1',
            description: '',
            categories: [{ id: 1, name: 'Pub' }],
            meta: [],
        },
        {
            id: 2,
            title: 'Vault Hidden Title',
            sourceId: '9',
            url: '/m/secret',
            description: '',
            categories: [{ id: 9, name: 'Vault' }],
            meta: [],
        },
    ];
    const scoreCalls = [];
    const synCalls = [];
    t.mock.method(scoreBridge, 'lookup', async (payload) => {
        scoreCalls.push(payload?.title || '');
        return { ok: true, data: { version: 1, updatedAt: Date.now(), averageScore: 8.1, sites: { anilist: { score: 8.1 } }, review: null } };
    });
    t.mock.method(synopsisBridge, 'lookup', async (title) => {
        synCalls.push(title);
        return { ok: true, synopsis: 'Loaded.', source: 'AniList' };
    });

    // Case 1: Vault unverified (offline) -> hover preview opens WITHOUT external lookups or loading labels,
    // and score fetch bar refuses to lookup until Vault is verified.
    const sOffline = await createHomeStage(t, {
        library,
        categories: [{ id: 1, name: 'Pub' }, { id: 9, name: 'Vault' }],
        vaultRes: { ok: false, offline: true, vault: { enabled: false, hasPin: false, isUnlocked: false, hiddenCategoryNames: [], hiddenMangaKeys: [] } },
    });
    t.mock.method(syncBridge, 'loadConfig', async () => null);
    vaultBridge.getStatus.mock.mockImplementation(async () => ({ ok: false, offline: true, vault: { enabled: false, hasPin: false, isUnlocked: false, hiddenCategoryNames: [], hiddenMangaKeys: [] } }));

    const secretCard = {
        dataset: { mangaId: '2' },
        contains: () => false,
        getBoundingClientRect: () => ({ left: 100, right: 260, top: 100, bottom: 320 }),
    };
    const ev = new Event('mouseover');
    Object.defineProperty(ev, 'target', {
        value: { closest: (sel) => (sel === '.manga-card' ? secretCard : null) },
    });
    sOffline.el('#home-grid-container').dispatchEvent(ev);
    await new Promise((r) => setTimeout(r, 340));
    await sOffline.settle();
    const popOffline = sOffline.fakeDoc.getElementById('home-hover-preview');
    assert.ok(popOffline, 'Hover preview should still display local fields');
    assert.doesNotMatch(popOffline.innerHTML, /Loading review scores/);
    assert.doesNotMatch(popOffline.innerHTML, /Loading synopsis/);
    assert.deepEqual(scoreCalls, []);
    assert.deepEqual(synCalls, []);

    // Switch to review score sort and click Fetch review scores while offline -> must NOT call scoreBridge.lookup.
    sOffline.el('#home-sort').value = 'reviewAvg';
    sOffline.fire('#home-sort', 'change');
    sOffline.fire('#home-scores-fetch-btn');
    await sOffline.settle();
    await sOffline.settle();
    assert.deepEqual(scoreCalls, []);
    assert.match(sOffline.toasts.at(-1)?.msg || '', /Desktop bridge is offline/);
    sOffline.cleanup();

    // Case 2: Vault verified & locked -> score fetch only queries Public Title, never Vault Hidden Title.
    const lockedVault = { enabled: true, hasPin: true, isUnlocked: false, hiddenCategoryNames: ['Vault'], hiddenMangaKeys: ['9|/m/secret'] };
    const sLocked = await createHomeStage(t, {
        library,
        categories: [{ id: 1, name: 'Pub' }, { id: 9, name: 'Vault' }],
        vaultRes: { ok: true, vault: lockedVault },
    });
    sLocked.el('#home-sort').value = 'reviewAvg';
    sLocked.fire('#home-sort', 'change');
    sLocked.fire('#home-scores-fetch-btn');
    await sLocked.settle();
    await sLocked.settle();
    await sLocked.settle();
    assert.deepEqual(scoreCalls, ['Public Title']);
});

test('reader.js handles Alt+ArrowLeft and Mouse Back (button 3) via exitReader()', () => {
    const readerJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'reader.js'), 'utf8');
    const appJs = fs.readFileSync(path.join(webuiRoot, 'js', 'app.js'), 'utf8');
    assert.match(readerJs, /e\.key === 'ArrowLeft' && e\.altKey[\s\S]*?exitReader\(\)/);
    assert.match(readerJs, /function onMouseBackPrevent[\s\S]*?e\.button !== 3/);
    assert.match(readerJs, /function onMouseBackButton[\s\S]*?exitReader\(\)/);
    assert.match(appJs, /navHistory\.push\(normalizedTarget, top \? top\.scrollY : 0\)/);
});

test('review-scores.js, state.js, app.js, reader.js, more.js, and styles.css contain zero emojis', () => {
    const emojiRe = /\p{Extended_Pictographic}/u;
    const files = [
        'js/review-scores.js',
        'js/state.js',
        'js/app.js',
        'js/views/reader.js',
        'js/views/more.js',
        'js/views/home.js',
        'js/views/manga.js',
        'styles.css',
    ];
    for (const rel of files) {
        const src = fs.readFileSync(path.join(webuiRoot, rel), 'utf8');
        assert.equal(emojiRe.test(src), false, `${rel} must not contain emojis`);
    }
});

test('reviewMangadex sort, MD badge, UUID remoteId, partial TTL, and scoreBridge forwarding', async (t) => {
    const storage = createMemoryStorage();
    const prev = Object.getOwnPropertyDescriptor(globalThis, 'localStorage');
    Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: storage.api });
    t.after(() => {
        if (prev) Object.defineProperty(globalThis, 'localStorage', prev);
        else delete globalThis.localStorage;
    });

    const uuidA = '550e8400-e29b-41d4-a716-446655440000';
    const uuidB = 'a1b2c3d4-e5f6-4a7b-8c9d-0123456789ab';

    assert.equal(extractMangaDexIdFromManga({ url: `/title/${uuidA}/frieren` }), uuidA);
    assert.equal(extractMangaDexIdFromManga({ realUrl: `https://mangadex.org/manga/${uuidB.toUpperCase()}` }), uuidB);
    assert.equal(extractMangaDexIdFromManga({ url: '/series/not-a-uuid' }), '');

    const normalized = normalizeReviewScoresData({
        reviewFetched: true,
        partial: true,
        sites: {
            mangadex: {
                score: 8.81,
                rawScore: 8.81,
                scale: 10,
                votes: 4356,
                remoteId: uuidA,
                url: `https://mangadex.org/title/${uuidA}`,
            },
            anilist: { score: 7.6, remoteId: 12345 },
        },
    });
    assert.equal(normalized.sites.mangadex.remoteId, uuidA);
    assert.equal(normalized.sites.anilist.remoteId, 12345);
    assert.equal(normalized.reviewFetched, true);
    assert.equal(normalized.partial, true);
    assert.deepEqual(formatScoreBadge(normalized, 'reviewMangadex'), {
        text: 'MD 8.8',
        title: 'MangaDex score: 8.81 / 10',
        site: 'mangadex',
        value: 8.81,
    });

    // Partial entries expire after 24h; full entries live 7d.
    const baseTime = 1_700_000_000_000;
    const partialManga = { id: 91, sourceId: 'md', url: `/title/${uuidA}` };
    const fullManga = { id: 92, sourceId: 'md', url: `/title/${uuidB}` };
    writeCachedReviewScores(partialManga, { updatedAt: baseTime, partial: true, sites: { mangadex: { score: 8.5, remoteId: uuidA } } }, baseTime);
    writeCachedReviewScores(fullManga, { updatedAt: baseTime, partial: false, sites: { mangadex: { score: 9.1, remoteId: uuidB } } }, baseTime);
    assert.ok(readCachedReviewScores(partialManga, baseTime + REVIEW_SCORES_PARTIAL_TTL_MS - 1));
    assert.equal(readCachedReviewScores(partialManga, baseTime + REVIEW_SCORES_PARTIAL_TTL_MS + 1), null);
    assert.ok(readCachedReviewScores(fullManga, baseTime + REVIEW_SCORES_PARTIAL_TTL_MS + 1));
    assert.equal(readCachedReviewScores(fullManga, baseTime + REVIEW_SCORES_TTL_MS + 1), null);

    // Home sorting puts unrated last in BOTH desc and asc for reviewMangadex.
    const now = Date.now();
    const meta = (obj) => [{ key: REVIEW_SCORES_META_KEY, value: JSON.stringify({ version: 2, updatedAt: now, ...obj }) }];
    const library = [
        { id: 1, title: 'LowMD', meta: meta({ sites: { mangadex: { score: 7.2, remoteId: uuidA } } }) },
        { id: 2, title: 'HighMD', meta: meta({ sites: { mangadex: { score: 9.4, remoteId: uuidB } } }) },
        { id: 3, title: 'NoMD', meta: meta({ sites: { anilist: { score: 8.0 } } }) },
    ];
    const s = await createHomeStage(t, { library });
    s.el('#home-sort').value = 'reviewMangadex';
    s.fire('#home-sort', 'change');
    assert.deepEqual(s.ids(), ['2', '1', '3']);
    assert.match(s.el('#home-grid-container').innerHTML, /MD 9\.4/);
    s.fire('#home-sort-dir');
    assert.deepEqual(s.ids(), ['1', '2', '3']);

    // scoreBridge.lookup forwards mangadexId, sourceUrl, and forceRefresh.
    const calls = [];
    await withMockFetch(async (url, init) => {
        calls.push({ url, init });
        if (url.startsWith('/sync-config.json')) {
            return new Response(JSON.stringify({ apiBase: 'http://127.0.0.1:4568', token: 'tok-md' }), { status: 200 });
        }
        return new Response(JSON.stringify({ ok: true, data: { updatedAt: now, reviewFetched: true, sites: {} } }), { status: 200 });
    }, async () => {
        await syncBridge.loadConfig(true);
        calls.length = 0;
        await scoreBridge.lookup({
            title: 'Test',
            mangadexId: uuidA,
            sourceUrl: `https://mangadex.org/title/${uuidA}`,
            includeReview: true,
            forceRefresh: true,
        });
        assert.deepEqual(JSON.parse(calls[0].init.body), {
            title: 'Test',
            mangadexId: uuidA,
            sourceUrl: `https://mangadex.org/title/${uuidA}`,
            includeReview: true,
            forceRefresh: true,
        });
    });
});

test('hover preview does not re-fetch when reviewFetched is true even with null review and 0 sites', async (t) => {
    let lookupCalls = 0;
    t.mock.method(scoreBridge, 'lookup', async () => {
        lookupCalls += 1;
        return {
            ok: true,
            data: {
                version: 1,
                updatedAt: Date.now(),
                reviewFetched: true,
                partial: false,
                averageScore: null,
                sites: {},
                review: null,
            },
        };
    });
    t.mock.method(synopsisBridge, 'lookup', async () => ({ ok: false }));

    const library = [{
        id: 55,
        title: 'Obscure Indie',
        sourceId: '1',
        url: '/m/55',
        description: 'Already has a description.',
        meta: [],
    }];
    const s = await createHomeStage(t, { library });
    const fakeCard = {
        dataset: { mangaId: '55' },
        contains: () => false,
        getBoundingClientRect: () => ({ left: 100, right: 260, top: 100, bottom: 320 }),
    };
    const makeHover = () => {
        const ev = new Event('mouseover');
        Object.defineProperty(ev, 'target', {
            value: { closest: (sel) => (sel === '.manga-card' ? fakeCard : null) },
        });
        return ev;
    };

    // First hover fetches once and settles cleanly on "No review scores found".
    s.el('#home-grid-container').dispatchEvent(makeHover());
    await new Promise((r) => setTimeout(r, 340));
    await s.settle();
    await s.settle();
    assert.equal(lookupCalls, 1);
    const pop1 = s.fakeDoc.getElementById('home-hover-preview');
    assert.ok(pop1);
    assert.doesNotMatch(pop1.innerHTML, /Loading review scores/);
    assert.match(pop1.innerHTML, /No review scores found/);

    // Close and hover again -> MUST NOT re-fetch and MUST NOT show loading!
    s.fakeWin.dispatchEvent(Object.assign(new Event('keydown'), { key: 'Escape' }));
    s.el('#home-grid-container').dispatchEvent(makeHover());
    await new Promise((r) => setTimeout(r, 340));
    await s.settle();
    assert.equal(lookupCalls, 1);
    const pop2 = s.fakeDoc.getElementById('home-hover-preview');
    assert.ok(pop2);
    assert.doesNotMatch(pop2.innerHTML, /Loading review scores/);
    assert.match(pop2.innerHTML, /No review scores found/);
});

test('missing-only batch fetch skips scored & checked-unrated, Retry unrated sends forceRefresh, and concurrency is 2', async (t) => {
    const now = Date.now();
    const meta = (obj) => [{ key: REVIEW_SCORES_META_KEY, value: JSON.stringify({ version: 2, updatedAt: now, ...obj }) }];
    const library = [
        { id: 1, title: 'Scored', sourceId: '1', url: '/1', meta: meta({ averageScore: 8.5, sites: { anilist: { score: 8.5 } } }) },
        { id: 2, title: 'CheckedUnrated', sourceId: '1', url: '/2', meta: meta({ averageScore: null, reviewFetched: true, sites: {} }) },
        { id: 3, title: 'UncheckedA', sourceId: '1', url: '/3', meta: [] },
        { id: 4, title: 'UncheckedB', sourceId: '1', url: '/4', meta: [] },
        { id: 5, title: 'UncheckedC', sourceId: '1', url: '/5', meta: [] },
    ];

    const cov = classifyLibraryScoreCoverage(library, now);
    assert.deepEqual(cov, {
        total: 5,
        scored: 1,
        checkedUnrated: 1,
        unchecked: 3,
        uncheckedIds: [3, 4, 5],
        unratedIds: [2],
    });

    let active = 0;
    let maxActive = 0;
    const calls = [];
    t.mock.method(scoreBridge, 'lookup', async (payload) => {
        active += 1;
        maxActive = Math.max(maxActive, active);
        calls.push({ title: payload.title, forceRefresh: Boolean(payload.forceRefresh) });
        await new Promise((r) => setTimeout(r, 15));
        active -= 1;
        return {
            ok: true,
            data: {
                version: 1,
                updatedAt: Date.now(),
                reviewFetched: false,
                partial: false,
                averageScore: payload.title === 'UncheckedA' ? 8.2 : null,
                sites: payload.title === 'UncheckedA' ? { anilist: { score: 8.2 } } : {},
            },
        };
    });

    const s = await createHomeStage(t, { library });
    s.el('#home-sort').value = 'reviewAvg';
    s.fire('#home-sort', 'change');
    assert.match(s.el('#home-scores-bar').innerHTML, /1 \/ 5 scored · 3 unchecked/);
    assert.match(s.el('#home-scores-bar').innerHTML, /Fetch missing scores/);

    s.fire('#home-scores-fetch-btn');
    await new Promise((r) => setTimeout(r, 120));
    await s.settle();

    // Only UncheckedA, UncheckedB, UncheckedC were fetched (skipped Scored & CheckedUnrated), with concurrency 2.
    assert.equal(maxActive, 2);
    assert.deepEqual(calls.map((c) => c.title).sort(), ['UncheckedA', 'UncheckedB', 'UncheckedC']);
    assert.ok(calls.every((c) => c.forceRefresh === false));

    // Now unchecked === 0 and checkedUnrated === 3 -> bar shows Retry unrated.
    assert.equal(s.el('#home-scores-bar').hidden, false);
    assert.match(s.el('#home-scores-bar').innerHTML, /2 \/ 5 scored · 3 unrated/);
    assert.match(s.el('#home-scores-bar').innerHTML, /Retry unrated/);

    calls.length = 0;
    s.fire('#home-scores-retry-btn');
    await new Promise((r) => setTimeout(r, 120));
    await s.settle();

    assert.deepEqual(calls.map((c) => c.title).sort(), ['CheckedUnrated', 'UncheckedB', 'UncheckedC']);
    assert.ok(calls.every((c) => c.forceRefresh === true));
});

test('fetchAndCacheMangaScores honors safety timeout without hanging forever', async (t) => {
    const storage = createMemoryStorage();
    const prev = Object.getOwnPropertyDescriptor(globalThis, 'localStorage');
    Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: storage.api });
    t.after(() => {
        if (prev) Object.defineProperty(globalThis, 'localStorage', prev);
        else delete globalThis.localStorage;
    });

    t.mock.method(scoreBridge, 'lookup', () => new Promise(() => {}));
    const res = await fetchAndCacheMangaScores(
        { id: 88, sourceId: '1', url: '/hang', title: 'Slow Series', meta: [] },
        { includeReview: true, saveMeta: false, timeoutMs: 25 },
    );
    assert.equal(res.ok, false);
    assert.equal(res.timedOut, true);
    assert.equal(res.data, null);
});

test('manga.js Add to Library auto-fetches scores for public series and skips Vault-hidden series', async (t) => {
    const storage = createMemoryStorage();
    const prev = {
        window: Object.getOwnPropertyDescriptor(globalThis, 'window'),
        document: Object.getOwnPropertyDescriptor(globalThis, 'document'),
        localStorage: Object.getOwnPropertyDescriptor(globalThis, 'localStorage'),
    };
    Object.defineProperty(globalThis, 'window', { configurable: true, value: new EventTarget() });
    Object.defineProperty(globalThis, 'document', {
        configurable: true,
        value: Object.assign(new EventTarget(), { getElementById: () => null, createElement: () => makeFakeElement('div', { _byId: new Map() }) }),
    });
    Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: storage.api });
    t.after(() => {
        store.clearSessionLibrarySort();
        for (const [k, desc] of Object.entries(prev)) {
            if (desc) Object.defineProperty(globalThis, k, desc);
            else delete globalThis[k];
        }
    });

    const scoreCalls = [];
    t.mock.method(scoreBridge, 'lookup', async (payload) => {
        scoreCalls.push(payload);
        return { ok: true, data: { version: 1, updatedAt: Date.now(), reviewFetched: true, sites: { anilist: { score: 8.4 } } } };
    });
    t.mock.method(api, 'getTrackers', async () => []);
    t.mock.method(api, 'getCategories', async () => [
        { id: 1, name: 'Public Shelf' },
        { id: 2, name: 'Vault Shelf' },
    ]);
    t.mock.method(api, 'setMangaCategories', async () => ({ categories: { nodes: [] } }));
    t.mock.method(api, 'updateManga', async () => ({}));
    t.mock.method(api, 'saveMangaReviewScores', async () => ({}));
    t.mock.method(syncBridge, 'getStatus', async () => ({ available: false }));
    t.mock.method(store, 'getAppSettings', () => ({ incognitoMode: false, downloadedOnly: false }));
    t.mock.method(store, 'showToast', () => {});
    t.mock.method(store, 'closeModal', () => {});

    let modalEl = null;
    let checkedIds = [];
    t.mock.method(store, 'openModal', (_html, onBind) => {
        const nodes = new Map();
        const get = (sel) => {
            if (!nodes.has(sel)) {
                nodes.set(sel, Object.assign(new EventTarget(), {
                    disabled: false,
                    hidden: false,
                    value: '',
                    focus() {},
                }));
            }
            return nodes.get(sel);
        };
        modalEl = {
            querySelector: get,
            querySelectorAll: (sel) => (sel === 'input[name="catIds"]:checked' ? checkedIds.map((v) => ({ value: String(v) })) : []),
        };
        onBind?.(modalEl, () => {});
    });

    const runAdd = async ({ manga, vault, pickCatIds }) => {
        t.mock.method(api, 'getManga', async () => manga);
        t.mock.method(vaultBridge, 'getStatus', async () => ({ ok: true, vault }));
        const elements = new Map();
        const get = (sel) => {
            if (!elements.has(sel)) {
                elements.set(sel, Object.assign(new EventTarget(), {
                    dataset: {},
                    innerHTML: '',
                    hidden: false,
                    disabled: false,
                    querySelector: get,
                    querySelectorAll: () => [],
                    classList: { toggle() {}, add() {}, remove() {} },
                }));
            }
            return elements.get(sel);
        };
        const root = get('root');
        const cleanup = await renderMangaView(root, { id: manga.id });
        const settle = () => new Promise((r) => setImmediate(r));
        await settle();
        await settle();
        checkedIds = pickCatIds;
        get('#manga-library-btn').dispatchEvent(new Event('click'));
        modalEl.querySelector('#cat-assign-form').dispatchEvent(new Event('submit'));
        await settle();
        await settle();
        await settle();
        cleanup();
    };

    // Public series added to Public Shelf -> triggers background score lookup.
    await runAdd({
        manga: { id: 101, title: 'Public Add', sourceId: '1', url: '/pub-101', initialized: true, inLibrary: false, meta: [], categories: { nodes: [] }, chapters: { nodes: [] } },
        vault: { enabled: true, hasPin: true, isUnlocked: false, hiddenCategoryNames: ['Vault Shelf'], hiddenMangaKeys: [] },
        pickCatIds: [1],
    });
    assert.equal(scoreCalls.length, 1);
    assert.equal(scoreCalls[0].title, 'Public Add');
    assert.equal(scoreCalls[0].includeReview, true);

    // Vault-hidden manga key even when Vault is unlocked -> MUST skip background score lookup!
    await runAdd({
        manga: { id: 102, title: 'Secret Add', sourceId: '9', url: '/secret-102', initialized: true, inLibrary: false, meta: [], categories: { nodes: [] }, chapters: { nodes: [] } },
        vault: { enabled: true, hasPin: true, isUnlocked: true, hiddenCategoryNames: ['Vault Shelf'], hiddenMangaKeys: ['9|/secret-102'] },
        pickCatIds: [1],
    });
    assert.equal(scoreCalls.length, 1);

    // Public manga added to Vault Shelf while unlocked -> MUST skip background score lookup!
    await runAdd({
        manga: { id: 103, title: 'Into Vault Shelf', sourceId: '1', url: '/pub-103', initialized: true, inLibrary: false, meta: [], categories: { nodes: [] }, chapters: { nodes: [] } },
        vault: { enabled: true, hasPin: true, isUnlocked: true, hiddenCategoryNames: ['Vault Shelf'], hiddenMangaKeys: [] },
        pickCatIds: [2],
    });
    assert.equal(scoreCalls.length, 1);
});

test('review-scores schema v2 invalidates stale v1 unrated and pre-MangaDex entries while preserving v2 unrated and v1 MangaDex entries', async (t) => {
    const storage = createMemoryStorage();
    const prev = Object.getOwnPropertyDescriptor(globalThis, 'localStorage');
    Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: storage.api });
    t.after(() => {
        if (prev) Object.defineProperty(globalThis, 'localStorage', prev);
        else delete globalThis.localStorage;
    });

    assert.equal(REVIEW_SCORES_SCHEMA_VERSION, 2);

    const now = Date.now();
    const meta = (obj) => [{ key: REVIEW_SCORES_META_KEY, value: JSON.stringify({ updatedAt: now, ...obj }) }];

    // normalizeReviewScoresData preserves incoming version (defaulting invalid/missing to 1).
    assert.equal(normalizeReviewScoresData({ version: 1, sites: {} }).version, 1);
    assert.equal(normalizeReviewScoresData({ version: 2, sites: {} }).version, 2);
    assert.equal(normalizeReviewScoresData({ sites: {} }).version, 1);

    const v1Unrated = {
        id: 1,
        title: 'V1 Unrated',
        sourceId: '1',
        url: '/v1-unrated',
        meta: meta({ version: 1, averageScore: null, reviewFetched: true, sites: {} }),
    };
    const v1AniListOnly = {
        id: 2,
        title: 'V1 AniList Only',
        sourceId: '1',
        url: '/v1-anilist',
        meta: meta({ version: 1, averageScore: 8.1, sites: { anilist: { score: 8.1 } } }),
    };
    const v1WithMangaDex = {
        id: 3,
        title: 'V1 With MD',
        sourceId: '1',
        url: '/v1-md',
        meta: meta({ version: 1, averageScore: 8.4, sites: { mangadex: { score: 8.4, remoteId: '550e8400-e29b-41d4-a716-446655440000' } } }),
    };
    const v2Unrated = {
        id: 4,
        title: 'V2 Unrated',
        sourceId: '1',
        url: '/v2-unrated',
        meta: meta({ version: 2, averageScore: null, reviewFetched: true, sites: {} }),
    };

    // Meta reads invalidate stale v1 unrated and v1 AniList-only entries.
    assert.equal(reviewScoresFromMeta(v1Unrated.meta), null);
    assert.equal(reviewScoresFromMeta(v1AniListOnly.meta), null);
    assert.equal(reviewScoresFromMeta(v1WithMangaDex.meta)?.sites?.mangadex?.score, 8.4);
    assert.equal(reviewScoresFromMeta(v2Unrated.meta)?.version, 2);
    assert.equal(reviewScoresFromMeta(v2Unrated.meta)?.averageScore, null);

    // LocalStorage cache reads apply the exact same schema invalidation.
    storage.map.set(REVIEW_SCORES_CACHE_KEY, JSON.stringify({
        '1|/v1-unrated': { version: 1, updatedAt: now, averageScore: null, reviewFetched: true, sites: {} },
        '1|/v1-anilist': { version: 1, updatedAt: now, averageScore: 8.1, sites: { anilist: { score: 8.1 } } },
        '1|/v1-md': { version: 1, updatedAt: now, averageScore: 8.4, sites: { mangadex: { score: 8.4 } } },
        '1|/v2-unrated': { version: 2, updatedAt: now, averageScore: null, reviewFetched: true, sites: {} },
    }));
    assert.equal(readCachedReviewScores(v1Unrated, now), null);
    assert.equal(readCachedReviewScores(v1AniListOnly, now), null);
    assert.equal(readCachedReviewScores(v1WithMangaDex, now)?.sites?.mangadex?.score, 8.4);
    assert.equal(readCachedReviewScores(v2Unrated, now)?.version, 2);

    // Coverage marks stale v1 entries as unchecked, v1 with MangaDex as scored, and v2 unrated as checked-unrated.
    const cov = classifyLibraryScoreCoverage([v1Unrated, v1AniListOnly, v1WithMangaDex, v2Unrated], now);
    assert.deepEqual(cov, {
        total: 4,
        scored: 1,
        checkedUnrated: 1,
        unchecked: 2,
        uncheckedIds: [1, 2],
        unratedIds: [4],
    });

    // fetchAndCacheMangaScores stamps version: REVIEW_SCORES_SCHEMA_VERSION (2) on stored records.
    t.mock.method(scoreBridge, 'lookup', async () => ({
        ok: true,
        data: { version: 1, updatedAt: now, averageScore: null, reviewFetched: true, sites: {} },
    }));
    const fresh = { id: 5, title: 'Fresh Check', sourceId: '1', url: '/fresh', meta: [] };
    const res = await fetchAndCacheMangaScores(fresh, { includeReview: true, saveMeta: false });
    assert.equal(res.ok, true);
    assert.equal(res.data.version, 2);
    assert.equal(readCachedReviewScores(fresh, now)?.version, 2);
    assert.equal(reviewScoresFromMeta(fresh.meta)?.version, 2);
});

test('manga cards suppress native title tooltips when hover preview is enabled, decode async, and always show score badges', async (t) => {
    const now = Date.now();
    const uuid = '550e8400-e29b-41d4-a716-446655440000';
    const meta = (obj) => [{ key: REVIEW_SCORES_META_KEY, value: JSON.stringify({ version: 2, updatedAt: now, ...obj }) }];
    const library = [
        {
            id: 1,
            title: 'Dungeon Meshi',
            thumbnailUrl: '/api/v1/manga/1/thumbnail',
            downloadCount: 4,
            unreadCount: 2,
            latestUploadedChapter: { id: 101, chapterNumber: 97, uploadDate: now - 5000 },
            lastReadChapter: { id: 99, chapterNumber: 95, lastReadAt: now - 1000, pageCount: 20, lastPageRead: 5 },
            meta: meta({
                sites: {
                    mangadex: { score: 9.1, remoteId: uuid },
                    anilist: { score: 8.6 },
                    mal: { score: 8.8 },
                    mangaupdates: { score: 8.4 },
                },
            }),
        },
        {
            id: 2,
            title: 'Unrated Series',
            thumbnailUrl: '/api/v1/manga/2/thumbnail',
            downloadCount: 0,
            unreadCount: 0,
            latestUploadedChapter: { id: 102, chapterNumber: 12, uploadDate: now - 9000 },
            meta: [],
        },
    ];

    const sOn = await createHomeStage(t, { library, settings: { homeHoverPreview: true } });
    assert.match(sOn.root.innerHTML, /class="continue-cover"[^>]*decoding="async"/);

    const gridOn = sOn.el('#home-grid-container').innerHTML;
    assert.match(gridOn, /class="manga-cover"[^>]*decoding="async"/);
    // Card anchor must never have native title="..."
    const cardTagsOn = [...gridOn.matchAll(/<a class="manga-card[^"]*"[^>]*>/g)].map((m) => m[0]);
    assert.equal(cardTagsOn.length, 2);
    for (const tag of cardTagsOn) {
        assert.doesNotMatch(tag, /\btitle="/);
    }
    // Badges suppress title while keeping aria-label when homeHoverPreview is on
    for (const cls of ['badge-chapter', 'badge-downloaded', 'badge-score']) {
        const badgeTag = gridOn.match(new RegExp(`<span class="${cls}[^"]*"[^>]*>`))?.[0];
        assert.ok(badgeTag, `Expected ${cls} badge`);
        assert.doesNotMatch(badgeTag, /\btitle="/);
        assert.match(badgeTag, /\baria-label="[^"]+"/);
    }

    // Score badge renders star average on non-review sorts (lastRead, title, lastUpdated)
    for (const sortKey of ['lastRead', 'title', 'lastUpdated']) {
        sOn.el('#home-sort').value = sortKey;
        sOn.fire('#home-sort', 'change');
        assert.match(sOn.el('#home-grid-container').innerHTML, />\u2605 8\.7</);
    }
    // Switches to site-specific badges on review sorts
    const siteExpectations = [
        ['reviewAnilist', /AL 8\.6/],
        ['reviewMal', /MAL 8\.8/],
        ['reviewMu', /MU 8\.4/],
        ['reviewMangadex', /MD 9\.1/],
    ];
    for (const [sortKey, pattern] of siteExpectations) {
        sOn.el('#home-sort').value = sortKey;
        sOn.fire('#home-sort', 'change');
        assert.match(sOn.el('#home-grid-container').innerHTML, pattern);
    }
    sOn.cleanup();

    // When homeHoverPreview is disabled, card anchor still omits title while badges keep title + aria-label
    const sOff = await createHomeStage(t, { library, settings: { homeHoverPreview: false } });
    const gridOff = sOff.el('#home-grid-container').innerHTML;
    const cardTagsOff = [...gridOff.matchAll(/<a class="manga-card[^"]*"[^>]*>/g)].map((m) => m[0]);
    assert.equal(cardTagsOff.length, 2);
    for (const tag of cardTagsOff) {
        assert.doesNotMatch(tag, /\btitle="/);
    }
    for (const cls of ['badge-chapter', 'badge-downloaded', 'badge-score']) {
        const badgeTag = gridOff.match(new RegExp(`<span class="${cls}[^"]*"[^>]*>`))?.[0];
        assert.ok(badgeTag, `Expected ${cls} badge`);
        assert.match(badgeTag, /\btitle="[^"]+"/);
        assert.match(badgeTag, /\baria-label="[^"]+"/);
    }
    sOff.cleanup();
});

test('runFetchReviewScores and hover score fetch patch badges in place without wiping gridEl.innerHTML', async (t) => {
    const now = Date.now();
    const library = [
        { id: 1, title: 'Series One', sourceId: '1', url: '/1', description: 'Desc 1', meta: [] },
        { id: 2, title: 'Series Two', sourceId: '1', url: '/2', description: 'Desc 2', meta: [] },
    ];
    t.mock.method(scoreBridge, 'lookup', async (payload) => {
        await new Promise((r) => setTimeout(r, 10));
        const score = payload.title === 'Series One' ? 8.3 : 9.1;
        return {
            ok: true,
            data: {
                version: 2,
                updatedAt: now,
                reviewFetched: true,
                partial: false,
                averageScore: score,
                sites: { anilist: { score } },
                review: null,
            },
        };
    });

    const s = await createHomeStage(t, { library, settings: { homeHoverPreview: true } });
    const gridEl = s.el('#home-grid-container');

    // Attach real-DOM-like card/wrap nodes to gridEl and count innerHTML writes.
    const cardsById = new Map();
    for (const item of library) {
        const wrap = makeFakeElement('div', s.fakeDoc);
        wrap.className = 'manga-cover-wrap';
        wrap.querySelector = (sel) => (sel === '.badge-score'
            ? wrap.children.find((c) => c.className?.includes('badge-score')) ?? null
            : null);
        const card = makeFakeElement('a', s.fakeDoc);
        card.className = 'manga-card';
        card.dataset = { mangaId: String(item.id) };
        card.querySelector = (sel) => (sel === '.manga-cover-wrap' ? wrap : null);
        cardsById.set(String(item.id), { card, wrap });
    }
    const origDesc = Object.getOwnPropertyDescriptor(gridEl, 'innerHTML');
    let innerHtmlWrites = 0;
    Object.defineProperty(gridEl, 'innerHTML', {
        configurable: true,
        get: () => origDesc.get.call(gridEl),
        set: (v) => {
            innerHtmlWrites += 1;
            origDesc.set.call(gridEl, v);
        },
    });
    const origQuerySelector = gridEl.querySelector.bind(gridEl);
    gridEl.querySelector = (sel) => {
        const m = sel.match(/^\[data-manga-id="(\d+)"\]$/);
        if (m && cardsById.has(m[1])) return cardsById.get(m[1]).card;
        return origQuerySelector(sel);
    };

    // Hover score fetch on non-review sort patches card #1 in place with ZERO innerHTML wipes.
    const card1 = cardsById.get('1').card;
    const ev = new Event('mouseover');
    Object.defineProperty(ev, 'target', {
        value: { closest: (sel) => (sel === '.manga-card' ? card1 : null) },
    });
    gridEl.dispatchEvent(ev);
    await new Promise((r) => setTimeout(r, 340));
    await s.settle();
    await s.settle();

    assert.equal(innerHtmlWrites, 0, 'Hover score fetch must not wipe gridEl.innerHTML on non-review sort');
    const patchedBadge1 = cardsById.get('1').wrap.querySelector('.badge-score');
    assert.ok(patchedBadge1, 'Expected .badge-score appended in place');
    assert.equal(patchedBadge1.textContent, '\u2605 8.3');
    assert.equal(patchedBadge1.getAttribute('title'), null);
    assert.match(patchedBadge1.getAttribute('aria-label') || '', /8\.3/);

    // Switch to reviewAvg sort (1 initial wipe for re-sort), then batch fetch remaining Series Two.
    s.el('#home-sort').value = 'reviewAvg';
    s.fire('#home-sort', 'change');
    const writesBeforeBatch = innerHtmlWrites;
    s.fire('#home-scores-fetch-btn');
    await new Promise((r) => setTimeout(r, 120));
    await s.settle();

    const patchedBadge2 = cardsById.get('2').wrap.querySelector('.badge-score');
    assert.ok(patchedBadge2, 'Expected Series Two .badge-score appended in place');
    assert.equal(patchedBadge2.textContent, '\u2605 9.1');
    // Only the single final re-sort wipe in finally should occur for review sort.
    assert.equal(innerHtmlWrites - writesBeforeBatch, 1, 'Batch fetch should patch in place and re-sort once in finally');
});

test('home view defaults to lastUpdated and keeps chosen sort constant across re-renders until cleared', async (t) => {
    store.clearSessionLibrarySort();
    t.after(() => store.clearSessionLibrarySort());

    const now = Date.now();
    const library = [
        {
            id: 1,
            title: 'Zeta',
            latestUploadedChapter: { id: 101, chapterNumber: 1, uploadDate: now - 1000 },
            libraryChapters: { totalCount: 1 },
            downloadCount: 0,
            meta: [],
        },
        {
            id: 2,
            title: 'Alpha',
            latestUploadedChapter: { id: 102, chapterNumber: 1, uploadDate: now - 5000 },
            libraryChapters: { totalCount: 1 },
            downloadCount: 0,
            meta: [],
        },
    ];

    const first = await createHomeStage(t, { library });
    assert.equal(first.el('#home-sort').value, 'lastUpdated');
    assert.deepEqual(first.ids(), ['1', '2']);

    // Pick title (asc) and verify it persists in session sort.
    first.el('#home-sort').value = 'title';
    first.fire('#home-sort', 'change');
    assert.deepEqual(first.ids(), ['2', '1']);
    assert.deepEqual(store.getSessionLibrarySort(), { sortBy: 'title', sortDir: 'asc' });

    // Flip direction to desc and verify it persists across re-invoking renderHomeView (navigating away and back).
    first.fire('#home-sort-dir');
    assert.deepEqual(first.ids(), ['1', '2']);
    assert.deepEqual(store.getSessionLibrarySort(), { sortBy: 'title', sortDir: 'desc' });

    const second = await createHomeStage(t, { library });
    assert.equal(second.el('#home-sort').value, 'title');
    assert.equal(second.el('#home-sort-dir').getAttribute('data-sort-dir'), 'desc');
    assert.deepEqual(second.ids(), ['1', '2']);

    // Clearing session sort restores fresh default (lastUpdated desc).
    store.clearSessionLibrarySort();
    const third = await createHomeStage(t, { library });
    assert.equal(third.el('#home-sort').value, 'lastUpdated');
    assert.equal(third.el('#home-sort-dir').getAttribute('data-sort-dir'), 'desc');
    assert.deepEqual(third.ids(), ['1', '2']);
});

test('normalizeScoreCacheTitleKey matches cross-platform contract', () => {
    assert.equal(normalizeScoreCacheTitleKey('  Solo   Leveling: (ARISE)!  '), 'solo leveling arise');
    assert.equal(normalizeScoreCacheTitleKey('\uFF22\uFF45\uFF52\uFF53\uFF45\uFF52\uFF4B'), 'berserk');
    assert.equal(normalizeScoreCacheTitleKey('!!! ---'), '');
    assert.equal(normalizeScoreCacheTitleKey('a'.repeat(210)).length, 160);
});

test('home.js hydrates missing scores from shared cache and strictly skips Vault-hidden, unlocked, and Incognito', async (t) => {
    const flush = () => new Promise((r) => setTimeout(r, 20));
    const library = [
        { id: 1, title: 'Public Title', sourceId: '1', url: '/manga/1', meta: [] },
        { id: 2, title: 'Hidden Title', sourceId: '1', url: '/manga/2', meta: [] },
    ];
    const batchCalls = [];
    t.mock.method(supabaseBridge, 'batchLookupScores', async (titles) => {
        batchCalls.push(titles);
        return {
            ok: true,
            hits: {
                'public title': {
                    version: REVIEW_SCORES_SCHEMA_VERSION,
                    updatedAt: Date.now(),
                    reviewFetched: false,
                    partial: false,
                    averageScore: 8.75,
                    sites: {
                        anilist: { score: 8.75, rawScore: 87.5, scale: 100, votes: 1000, remoteId: 10 },
                    },
                    review: null,
                },
            },
        };
    });

    // Offline bridge -> no batch call made.
    const lockedVault = {
        enabled: true,
        hasPin: true,
        isUnlocked: false,
        hiddenCategoryNames: [],
        hiddenMangaKeys: ['1|/manga/2'],
    };
    const stageOffline = await createHomeStage(t, {
        library,
        vaultRes: { ok: true, vault: lockedVault },
    });
    await flush();
    assert.deepEqual(stageOffline.ids(), ['1']);
    assert.equal(batchCalls.length, 0);

    // Online bridge, locked Vault -> only public title sent and hydrated in place.
    const stageOnline = await createHomeStage(t, {
        library,
        vaultRes: { ok: true, vault: lockedVault },
        syncStatus: { available: true },
    });
    await flush();
    assert.deepEqual(stageOnline.ids(), ['1']);
    assert.deepEqual(batchCalls, [['Public Title']]);

    // Online bridge, unlocked Vault -> strictly skipped.
    const unlockedVault = { ...lockedVault, isUnlocked: true };
    await createHomeStage(t, {
        library,
        vaultRes: { ok: true, vault: unlockedVault },
        syncStatus: { available: true },
    });
    await flush();
    assert.equal(batchCalls.length, 1);

    // Online bridge, Incognito enabled -> strictly skipped.
    await createHomeStage(t, {
        library,
        vaultRes: { ok: true, vault: lockedVault },
        syncStatus: { available: true },
        settings: { incognitoMode: true },
    });
    await flush();
    assert.equal(batchCalls.length, 1);
});
