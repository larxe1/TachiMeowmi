import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
    api,
    bookmarksBridge,
    driveBridge,
    filterCategoriesByVault,
    filterMangasByVault,
    getMangaVaultKey,
    gql,
    isCategoryHiddenByVault,
    isItemHiddenByVault,
    isMangaHiddenByVault,
    resolveAssetUrl,
    supabaseBridge,
    syncBridge,
    synopsisBridge,
    updaterBridge,
    vaultBridge,
} from '../js/graphql.js';
import { store } from '../js/state.js';
import { renderMoreView } from '../js/views/more.js';
import { renderHomeView } from '../js/views/home.js';
import { createPostReadingSyncScheduler } from '../js/views/reader.js';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const webuiRoot = path.resolve(__dirname, '..');

test('desktop rail has direct destinations and reuses the four mobile sections', () => {
    const html = fs.readFileSync(path.join(webuiRoot, 'index.html'), 'utf8');
    const rail = html.split('</aside>')[0];
    for (const key of ['bookmarks', 'stats', 'vault', 'settings']) {
        assert.ok(rail.includes('href="#more/' + key + '"'), key);
        assert.ok(rail.includes('data-nav="' + key + '"'), key);
    }
    assert.match(rail, /data-nav="vault"[^>]*>[\s\S]*?<use href="#vault-closed"/);
    assert.equal((html.split('class="nav-bottom"')[1].match(/data-nav=/g) || []).length, 4);
});

test('direct Vault screen uses only Vault status, including offline and disabled states', async (t) => {
    const status = t.mock.method(vaultBridge, 'getStatus', async () => ({}));
    const other = t.mock.method(api, 'getCategories', async () => []);
    const container = { innerHTML: '', querySelector: () => null, querySelectorAll: () => [] };
    for (const [ok, enabled, isUnlocked, expected] of [
        [false, false, false, 'Offline'], [true, false, false, 'vault-setup-btn'],
        [true, true, false, 'vault-unlock-btn'], [true, true, true, 'vault-lock-btn'],
    ]) {
        status.mock.mockImplementation(async () => ({ ok, vault: { enabled, isUnlocked } }));
        const cleanup = await renderMoreView(container, { section: 'vault' });
        try {
            await new Promise(resolve => setImmediate(resolve));
            assert.ok(container.innerHTML.includes(expected), expected);
            assert.equal(container.innerHTML.includes('id="more-sync-card"'), false);
            assert.equal(container.innerHTML.includes('id="vault-unlock-btn"'), ok && enabled && !isUnlocked);
            assert.equal(container.innerHTML.includes('id="vault-lock-btn"'), ok && enabled && isUnlocked);
            if (!ok) assert.doesNotMatch(container.innerHTML, /data-vault-action=/);
        } finally { cleanup(); }
    }
    assert.equal(other.mock.callCount(), 0);
});

test('Vault retry publishes recovered status to the sidebar', async (t) => {
    const previous = globalThis.window;
    globalThis.window = new EventTarget();
    let retry;
    const events = [];
    window.addEventListener('tachimeowmi:vault-changed', event => events.push(event.detail));
    const vault = { enabled: true, isUnlocked: true };
    const status = t.mock.method(vaultBridge, 'getStatus', async () => ({ ok: false }));
    const container = {
        innerHTML: '',
        querySelector: selector => selector === '#vault-retry'
            ? { addEventListener: (_, fn) => { retry = fn; } } : null,
    };
    let cleanup;
    try {
        cleanup = await renderMoreView(container, { section: 'vault' });
        await new Promise(resolve => setImmediate(resolve));
        assert.match(container.innerHTML, /Offline/);
        assert.equal(events.length, 0);
        status.mock.mockImplementation(async () => ({ ok: true, vault }));
        await retry();
        assert.match(container.innerHTML, /id="vault-lock-btn"/);
        assert.deepEqual(events, [vault]);
    } finally {
        cleanup?.();
        if (previous === undefined) delete globalThis.window;
        else globalThis.window = previous;
    }
});

