import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { api, bookmarksBridge, driveBridge, gql, resolveAssetUrl, syncBridge, synopsisBridge, updaterBridge } from '../js/graphql.js';
import { store } from '../js/state.js';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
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

test('resolveAssetUrl keeps relative proxy paths and blocks unsafe schemes', () => {
    assert.equal(resolveAssetUrl('/api/v1/manga/42/thumbnail'), '/api/v1/manga/42/thumbnail');
    assert.equal(resolveAssetUrl('  /api/v1/chapter/9/page/0  '), '/api/v1/chapter/9/page/0');
    assert.equal(
        resolveAssetUrl('http://127.0.0.1:4568/drive/chapter/page/file123/0?token=tok1'),
        'http://127.0.0.1:4568/drive/chapter/page/file123/0?token=tok1',
    );
    assert.equal(
        resolveAssetUrl('http://localhost:4568/drive/chapter/page/file123/2?token=tok2'),
        'http://localhost:4568/drive/chapter/page/file123/2?token=tok2',
    );
    assert.equal(resolveAssetUrl('http://127.0.0.1:9999/drive/chapter/page/file123/0?token=bad'), '');
    assert.equal(resolveAssetUrl('https://evil.example/drive/chapter/page/file123/0?token=bad'), '');
    assert.equal(resolveAssetUrl('http://evil.example:4568/drive/chapter/page/file123/0?token=bad'), '');
    assert.equal(resolveAssetUrl('http://127.0.0.1:4568/sync/status'), '');
    assert.equal(resolveAssetUrl('javascript:alert(1)'), '');
    assert.equal(resolveAssetUrl('JaVaScRiPt:alert(1)'), '');
    assert.equal(resolveAssetUrl('data:image/svg+xml,<svg/>'), '');
    assert.equal(resolveAssetUrl('vbscript:msgbox(1)'), '');
    assert.equal(resolveAssetUrl('file:///C:/secret.txt'), '');
    assert.equal(resolveAssetUrl('//evil.example/cover.jpg'), '');
    assert.equal(resolveAssetUrl('https://evil.example/api/v1/manga/1/thumbnail'), '');
    assert.equal(resolveAssetUrl(''), '');
    assert.equal(resolveAssetUrl(null), '');
});

test('store formatting and escaping helpers work cleanly in Node', () => {
    assert.equal(store.escapeHtml(`<script>"a" & 'b'</script>`), '&lt;script&gt;&quot;a&quot; &amp; &#39;b&#39;&lt;/script&gt;');
    assert.equal(store.formatChapterNum(12), '12');
    assert.equal(store.formatChapterNum(12.0), '12');
    assert.equal(store.formatChapterNum(12.5), '12.5');
    assert.equal(store.formatChapterNum(0), '0');
    assert.equal(store.formatChapterNum(-1), '');
    assert.equal(store.formatChapterNum(null), '');

    const nowSec = Math.floor(Date.now() / 1000);
    assert.equal(store.formatRelativeTime(nowSec - 15), 'Just now');
    assert.equal(store.formatRelativeTime((nowSec - 300) * 1000), '5m ago');
    assert.equal(store.formatRelativeTime(nowSec - 7200), '2h ago');
    assert.equal(store.formatRelativeTime(nowSec - 172800), '2d ago');
    assert.equal(store.formatRelativeTime(0), '');
});

test('gql sends query + variables and throws clean error on GraphQL errors', async () => {
    let capturedUrl = '';
    let capturedInit = null;

    await withMockFetch(
        async (url, init) => {
            capturedUrl = url;
            capturedInit = init;
            return new Response(JSON.stringify({ data: { manga: { id: 7, title: 'Yotsuba' } } }), {
                status: 200,
                headers: { 'Content-Type': 'application/json' },
            });
        },
        async () => {
            const data = await gql('query ($id: Int!) { manga(id: $id) { id title } }', { id: 7 });
            assert.equal(capturedUrl, '/api/graphql');
            assert.equal(capturedInit.method, 'POST');
            assert.deepEqual(JSON.parse(capturedInit.body), {
                query: 'query ($id: Int!) { manga(id: $id) { id title } }',
                variables: { id: 7 },
            });
            assert.deepEqual(data, { manga: { id: 7, title: 'Yotsuba' } });
        },
    );

    await withMockFetch(
        async () =>
            new Response(
                JSON.stringify({ errors: [{ message: 'Manga not found' }, { message: 'Second error' }] }),
                { status: 200, headers: { 'Content-Type': 'application/json' } },
            ),
        async () => {
            await assert.rejects(
                () => gql('query { manga(id: 999) { id } }'),
                /Manga not found; Second error/,
            );
        },
    );
});

