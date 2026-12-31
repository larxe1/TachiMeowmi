import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
    TRACKER_TAGS_META_KEY,
    api,
    formatSourceError,
    getAllMangaTags,
    syncBridge,
    tagsBridge,
    trackerTagsFromMeta,
    vaultBridge,
} from '../js/graphql.js';
import { store } from '../js/state.js';
import { getLatestChapterBadgeInfo, renderHomeView } from '../js/views/home.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const webuiRoot = path.resolve(__dirname, '..');

function withMockFetch(mockImpl, fn) {
    const originalFetch = globalThis.fetch;
    globalThis.fetch = mockImpl;
    return Promise.resolve()
        .then(fn)
        .finally(() => {
            globalThis.fetch = originalFetch;
        });
}

test('trackerTagsFromMeta parses safely and deduplicates case-insensitively', () => {
    assert.deepEqual(trackerTagsFromMeta(null), { tags: [], sources: [], updatedAt: 0 });
    assert.deepEqual(trackerTagsFromMeta([]), { tags: [], sources: [], updatedAt: 0 });
    assert.deepEqual(
        trackerTagsFromMeta([{ key: TRACKER_TAGS_META_KEY, value: 'not-json' }]),
        { tags: [], sources: [], updatedAt: 0 },
    );
    assert.deepEqual(
        trackerTagsFromMeta([{
            key: TRACKER_TAGS_META_KEY,
            value: JSON.stringify({
                tags: ['Isekai', ' isekai ', 'Reincarnation', '', 42],
                sources: ['AniList', 'anilist', 'MangaUpdates'],
                updatedAt: 1735536000000,
            }),
        }]),
        {
            tags: ['Isekai', 'Reincarnation'],
            sources: ['AniList', 'MangaUpdates'],
            updatedAt: 1735536000000,
        },
    );
});

test('getAllMangaTags merges genre and tracker tags preserving first display casing', () => {
    const manga = {
        genre: ['Action', 'Fantasy'],
        meta: [{
            key: TRACKER_TAGS_META_KEY,
            value: JSON.stringify({
                tags: ['fantasy', 'Isekai', 'Reincarnation', 'ACTION'],
                sources: ['AniList'],
                updatedAt: 1735536000000,
            }),
        }],
    };
    assert.deepEqual(getAllMangaTags(manga), ['Action', 'Fantasy', 'Isekai', 'Reincarnation']);
    assert.deepEqual(getAllMangaTags({ genre: null, meta: [] }), []);
});

test('LIBRARY_QUERY includes highestNumberedChapter and trackRecords', () => {
    const src = fs.readFileSync(path.join(webuiRoot, 'js', 'graphql.js'), 'utf8');
    const match = src.match(/const LIBRARY_QUERY = `([\s\S]*?)`;/);
    assert.ok(match, 'LIBRARY_QUERY must exist');
    assert.match(match[1], /highestNumberedChapter\s*\{[\s\S]*?chapterNumber[\s\S]*?\}/);
    assert.match(match[1], /trackRecords\s*\{[\s\S]*?trackerId[\s\S]*?remoteId[\s\S]*?\}/);
});

test('api.setMangaTrackerTags stores normalized JSON in setMangaMeta', async () => {
    const calls = [];
    await withMockFetch(
        async (_url, init) => {
            calls.push(JSON.parse(init.body));
            return new Response(JSON.stringify({
                data: { setMangaMeta: { meta: { key: TRACKER_TAGS_META_KEY, value: '{}' } } },
            }), { status: 200 });
        },
        async () => {
            const saved = await api.setMangaTrackerTags(42, {
                tags: ['Isekai', 'isekai', 'Magic'],
                sources: ['AniList', 'MangaUpdates'],
                updatedAt: 1735536000000,
            });
            assert.deepEqual(saved, {
                tags: ['Isekai', 'Magic'],
                sources: ['AniList', 'MangaUpdates'],
                updatedAt: 1735536000000,
            });
            assert.equal(calls.length, 1);
            assert.match(calls[0].query, /setMangaMeta/);
            const metaInput = calls[0].variables.input.meta;
            assert.equal(metaInput.mangaId, 42);
            assert.equal(metaInput.key, TRACKER_TAGS_META_KEY);
            assert.deepEqual(JSON.parse(metaInput.value), saved);
        },
    );
});

