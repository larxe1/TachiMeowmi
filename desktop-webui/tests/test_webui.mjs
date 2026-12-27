import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { gql, resolveAssetUrl, syncBridge } from '../js/graphql.js';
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

test('syncBridge attaches X-Meowmi-Token header and degrades cleanly offline', async () => {
    const calls = [];
    await withMockFetch(
        async (url, init) => {
            calls.push({ url, init });
            if (url === '/sync-config.json') {
                return new Response(
                    JSON.stringify({
                        apiBase: 'http://127.0.0.1:4568',
                        token: 'deadbeef1234',
                        version: '2.0.0',
                    }),
                    { status: 200, headers: { 'Content-Type': 'application/json' } },
                );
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
            assert.equal(calls.length, 2);
            assert.equal(calls[1].url, 'http://127.0.0.1:4568/sync/status');
            assert.equal(calls[1].init.headers['X-Meowmi-Token'], 'deadbeef1234');
        },
    );

    await withMockFetch(
        async () => new Response('Not found', { status: 404 }),
        async () => {
            await syncBridge.loadConfig(true);
            const offline = await syncBridge.getStatus();
            assert.equal(offline.available, false);
            assert.equal(offline.isSignedIn, false);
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
    assert.equal(emojiRe.test(indexHtml), false, 'index.html must not contain emojis');
    assert.equal(emojiRe.test(stylesCss), false, 'styles.css must not contain emojis');
    assert.equal(emojiRe.test(appJs), false, 'app.js must not contain emojis');
    assert.equal(emojiRe.test(graphqlJs), false, 'graphql.js must not contain emojis');
    assert.equal(emojiRe.test(stateJs), false, 'state.js must not contain emojis');
    assert.match(appJs, /handleGlobalSearchShortcut/);
});
