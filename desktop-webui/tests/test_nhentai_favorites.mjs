import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { api, vaultBridge } from '../js/graphql.js';
import {
    NHENTAI_PACKAGE,
    NHENTAI_ROUTE,
    buildFavoritesFilterChange,
    cleanEngineError,
    describeImportResult,
    engineWebViewUrl,
    findApiKeyPreference,
    importFavorites,
    isNhentaiSignInError,
    pickNhentaiSource,
    pickVaultShelves,
} from '../js/nhentai-favorites.js';
import { renderMoreView } from '../js/views/more.js';
import { renderNhentaiFavoritesView } from '../js/views/nhentai.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const webuiRoot = path.resolve(__dirname, '..');

const ALL = { id: '7309872737163460316', name: 'NHentai', lang: 'all', pkgName: NHENTAI_PACKAGE };
const EN = { id: '3122156392225024195', name: 'NHentai', lang: 'en', pkgName: NHENTAI_PACKAGE };
const LOOKALIKES = [
    { id: '7910220811455615939', name: 'NHentai.to', lang: 'all', pkgName: 'eu.kanade.tachiyomi.extension.all.nhentaito' },
    { id: '2384499981488817067', name: 'NHentai.xxx', lang: 'all', pkgName: 'eu.kanade.tachiyomi.extension.all.nhentaixxx' },
];
// The live filter list of the extension, as the engine reports it.
const LIVE_FILTERS = [
    { __typename: 'HeaderFilter' }, { __typename: 'HeaderFilter' },
    { __typename: 'TextFilter' }, { __typename: 'TextFilter' }, { __typename: 'TextFilter' },
    { __typename: 'TextFilter' }, { __typename: 'TextFilter' }, { __typename: 'TextFilter' },
    { __typename: 'HeaderFilter' }, { __typename: 'HeaderFilter' }, { __typename: 'TextFilter' },
    { __typename: 'HeaderFilter' }, { __typename: 'TextFilter' }, { __typename: 'SeparatorFilter' },
    { __typename: 'SelectFilter' }, { __typename: 'TextFilter' }, { __typename: 'HeaderFilter' },
    { __typename: 'CheckBoxFilter', name: 'Show favorites only' },
];
const OPEN_VAULT = { enabled: true, hasPin: true, isUnlocked: true, hiddenCategoryNames: ['Private'], hiddenMangaKeys: [] };

function makeContainer() {
    return { innerHTML: '', querySelector: () => null, querySelectorAll: () => [] };
}
const settle = async () => { for (let i = 0; i < 12; i += 1) await new Promise((resolve) => setImmediate(resolve)); };

function mockEngine(t, overrides = {}) {
    const calls = { fetch: [] };
    t.mock.method(vaultBridge, 'getStatus', overrides.getStatus || (async () => ({ ok: true, vault: OPEN_VAULT })));
    t.mock.method(api, 'getSourcesWithPackage', overrides.getSourcesWithPackage || (async () => [...LOOKALIKES, EN, ALL]));
    t.mock.method(api, 'getSourceFilters', overrides.getSourceFilters || (async () => LIVE_FILTERS));
    t.mock.method(api, 'getSourcePreferences', overrides.getSourcePreferences || (async () => [
        { position: 0, type: 'ListPreference', key: 'a', title: 'Display manga title as:', hasValue: false },
        { position: 1, type: 'ListPreference', key: 'b', title: 'Default sort', hasValue: false },
        { position: 2, type: 'EditTextPreference', key: 'api_key', title: 'API key', hasValue: false },
    ]));
    t.mock.method(api, 'fetchSourceManga', async (...args) => {
        calls.fetch.push(args);
        if (overrides.fetchSourceManga) return overrides.fetchSourceManga(...args);
        return {
            hasNextPage: true,
            mangas: [
                { id: 11, title: 'First <b>fav</b>', thumbnailUrl: '/api/v1/manga/11/thumbnail', inLibrary: false },
                { id: 12, title: 'Second fav', thumbnailUrl: '/api/v1/manga/12/thumbnail', inLibrary: true },
            ],
        };
    });
    return calls;
}

test('only the real nhentai.net extension is picked, all-languages first', () => {
    assert.equal(pickNhentaiSource([...LOOKALIKES, EN, ALL]).id, ALL.id);
    assert.equal(pickNhentaiSource([...LOOKALIKES, EN]).id, EN.id);
    assert.equal(pickNhentaiSource(LOOKALIKES), null);
    assert.equal(pickNhentaiSource([]), null);
    assert.equal(pickNhentaiSource(null), null);
    // A future language edition of the same extension still counts.
    assert.equal(pickNhentaiSource([{ id: '5', lang: 'ko', pkgName: NHENTAI_PACKAGE }]).id, '5');
});