test('tagsBridge.lookup posts to /tags/lookup with X-Meowmi-Token', async () => {
    const calls = [];
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url.startsWith('/sync-config.json')) {
                return new Response(JSON.stringify({
                    apiBase: 'http://127.0.0.1:4568',
                    token: 'tags-tok-1',
                    version: '1.0.22',
                    build: 27,
                }), { status: 200, headers: { 'Content-Type': 'application/json' } });
            }
            if (url.includes('/sync/handshake')) {
                return new Response('Not found', { status: 404 });
            }
            return new Response(JSON.stringify({ ok: true, tags: ['Isekai'], sources: ['AniList'] }), {
                status: 200,
                headers: { 'Content-Type': 'application/json' },
            });
        },
        async () => {
            await syncBridge.loadConfig(true);
            calls.length = 0;
            const res = await tagsBridge.lookup({ title: 'Solo Leveling', anilistId: 105398, malId: 121496, muId: 0 });
            assert.equal(res.ok, true);
            assert.equal(calls.length, 1);
            assert.equal(calls[0].init.method, 'POST');
            assert.equal(calls[0].url, 'http://127.0.0.1:4568/tags/lookup');
            assert.equal(calls[0].init.headers['X-Meowmi-Token'], 'tags-tok-1');
            assert.deepEqual(JSON.parse(calls[0].init.body), {
                title: 'Solo Leveling',
                anilistId: 105398,
                malId: 121496,
            });
        },
    );
});

test('api.markMangasRead chunks manga fetches by 50 and chapter updates by 400', async () => {
    const fetchChunks = [];
    const updateChunks = [];
    const progressEvents = [];
    const mangaIds = Array.from({ length: 120 }, (_, i) => i + 1);

    await withMockFetch(
        async (_url, init) => {
            const payload = JSON.parse(init.body);
            if (payload.query.includes('ChaptersForMarkRead')) {
                const ids = payload.variables.ids;
                fetchChunks.push(ids.length);
                const nodes = [];
                for (const mId of ids) {
                    // 10 unread + 1 already-read per manga = 1200 to update, 120 skipped
                    for (let j = 0; j < 10; j += 1) {
                        nodes.push({ id: mId * 100 + j, mangaId: mId, isRead: false });
                    }
                    nodes.push({ id: mId * 100 + 99, mangaId: mId, isRead: true });
                }
                return new Response(JSON.stringify({ data: { chapters: { nodes } } }), { status: 200 });
            }
            if (payload.query.includes('UpdateChapters')) {
                updateChunks.push(payload.variables.ids.length);
                assert.match(payload.query, /isRead:\s*true/);
                return new Response(JSON.stringify({ data: { updateChapters: { chapters: [] } } }), { status: 200 });
            }
            throw new Error(`Unexpected query: ${payload.query}`);
        },
        async () => {
            const result = await api.markMangasRead(mangaIds, true, (ev) => progressEvents.push(ev));
            assert.deepEqual(fetchChunks, [50, 50, 20]);
            assert.deepEqual(updateChunks, [400, 400, 400]);
            assert.deepEqual(result, { updatedChapters: 1200, updatedMangas: 120 });
            assert.equal(progressEvents.length, 6);
        },
    );

    assert.deepEqual(await api.markMangasRead([], true), { updatedChapters: 0, updatedMangas: 0 });
});

