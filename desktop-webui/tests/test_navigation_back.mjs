import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { api, vaultBridge } from '../js/graphql.js';
import { createNavigationHistory, routeLabelForHash, store } from '../js/state.js';
import { renderMangaView } from '../js/views/manga.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const webuiRoot = path.resolve(__dirname, '..');

test('createNavigationHistory tracks push, dedup, back, scrollY, maxEntries cap, and reset', () => {
    const history = createNavigationHistory(3);
    assert.equal(history.canGoBack(), false);
    assert.equal(history.current(), null);
    assert.equal(history.peekBack(), null);
    assert.equal(history.back(), null);

    history.push('', 0);
    assert.deepEqual(history.current(), { hash: '#home', scrollY: 0 });
    assert.equal(history.canGoBack(), false);

    // Duplicate consecutive hash is ignored and does not alter prior scroll.
    history.push('#home', 120);
    assert.equal(history.canGoBack(), false);

    history.push('#browse?q=solo', 480);
    assert.equal(history.canGoBack(), true);
    assert.deepEqual(history.peekBack(), { hash: '#home', scrollY: 480 });
    assert.deepEqual(history.current(), { hash: '#browse?q=solo', scrollY: 0 });

    history.push('#manga/42', 310);
    assert.deepEqual(history.peekBack(), { hash: '#browse?q=solo', scrollY: 310 });

    // Exceeding maxEntries (3) drops oldest entry (#home).
    history.push('#updates', 90);
    assert.deepEqual(history.back(), { hash: '#manga/42', scrollY: 90 });
    assert.deepEqual(history.back(), { hash: '#browse?q=solo', scrollY: 310 });
    assert.equal(history.back(), null);
    assert.equal(history.canGoBack(), false);

    history.reset();
    assert.equal(history.current(), null);
    assert.equal(history.canGoBack(), false);
});

test('routeLabelForHash returns human-readable labels for all routes', () => {
    const cases = [
        ['', 'Home'],
        ['#home', 'Home'],
        ['#home?tag=isekai', 'Home'],
        ['#browse', 'Browse'],
        ['#browse/extensions', 'Browse'],
        ['#browse?q=Re%3AZero', 'Browse'],
        ['#updates', 'Updates'],
        ['#manga/42', 'Series'],
        ['#reader/42/101', 'Reader'],
        ['#drive/read/folder1/file1', 'Reader'],
        ['#drive', 'Drive'],
        ['#drive/folder1', 'Drive'],
        ['#more/bookmarks', 'Bookmarks'],
        ['#more/stats', 'Stats'],
        ['#more/vault', 'Vault'],
        ['#more/vault/nhentai', 'NHentai'],
        ['#more/settings', 'Settings'],
        ['#more/mangadex', 'MangaDex Follows'],
        ['#browse/mangadex', 'MangaDex Follows'],
        ['#more', 'More'],
    ];
    for (const [hash, expected] of cases) {
        assert.equal(routeLabelForHash(hash), expected, hash);
    }
});

test('store navigation helpers fall back gracefully when unbound and delegate when bound', () => {
    const visited = [];
    const navMock = store.navigate;
    store.navigate = (hash) => visited.push(hash);
    try {
        store.bindNavigationHistory(null);
        assert.equal(store.canGoBack(), false);
        assert.equal(store.previousRouteLabel(), '');
        assert.equal(store.goBack('#home'), null);
        assert.deepEqual(visited, ['#home']);

        const history = createNavigationHistory(10);
        history.push('#updates', 0);
        history.push('#manga/7', 250);
        store.bindNavigationHistory(history);
        assert.equal(store.canGoBack(), true);
        assert.equal(store.previousRouteLabel(), 'Updates');
        assert.deepEqual(store.goBack('#home'), { hash: '#updates', scrollY: 250 });
        assert.deepEqual(visited, ['#home', '#updates']);
        assert.equal(store.canGoBack(), false);
    } finally {
        store.bindNavigationHistory(null);
        store.navigate = navMock;
    }
});