test('syncBridge attaches X-Meowmi-Token header, cache-busts config, and degrades cleanly offline', async () => {
    const calls = [];
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url.startsWith('/sync-config.json')) {
                return new Response(
                    JSON.stringify({
                        apiBase: 'http://127.0.0.1:4568',
                        token: 'deadbeef1234',
                        version: '1.0.3',
                        build: 8,
                    }),
                    { status: 200, headers: { 'Content-Type': 'application/json' } },
                );
            }
            if (url.includes('/sync/handshake')) {
                return new Response('Not found', { status: 404 });
            }
            return new Response(
                JSON.stringify({
                    available: true,
                    hasCredentials: true,
                    isSignedIn: true,
                    autoSync: false,
                    isBusy: false,
                    statusText: 'Ready',
                    lastSyncedAt: '',
                    clientIdMasked: '1234...abcd',
                }),
                { status: 200, headers: { 'Content-Type': 'application/json' } },
            );
        },
        async () => {
            await syncBridge.loadConfig(true);
            const status = await syncBridge.getStatus();
            assert.equal(status.available, true);
            assert.equal(status.isSignedIn, true);
            assert.equal(calls.length, 3);
            assert.match(calls[0].url, /^\/sync-config\.json\?_t=\d+$/);
            assert.equal(calls[0].init.cache, 'no-store');
            assert.match(calls[1].url, /^http:\/\/127\.0\.0\.1:4568\/sync\/handshake\?_t=\d+$/);
            assert.equal(calls[1].init.cache, 'no-store');
            assert.equal(calls[1].init.mode, 'cors');
            assert.equal(calls[2].url, 'http://127.0.0.1:4568/sync/status');
            assert.equal(calls[2].init.headers['X-Meowmi-Token'], 'deadbeef1234');
        },
    );

    await withMockFetch(
        async () => new Response('Not found', { status: 404 }),
        async () => {
            await syncBridge.loadConfig(true);
            const offline = await syncBridge.getStatus();
            assert.equal(offline.available, false);
            assert.equal(offline.isSignedIn, false);
            assert.equal(offline.statusText, 'Standalone mode');
        },
    );
});

test('syncBridge refreshes token once on 403 INVALID_TOKEN and retries cleanly', async () => {
    const calls = [];
    let configReads = 0;
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url.startsWith('/sync-config.json')) {
                configReads += 1;
                return new Response(
                    JSON.stringify({
                        apiBase: 'http://127.0.0.1:4568',
                        token: configReads === 1 ? 'stale-token' : 'fresh-token',
                        version: '1.0.3',
                        build: 8,
                    }),
                    { status: 200, headers: { 'Content-Type': 'application/json' } },
                );
            }
            if (url.includes('/sync/handshake')) {
                return new Response('Not found', { status: 404 });
            }
            if (init.headers['X-Meowmi-Token'] === 'stale-token') {
                return new Response(
                    JSON.stringify({ ok: false, code: 'INVALID_TOKEN', error: 'Invalid or missing token.' }),
                    { status: 403, headers: { 'Content-Type': 'application/json' } },
                );
            }
            return new Response(
                JSON.stringify({
                    ok: true,
                    status: {
                        available: true,
                        hasCredentials: true,
                        usingBuiltInCredentials: true,
                        isSignedIn: false,
                        autoSync: true,
                        isBusy: false,
                        statusText: 'Credentials saved. Sign in to connect Google Drive.',
                        lastSyncedAt: '',
                        clientIdMasked: '239834...nt.com',
                        lastError: '',
                        summary: null,
                    },
                }),
                { status: 200, headers: { 'Content-Type': 'application/json' } },
            );
        },
        async () => {
            await syncBridge.loadConfig(true);
            const status = await syncBridge.getStatus();
            assert.equal(configReads, 2);
            assert.equal(status.available, true);
            assert.equal(status.hasCredentials, true);
            assert.equal(status.usingBuiltInCredentials, true);
            assert.equal(Boolean(status.authError), false);
            const statusCalls = calls.filter((c) => c.url === 'http://127.0.0.1:4568/sync/status');
            assert.equal(statusCalls.length, 2);
            assert.equal(statusCalls[0].init.headers['X-Meowmi-Token'], 'stale-token');
            assert.equal(statusCalls[1].init.headers['X-Meowmi-Token'], 'fresh-token');
        },
    );
});

test('syncBridge does not fabricate Standalone mode on persistent 403', async () => {
    let configReads = 0;
    let statusCalls = 0;
    await withMockFetch(
        async (url) => {
            if (url.startsWith('/sync-config.json')) {
                configReads += 1;
                return new Response(
                    JSON.stringify({
                        apiBase: 'http://127.0.0.1:4568',
                        token: 'bad-token',
                        version: '1.0.3',
                        build: 8,
                    }),
                    { status: 200, headers: { 'Content-Type': 'application/json' } },
                );
            }
            if (url.includes('/sync/handshake')) {
                return new Response('Not found', { status: 404 });
            }
            statusCalls += 1;
            return new Response(
                JSON.stringify({ ok: false, code: 'INVALID_TOKEN', error: 'Invalid or missing token.' }),
                { status: 403, headers: { 'Content-Type': 'application/json' } },
            );
        },
        async () => {
            await syncBridge.loadConfig(true);
            const status = await syncBridge.getStatus();
            assert.equal(configReads, 2);
            assert.equal(statusCalls, 2);
            assert.equal(status.available, true);
            assert.equal(status.authError, true);
            assert.equal(status.statusText, 'Invalid or missing token.');
            assert.equal(status.lastError, 'Invalid or missing token.');
            assert.notEqual(status.statusText, 'Standalone mode');
        },
    );
});

test('syncBridge.logout posts to /sync/logout with X-Meowmi-Token', async () => {
    const calls = [];
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url.startsWith('/sync-config.json')) {
                return new Response(
                    JSON.stringify({
                        apiBase: 'http://127.0.0.1:4568',
                        token: 'logout-token',
                        version: '1.0.3',
                        build: 8,
                    }),
                    { status: 200, headers: { 'Content-Type': 'application/json' } },
                );
            }
            if (url.includes('/sync/handshake')) {
                return new Response('Not found', { status: 404 });
            }
            return new Response(
                JSON.stringify({
                    ok: true,
                    status: {
                        available: true,
                        hasCredentials: true,
                        isSignedIn: false,
                        autoSync: false,
                        isBusy: false,
                        statusText: 'Signed out.',
                        lastSyncedAt: '',
                        clientIdMasked: '1234...abcd',
                        lastError: '',
                        summary: null,
                    },
                }),
                { status: 200, headers: { 'Content-Type': 'application/json' } },
            );
        },
        async () => {
            await syncBridge.loadConfig(true);
            const res = await syncBridge.logout();
            assert.equal(res.ok, true);
            assert.equal(res.status.isSignedIn, false);
            const logoutCall = calls.find((c) => c.url === 'http://127.0.0.1:4568/sync/logout');
            assert.ok(logoutCall);
            assert.equal(logoutCall.init.method, 'POST');
            assert.equal(logoutCall.init.headers['X-Meowmi-Token'], 'logout-token');
        },
    );
});