test('getLatestChapterBadgeInfo handles unread red, all-read green, fallback, and zero chapters', () => {
    // Highest numbered wins over latest uploaded
    const unread = getLatestChapterBadgeInfo({
        highestNumberedChapter: { chapterNumber: 142.5 },
        latestUploadedChapter: { chapterNumber: 90 },
        unreadCount: 5,
        libraryChapters: { totalCount: 150 },
    });
    assert.deepEqual(unread, {
        label: 'Ch. 142.5',
        title: 'Latest: Ch. 142.5 (5 unread)',
        isUnread: true,
        unread: 5,
        latestChapterNum: 142.5,
        totalChapters: 150,
    });

    // All read -> green dot
    const read = getLatestChapterBadgeInfo({
        highestNumberedChapter: { chapterNumber: 142 },
        unreadCount: 0,
        libraryChapters: { totalCount: 142 },
    });
    assert.equal(read.isUnread, false);
    assert.equal(read.label, 'Ch. 142');
    assert.equal(read.title, 'Latest: Ch. 142 (all read)');

    // Fallback to latestUploadedChapter when highestNumberedChapter is negative
    const fallbackUpload = getLatestChapterBadgeInfo({
        highestNumberedChapter: { chapterNumber: -1 },
        latestUploadedChapter: { chapterNumber: 12 },
        unreadCount: 2,
        libraryChapters: { totalCount: 12 },
    });
    assert.equal(fallbackUpload.label, 'Ch. 12');

    // Fallback to total count when no valid chapterNumber
    const fallbackCount = getLatestChapterBadgeInfo({
        highestNumberedChapter: { chapterNumber: -1 },
        latestUploadedChapter: null,
        unreadCount: 0,
        libraryChapters: { totalCount: 7 },
    });
    assert.equal(fallbackCount.label, '7 ch');
    assert.equal(fallbackCount.isUnread, false);
    assert.equal(fallbackCount.title, 'Latest: 7 ch (all read)');

    // Chapter 0 is valid
    const chZero = getLatestChapterBadgeInfo({
        highestNumberedChapter: { chapterNumber: 0 },
        unreadCount: 1,
        libraryChapters: { totalCount: 1 },
    });
    assert.equal(chZero.label, 'Ch. 0');

    // Zero chapters hidden
    assert.equal(getLatestChapterBadgeInfo({
        highestNumberedChapter: null,
        latestUploadedChapter: null,
        unreadCount: 0,
        libraryChapters: { totalCount: 0 },
    }), null);

    // Respects showUnreadBadge: false
    assert.equal(getLatestChapterBadgeInfo({
        highestNumberedChapter: { chapterNumber: 10 },
        unreadCount: 3,
        libraryChapters: { totalCount: 10 },
    }, { showUnreadBadge: false }), null);
});