test('late Vault status cannot replace the next view after navigation', async (t) => {
    let resolveStatus;
    const pending = new Promise(resolve => { resolveStatus = resolve; });
    t.mock.method(vaultBridge, 'getStatus', () => pending);
    const container = { innerHTML: '', querySelector: () => null };
    const cleanup = await renderMoreView(container, { section: 'vault' });
    cleanup();
    container.innerHTML = 'Next view';
    resolveStatus({ ok: true, vault: { enabled: true, isUnlocked: true } });
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(container.innerHTML, 'Next view');
});

test('empty Home retains an icon shortcut even when the Vault bridge is offline', async (t) => {
    t.mock.method(api, 'getLibrary', async () => []);
    t.mock.method(api, 'getCategories', async () => []);
    t.mock.method(vaultBridge, 'getStatus', async () => ({ ok: false }));
    const container = { innerHTML: '', querySelector: () => null };
    const cleanup = await renderHomeView(container);
    try {
        assert.match(container.innerHTML, /href="#more\/vault"/);
        assert.match(container.innerHTML, /<use href="#vault-closed"/);
        assert.doesNotMatch(container.innerHTML, /data-vault-action=/);
    } finally { cleanup(); }
});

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
    assert.ok(stylesCss.includes('#F45D58'));
    assert.ok(stylesCss.includes('#111318'));
    assert.ok(stylesCss.includes('#FAF7F2'));
    assert.ok(stylesCss.includes('#000000'));
    assert.ok(stylesCss.includes('#C01A1E'));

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

test('more.js enforces Keep-Drive-Copy policy and reader/manga expose Drive controls', () => {
    const moreJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'more.js'), 'utf8');
    const readerJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'reader.js'), 'utf8');
    const mangaJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'manga.js'), 'utf8');
    const stateJs = fs.readFileSync(path.join(webuiRoot, 'js', 'state.js'), 'utf8');

    assert.match(moreJs, /id="sync-backup-chapters-toggle"/);
    assert.equal(/id="sync-delete-drive-toggle"/.test(moreJs), false, 'Automatic Drive delete toggle must be removed');
    assert.equal(/id="set-sync-delete-drive"/.test(moreJs), false, 'Settings automatic Drive delete toggle must be removed');
    assert.equal(/Delete chapter from Google Drive when deleted locally/.test(moreJs), false);
    assert.match(moreJs, /Keep-Drive-Copy policy/);
    assert.match(moreJs, /explicit Move-to-Trash actions only/);
    assert.match(moreJs, /Back up downloaded chapters to Google Drive \(\.cbz\)/);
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
    // The reader picks the Drive copy by itself, so the chapter list carries no Drive reading button.
    assert.doesNotMatch(mangaJs, /Read from Drive/);
    assert.match(mangaJs, /Back up to Drive/);
    assert.equal(/driveBridge\.deleteChapterBackup/.test(mangaJs), false, 'Local download delete must not auto-delete Drive copy');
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
        assert.equal(defaults.libraryDefaultSort, 'lastUpdated');
        assert.equal(defaults.libraryDefaultSortChosen, false);
        assert.equal(defaults.showUnreadBadge, true);
        assert.equal(defaults.showDownloadBadge, true);
        assert.equal(defaults.contentFilterMode, 'safe');
        assert.equal(defaults.preferredLanguage, 'en');
        assert.equal(defaults.confirmMarkRead, false);

        // Legacy untouched default 'lastRead' migrates cleanly to 'lastUpdated'.
        backing.set('tachimeowmi.appSettings', JSON.stringify({ libraryDefaultSort: 'lastRead' }));
        assert.equal(store.getAppSettings().libraryDefaultSort, 'lastUpdated');
        assert.equal(store.getAppSettings().libraryDefaultSortChosen, false);

        // Explicit user choice preserves 'lastRead'.
        backing.set('tachimeowmi.appSettings', JSON.stringify({
            libraryDefaultSort: 'lastRead',
            libraryDefaultSortChosen: true,
        }));
        assert.equal(store.getAppSettings().libraryDefaultSort, 'lastRead');
        assert.equal(store.getAppSettings().libraryDefaultSortChosen, true);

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
            assert.match(ops[1].query, /^\s*query\s+SearchTracker\b/);
        },
    );
});