test('manga view does not render redundant #manga-back-btn', async (t) => {
    const elements = new Map();
    const prevWindow = globalThis.window;
    Object.defineProperty(globalThis, 'window', {
        configurable: true,
        value: new EventTarget(),
    });
    t.after(() => {
        if (prevWindow !== undefined) {
            Object.defineProperty(globalThis, 'window', { configurable: true, value: prevWindow });
        } else {
            delete globalThis.window;
        }
    });

    t.mock.method(api, 'getManga', async () => ({
        id: 7,
        title: 'Re:Zero',
        description: 'Return by death.',
        initialized: true,
        inLibrary: true,
        sourceId: '1',
        url: '/m/7',
        meta: [],
        chapters: { nodes: [] },
    }));
    t.mock.method(api, 'getCategories', async () => []);
    t.mock.method(api, 'getTrackers', async () => []);
    t.mock.method(vaultBridge, 'getStatus', async () => ({
        ok: true,
        vault: {
            enabled: false,
            hasPin: false,
            isUnlocked: false,
            hiddenCategoryNames: [],
            hiddenMangaKeys: [],
        },
    }));

    function makeNode(selector) {
        const node = Object.assign(new EventTarget(), {
            dataset: {},
            value: '',
            hidden: false,
            disabled: false,
            setAttribute() {},
            getAttribute() { return ''; },
            querySelector: (s) => elements.get(s) ?? null,
            querySelectorAll: () => [],
        });
        elements.set(selector, node);
        let html = '';
        Object.defineProperty(node, 'innerHTML', {
            get: () => html,
            set: (val) => {
                html = val;
                for (const [, id] of html.matchAll(/\bid="([a-z][\w-]*)"/g)) {
                    makeNode('#' + id);
                }
            },
        });
        return node;
    }

    const root = makeNode('root');
    const cleanup = await renderMangaView(root, { id: '7' });
    t.after(cleanup);

    assert.doesNotMatch(root.innerHTML, /id="manga-back-btn"/);
    assert.doesNotMatch(root.innerHTML, /class="manga-back-bar"/);
    assert.equal(elements.get('#manga-back-btn'), undefined);
});

test('index.html, app.js, and styles.css wire back buttons and shortcuts cleanly', () => {
    const html = fs.readFileSync(path.join(webuiRoot, 'index.html'), 'utf8');
    const appJs = fs.readFileSync(path.join(webuiRoot, 'js', 'app.js'), 'utf8');
    const css = fs.readFileSync(path.join(webuiRoot, 'styles.css'), 'utf8');

    assert.match(html, /id="nav-back-btn"/);
    assert.match(html, /id="nav-bottom-back-btn"/);
    assert.match(appJs, /createNavigationHistory\(80\)/);
    assert.match(appJs, /isVaultOnlyHash/);
    assert.match(appJs, /requestAnimationFrame/);
    assert.match(appJs, /ArrowLeft/);
    assert.match(appJs, /event\.button !== 3/);
    assert.match(css, /\.nav-back-btn\s*\{/);
    assert.match(css, /\.nav-bottom-back-btn\s*\{/);
    assert.doesNotMatch(css, /\.manga-back-btn\s*\{/);
    assert.doesNotMatch(css, /\.manga-back-bar\s*\{/);
});

test('createNavigationHistory.prune removes matching entries and collapses adjacent duplicates', () => {
    const isVaultOnly = (hash) => hash === '#more/vault/nhentai' || hash.startsWith('#more/vault/nhentai/');

    // Case 1: [#home, vault, #home] -> [#home]
    const h1 = createNavigationHistory(10);
    h1.push('#home', 0);
    h1.push('#more/vault/nhentai', 400);
    h1.push('#home', 120);
    h1.prune(isVaultOnly);
    assert.equal(h1.canGoBack(), false);
    assert.equal(h1.peekBack(), null);
    assert.equal(h1.current().hash, '#home');

    // Case 2: [#home, vault, #manga/42] -> [#home, #manga/42]
    const h2 = createNavigationHistory(10);
    h2.push('#home', 0);
    h2.push('#more/vault/nhentai', 320);
    h2.push('#manga/42', 80);
    h2.prune(isVaultOnly);
    assert.equal(h2.canGoBack(), true);
    assert.deepEqual(h2.peekBack(), { hash: '#home', scrollY: 320 });
    assert.deepEqual(h2.current(), { hash: '#manga/42', scrollY: 0 });

    // Case 3: [vault, #manga/42] -> [#manga/42]
    const h3 = createNavigationHistory(10);
    h3.push('#more/vault/nhentai', 0);
    h3.push('#manga/42', 50);
    h3.prune(isVaultOnly);
    assert.equal(h3.canGoBack(), false);
    assert.equal(h3.peekBack(), null);
    assert.equal(h3.current().hash, '#manga/42');
});

test('app.js prunes locked Vault history and prevents native back fallthrough on shortcuts', () => {
    const appJs = fs.readFileSync(path.join(webuiRoot, 'js', 'app.js'), 'utf8');
    assert.match(appJs, /pruneLockedVaultHistory/);
    assert.match(appJs, /peekSafeBack/);
    assert.match(appJs, /canSafelyGoBack/);
    assert.match(appJs, /navHistory\.prune\(isVaultOnlyHash\)/);
    assert.match(appJs, /document\.addEventListener\('mousedown', handleMouseBackPrevent\)/);
    assert.match(appJs, /document\.addEventListener\('auxclick', handleMouseBackPrevent\)/);
    assert.match(appJs, /document\.addEventListener\('mouseup', handleMouseBackButton\)/);
    assert.match(
        appJs,
        /function handleGlobalBackShortcut[\s\S]*?event\.preventDefault\(\);\s*if \(canSafelyGoBack\(\)\)/,
    );
    assert.match(
        appJs,
        /function handleMouseBackButton[\s\S]*?event\.preventDefault\(\);\s*if \(canSafelyGoBack\(\)\)/,
    );
});