test('updaterBridge calls update endpoints with X-Meowmi-Token and retries once on 403', async () => {
    const calls = [];
    let configReads = 0;
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url.startsWith('/sync-config.json')) {
                configReads += 1;
                return new Response(
                    JSON.stringify({
                        apiBase: 'http://127.0.0.1:4568',
                        token: configReads === 1 ? 'old-tok' : 'new-tok',
                        version: '1.0.3',
                        build: 8,
                    }),
                    { status: 200, headers: { 'Content-Type': 'application/json' } },
                );
            }
            if (url.includes('/sync/handshake')) {
                return new Response('Not found', { status: 404 });
            }
            if (init.headers['X-Meowmi-Token'] === 'old-tok') {
                return new Response(
                    JSON.stringify({ ok: false, code: 'INVALID_TOKEN', error: 'Invalid or missing token.' }),
                    { status: 403, headers: { 'Content-Type': 'application/json' } },
                );
            }
            return new Response(
                JSON.stringify({
                    ok: true,
                    update: {
                        available: true,
                        currentVersion: '1.0.2',
                        currentBuild: 7,
                        state: 'available',
                        latestVersion: '1.0.3',
                        latestBuild: 8,
                        releaseNotes: 'Bug fixes',
                        downloadProgress: 0,
                        downloadedBytes: 0,
                        totalBytes: 1024,
                        statusText: 'Update v1.0.3 available',
                        error: '',
                        checkedAt: '2026-12-27T07:00:00Z',
                    },
                }),
                { status: 200, headers: { 'Content-Type': 'application/json' } },
            );
        },
        async () => {
            await syncBridge.loadConfig(true);
            const status = await updaterBridge.getStatus();
            assert.equal(status.available, true);
            assert.equal(status.state, 'available');
            assert.equal(status.latestVersion, '1.0.3');
            assert.equal(configReads, 2);

            const checked = await updaterBridge.checkForUpdates();
            assert.equal(checked.ok, true);
            const installed = await updaterBridge.installUpdate();
            assert.equal(installed.ok, true);
            const cancelled = await updaterBridge.cancelUpdate();
            assert.equal(cancelled.ok, true);

            const apiCalls = calls.filter((c) => c.url.startsWith('http://127.0.0.1:4568/update/'));
            assert.deepEqual(
                apiCalls.map((c) => `${c.init.method} ${new URL(c.url).pathname}`),
                [
                    'GET /update/status',
                    'GET /update/status',
                    'POST /update/check',
                    'POST /update/install',
                    'POST /update/cancel',
                ],
            );
            assert.equal(apiCalls[0].init.headers['X-Meowmi-Token'], 'old-tok');
            assert.equal(apiCalls[1].init.headers['X-Meowmi-Token'], 'new-tok');
            assert.equal(apiCalls[2].init.headers['X-Meowmi-Token'], 'new-tok');
            assert.equal(apiCalls[3].init.headers['X-Meowmi-Token'], 'new-tok');
            assert.equal(apiCalls[4].init.headers['X-Meowmi-Token'], 'new-tok');
        },
    );
});

test('syncBridge recovers from stale Jetty-cached sync-config.json via /sync/handshake on 403', async () => {
    const calls = [];
    let handshakeAvailable = false;
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url.startsWith('/sync-config.json')) {
                return new Response(
                    JSON.stringify({
                        apiBase: 'http://127.0.0.1:4568',
                        token: 'stale-jetty-token',
                        version: '1.0.3',
                        build: 8,
                    }),
                    { status: 200, headers: { 'Content-Type': 'application/json' } },
                );
            }
            if (url.startsWith('http://127.0.0.1:4568/sync/handshake')) {
                if (!handshakeAvailable) {
                    return new Response('Not found', { status: 404 });
                }
                return new Response(
                    JSON.stringify({
                        ok: true,
                        apiBase: 'http://127.0.0.1:4568',
                        token: 'live-handshake-token',
                        version: '1.0.4',
                        build: 9,
                        suwayomiVersion: 'v2.4.2373',
                    }),
                    { status: 200, headers: { 'Content-Type': 'application/json' } },
                );
            }
            if (init.headers['X-Meowmi-Token'] === 'stale-jetty-token') {
                return new Response(
                    JSON.stringify({ ok: false, code: 'INVALID_TOKEN', error: 'Invalid or missing token.' }),
                    { status: 403, headers: { 'Content-Type': 'application/json' } },
                );
            }
            return new Response(
                JSON.stringify({
                    ok: true,
                    status: {
                        available: true,
                        hasCredentials: true,
                        isSignedIn: true,
                        autoSync: true,
                        isBusy: false,
                        statusText: 'Ready',
                        lastSyncedAt: '',
                        clientIdMasked: '1234...abcd',
                        lastError: '',
                        summary: null,
                    },
                }),
                { status: 200, headers: { 'Content-Type': 'application/json' } },
            );
        },
        async () => {
            // Seed cache with stale token, then enable /sync/handshake to simulate live recovery on 403.
            await syncBridge.loadConfig(true);
            handshakeAvailable = true;
            calls.length = 0;

            const status = await syncBridge.getStatus();
            assert.equal(status.available, true);
            assert.equal(status.isSignedIn, true);
            assert.equal(Boolean(status.authError), false);

            const statusCalls = calls.filter((c) => c.url === 'http://127.0.0.1:4568/sync/status');
            const handshakeCalls = calls.filter((c) => c.url.startsWith('http://127.0.0.1:4568/sync/handshake'));
            assert.equal(statusCalls.length, 2);
            assert.equal(statusCalls[0].init.headers['X-Meowmi-Token'], 'stale-jetty-token');
            assert.equal(statusCalls[1].init.headers['X-Meowmi-Token'], 'live-handshake-token');
            assert.equal(handshakeCalls.length, 1);
            assert.match(handshakeCalls[0].url, /^http:\/\/127\.0\.0\.1:4568\/sync\/handshake\?_t=\d+$/);
            assert.equal(handshakeCalls[0].init.cache, 'no-store');
            assert.equal(handshakeCalls[0].init.mode, 'cors');
            assert.equal(handshakeCalls[0].init.headers['X-Meowmi-Token'], undefined);

            // Subsequent call reuses the live token from cache without another 403 or handshake.
            calls.length = 0;
            const secondStatus = await syncBridge.getStatus();
            assert.equal(secondStatus.available, true);
            assert.equal(calls.length, 1);
            assert.equal(calls[0].url, 'http://127.0.0.1:4568/sync/status');
            assert.equal(calls[0].init.headers['X-Meowmi-Token'], 'live-handshake-token');
        },
    );
});