test('MANGA_QUERY omits orderBy/orderByType on manga.chapters and refreshManga uses fetchMangaAndChapters', () => {
    const src = fs.readFileSync(path.join(webuiRoot, 'js', 'graphql.js'), 'utf8');
    const mangaQueryMatch = src.match(/const MANGA_QUERY = `([\s\S]*?)`;/);
    assert.ok(mangaQueryMatch, 'MANGA_QUERY must exist');
    assert.doesNotMatch(mangaQueryMatch[1], /chapters\s*\(\s*orderBy/i);
    assert.match(mangaQueryMatch[1], /\bchapters\s*\{/);
    assert.match(src, /fetchMangaAndChapters\s*\(\s*input:\s*\{\s*id:\s*\$id,\s*fetchManga:\s*true,\s*fetchChapters:\s*true\s*\}/);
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

test('syncBridge.confirmRemoval and OFFLINE_SYNC_STATUS Phase 1B fields work as contracted', async () => {
    await withMockFetch(
        async () => new Response('Not found', { status: 404 }),
        async () => {
            await syncBridge.loadConfig(true);
            const offline = await syncBridge.getStatus();
            assert.equal(offline.deleteDriveBackupOnLocalDelete, false);
            assert.equal(offline.pendingRemovalReview, null);
            assert.equal(offline.oldWriterWarning, '');
        },
    );

    const calls = [];
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url.startsWith('/sync-config.json')) {
                return new Response(
                    JSON.stringify({
                        apiBase: 'http://127.0.0.1:4568',
                        token: 'phase1b-tok',
                        version: '1.0.8',
                        build: 13,
                    }),
                    { status: 200, headers: { 'Content-Type': 'application/json' } },
                );
            }
            if (url.includes('/sync/handshake')) {
                return new Response('Not found', { status: 404 });
            }
            return new Response(JSON.stringify({ ok: true, status: { available: true, pendingRemovalReview: null } }), {
                status: 200,
                headers: { 'Content-Type': 'application/json' },
            });
        },
        async () => {
            await syncBridge.loadConfig(true);
            calls.length = 0;

            await syncBridge.confirmRemoval('tok-abc', 'confirm');
            await syncBridge.confirmRemoval(12345, 'cancel');

            assert.equal(calls.length, 2);
            assert.equal(calls[0].init.method, 'POST');
            assert.equal(new URL(calls[0].url).pathname, '/sync/confirm-removal');
            assert.equal(calls[0].init.headers['X-Meowmi-Token'], 'phase1b-tok');
            assert.deepEqual(JSON.parse(calls[0].init.body), { token: 'tok-abc', action: 'confirm' });

            assert.equal(calls[1].init.method, 'POST');
            assert.equal(new URL(calls[1].url).pathname, '/sync/confirm-removal');
            assert.deepEqual(JSON.parse(calls[1].init.body), { token: '12345', action: 'cancel' });

            await assert.rejects(
                () => syncBridge.confirmRemoval('tok-abc', 'delete'),
                /confirm.*cancel/i,
            );
        },
    );
});

test('vaultBridge covers all 5 endpoints and fails closed when offline', async () => {
    await withMockFetch(
        async () => new Response('Not found', { status: 404 }),
        async () => {
            await syncBridge.loadConfig(true);
            const offline = await vaultBridge.getStatus();
            assert.deepEqual(offline, {
                ok: false,
                offline: true,
                vault: {
                    enabled: false,
                    hasPin: false,
                    isUnlocked: false,
                    acceptedLocalDbCaveat: false,
                    hiddenCategoryNames: [],
                    hiddenMangaKeys: [],
                },
            });
        },
    );

    const calls = [];
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url.startsWith('/sync-config.json')) {
                return new Response(
                    JSON.stringify({
                        apiBase: 'http://127.0.0.1:4568',
                        token: 'vault-tok',
                        version: '1.0.8',
                        build: 13,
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
                    vault: {
                        enabled: true,
                        hasPin: true,
                        isUnlocked: init.method === 'GET' ? false : url.endsWith('/unlock'),
                        acceptedLocalDbCaveat: true,
                        hiddenCategoryNames: ['Private'],
                        hiddenMangaKeys: ['99|/manga/secret'],
                    },
                }),
                { status: 200, headers: { 'Content-Type': 'application/json' } },
            );
        },
        async () => {
            await syncBridge.loadConfig(true);
            calls.length = 0;

            const status = await vaultBridge.getStatus();
            assert.equal(status.ok, true);
            assert.equal(status.vault.enabled, true);
            assert.equal(status.vault.isUnlocked, false);
            assert.deepEqual(status.vault.hiddenCategoryNames, ['Private']);
            assert.deepEqual(status.vault.hiddenMangaKeys, ['99|/manga/secret']);

            await vaultBridge.setup('4321', true);
            await vaultBridge.unlock('4321');
            await vaultBridge.lock();
            await vaultBridge.disable('4321');

            assert.equal(calls.length, 5);
            for (const c of calls) {
                assert.equal(c.init.headers['X-Meowmi-Token'], 'vault-tok');
            }
            assert.equal(calls[0].init.method, 'GET');
            assert.equal(new URL(calls[0].url).pathname, '/vault/status');

            assert.equal(calls[1].init.method, 'POST');
            assert.equal(new URL(calls[1].url).pathname, '/vault/setup');
            assert.deepEqual(JSON.parse(calls[1].init.body), { pin: '4321', acceptedLocalDbCaveat: true });

            assert.equal(calls[2].init.method, 'POST');
            assert.equal(new URL(calls[2].url).pathname, '/vault/unlock');
            assert.deepEqual(JSON.parse(calls[2].init.body), { pin: '4321' });

            assert.equal(calls[3].init.method, 'POST');
            assert.equal(new URL(calls[3].url).pathname, '/vault/lock');

            assert.equal(calls[4].init.method, 'POST');
            assert.equal(new URL(calls[4].url).pathname, '/vault/disable');
            assert.deepEqual(JSON.parse(calls[4].init.body), { pin: '4321' });
        },
    );
});