test('favorites filter is found by name, inside a group, or by a single look-alike name', () => {
    assert.deepEqual(buildFavoritesFilterChange(LIVE_FILTERS), [{ position: 17, checkBoxState: true }]);
    assert.deepEqual(
        buildFavoritesFilterChange([
            { __typename: 'TextFilter' },
            { __typename: 'GroupFilter', name: 'Account', filters: [{ __typename: 'CheckBoxFilter', name: 'Other' }, { __typename: 'CheckBoxFilter', name: 'SHOW FAVORITES ONLY' }] },
        ]),
        [{ position: 1, groupChange: { position: 1, checkBoxState: true } }],
    );
    assert.deepEqual(
        buildFavoritesFilterChange([{ __typename: 'CheckBoxFilter', name: 'My favorites' }]),
        [{ position: 0, checkBoxState: true }],
    );
    // Two candidates and no exact name: do not guess.
    assert.equal(buildFavoritesFilterChange([
        { __typename: 'CheckBoxFilter', name: 'Favorites A' }, { __typename: 'CheckBoxFilter', name: 'Favorites B' },
    ]), null);
    assert.equal(buildFavoritesFilterChange([{ __typename: 'TextFilter', name: 'Tags' }]), null);
    assert.equal(buildFavoritesFilterChange(null), null);
});

test('sign-in errors are told apart from network errors', () => {
    // What the engine really answers when nobody is signed in (seen on the PC, 2026-12-28).
    const live = 'Exception while fetching data (/fetchSourceManga) : Log in via WebView or add API key in the settings to view favorites\r\n\r\njava.io.IOException: Log in via WebView or add API key in the settings to view favorites\r\n\tat keiyoushi.a.v.a(Unknown Source)';
    for (const text of [live, 'Log in via WebView to view favorites', 'Set an API key in settings', 'HTTP error 401', 'Unauthorized']) {
        assert.equal(isNhentaiSignInError(text), true, text);
    }
    assert.equal(cleanEngineError(live), 'Log in via WebView or add API key in the settings to view favorites');
    assert.equal(cleanEngineError('HTTP error 503'), 'HTTP error 503');
    assert.equal(cleanEngineError('', 'Fallback text'), 'Fallback text');
    assert.equal(cleanEngineError(undefined), 'Something went wrong.');
    for (const text of ['HTTP error 503', 'timeout', '', null, undefined]) {
        assert.equal(isNhentaiSignInError(text), false, String(text));
    }
});

test('helpers find the API key setting, Vault shelves and the engine browser address', () => {
    const prefs = [
        { position: 0, type: 'ListPreference', key: 'api_key', title: 'API key' },
        { position: 2, type: 'EditTextPreference', key: 'api_key', title: 'API key', hasValue: true },
    ];
    assert.equal(findApiKeyPreference(prefs).position, 2);
    assert.equal(findApiKeyPreference([{ position: 4, type: 'EditTextPreference', key: 'k', title: 'Api Key' }]).position, 4);
    assert.equal(findApiKeyPreference([{ position: 0, type: 'EditTextPreference', key: 'x', title: 'Mirror' }]), null);

    const categories = [
        { id: 0, name: 'Default' }, { id: 3, name: ' private ' }, { id: 4, name: 'Reading' }, { id: 5, name: 'Secret' },
    ];
    assert.deepEqual(pickVaultShelves(categories, { hiddenCategoryNames: ['Private', 'SECRET'] }).map((c) => c.id), [3, 5]);
    assert.deepEqual(pickVaultShelves(categories, { hiddenCategoryNames: [] }), []);
    assert.deepEqual(pickVaultShelves(categories, null), []);

    assert.equal(engineWebViewUrl('https://nhentai.net/login/'), '/api/v1/webview#https%3A%2F%2Fnhentai.net%2Flogin%2F');
});

test('import sets the Vault shelf before adding to the library and leaves library titles alone', async () => {
    const order = [];
    const fake = {
        async setMangaCategories(id, ids) {
            order.push(`shelf:${id}:${ids.join(',')}`);
            if (id === 3) throw new Error('boom');
        },
        async updateManga(id, patch) { order.push(`library:${id}:${patch.inLibrary}`); },
    };
    const result = await importFavorites([
        { id: 1, inLibrary: false }, { id: 2, inLibrary: true }, { id: 3, inLibrary: false }, null,
    ], 7, { api: fake });

    assert.deepEqual(order, ['shelf:1:7', 'library:1:true', 'shelf:3:7']);
    assert.deepEqual(result, { added: ['1'], alreadyInLibrary: 1, failed: 1 });
    assert.equal(describeImportResult(result, 'Private'), 'Added 1 to Private. 1 already in your library. 1 could not be added.');
    assert.equal(describeImportResult({ added: [], alreadyInLibrary: 0, failed: 0 }, 'Private'), 'Nothing was added.');
    await assert.rejects(() => importFavorites([{ id: 1 }], 0, { api: fake }), /Vault shelf/);
});