test('syncBridge falls back to default /sync/handshake when /sync-config.json returns 404', async () => {
    const freshModule = await import('../js/graphql.js?missing-sync-config=1');
    const calls = [];
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url.startsWith('/sync-config.json')) {
                return new Response('Not found', { status: 404 });
            }
            if (url.startsWith('http://127.0.0.1:4568/sync/handshake')) {
                return new Response(
                    JSON.stringify({
                        ok: true,
                        apiBase: 'http://127.0.0.1:4568',
                        token: 'handshake-only-token',
                        version: '1.0.4',
                        build: 9,
                        suwayomiVersion: 'v2.4.2373',
                    }),
                    { status: 200, headers: { 'Content-Type': 'application/json' } },
                );
            }
            return new Response(
                JSON.stringify({
                    ok: true,
                    status: {
                        available: true,
                        hasCredentials: true,
                        isSignedIn: true,
                        autoSync: false,
                        isBusy: false,
                        statusText: 'Ready',
                        lastSyncedAt: '',
                        clientIdMasked: '5678...efgh',
                        lastError: '',
                        summary: null,
                    },
                }),
                { status: 200, headers: { 'Content-Type': 'application/json' } },
            );
        },
        async () => {
            const cfg = await freshModule.syncBridge.loadConfig();
            assert.deepEqual(cfg, {
                apiBase: 'http://127.0.0.1:4568',
                token: 'handshake-only-token',
                version: '1.0.4',
                build: 9,
                suwayomiVersion: 'v2.4.2373',
            });

            const status = await freshModule.syncBridge.getStatus();
            assert.equal(status.available, true);
            assert.equal(status.isSignedIn, true);
            assert.equal(calls.length, 3);
            assert.match(calls[0].url, /^\/sync-config\.json\?_t=\d+$/);
            assert.match(calls[1].url, /^http:\/\/127\.0\.0\.1:4568\/sync\/handshake\?_t=\d+$/);
            assert.equal(calls[1].init.cache, 'no-store');
            assert.equal(calls[1].init.mode, 'cors');
            assert.equal(calls[2].url, 'http://127.0.0.1:4568/sync/status');
            assert.equal(calls[2].init.headers['X-Meowmi-Token'], 'handshake-only-token');
        },
    );
});