test('Vault privacy-wins filtering hides mixed public+Vault titles when locked or disabled and reveals when unlocked', () => {
    const publicCat = { id: 1, name: 'Shonen' };
    const vaultCat = { id: 2, name: 'Private' };
    const vaultCatLower = { id: 3, name: '  private  ' };

    const publicManga = {
        id: 10,
        sourceId: '100',
        url: '/manga/public',
        title: 'Public Series',
        categories: { nodes: [publicCat] },
    };
    const mixedManga = {
        id: 11,
        sourceId: '100',
        url: '/manga/mixed',
        title: 'Mixed Series',
        categories: { nodes: [publicCat, vaultCat] },
    };
    const keyedVaultManga = {
        id: 12,
        sourceId: '200',
        url: '/manga/keyed',
        title: 'Keyed Secret',
        categories: { nodes: [publicCat] },
    };

    const lockedState = {
        enabled: true,
        hasPin: true,
        isUnlocked: false,
        acceptedLocalDbCaveat: true,
        hiddenCategoryNames: ['Private'],
        hiddenMangaKeys: ['200|/manga/keyed'],
    };
    const disabledWithHiddenState = {
        enabled: false,
        hasPin: false,
        isUnlocked: false,
        acceptedLocalDbCaveat: false,
        hiddenCategoryNames: ['Private'],
        hiddenMangaKeys: ['200|/manga/keyed'],
    };
    const unlockedState = {
        enabled: true,
        hasPin: true,
        isUnlocked: true,
        acceptedLocalDbCaveat: true,
        hiddenCategoryNames: ['Private'],
        hiddenMangaKeys: ['200|/manga/keyed'],
    };

    assert.equal(getMangaVaultKey(keyedVaultManga), '200|/manga/keyed');

    // Locked state: fail-closed, mixed category stays hidden
    assert.equal(isCategoryHiddenByVault(publicCat, lockedState), false);
    assert.equal(isCategoryHiddenByVault(vaultCat, lockedState), true);
    assert.equal(isCategoryHiddenByVault(vaultCatLower, lockedState), true);
    assert.equal(isMangaHiddenByVault(publicManga, lockedState), false);
    assert.equal(isMangaHiddenByVault(mixedManga, lockedState), true);
    assert.equal(isMangaHiddenByVault(keyedVaultManga, lockedState), true);
    assert.equal(isItemHiddenByVault({ manga: mixedManga }, lockedState), true);
    assert.equal(isItemHiddenByVault({ manga: publicManga }, lockedState), false);
    assert.deepEqual(
        filterCategoriesByVault([publicCat, vaultCat, vaultCatLower], lockedState).map((c) => c.id),
        [1],
    );
    assert.deepEqual(
        filterMangasByVault([publicManga, mixedManga, keyedVaultManga], lockedState).map((m) => m.id),
        [10],
    );

    // Disabled state with hidden lists: still fail-closed because isUnlocked !== true
    assert.equal(isMangaHiddenByVault(mixedManga, disabledWithHiddenState), true);
    assert.equal(isMangaHiddenByVault(keyedVaultManga, disabledWithHiddenState), true);
    assert.deepEqual(
        filterMangasByVault([publicManga, mixedManga, keyedVaultManga], disabledWithHiddenState).map((m) => m.id),
        [10],
    );

    // Missing isUnlocked fails closed
    assert.equal(
        isMangaHiddenByVault(mixedManga, { hiddenCategoryNames: ['Private'], hiddenMangaKeys: [] }),
        true,
    );

    // Unlocked state: all visible
    assert.equal(isCategoryHiddenByVault(vaultCat, unlockedState), false);
    assert.equal(isMangaHiddenByVault(mixedManga, unlockedState), false);
    assert.equal(isMangaHiddenByVault(keyedVaultManga, unlockedState), false);
    assert.deepEqual(
        filterCategoriesByVault([publicCat, vaultCat], unlockedState).map((c) => c.id),
        [1, 2],
    );
    assert.deepEqual(
        filterMangasByVault([publicManga, mixedManga, keyedVaultManga], unlockedState).map((m) => m.id),
        [10, 11, 12],
    );
});