test('api sends the favorites filter with a search and never returns a saved key', async (t) => {
    const bodies = [];
    t.mock.method(globalThis, 'fetch', async (_url, init) => {
        const body = JSON.parse(init.body);
        bodies.push(body);
        let data = {};
        if (body.query.includes('fetchSourceManga')) data = { fetchSourceManga: { hasNextPage: false, mangas: [{ id: 1 }] } };
        else if (body.query.includes('SourcePreferences')) {
            data = { source: { preferences: [
                { __typename: 'ListPreference' },
                { __typename: 'EditTextPreference', key: 'api_key', title: 'API key', currentValue: 'SECRET-KEY' },
            ] } };
        } else if (body.query.includes('SourcesWithPackage')) {
            data = { sources: { nodes: [{ id: '7', name: 'NHentai', lang: 'all', extension: { pkgName: NHENTAI_PACKAGE } }] } };
        }
        return { ok: true, json: async () => ({ data }) };
    });

    const change = [{ position: 17, checkBoxState: true }];
    const page = await api.fetchSourceManga('7309872737163460316', 'SEARCH', 2, '', change);
    assert.equal(page.mangas.length, 1);
    assert.deepEqual(bodies[0].variables, { source: '7309872737163460316', page: 2, query: '', filters: change });
    assert.match(bodies[0].query, /type: SEARCH/);
    await assert.rejects(() => api.fetchSourceManga('1', 'POPULAR', 1, null, change), /SEARCH/);

    // Plain browsing is unchanged: no filters variable is sent.
    await api.fetchSourceManga('1', 'POPULAR', 1);
    assert.deepEqual(bodies[1].variables, { source: '1', page: 1 });

    const prefs = await api.getSourcePreferences('7');
    assert.deepEqual(prefs[1], { position: 1, type: 'EditTextPreference', key: 'api_key', title: 'API key', hasValue: true });
    assert.equal(JSON.stringify(prefs).includes('SECRET-KEY'), false);

    assert.deepEqual(await api.getSourcesWithPackage(), [{ id: '7', name: 'NHentai', lang: 'all', pkgName: NHENTAI_PACKAGE }]);

    await api.setSourceTextPreference('7', 2, 'new-key');
    assert.deepEqual(bodies.at(-1).variables, { input: { source: '7', change: { position: 2, editTextState: 'new-key' } } });
});

test('screen shows the favorites grid for an unlocked Vault and escapes titles', async (t) => {
    const calls = mockEngine(t);
    const container = makeContainer();
    const cleanup = await renderNhentaiFavoritesView(container);
    try {
        await settle();
        assert.deepEqual(calls.fetch[0], [ALL.id, 'SEARCH', 1, '', [{ position: 17, checkBoxState: true }]]);
        assert.ok(container.innerHTML.includes('data-nh-id="11"'));
        assert.ok(container.innerHTML.includes('First &lt;b&gt;fav&lt;/b&gt;'));
        assert.equal(container.innerHTML.includes('<b>fav</b>'), false);
        // The title already in the library cannot be picked again.
        assert.match(container.innerHTML, /data-nh-id="12" aria-pressed="false" disabled/);
        assert.ok(container.innerHTML.includes('id="nh-load-more"'));
        assert.ok(container.innerHTML.includes('id="nh-add"'));
    } finally { cleanup(); }
});

test('screen shows nothing from nhentai while the Vault is locked, off or offline', async (t) => {
    for (const status of [
        { ok: true, vault: { ...OPEN_VAULT, isUnlocked: false } },
        { ok: true, vault: { ...OPEN_VAULT, enabled: false } },
        { ok: false },
        null,
    ]) {
        const calls = mockEngine(t, { getStatus: async () => status });
        const container = makeContainer();
        const cleanup = await renderNhentaiFavoritesView(container);
        try {
            await settle();
            assert.ok(container.innerHTML.includes('Vault is locked'));
            assert.equal(calls.fetch.length, 0);
            assert.equal(api.getSourcesWithPackage.mock.callCount(), 0);
            assert.equal(container.innerHTML.includes('data-nh-id'), false);
        } finally { cleanup(); t.mock.restoreAll(); }
    }
});