test('index.html and styles.css define exact DESIGN.md themes and zero emojis', () => {
    const indexHtml = fs.readFileSync(path.join(webuiRoot, 'index.html'), 'utf8');
    const stylesCss = fs.readFileSync(path.join(webuiRoot, 'styles.css'), 'utf8');

    assert.match(indexHtml, /data-theme="charcoal"/);
    assert.match(indexHtml, /id="app-shell"/);
    assert.match(indexHtml, /id="view-root"/);
    assert.match(indexHtml, /id="reader-root"/);
    assert.match(indexHtml, /id="toast-root"/);
    assert.match(indexHtml, /id="modal-root"/);
    assert.match(indexHtml, /href="#home"/);
    assert.match(indexHtml, /href="#updates"/);
    assert.match(indexHtml, /href="#browse"/);
    assert.match(indexHtml, /href="#more"/);
    assert.equal((indexHtml.match(/href="#home"/g) || []).length, 3, 'Home link appears in brand mark, rail, and bottom nav');
    assert.equal((indexHtml.match(/href="#updates"/g) || []).length, 2, 'Updates nav item must appear in both rail and bottom nav');
    assert.equal((indexHtml.match(/href="#browse"/g) || []).length, 2, 'Browse nav item must appear in both rail and bottom nav');
    assert.equal((indexHtml.match(/href="#more"/g) || []).length, 2, 'More nav item must appear in both rail and bottom nav');
    assert.equal(/data-nav="drive"/.test(indexHtml), false, 'Top-level Drive nav tab must be removed from index.html');
    assert.equal(/href="#drive"/.test(indexHtml), false, 'Top-level Drive link must be removed from index.html');
    assert.match(stylesCss, /\.nav-bottom\s*\{[^}]*grid-template-columns:\s*repeat\(4,\s*1fr\)/);

    assert.match(stylesCss, /html\[data-theme="charcoal"\]/);
    assert.match(stylesCss, /html\[data-theme="oled"\]/);
    assert.match(stylesCss, /html\[data-theme="paper"\]/);
    assert.ok(stylesCss.includes('#E0A458'));
    assert.ok(stylesCss.includes('#111318'));
    assert.ok(stylesCss.includes('#FAF7F2'));
    assert.ok(stylesCss.includes('#000000'));
    assert.ok(stylesCss.includes('#B87424'));

    const emojiRe = /\p{Extended_Pictographic}/u;
    const appJs = fs.readFileSync(path.join(webuiRoot, 'js', 'app.js'), 'utf8');
    const graphqlJs = fs.readFileSync(path.join(webuiRoot, 'js', 'graphql.js'), 'utf8');
    const stateJs = fs.readFileSync(path.join(webuiRoot, 'js', 'state.js'), 'utf8');
    const driveJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'drive.js'), 'utf8');
    const readerJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'reader.js'), 'utf8');
    const mangaJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'manga.js'), 'utf8');
    const moreJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'more.js'), 'utf8');
    assert.equal(emojiRe.test(indexHtml), false, 'index.html must not contain emojis');
    assert.equal(emojiRe.test(stylesCss), false, 'styles.css must not contain emojis');
    assert.equal(emojiRe.test(appJs), false, 'app.js must not contain emojis');
    assert.equal(emojiRe.test(graphqlJs), false, 'graphql.js must not contain emojis');
    assert.equal(emojiRe.test(stateJs), false, 'state.js must not contain emojis');
    assert.equal(emojiRe.test(driveJs), false, 'drive.js must not contain emojis');
    assert.equal(emojiRe.test(readerJs), false, 'reader.js must not contain emojis');
    assert.equal(emojiRe.test(mangaJs), false, 'manga.js must not contain emojis');
    assert.equal(emojiRe.test(moreJs), false, 'more.js must not contain emojis');
    assert.match(appJs, /handleGlobalSearchShortcut/);
});

test('syncBridge.updateSettings and driveBridge hit exact contract endpoints with X-Meowmi-Token', async () => {
    const calls = [];
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url.startsWith('/sync-config.json')) {
                return new Response(
                    JSON.stringify({
                        apiBase: 'http://127.0.0.1:4568',
                        token: 'drive-tok-1',
                        version: '1.0.6',
                        build: 11,
                    }),
                    { status: 200, headers: { 'Content-Type': 'application/json' } },
                );
            }
            if (url.includes('/sync/handshake')) {
                return new Response('Not found', { status: 404 });
            }
            return new Response(JSON.stringify({ ok: true, found: true, pages: [], folders: [], chapters: [] }), {
                status: 200,
                headers: { 'Content-Type': 'application/json' },
            });
        },
        async () => {
            await syncBridge.loadConfig(true);
            calls.length = 0;

            await syncBridge.updateSettings({
                backupDownloadedChapters: true,
                deleteDriveBackupOnLocalDelete: false,
            });
            await driveBridge.listLibrary();
            await driveBridge.listLibrary('folder 1');
            await driveBridge.getMangaBackups('123|/manga/foo', 'Foo Title');
            await driveBridge.getChapterPages({ fileId: 'file-99' });
            await driveBridge.getChapterPages({
                mangaKey: '123|/manga/foo',
                chapterUrl: '/ch/1',
                title: 'Foo Title',
                chapterName: 'Ch. 1',
                chapterNum: 1,
            });
            await driveBridge.backupChapter(42);
            await driveBridge.deleteChapterBackup({ fileId: 'file-99', chapterHash: 'abc123' });

            assert.equal(calls.length, 8);
            for (const c of calls) {
                assert.equal(c.init.headers['X-Meowmi-Token'], 'drive-tok-1');
            }

            assert.equal(calls[0].init.method, 'POST');
            assert.equal(calls[0].url, 'http://127.0.0.1:4568/sync/settings');
            assert.deepEqual(JSON.parse(calls[0].init.body), {
                backupDownloadedChapters: true,
                deleteDriveBackupOnLocalDelete: false,
            });

            assert.equal(calls[1].init.method, 'GET');
            assert.equal(calls[1].url, 'http://127.0.0.1:4568/drive/library');

            assert.equal(calls[2].init.method, 'GET');
            assert.equal(calls[2].url, 'http://127.0.0.1:4568/drive/library?folderId=folder%201');

            const mangaUrl = new URL(calls[3].url);
            assert.equal(calls[3].init.method, 'GET');
            assert.equal(mangaUrl.pathname, '/drive/manga');
            assert.equal(mangaUrl.searchParams.get('mangaKey'), '123|/manga/foo');
            assert.equal(mangaUrl.searchParams.get('title'), 'Foo Title');

            const byFileUrl = new URL(calls[4].url);
            assert.equal(calls[4].init.method, 'GET');
            assert.equal(byFileUrl.pathname, '/drive/chapter/pages');
            assert.equal(byFileUrl.searchParams.get('fileId'), 'file-99');

            const byMetaUrl = new URL(calls[5].url);
            assert.equal(calls[5].init.method, 'GET');
            assert.equal(byMetaUrl.pathname, '/drive/chapter/pages');
            assert.equal(byMetaUrl.searchParams.get('mangaKey'), '123|/manga/foo');
            assert.equal(byMetaUrl.searchParams.get('chapterUrl'), '/ch/1');
            assert.equal(byMetaUrl.searchParams.get('title'), 'Foo Title');
            assert.equal(byMetaUrl.searchParams.get('chapterName'), 'Ch. 1');
            assert.equal(byMetaUrl.searchParams.get('chapterNum'), '1');

            assert.equal(calls[6].init.method, 'POST');
            assert.equal(calls[6].url, 'http://127.0.0.1:4568/drive/chapter/backup');
            assert.deepEqual(JSON.parse(calls[6].init.body), { chapterId: 42 });

            assert.equal(calls[7].init.method, 'POST');
            assert.equal(calls[7].url, 'http://127.0.0.1:4568/drive/chapter/delete');
            assert.deepEqual(JSON.parse(calls[7].init.body), { fileId: 'file-99', chapterHash: 'abc123' });
        },
    );
});