test('Phase 1A-1C UI contracts, XSS escaping, and zero-storage PIN rules hold', () => {
    const appJs = fs.readFileSync(path.join(webuiRoot, 'js', 'app.js'), 'utf8');
    const moreJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'more.js'), 'utf8');
    const homeJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'home.js'), 'utf8');
    const updatesJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'updates.js'), 'utf8');
    const mangaJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'manga.js'), 'utf8');
    const browseJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'browse.js'), 'utf8');
    const stylesCss = fs.readFileSync(path.join(webuiRoot, 'styles.css'), 'utf8');

    // app.js Vault unlocked pill
    assert.match(appJs, /tachimeowmi:vault-changed/);
    assert.match(appJs, /vaultBridge\.getStatus/);
    assert.match(appJs, /mode-pill is-vault/);
    assert.match(appJs, /Vault Unlocked/);
    assert.match(appJs, /Lock Vault/);

    // more.js 1A, 1B, 1C
    assert.match(moreJs, /Keep-Drive-Copy policy/);
    assert.match(moreJs, /Sync Removal Review Needed/);
    assert.match(moreJs, /Confirm Removal/);
    assert.match(moreJs, /Cancel &amp; Keep Baseline/);
    assert.match(moreJs, /syncBridge\.confirmRemoval/);
    assert.match(moreJs, /sync-old-writer-banner/);
    assert.match(moreJs, /store\.escapeHtml\(warningText\)/);
    assert.match(moreJs, /store\.escapeHtml\(reason\)/);
    assert.match(moreJs, /samples\.map\(\(t\) => `<li>\$\{store\.escapeHtml\(t\)\}<\/li>`\)/);
    assert.match(moreJs, /Set Up Windows Vault \(PIN\)/);
    assert.ok(
        moreJs.includes("I understand this Windows UI PIN lock does not encrypt Suwayomi's local database or localhost API (127.0.0.1:4567)."),
        'Exact local DB caveat disclosure text must be present in more.js',
    );
    assert.match(moreJs, /vault-setup-disclosure/);
    assert.match(moreJs, /Unlock Vault/);
    assert.match(moreJs, /Lock Vault/);
    assert.match(moreJs, /Disable Vault/);
    assert.match(moreJs, /filterMangasByVault\(statsLibrary,\s*vaultState\)/);
    assert.match(moreJs, /more-vault-card/);
    assert.match(moreJs, /settings-vault-card/);
    assert.match(moreJs, /removeEventListener\('tachimeowmi:vault-changed'/);

    // home.js, updates.js, browse.js, manga.js listeners & cleanup
    for (const [name, src] of [
        ['home.js', homeJs],
        ['updates.js', updatesJs],
        ['manga.js', mangaJs],
        ['browse.js', browseJs],
    ]) {
        assert.match(src, /addEventListener\('tachimeowmi:vault-changed'/, `${name} must listen for vault-changed`);
        assert.match(src, /removeEventListener\('tachimeowmi:vault-changed'/, `${name} must clean up vault-changed`);
        assert.equal(/localStorage|sessionStorage/i.test(src), false, `${name} must never store Vault PINs in Web Storage`);
    }
    assert.equal(/localStorage|sessionStorage/i.test(moreJs), false, 'more.js must never store Vault PINs in Web Storage');

    // Direct #manga/:id gate leaks zero title/cover/chapters when locked
    assert.match(mangaJs, /if \(isMangaHiddenByVault\(manga, vaultState\)\) \{\s*renderVaultGate\(\);\s*return;\s*\}/);
    const gateFnMatch = mangaJs.match(/function renderVaultGate\(\) \{[\s\S]*?\n    \}/);
    assert.ok(gateFnMatch, 'renderVaultGate must exist in manga.js');
    assert.equal(/manga\.title|manga\.thumbnailUrl|manga\.description|manga\.chapters/.test(gateFnMatch[0]), false, 'Vault gate must not leak manga metadata');

    // Required editorial CSS classes
    for (const cls of [
        '.sync-review-card',
        '.sync-old-writer-banner',
        '.vault-card',
        '.vault-disclosure-box',
        '.vault-gate',
        '.mode-pill.is-vault',
    ]) {
        assert.ok(stylesCss.includes(cls), `styles.css must define ${cls}`);
    }

    // Zero emojis in updated files
    const emojiRe = /\p{Extended_Pictographic}/u;
    for (const [name, src] of [
        ['app.js', appJs],
        ['updates.js', updatesJs],
        ['styles.css', stylesCss],
    ]) {
        assert.equal(emojiRe.test(src), false, `${name} must not contain emojis`);
    }
});

test('more.js offers 5-min auto-sync interval default and session sort persists cleanly', () => {
    const moreJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'more.js'), 'utf8');
    assert.match(moreJs, /const SYNC_INTERVALS = \[5, 10, 15, 30, 60, 180, 360\];/);
    assert.match(moreJs, /libraryDefaultSortChosen:\s*true/);
    assert.match(moreJs, /setSessionLibrarySort/);

    const originalSession = globalThis.sessionStorage;
    const sessionData = new Map();
    globalThis.sessionStorage = {
        getItem: (k) => (sessionData.has(k) ? sessionData.get(k) : null),
        setItem: (k, v) => sessionData.set(k, String(v)),
        removeItem: (k) => sessionData.delete(k),
    };
    try {
        store.clearSessionLibrarySort();
        assert.equal(store.getSessionLibrarySort(), null);
        assert.deepEqual(store.setSessionLibrarySort('title', 'asc'), { sortBy: 'title', sortDir: 'asc' });
        assert.deepEqual(store.getSessionLibrarySort(), { sortBy: 'title', sortDir: 'asc' });
        assert.ok(sessionData.has('tachimeowmi.sessionLibrarySort.v1'));
        store.clearSessionLibrarySort();
        assert.equal(store.getSessionLibrarySort(), null);
        assert.equal(sessionData.has('tachimeowmi.sessionLibrarySort.v1'), false);
    } finally {
        globalThis.sessionStorage = originalSession;
        store.clearSessionLibrarySort();
    }
});