test('styles.css, home.js, and manga.js expose required selectors and zero emojis', () => {
    const css = fs.readFileSync(path.join(webuiRoot, 'styles.css'), 'utf8');
    const homeJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'home.js'), 'utf8');
    const mangaJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'manga.js'), 'utf8');
    const smartJs = fs.readFileSync(path.join(webuiRoot, 'js', 'smart-shelves.js'), 'utf8');
    const mdFollows = fs.readFileSync(path.join(webuiRoot, 'js', 'mangadex-follows.js'), 'utf8');
    const mdView = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'mangadex.js'), 'utf8');

    assert.match(css, /\.badge-chapter\.is-unread::before\s*\{[^}]*#F45D58/);
    assert.match(css, /\.badge-chapter\.is-read::before\s*\{[^}]*#34D399/);
    assert.match(css, /\.selection-bar\s*\{/);
    assert.match(css, /\.context-menu\s*\{/);
    assert.match(css, /\.tag-panel\s*\{/);

    assert.match(homeJs, /id="home-select-toggle"/);
    assert.match(homeJs, /id="home-tags-toggle"/);
    assert.match(homeJs, /id="home-sync-btn"/);
    assert.match(homeJs, /id="home-selection-bar"/);
    assert.match(homeJs, /id="home-tag-panel"/);
    assert.match(homeJs, /id="home-active-tags"/);
    assert.match(homeJs, /Mark all chapters read/);
    assert.match(homeJs, /Mark all chapters unread/);
    assert.match(homeJs, /Change shelves\.\.\./);
    assert.match(homeJs, /Fetch tags \(AniList \/ MU \/ MAL\)/);
    assert.match(homeJs, /Remove from library/);

    assert.match(mangaJs, /id="tags-fetch-btn"/);
    assert.doesNotMatch(mangaJs, /id="manga-back-btn"/);
    assert.match(mangaJs, /#home\?tag=/);
    assert.match(mangaJs, /is-tracker-tag/);
    assert.doesNotMatch(mangaJs, /id="manga-related"/);
    assert.match(mangaJs, /Similar &amp; Related Works/);

    const emojiRe = /\p{Extended_Pictographic}/u;
    for (const [name, src] of [
        ['styles.css', css],
        ['home.js', homeJs],
        ['manga.js', mangaJs],
        ['smart-shelves.js', smartJs],
        ['mangadex-follows.js', mdFollows],
        ['views/mangadex.js', mdView],
    ]) {
        assert.equal(emojiRe.test(src), false, `${name} must not contain emojis`);
    }
});

test('formatSourceError cleans Java stack traces and maps known source errors', () => {
    const cloudflareTrace = [
        'Exception while fetching data (/fetchSourceManga) : java.io.IOException: Cloudflare bypass currently disabled (HTTP error 403)',
        '\tat eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor.intercept(CloudflareInterceptor.kt:42)',
        '\tat okhttp3.internal.http.RealInterceptorChain.proceed(RealInterceptorChain.kt:109)',
    ].join('\n');
    assert.equal(
        formatSourceError(new Error(cloudflareTrace)),
        'Blocked by Cloudflare protection on PC (try another source or open on Android).',
    );
    assert.equal(
        formatSourceError('Exception while fetching data (/fetchSourceManga): eu.kanade.tachiyomi.network.HttpException: HTTP error 403'),
        'Access blocked by source (HTTP 403).',
    );
    assert.equal(formatSourceError('HTTP error 404'), 'Source page not found (HTTP 404).');
    assert.equal(formatSourceError('Too Many Requests'), 'Rate limited by source (HTTP 429). Try again shortly.');
    assert.equal(formatSourceError('HTTP error 502'), 'Source server error (HTTP 502).');
    assert.equal(formatSourceError('java.net.SocketTimeoutException: timeout'), 'Source timed out.');
    assert.equal(formatSourceError('java.net.UnknownHostException: Unable to resolve host'), 'Could not reach source.');
    assert.equal(formatSourceError('java.net.ConnectException: Connection refused'), 'Could not reach source.');
    assert.equal(
        formatSourceError('Exception while fetching data (/fetchSourceManga): java.lang.IllegalStateException: Selector mismatch\n\tat eu.kanade.tachiyomi.source.Foo.parse(Foo.kt:12)'),
        'Selector mismatch',
    );
    assert.equal(
        formatSourceError('Caused by: java.io.IOException: Bad JSON payload\n\tat okhttp3.Response.body(Response.kt:55)'),
        'Bad JSON payload',
    );
    const longErr = 'A'.repeat(200);
    const capped = formatSourceError(longErr);
    assert.equal(capped.length <= 140, true);
    assert.equal(capped.endsWith('...'), true);
    assert.equal(formatSourceError(''), 'Failed to load from source.');
    assert.equal(formatSourceError(null), 'Failed to load from source.');

    const browseJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'browse.js'), 'utf8');
    assert.match(browseJs, /formatSourceError/);
    assert.equal((browseJs.match(/formatSourceError\(err\)/g) || []).length, 3);
});

test('api.triggerLibraryUpdate queries updateStatus.jobsInfo and returns updateStatus', async () => {
    const calls = [];
    const expectedStatus = { jobsInfo: { isRunning: true, totalJobs: 12, finishedJobs: 3 } };
    await withMockFetch(
        async (_url, init) => {
            calls.push(JSON.parse(init.body));
            return new Response(JSON.stringify({
                data: { updateLibrary: { updateStatus: expectedStatus } },
            }), { status: 200 });
        },
        async () => {
            const result = await api.triggerLibraryUpdate();
            assert.deepEqual(result, expectedStatus);
            assert.equal(calls.length, 1);
            assert.match(
                calls[0].query,
                /updateStatus\s*\{\s*jobsInfo\s*\{\s*isRunning\s+totalJobs\s+finishedJobs\s*\}\s*\}/,
            );
            assert.doesNotMatch(calls[0].query, /updateStatus\s*\{\s*isRunning\s*\}/);
        },
    );
});

function createHomeStage(t) {
    const elements = new Map();
    const routes = [];
    const toasts = [];
    const prevWin = globalThis.window;
    const prevDoc = globalThis.document;
    const prevStorage = globalThis.localStorage;
    const storageData = new Map();
    globalThis.window = new EventTarget();
    globalThis.document = new EventTarget();
    globalThis.localStorage = {
        getItem: (k) => (storageData.has(k) ? storageData.get(k) : null),
        setItem: (k, v) => storageData.set(k, String(v)),
        removeItem: (k) => storageData.delete(k),
    };
    t.after(() => {
        if (prevWin === undefined) delete globalThis.window;
        else globalThis.window = prevWin;
        if (prevDoc === undefined) delete globalThis.document;
        else globalThis.document = prevDoc;
        if (prevStorage === undefined) delete globalThis.localStorage;
        else globalThis.localStorage = prevStorage;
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
            disabled: false,
            focus() {},
            classList: {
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
                attrs.set(name, String(val));
            },
            getAttribute(name) {
                return attrs.has(name) ? attrs.get(name) : null;
            },
            removeAttribute(name) {
                attrs.delete(name);
            },
            querySelector: el,
            querySelectorAll: () => [],
        });
        let html = '';
        Object.defineProperty(node, 'innerHTML', {
            get: () => html,
            set: (value) => {
                html = String(value);
                for (const [, id] of html.matchAll(/\bid="([a-z][\w-]*)"/g)) {
                    const child = makeNode('#' + id);
                    const tagMatch = html.match(new RegExp(`<button[^>]*\\bid="${id}"[^>]*>`));
                    if (tagMatch) {
                        for (const [, attr, val] of tagMatch[0].matchAll(/\b(title|aria-label)="([^"]*)"/g)) {
                            child.setAttribute(attr, val);
                        }
                    }
                }
            },
        });
        elements.set(selector, node);
        return node;
    }

    const root = makeNode('root');
    const settle = () => new Promise((resolve) => setImmediate(resolve));
    const click = async (selector) => {
        const target = el(selector);
        assert.ok(target, `Expected ${selector} to exist`);
        target.dispatchEvent(new Event('click'));
        await settle();
        await settle();
    };
    return { root, el, routes, toasts, settle, click };
}