test('more.js exposes Drive chapter backup toggles and reader/manga expose Drive controls', () => {
    const moreJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'more.js'), 'utf8');
    const readerJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'reader.js'), 'utf8');
    const mangaJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'manga.js'), 'utf8');
    const stateJs = fs.readFileSync(path.join(webuiRoot, 'js', 'state.js'), 'utf8');

    assert.match(moreJs, /id="sync-backup-chapters-toggle"/);
    assert.match(moreJs, /id="sync-delete-drive-toggle"/);
    assert.match(moreJs, /Back up downloaded chapters to Google Drive \(\.cbz\)/);
    assert.match(moreJs, /Delete chapter from Google Drive when deleted locally/);
    assert.match(moreJs, /Browse Drive Backups/);
    assert.match(moreJs, /href="#drive"/);
    assert.match(stateJs, /pageSource:\s*'auto'/);
    assert.match(stateJs, /setReaderPref\(/);
    assert.match(readerJs, /<button[^>]*data-source-pill=/);
    assert.match(readerJs, /data-page-source=/);
    assert.match(readerJs, /local_online/);
    assert.match(readerJs, /Reading from Google Drive/);
    assert.match(readerJs, /Reading from Local/);
    assert.match(readerJs, /Reading Online/);
    assert.match(readerJs, /tachimeowmi:driveProgress:/);
    assert.match(mangaJs, /data-cf="drive"/);
    assert.match(mangaJs, /Read from Drive/);
    assert.match(mangaJs, /Back up to Drive/);
});

test('store readerPrefs default pageSource to auto and validate setReaderPref values', () => {
    const backing = new Map();
    const originalStorage = globalThis.localStorage;
    globalThis.localStorage = {
        getItem: (k) => (backing.has(k) ? backing.get(k) : null),
        setItem: (k, v) => backing.set(k, String(v)),
        removeItem: (k) => backing.delete(k),
    };
    try {
        assert.equal(store.getReaderPrefs().pageSource, 'auto');
        assert.equal(store.setReaderPref('pageSource', 'drive').pageSource, 'drive');
        assert.equal(store.getReaderPrefs().pageSource, 'drive');
        assert.equal(store.setReaderPref('pageSource', 'local_online').pageSource, 'local_online');
        assert.equal(store.setReaderPref('pageSource', 'invalid').pageSource, 'auto');
        assert.equal(store.getReaderPrefs().pageSource, 'auto');
    } finally {
        globalThis.localStorage = originalStorage;
    }
});