test('createPostReadingSyncScheduler debounces, checks status guards, flushes, and swallows errors', async () => {
    let runCalls = 0;
    let status = { available: true, isSignedIn: true, autoSync: true, isBusy: false };
    const scheduler = createPostReadingSyncScheduler({
        getStatus: async () => status,
        runSync: async () => {
            runCalls += 1;
        },
        delayMs: 25,
    });

    // Debounces rapid calls into a single run.
    scheduler.schedule();
    scheduler.schedule();
    assert.equal(runCalls, 0);
    await new Promise((r) => setTimeout(r, 50));
    assert.equal(runCalls, 1);

    // Guards: offline, signed out, autoSync off, or busy skip sync.
    for (const blocked of [
        { available: false, isSignedIn: true, autoSync: true, isBusy: false },
        { available: true, isSignedIn: false, autoSync: true, isBusy: false },
        { available: true, isSignedIn: true, autoSync: false, isBusy: false },
        { available: true, isSignedIn: true, autoSync: true, isBusy: true },
    ]) {
        status = blocked;
        scheduler.schedule();
        const didSync = await scheduler.flush();
        assert.equal(didSync, false);
    }
    assert.equal(runCalls, 1);

    // Errors are swallowed quietly.
    const failing = createPostReadingSyncScheduler({
        getStatus: async () => {
            throw new Error('offline');
        },
        runSync: async () => {
            runCalls += 1;
        },
        delayMs: 25,
    });
    failing.schedule();
    assert.equal(await failing.flush(), false);
    assert.equal(runCalls, 1);
});