test('home manual sync button renders tooltip, redirects signed-out user, reloads on success, and reports errors', async (t) => {
    const initialLibrary = [{ id: 1, title: 'Alpha', categories: { nodes: [] }, unreadCount: 2, libraryChapters: { totalCount: 5 } }];
    const updatedLibrary = [
        ...initialLibrary,
        { id: 2, title: 'Beta', categories: { nodes: [] }, unreadCount: 1, libraryChapters: { totalCount: 3 } },
    ];
    let libCalls = 0;
    let statusResponse = { available: true, isSignedIn: false, lastSyncedAt: '' };
    let runSyncImpl = async () => ({ ok: true, status: { available: true, isSignedIn: true, lastSyncedAt: new Date().toISOString() } });

    t.mock.method(api, 'getLibrary', async () => {
        libCalls += 1;
        return libCalls === 1 ? initialLibrary : updatedLibrary;
    });
    t.mock.method(api, 'getCategories', async () => []);
    t.mock.method(vaultBridge, 'getStatus', async () => ({
        ok: true,
        vault: { enabled: false, isUnlocked: false, hiddenCategoryNames: [], hiddenMangaKeys: [] },
    }));
    t.mock.method(syncBridge, 'getStatus', async () => statusResponse);
    t.mock.method(syncBridge, 'runSync', () => runSyncImpl());

    const s = createHomeStage(t);
    const cleanup = await renderHomeView(s.root);
    t.after(cleanup);
    await s.settle();

    // 1. Button rendered with signed-out tooltip; clicking redirects to #more.
    assert.ok(s.el('#home-sync-btn'), '#home-sync-btn must render on Home toolbar');
    assert.equal(s.el('#home-sync-btn').getAttribute('title'), 'Set up Google Drive Sync');
    await s.click('#home-sync-btn');
    assert.deepEqual(s.routes, ['#more']);
    assert.equal(s.toasts.at(-1)?.msg, 'Sign in to Google Drive Sync first.');

    // 2. Signed-in successful sync reloads library, updates grid, and shows success toast.
    statusResponse = { available: true, isSignedIn: true, lastSyncedAt: new Date().toISOString() };
    await s.click('#home-sync-btn');
    assert.equal(libCalls >= 2, true);
    assert.match(s.el('#home-grid-container').innerHTML, /Beta/);
    assert.equal(s.toasts.at(-1)?.msg, 'Synced with Google Drive.');
    assert.equal(s.toasts.at(-1)?.level, 'success');
    assert.equal(s.el('#home-sync-btn').disabled, false);

    // 3. Failed sync shows error toast and restores button state.
    runSyncImpl = async () => ({ ok: false, error: 'Drive quota exceeded.' });
    await s.click('#home-sync-btn');
    assert.equal(s.toasts.at(-1)?.msg, 'Drive quota exceeded.');
    assert.equal(s.toasts.at(-1)?.level, 'error');
    assert.equal(s.el('#home-sync-btn').disabled, false);

    // 4. Busy sync status skips duplicate runSync call.
    let runSyncCalled = false;
    runSyncImpl = async () => {
        runSyncCalled = true;
        return { ok: true };
    };
    statusResponse = { available: true, isSignedIn: true, isBusy: true };
    await s.click('#home-sync-btn');
    assert.equal(runSyncCalled, false);
    assert.equal(s.toasts.at(-1)?.msg, 'Sync already in progress.');
    assert.equal(s.toasts.at(-1)?.level, 'info');
});