test('more.js refreshes sync status on login error, escapes console URLs, and auto-syncs after backup restore', () => {
    const moreJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'more.js'), 'utf8');

    assert.ok(
        moreJs.includes('Export or restore compatible .tachibk backups. Restored backups automatically sync to Google Drive and Android when connected.'),
        'Backup & Restore subtitle must match expected copy',
    );
    assert.match(moreJs, /#sync-login-btn[\s\S]*?catch\s*\(err\)\s*\{[\s\S]*?syncStatus\s*=\s*await\s+syncBridge\.getStatus\(\)\.catch\(\(\)\s*=>\s*syncStatus\);[\s\S]*?rerenderSyncCard\(\);/);
    assert.match(moreJs, /function formatSyncErrorHtml\(text\)/);
    assert.match(moreJs, /store\.escapeHtml\(/);
    assert.match(moreJs, /#backup-restore-input[\s\S]*?await\s+api\.restoreBackupFile\(file\);[\s\S]*?if\s*\(syncStatus\?\.available\s*&&\s*syncStatus\?\.isSignedIn\)/);
    assert.match(moreJs, /Backup restored\. Syncing to Google Drive\.\.\./);
    assert.match(moreJs, /Backup synced to Google Drive\./);
});

test('store appSettings and synopsesCache normalize values and dispatch settings-changed event', () => {
    const backing = new Map();
    const originalStorage = globalThis.localStorage;
    const originalWindow = globalThis.window;
    const dispatched = [];
    globalThis.localStorage = {
        getItem: (k) => (backing.has(k) ? backing.get(k) : null),
        setItem: (k, v) => backing.set(k, String(v)),
        removeItem: (k) => backing.delete(k),
    };
    globalThis.window = {
        dispatchEvent: (ev) => dispatched.push(ev),
    };
    try {
        const defaults = store.getAppSettings();
        assert.equal(defaults.incognitoMode, false);
        assert.equal(defaults.downloadedOnly, false);
        assert.equal(defaults.autoFetchSynopsis, true);
        assert.equal(defaults.libraryGridColumns, 'comfortable');
        assert.equal(defaults.libraryDefaultSort, 'lastRead');
        assert.equal(defaults.showUnreadBadge, true);
        assert.equal(defaults.showDownloadBadge, true);
        assert.equal(defaults.contentFilterMode, 'safe');
        assert.equal(defaults.preferredLanguage, 'all');
        assert.equal(defaults.confirmMarkRead, false);

        const updated = store.setAppSettings({
            incognitoMode: 1,
            downloadedOnly: true,
            libraryGridColumns: 'bogus',
            libraryDefaultSort: 'unread',
            contentFilterMode: 'mixed',
            preferredLanguage: 'en',
        });
        assert.equal(updated.incognitoMode, true);
        assert.equal(updated.downloadedOnly, true);
        assert.equal(updated.libraryGridColumns, 'comfortable');
        assert.equal(updated.libraryDefaultSort, 'unread');
        assert.equal(updated.contentFilterMode, 'mixed');
        assert.equal(updated.preferredLanguage, 'en');
        assert.equal(dispatched.length, 1);
        assert.equal(dispatched[0].type, 'tachimeowmi:settings-changed');

        assert.equal(store.getCachedSynopsis('1|/manga/x'), null);
        const saved = store.setCachedSynopsis('1|/manga/x', { synopsis: 'A great story.', source: 'MangaUpdates' });
        assert.equal(saved.synopsis, 'A great story.');
        assert.equal(saved.source, 'MangaUpdates');
        const roundTrip = store.getCachedSynopsis('1|/manga/x');
        assert.equal(roundTrip.synopsis, 'A great story.');
        assert.equal(roundTrip.source, 'MangaUpdates');
    } finally {
        globalThis.localStorage = originalStorage;
        globalThis.window = originalWindow;
    }
});

test('driveBridge backup endpoints, synopsisBridge, bookmarksBridge, and syncBridge extended settings hit exact paths', async () => {
    const calls = [];
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url.startsWith('/sync-config.json')) {
                return new Response(
                    JSON.stringify({
                        apiBase: 'http://127.0.0.1:4568',
                        token: 'r1-tok',
                        version: '1.0.8',
                        build: 13,
                    }),
                    { status: 200, headers: { 'Content-Type': 'application/json' } },
                );
            }
            if (url.includes('/sync/handshake')) {
                return new Response('Not found', { status: 404 });
            }
            return new Response(JSON.stringify({ ok: true, found: true, bookmarks: [], backup: { isRunning: false } }), {
                status: 200,
                headers: { 'Content-Type': 'application/json' },
            });
        },
        async () => {
            await syncBridge.loadConfig(true);
            calls.length = 0;

            await driveBridge.getBackupStatus();
            await driveBridge.backupAllDownloads();
            await synopsisBridge.lookup('Yotsuba&!', { malId: 104, muId: 5 });
            await synopsisBridge.getSaved('123|/manga/104');
            await synopsisBridge.save('123|/manga/104', 'Clean synopsis', 'MyAnimeList');
            await bookmarksBridge.list();
            await bookmarksBridge.add({ mangaId: 1, chapterId: 2, pageIndex: 3, note: 'Best panel' });
            await bookmarksBridge.remove('bm-1');
            await syncBridge.updateSettings({
                autoSyncIntervalMinutes: 60,
                autoSynopsisEnabled: false,
            });

            assert.equal(calls.length, 9);
            for (const c of calls) {
                assert.equal(c.init.headers['X-Meowmi-Token'], 'r1-tok');
            }
            assert.equal(calls[0].init.method, 'GET');
            assert.equal(new URL(calls[0].url).pathname, '/drive/backup/status');

            assert.equal(calls[1].init.method, 'POST');
            assert.equal(new URL(calls[1].url).pathname, '/drive/backup/all');

            const lookupUrl = new URL(calls[2].url);
            assert.equal(calls[2].init.method, 'GET');
            assert.equal(lookupUrl.pathname, '/synopsis/lookup');
            assert.equal(lookupUrl.searchParams.get('title'), 'Yotsuba&!');
            assert.equal(lookupUrl.searchParams.get('malId'), '104');
            assert.equal(lookupUrl.searchParams.get('muId'), '5');

            const getSavedUrl = new URL(calls[3].url);
            assert.equal(calls[3].init.method, 'GET');
            assert.equal(getSavedUrl.pathname, '/synopsis/get');
            assert.equal(getSavedUrl.searchParams.get('mangaKey'), '123|/manga/104');

            assert.equal(calls[4].init.method, 'POST');
            assert.equal(new URL(calls[4].url).pathname, '/synopsis/save');
            assert.deepEqual(JSON.parse(calls[4].init.body), {
                mangaKey: '123|/manga/104',
                synopsis: 'Clean synopsis',
                source: 'MyAnimeList',
            });

            assert.equal(calls[5].init.method, 'GET');
            assert.equal(new URL(calls[5].url).pathname, '/bookmarks/panel');

            assert.equal(calls[6].init.method, 'POST');
            assert.equal(new URL(calls[6].url).pathname, '/bookmarks/panel');
            assert.equal(JSON.parse(calls[6].init.body).note, 'Best panel');

            assert.equal(calls[7].init.method, 'POST');
            assert.equal(new URL(calls[7].url).pathname, '/bookmarks/panel/delete');
            assert.deepEqual(JSON.parse(calls[7].init.body), { id: 'bm-1' });

            assert.equal(calls[8].init.method, 'POST');
            assert.equal(new URL(calls[8].url).pathname, '/sync/settings');
            assert.deepEqual(JSON.parse(calls[8].init.body), {
                autoSyncIntervalMinutes: 60,
                autoSynopsisEnabled: false,
            });
        },
    );
});