test('supabaseBridge degrades gracefully offline and hits expected bridge endpoints', async () => {
    const calls = [];
    const origFetch = globalThis.fetch;
    globalThis.fetch = async (url, init = {}) => {
        calls.push({ url: String(url), method: init.method || 'GET', body: init.body || '' });
        if (String(url).includes('sync-config.json')) {
            return {
                ok: true,
                status: 200,
                json: async () => ({ apiBase: 'http://127.0.0.1:4568', token: 'tok-sb' }),
                text: async () => JSON.stringify({ apiBase: 'http://127.0.0.1:4568', token: 'tok-sb' }),
            };
        }
        if (String(url).endsWith('/supabase/status')) {
            return {
                ok: true,
                status: 200,
                json: async () => ({ ok: true, configured: true, liveConnected: true, lastRemotePulse: null, lastPulseSentAt: '' }),
                text: async () => JSON.stringify({ ok: true, configured: true, liveConnected: true, lastRemotePulse: null, lastPulseSentAt: '' }),
            };
        }
        if (String(url).endsWith('/scores/cache-batch')) {
            return {
                ok: true,
                status: 200,
                json: async () => ({ ok: true, hits: { berserk: { averageScore: 9.2, sites: {} } } }),
                text: async () => JSON.stringify({ ok: true, hits: { berserk: { averageScore: 9.2, sites: {} } } }),
            };
        }
        if (String(url).endsWith('/supabase/pulse')) {
            return {
                ok: true,
                status: 200,
                json: async () => ({ ok: true, queued: true }),
                text: async () => JSON.stringify({ ok: true, queued: true }),
            };
        }
        throw new Error('network down');
    };
    try {
        await syncBridge.loadConfig(true);
        const st = await supabaseBridge.getStatus();
        assert.equal(st.ok, true);
        assert.equal(st.configured, true);
        assert.equal(st.liveConnected, true);

        const batch = await supabaseBridge.batchLookupScores(['Berserk', 'Berserk', '']);
        assert.equal(batch.ok, true);
        assert.equal(batch.hits.berserk.averageScore, 9.2);
        const batchCall = calls.find((c) => c.url.endsWith('/scores/cache-batch'));
        assert.deepEqual(JSON.parse(batchCall.body), { titles: ['Berserk'] });

        const pulse = await supabaseBridge.sendReadingPulse({
            manga_key: '1|/manga/10',
            manga_title: 'Berserk',
            chapter_number: 12,
            page_index: 4,
            page_count: 20,
        });
        assert.equal(pulse.ok, true);

        // Offline fallback never throws.
        globalThis.fetch = async () => { throw new Error('offline'); };
        await syncBridge.loadConfig(true);
        const offlineStatus = await supabaseBridge.getStatus();
        assert.equal(offlineStatus.ok, false);
        assert.equal(offlineStatus.liveConnected, false);
        const offlineBatch = await supabaseBridge.batchLookupScores(['Berserk']);
        assert.equal(offlineBatch.ok, false);
        assert.deepEqual(offlineBatch.hits, {});
    } finally {
        globalThis.fetch = origFetch;
    }

    const moreJs = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'more.js'), 'utf8');
    assert.match(moreJs, /Live Sync &amp; Shared Score Cache/);
    assert.match(moreJs, /Connected — instant sync active/);
    assert.match(moreJs, /Using Google Drive fallback/);
    assert.equal(/localStorage|sessionStorage/i.test(moreJs), false);
});