test('home post-sync reload fails closed when vaultBridge.getStatus rejects', async (t) => {
    const lib = [
        { id: 1, title: 'Public', categories: { nodes: [{ id: 1, name: 'General' }] } },
        { id: 2, title: 'Secret Vault Title', categories: { nodes: [{ id: 9, name: 'Private' }] } },
    ];
    let vaultCalls = 0;
    t.mock.method(api, 'getLibrary', async () => lib);
    t.mock.method(api, 'getCategories', async () => [
        { id: 1, name: 'General', order: 1 },
        { id: 9, name: 'Private', order: 2 },
    ]);
    t.mock.method(vaultBridge, 'getStatus', async () => {
        vaultCalls += 1;
        if (vaultCalls === 1) {
            return {
                ok: true,
                vault: { enabled: true, isUnlocked: true, hiddenCategoryNames: ['Private'], hiddenMangaKeys: [] },
            };
        }
        throw new Error('vault bridge offline');
    });
    t.mock.method(syncBridge, 'getStatus', async () => ({ available: true, isSignedIn: true }));
    t.mock.method(syncBridge, 'runSync', async () => ({
        ok: true,
        status: { available: true, isSignedIn: true, lastSyncedAt: new Date().toISOString() },
    }));

    const s = createHomeStage(t);
    const cleanup = await renderHomeView(s.root);
    t.after(cleanup);
    await s.settle();
    assert.match(s.el('#home-grid-container').innerHTML, /Secret Vault Title/);

    await s.click('#home-sync-btn');
    assert.doesNotMatch(s.el('#home-grid-container').innerHTML, /Secret Vault Title/);
});

test('manga.js does not render redundant #manga-related button while keeping Similar & Related Works carousel', () => {
    const mangaJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'manga.js'), 'utf8');
    assert.doesNotMatch(mangaJs, /id="manga-related"/);
    assert.doesNotMatch(mangaJs, /\bshowRelated\b/);
    assert.match(mangaJs, /id="manga-similar-section"/);
    assert.match(mangaJs, /Similar &amp; Related Works/);
});