test('api tracker GraphQL methods issue expected queries and mutations', async () => {
    const ops = [];
    await withMockFetch(
        async (_url, init) => {
            const payload = JSON.parse(init.body);
            ops.push(payload);
            const q = payload.query || '';
            if (q.includes('trackers {')) {
                return new Response(JSON.stringify({ data: { trackers: { nodes: [{ id: 1, name: 'MyAnimeList', isLoggedIn: true }] } } }), { status: 200 });
            }
            if (q.includes('searchTracker')) {
                return new Response(JSON.stringify({ data: { searchTracker: { trackSearches: [{ remoteId: '10', title: 'Test' }] } } }), { status: 200 });
            }
            if (q.includes('unbindTrack')) {
                return new Response(JSON.stringify({ data: { unbindTrack: { trackRecord: { id: 99 } } } }), { status: 200 });
            }
            if (q.includes('bindTrack')) {
                return new Response(JSON.stringify({ data: { bindTrack: { trackRecord: { id: 99, trackerId: 1, remoteId: '10' } } } }), { status: 200 });
            }
            if (q.includes('updateTrack')) {
                return new Response(JSON.stringify({ data: { updateTrack: { trackRecord: { id: 99, status: 2, lastChapterRead: 5, score: 8 } } } }), { status: 200 });
            }
            if (q.includes('loginTrackerCredentials')) {
                return new Response(JSON.stringify({ data: { loginTrackerCredentials: { isLoggedIn: true, tracker: { id: 7, name: 'MangaUpdates', isLoggedIn: true } } } }), { status: 200 });
            }
            if (q.includes('logoutTracker')) {
                return new Response(JSON.stringify({ data: { logoutTracker: { isLoggedIn: false, tracker: { id: 7, name: 'MangaUpdates', isLoggedIn: false } } } }), { status: 200 });
            }
            return new Response(JSON.stringify({ data: {} }), { status: 200 });
        },
        async () => {
            const list = await api.getTrackers();
            assert.equal(list.length, 1);
            const hits = await api.searchTracker(1, 'Test');
            assert.equal(hits.length, 1);
            const bound = await api.bindTrack(5, 1, '10');
            assert.equal(bound.id, 99);
            const updated = await api.updateTrack(99, { status: 2, lastChapterRead: 5, score: 8 });
            assert.equal(updated.status, 2);
            const unbound = await api.unbindTrack(99);
            assert.equal(unbound.id, 99);
            const loginRes = await api.loginTrackerCredentials(7, 'user', 'pass');
            assert.equal(loginRes.isLoggedIn, true);
            const logoutRes = await api.logoutTracker(7);
            assert.equal(logoutRes.isLoggedIn, false);
            assert.equal(ops.length, 7);
        },
    );
});

test('Release 1 manifest, icons, and view contracts are present with zero emojis', () => {
    const manifestPath = path.join(webuiRoot, 'manifest.webmanifest');
    assert.equal(fs.existsSync(manifestPath), true, 'manifest.webmanifest must exist');
    const manifest = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
    assert.equal(manifest.name, 'TachiMeowmi');
    assert.equal(manifest.display, 'standalone');
    assert.ok(Array.isArray(manifest.icons) && manifest.icons.length >= 2);

    for (const rel of ['icons/icon-32.png', 'icons/icon-192.png', 'icons/icon-512.png', 'icons/favicon.ico']) {
        const full = path.join(webuiRoot, rel);
        assert.equal(fs.existsSync(full), true, `${rel} must exist`);
        assert.ok(fs.statSync(full).size > 0, `${rel} must be non-empty`);
    }

    const indexHtml = fs.readFileSync(path.join(webuiRoot, 'index.html'), 'utf8');
    const moreJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'more.js'), 'utf8');
    const homeJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'home.js'), 'utf8');
    const mangaJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'manga.js'), 'utf8');
    const readerJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'reader.js'), 'utf8');
    const browseJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'browse.js'), 'utf8');
    const graphqlJs = fs.readFileSync(path.join(webuiRoot, 'js', 'graphql.js'), 'utf8');

    assert.match(indexHtml, /manifest\.webmanifest/);
    assert.match(indexHtml, /id="mode-banner-root"/);
    assert.match(graphqlJs, /trackRecords\s*\{/);

    assert.match(moreJs, /id="mode-downloaded-only-toggle"/);
    assert.match(moreJs, /id="mode-incognito-toggle"/);
    assert.match(moreJs, /id="more-drive-backup-card"/);
    assert.match(moreJs, /id="drive-backup-all-btn"/);
    assert.match(moreJs, /Browse Drive Library/);
    assert.match(moreJs, /#more\/settings/);
    assert.match(moreJs, /#more\/stats/);
    assert.match(moreJs, /#more\/bookmarks/);
    assert.match(moreJs, /Auto-fill missing synopses/);

    assert.match(homeJs, /tachimeowmi:settings-changed/);
    assert.match(homeJs, /density-\$\{appSettings\.libraryGridColumns\}/);
    assert.match(homeJs, /showUnreadBadge/);
    assert.match(homeJs, /showDownloadBadge/);

    assert.match(mangaJs, /synopsis-fetch-btn/);
    assert.match(mangaJs, /Fetch Synopsis \(MAL \/ MU\)/);
    assert.match(mangaJs, /manga-tracking-section/);
    assert.match(mangaJs, /safeExternalUrl/);

    assert.match(readerJs, /reader-incognito-pill/);
    assert.match(readerJs, /reader-bookmark-panel-btn/);
    assert.match(readerJs, /bookmarksBridge\.add/);
    assert.match(readerJs, /isIncognitoEnabled\(\)/);

    const emojiRe = /\p{Extended_Pictographic}/u;
    for (const [name, content] of [
        ['more.js', moreJs],
        ['home.js', homeJs],
        ['manga.js', mangaJs],
        ['reader.js', readerJs],
        ['browse.js', browseJs],
    ]) {
        assert.equal(emojiRe.test(content), false, `${name} must not contain emojis`);
    }
});