test('screen explains a missing extension, a missing filter, sign-in and plain errors', async (t) => {
    for (const [overrides, expected, unexpected] of [
        [{ getSourcesWithPackage: async () => LOOKALIKES }, 'NHentai extension not installed', 'nh-key-form'],
        [{ getSourceFilters: async () => [{ __typename: 'TextFilter', name: 'Tags' }] }, 'Favorites are not available', 'nh-key-form'],
        [{ fetchSourceManga: async () => { throw new Error('Log in via WebView to view favorites'); } }, 'id="nh-key-form"', 'data-nh-id'],
        [{ fetchSourceManga: async () => { throw new Error('HTTP error 503'); } }, 'Could not load favorites', 'nh-key-form'],
        [{ fetchSourceManga: async () => { throw new Error('Exception while fetching data (/fetchSourceManga) : HTTP error 503\n\njava.io.IOException: HTTP error 503\n\tat a.b.c(Unknown Source)'); } }, '<p class="empty-state-body">HTTP error 503</p>', 'java.io'],
        [{ fetchSourceManga: async () => ({ hasNextPage: false, mangas: [] }) }, 'No favorites yet', 'nh-add'],
        [{ getSourcesWithPackage: async () => { throw new Error('engine down'); } }, 'engine down', 'data-nh-id'],
    ]) {
        mockEngine(t, overrides);
        const container = makeContainer();
        const cleanup = await renderNhentaiFavoritesView(container);
        try {
            await settle();
            assert.ok(container.innerHTML.includes(expected), expected);
            assert.equal(container.innerHTML.includes(unexpected), false, `${expected} -> ${unexpected}`);
        } finally { cleanup(); t.mock.restoreAll(); }
    }
});

test('sign-in screen offers the site link and the engine browser, with no key box if the extension has none', async (t) => {
    mockEngine(t, {
        getSourcePreferences: async () => [],
        fetchSourceManga: async () => { throw new Error('Unauthorized'); },
    });
    const container = makeContainer();
    const cleanup = await renderNhentaiFavoritesView(container);
    try {
        await settle();
        assert.ok(container.innerHTML.includes('id="nh-webview-btn"'));
        assert.equal(container.innerHTML.includes('nh-key-form'), false);
    } finally { cleanup(); }
});

test('locking the Vault clears the favorites from the screen at once', async (t) => {
    const listeners = {};
    const realWindow = globalThis.window;
    globalThis.window = {
        addEventListener: (name, fn) => { listeners[name] = fn; },
        removeEventListener: (name) => { delete listeners[name]; },
    };
    t.after(() => { globalThis.window = realWindow; });
    mockEngine(t);
    const container = makeContainer();
    const cleanup = await renderNhentaiFavoritesView(container);
    try {
        await settle();
        assert.ok(container.innerHTML.includes('data-nh-id="11"'));
        listeners['tachimeowmi:vault-changed']({ detail: { ...OPEN_VAULT, isUnlocked: false } });
        assert.ok(container.innerHTML.includes('Vault is locked'));
        assert.equal(container.innerHTML.includes('data-nh-id'), false);
    } finally { cleanup(); }
    assert.equal(listeners['tachimeowmi:vault-changed'], undefined);
});

test('Vault page links to NHentai Favorites only while unlocked, and the route is wired', async (t) => {
    const status = t.mock.method(vaultBridge, 'getStatus', async () => ({}));
    const container = makeContainer();
    for (const [ok, enabled, isUnlocked] of [[false, false, false], [true, false, false], [true, true, false], [true, true, true]]) {
        status.mock.mockImplementation(async () => ({ ok, vault: { enabled, isUnlocked } }));
        const cleanup = await renderMoreView(container, { section: 'vault' });
        try {
            await settle();
            assert.equal(container.innerHTML.includes(`href="${NHENTAI_ROUTE}"`), ok && enabled && isUnlocked);
        } finally { cleanup(); }
    }

    const app = fs.readFileSync(path.join(webuiRoot, 'js', 'app.js'), 'utf8');
    assert.match(app, /segments\[1\] === 'vault' && segments\[2\] === 'nhentai'/);
    assert.match(app, /case 'nhentai':\s+cleanup = await renderNhentaiFavoritesView\(/);
    // Highlights the Vault entry in the side rail.
    assert.match(app, /name: 'nhentai', nav: 'more', params: \{ section: 'vault' \}/);
    assert.equal(NHENTAI_ROUTE, '#more/vault/nhentai');
});
