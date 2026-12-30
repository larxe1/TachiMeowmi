import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { api, mangaDexBridge, syncBridge, vaultBridge } from '../js/graphql.js';
import { MANGADEX_BROWSER_EXPORT_SCRIPT, MANGADEX_PACKAGE, MANGADEX_ROUTE } from '../js/mangadex-follows.js';
import { store } from '../js/state.js';
import { renderBrowseView } from '../js/views/browse.js';
import { renderMangaDexFollowsView } from '../js/views/mangadex.js';
import { renderMoreView } from '../js/views/more.js';

// The MangaDex Follows page is exercised on a fake stage with a stand-in launcher and engine, never
// a running server and never MangaDex. Every ID, name, password and key here is made up.

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const webuiRoot = path.resolve(__dirname, '..');

const ID_A = '11111111-1111-4111-8111-111111111111';
const ID_B = '22222222-2222-4222-8222-222222222222';
const ID_C = '33333333-3333-4333-8333-333333333333';
const ID_D = '44444444-4444-4444-8444-444444444444';
const ID_E = '55555555-5555-4555-8555-555555555555';

const SOURCE_EN = { id: '900', name: 'MangaDex', lang: 'en', pkgName: MANGADEX_PACKAGE };
const SOURCE_FR = { id: '901', name: 'MangaDex', lang: 'fr', pkgName: MANGADEX_PACKAGE };
const OTHER = { id: '77', name: 'Other', lang: 'en', pkgName: 'eu.kanade.tachiyomi.extension.en.other' };

const LOCKED_VAULT = { enabled: true, hasPin: true, isUnlocked: false, hiddenCategoryNames: ['Private'], hiddenMangaKeys: [] };
const OPEN_VAULT = { ...LOCKED_VAULT, isUnlocked: true };

const title = (id, name, extra = {}) => ({
    id, title: name, coverFileName: 'cover.jpg', contentRating: 'safe', languages: ['en'], ...extra,
});

// What the stand-in account holds: A and B followed, C followed and already saved, D followed and
// saved inside the Vault, E only has a reading status.
const ACCOUNT = {
    ok: true,
    follows: [title(ID_A, 'Alpha <b>bold</b>'), title(ID_B, 'Beta'), title(ID_C, 'Gamma'), title(ID_D, 'Delta')],
    statuses: { [ID_A]: 'reading', [ID_B]: 'completed', [ID_E]: 'reading' },
    details: [title(ID_E, 'Epsilon', { contentRating: 'erotica', languages: ['ja'] })],
};
const LIBRARY = [
    { id: 31, sourceId: '901', url: `/manga/${ID_C}`, categories: { nodes: [{ id: 3, name: 'Reading' }] } },
    { id: 32, sourceId: '900', url: `/manga/${ID_D}`, categories: { nodes: [{ id: 7, name: 'Private' }] } },
    { id: 33, sourceId: '77', url: `/manga/${ID_A}`, categories: { nodes: [] } },
];
const CATEGORIES = [{ id: 0, name: 'Default' }, { id: 3, name: 'Reading' }, { id: 7, name: 'Private' }];

/**
 * A stand-in page. It keeps the HTML as text and hands out simple elements for the IDs and cards
 * found in it, so a test can click a card, type in the search box or submit the form.
 */
function makeStage() {
    let html = '';
    let elements = new Map();
    let gridHtml = null;
    let chipsHtml = null;

    const scanText = () => {
        let text = html;
        if (chipsHtml !== null) text = text.replace(/(<div id="md-chips"[^>]*>)[\s\S]*?(<\/div>)/, `$1${chipsHtml}$2`);
        if (gridHtml !== null) {
            const at = text.indexOf('<div id="md-grid">');
            if (at >= 0) text = `${text.slice(0, at)}<div id="md-grid">${gridHtml}</div>`;
        }
        return text;
    };

    const makeElement = (key, dataset = {}) => {
        const listeners = {};
        const attributes = {};
        const element = {
            key,
            dataset,
            value: '',
            checked: false,
            disabled: false,
            textContent: '',
            addEventListener: (name, fn) => { listeners[name] = fn; },
            setAttribute: (name, value) => { attributes[name] = String(value); },
            getAttribute: (name) => attributes[name],
            fire: (name, event = {}) => listeners[name]?.({ preventDefault() {}, target: element, ...event }),
        };
        if (key === '#md-grid' || key === '#md-chips') {
            Object.defineProperty(element, 'innerHTML', {
                get: () => (key === '#md-grid' ? gridHtml : chipsHtml) ?? '',
                set: (value) => {
                    if (key === '#md-grid') gridHtml = String(value);
                    else chipsHtml = String(value);
                    // Cards and chips are redrawn: forget the old ones.
                    for (const k of [...elements.keys()]) if (k.startsWith('[')) elements.delete(k);
                },
            });
        }
        return element;
    };

    const byKey = (key, dataset) => {
        if (!elements.has(key)) elements.set(key, makeElement(key, dataset));
        return elements.get(key);
    };

    const stage = {
        get innerHTML() { return scanText(); },
        set innerHTML(value) {
            html = String(value);
            elements = new Map();
            gridHtml = null;
            chipsHtml = null;
        },
        querySelector(selector) {
            if (!selector.startsWith('#')) return null;
            return scanText().includes(`id="${selector.slice(1)}"`) ? byKey(selector) : null;
        },
        querySelectorAll(selector) {
            const attr = { '[data-md-id]': 'data-md-id', '[data-md-view]': 'data-md-view', '[data-md-status]': 'data-md-status' }[selector];
            if (!attr) return [];
            const prop = attr.replace('data-md-', 'md').replace(/^md(.)/, (_m, c) => `md${c.toUpperCase()}`);
            const found = [];
            for (const match of scanText().matchAll(new RegExp(`${attr}="([^"]*)"`, 'g'))) {
                found.push(byKey(`[${attr}="${match[1]}"]`, { [prop]: match[1] }));
            }
            return found;
        },
        card: (id) => stage.querySelectorAll('[data-md-id]').find((el) => el.dataset.mdId === id),
        cardIds: () => stage.querySelectorAll('[data-md-id]').map((el) => el.dataset.mdId),
        ticked: () => [...scanText().matchAll(/data-md-id="([^"]*)" aria-pressed="true"/g)].map((m) => m[1]),
    };
    return stage;
}

const settle = async () => { for (let i = 0; i < 20; i += 1) await new Promise((resolve) => setImmediate(resolve)); };

function mockAll(t, overrides = {}) {
    const calls = { signIn: [], search: [], shelf: [], save: [], signOut: 0, library: 0, toasts: [], modals: [] };
    const use = (object, name, fallback) => t.mock.method(object, name, overrides[name] || fallback);
    use(api, 'getSourcesWithPackage', async () => [OTHER, SOURCE_FR, SOURCE_EN]);
    use(api, 'getLibrary', async () => LIBRARY);
    use(api, 'getCategories', async () => CATEGORIES);
    use(api, 'fetchSourceManga', async (sourceId, type, page, query) => {
        calls.search.push([sourceId, type, page, query]);
        const id = String(query).replace(/^id:/, '');
        return { mangas: [{ id: 500 + calls.search.length, url: `/manga/${id}`, sourceId, inLibrary: false }] };
    });
    use(api, 'setMangaCategories', async (id, ids) => { calls.shelf.push([id, ids]); });
    use(api, 'updateManga', async (id, patch) => { calls.save.push([id, patch]); });
    use(vaultBridge, 'getStatus', async () => ({ ok: true, vault: LOCKED_VAULT }));
    use(mangaDexBridge, 'getStatus', async () => ({ ok: true, signedIn: true, clientSaved: true }));
    use(mangaDexBridge, 'getLibrary', async () => { calls.library += 1; return ACCOUNT; });
    use(mangaDexBridge, 'signIn', async (details) => { calls.signIn.push({ ...details }); return { ok: true, signedIn: true }; });
    use(mangaDexBridge, 'signOut', async () => { calls.signOut += 1; return { ok: true }; });
    t.mock.method(store, 'showToast', (message, tone) => { calls.toasts.push([message, tone]); });
    t.mock.method(store, 'closeModal', () => {});
    t.mock.method(store, 'openModal', (html, onBind) => {
        const listeners = {};
        const modal = {
            html,
            pick: null,
            querySelector(selector) {
                if (selector === 'input[name="md-shelf"]:checked') return modal.pick === null ? null : { value: String(modal.pick) };
                return { addEventListener: (name, fn) => { listeners[`${selector}:${name}`] = fn; } };
            },
            submit: () => listeners['#md-shelf-form:submit']?.({ preventDefault() {} }),
        };
        calls.modals.push(modal);
        onBind?.(modal);
    });
    return calls;
}

test('the list opens with nothing ticked, saved titles hidden, and Vault titles left out', async (t) => {
    mockAll(t);
    const stage = makeStage();
    const cleanup = await renderMangaDexFollowsView(stage);
    try {
        await settle();
        // Gamma is already saved, Delta sits in the locked Vault: neither is shown.
        assert.deepEqual(stage.cardIds(), [ID_A, ID_B, ID_E]);
        assert.deepEqual(stage.ticked(), []);
        assert.ok(stage.innerHTML.includes('Alpha &lt;b&gt;bold&lt;/b&gt;'));
        assert.equal(stage.innerHTML.includes('<b>bold</b>'), false);
        assert.equal(stage.innerHTML.includes('Delta'), false);
        assert.equal(stage.querySelector('#md-add').disabled, true);
        assert.equal(stage.querySelector('#md-add').textContent, 'Add to Library');
        // The status-only title got its name and cover, and is flagged.
        assert.ok(stage.innerHTML.includes('Epsilon'));
        assert.ok(stage.innerHTML.includes('18+ / No English'));
        assert.ok(stage.innerHTML.includes(`https://uploads.mangadex.org/covers/${ID_A}/cover.jpg.256.jpg`));
        assert.ok(stage.innerHTML.includes('referrerpolicy="no-referrer"'));

        // Showing saved titles brings Gamma back, greyed and unpickable. Delta stays out: the Vault is locked.
        const hide = stage.querySelector('#md-hide-saved');
        hide.checked = false;
        hide.fire('change');
        assert.deepEqual(stage.cardIds(), [ID_A, ID_B, ID_C, ID_E]);
        assert.match(stage.innerHTML, new RegExp(`data-md-id="${ID_C}" aria-pressed="false" disabled`));
        assert.equal(stage.innerHTML.includes('Delta'), false);
        stage.card(ID_C).fire('click');
        assert.equal(stage.querySelector('#md-add').disabled, true);
    } finally { cleanup(); }
});

test('with the Vault unlocked, its title shows as already saved and Vault shelves are offered', async (t) => {
    const calls = mockAll(t);
    vaultBridge.getStatus.mock.mockImplementation(async () => ({ ok: true, vault: OPEN_VAULT }));
    const stage = makeStage();
    const cleanup = await renderMangaDexFollowsView(stage);
    try {
        await settle();
        const hide = stage.querySelector('#md-hide-saved');
        hide.checked = false;
        hide.fire('change');
        assert.deepEqual(stage.cardIds(), [ID_A, ID_B, ID_C, ID_D, ID_E]);
        assert.match(stage.innerHTML, new RegExp(`data-md-id="${ID_D}" aria-pressed="false" disabled`));

        stage.card(ID_A).fire('click');
        stage.querySelector('#md-add').fire('click');
        await settle();
        assert.equal(calls.modals.length, 1);
        assert.ok(calls.modals[0].html.includes('Private (Vault)'));
    } finally { cleanup(); }
});

test('only ticked titles that are still on screen are added, shelf first', async (t) => {
    const calls = mockAll(t);
    const stage = makeStage();
    const cleanup = await renderMangaDexFollowsView(stage);
    try {
        await settle();
        stage.card(ID_A).fire('click');
        stage.card(ID_B).fire('click');
        stage.card(ID_E).fire('click');
        assert.equal(stage.querySelector('#md-add').textContent, 'Add 3 to Library');
        assert.equal(stage.querySelector('#md-add').disabled, false);

        // Narrowing to "Reading" hides Beta (completed): its tick is dropped, not carried along.
        stage.querySelectorAll('[data-md-status]').find((el) => el.dataset.mdStatus === 'reading').fire('click');
        assert.deepEqual(stage.cardIds(), [ID_A, ID_E]);
        assert.deepEqual(stage.ticked(), [ID_A, ID_E]);
        assert.equal(stage.querySelector('#md-add').textContent, 'Add 2 to Library');

        // Searching hides Epsilon too.
        const search = stage.querySelector('#md-search');
        search.value = 'alph';
        search.fire('input');
        assert.deepEqual(stage.cardIds(), [ID_A]);
        assert.equal(stage.querySelector('#md-add').textContent, 'Add 1 to Library');

        // Clearing the search does not bring the dropped ticks back.
        search.value = '';
        search.fire('input');
        stage.querySelectorAll('[data-md-view]').find((el) => el.dataset.mdView === 'all').fire('click');
        assert.deepEqual(stage.cardIds(), [ID_A, ID_B, ID_E]);
        assert.deepEqual(stage.ticked(), [ID_A]);

        stage.querySelector('#md-add').fire('click');
        await settle();
        const modal = calls.modals[0];
        // The Vault is locked: its shelf is neither offered nor named. Default (0) is never offered.
        assert.equal(modal.html.includes('Default'), false);
        assert.ok(modal.html.includes('Reading'));
        assert.ok(modal.html.includes('+ Create new category'));
        assert.equal(modal.html.includes('Private'), false);
        modal.pick = 3;
        modal.submit();
        await settle();

        assert.deepEqual(calls.search, [['900', 'SEARCH', 1, `id:${ID_A}`]]);
        assert.deepEqual(calls.shelf, [[501, [3]]]);
        assert.deepEqual(calls.save, [[501, { inLibrary: true }]]);
        assert.deepEqual(calls.toasts.at(-1), ['Added 1 to Reading.', 'success']);
    } finally { cleanup(); }
});

test('Select All Shown takes exactly what is on screen', async (t) => {
    mockAll(t);
    const stage = makeStage();
    const cleanup = await renderMangaDexFollowsView(stage);
    try {
        await settle();
        stage.querySelectorAll('[data-md-status]').find((el) => el.dataset.mdStatus === 'completed').fire('click');
        stage.querySelector('#md-select-all').fire('click');
        assert.equal(stage.querySelector('#md-add').textContent, 'Add 1 to Library');
        assert.equal(stage.card(ID_B).getAttribute('aria-pressed'), 'true');
        stage.querySelector('#md-clear').fire('click');
        assert.equal(stage.querySelector('#md-add').disabled, true);
    } finally { cleanup(); }
});

test('a shelf that stops being available between choosing and adding is refused', async (t) => {
    const calls = mockAll(t);
    vaultBridge.getStatus.mock.mockImplementation(async () => ({ ok: true, vault: OPEN_VAULT }));
    const stage = makeStage();
    const cleanup = await renderMangaDexFollowsView(stage);
    try {
        await settle();
        stage.card(ID_A).fire('click');
        stage.querySelector('#md-add').fire('click');
        await settle();
        const modal = calls.modals[0];
        // The Vault locks while the shelf list is open.
        vaultBridge.getStatus.mock.mockImplementation(async () => ({ ok: true, vault: LOCKED_VAULT }));
        modal.pick = 7;
        modal.submit();
        await settle();
        assert.deepEqual(calls.search, []);
        assert.deepEqual(calls.save, []);
        assert.deepEqual(calls.toasts.at(-1), ['That shelf is not available right now.', 'error']);
    } finally { cleanup(); }
});

test('signing in passes what was typed on once and leaves none of it on the page', async (t) => {
    const calls = mockAll(t);
    mangaDexBridge.getStatus.mock.mockImplementation(async () => ({ ok: true, signedIn: false, clientSaved: false }));
    const stage = makeStage();
    let boxesWhileSending = null;
    mangaDexBridge.signIn.mock.mockImplementation(async (details) => {
        calls.signIn.push({ ...details });
        // While the request is on its way the form has been redrawn: the boxes are empty and locked.
        boxesWhileSending = ['#md-username', '#md-password', '#md-client-id', '#md-client-secret']
            .map((id) => stage.querySelector(id)?.value);
        assert.match(stage.innerHTML, /id="md-password"[^>]* disabled/);
        return { ok: true, signedIn: true };
    });
    const cleanup = await renderMangaDexFollowsView(stage);
    try {
        await settle();
        assert.equal(calls.library, 0);
        for (const id of ['md-username', 'md-password', 'md-client-id', 'md-client-secret']) {
            assert.ok(stage.innerHTML.includes(`id="${id}"`), id);
        }
        assert.match(stage.innerHTML, /id="md-password" class="input-field" type="password"/);
        assert.match(stage.innerHTML, /id="md-client-secret" class="input-field" type="password"/);

        stage.querySelector('#md-username').value = 'someone';
        stage.querySelector('#md-password').value = 'made-up-password';
        stage.querySelector('#md-client-id').value = 'personal-client-abc';
        stage.querySelector('#md-client-secret').value = 'made-up-secret';
        stage.querySelector('#md-signin-form').fire('submit');
        await settle();

        assert.deepEqual(calls.signIn, [{
            username: 'someone', password: 'made-up-password', clientId: 'personal-client-abc', clientSecret: 'made-up-secret',
        }]);
        assert.deepEqual(boxesWhileSending, ['', '', '', '']);
        for (const typed of ['made-up-password', 'made-up-secret', 'personal-client-abc', 'someone']) {
            assert.equal(stage.innerHTML.includes(typed), false, typed);
        }
        // Signed in: the list is loaded.
        assert.equal(calls.library, 1);
        assert.deepEqual(stage.cardIds(), [ID_A, ID_B, ID_E]);
    } finally { cleanup(); }
});

test('a refused sign-in shows fixed words, never the reply text, and asks for less once the client is saved', async (t) => {
    const calls = mockAll(t);
    mangaDexBridge.getStatus.mock.mockImplementation(async () => ({ ok: true, signedIn: false, clientSaved: true }));
    mangaDexBridge.signIn.mock.mockImplementation(async (details) => {
        calls.signIn.push({ ...details });
        return { ok: false, code: 'INVALID_CREDENTIALS', error: '<script>alert(1)</script> made-up-password' };
    });
    const stage = makeStage();
    const cleanup = await renderMangaDexFollowsView(stage);
    try {
        await settle();
        // The client is saved: only the name and password are asked for.
        assert.ok(stage.innerHTML.includes('id="md-username"'));
        assert.equal(stage.innerHTML.includes('id="md-client-id"'), false);
        assert.equal(stage.innerHTML.includes('id="md-client-secret"'), false);

        stage.querySelector('#md-username').value = 'someone';
        stage.querySelector('#md-password').value = 'made-up-password';
        stage.querySelector('#md-signin-form').fire('submit');
        await settle();

        assert.deepEqual(calls.signIn, [{ username: 'someone', password: 'made-up-password', clientId: '', clientSecret: '' }]);
        assert.ok(stage.innerHTML.includes('MangaDex did not accept these details.'));
        assert.equal(stage.innerHTML.includes('<script>'), false);
        assert.equal(stage.innerHTML.includes('alert(1)'), false);
        assert.equal(stage.innerHTML.includes('made-up-password'), false);
        assert.equal(calls.library, 0);
    } finally { cleanup(); }
});

test('the page explains an offline app, a missing extension, an ended session and plain failures', async (t) => {
    for (const [setup, expected, unexpected] of [
        [() => mangaDexBridge.getStatus.mock.mockImplementation(async () => ({ ok: false, offline: true })), 'Open the desktop app', 'data-md-id'],
        [() => api.getSourcesWithPackage.mock.mockImplementation(async () => [OTHER]), 'MangaDex extension needed', 'md-signin-form'],
        [() => api.getSourcesWithPackage.mock.mockImplementation(async () => { throw new Error('boom <b>'); }), 'Could not reach the reading engine.', 'boom'],
        [() => mangaDexBridge.getLibrary.mock.mockImplementation(async () => ({ ok: false, code: 'SIGN_IN_REQUIRED' })), 'id="md-signin-form"', 'data-md-id'],
        [() => mangaDexBridge.getLibrary.mock.mockImplementation(async () => ({ ok: false, code: 'RATE_LIMITED', retryAt: 1 })), 'MangaDex asked the app to slow down.', 'data-md-id'],
        [() => mangaDexBridge.getLibrary.mock.mockImplementation(async () => ({ ok: false, code: 'SERVER_ERROR', upstreamStatus: 503, error: 'raw <i>text</i>' })), 'MangaDex returned an error (503).', 'raw'],
        [() => mangaDexBridge.getLibrary.mock.mockImplementation(async () => ({ ok: false, code: 'SERVER_ERROR', upstreamStatus: 400, upstreamDetail: 'Invalid token sub format', error: 'secret' })), 'Dec 4, 2026', 'secret'],
        [() => mangaDexBridge.getLibrary.mock.mockImplementation(async () => ({ ok: false, code: 'NOT_FOUND' })), 'too old for MangaDex Follows', 'data-md-id'],
        [() => vaultBridge.getStatus.mock.mockImplementation(async () => ({ ok: false })), 'Could not read your library on this PC.', 'data-md-id'],
        [() => api.getLibrary.mock.mockImplementation(async () => { throw new Error('engine down'); }), 'Could not read your library on this PC.', 'engine down'],
    ]) {
        mockAll(t);
        setup();
        const stage = makeStage();
        const cleanup = await renderMangaDexFollowsView(stage);
        try {
            await settle();
            assert.ok(stage.innerHTML.includes(expected), expected);
            assert.equal(stage.innerHTML.includes(unexpected), false, `${expected} -> ${unexpected}`);
        } finally { cleanup(); t.mock.restoreAll(); }
    }
});

test('a missing extension never contacts the launcher about MangaDex', async (t) => {
    mockAll(t);
    api.getSourcesWithPackage.mock.mockImplementation(async () => [OTHER]);
    const stage = makeStage();
    const cleanup = await renderMangaDexFollowsView(stage);
    try {
        await settle();
        assert.equal(mangaDexBridge.getStatus.mock.callCount(), 0);
        assert.equal(mangaDexBridge.getLibrary.mock.callCount(), 0);
    } finally { cleanup(); }
});

test('signing out clears the list and shows the full form', async (t) => {
    const calls = mockAll(t);
    const stage = makeStage();
    const cleanup = await renderMangaDexFollowsView(stage);
    try {
        await settle();
        stage.querySelector('#md-signout').fire('click');
        await settle();
        assert.equal(calls.signOut, 1);
        assert.equal(stage.innerHTML.includes('data-md-id'), false);
        assert.ok(stage.innerHTML.includes('id="md-client-secret"'));
    } finally { cleanup(); }
});

test('locking the Vault while the list is open takes its title off the page', async (t) => {
    const listeners = {};
    const realWindow = globalThis.window;
    globalThis.window = {
        addEventListener: (name, fn) => { listeners[name] = fn; },
        removeEventListener: (name) => { delete listeners[name]; },
    };
    t.after(() => { globalThis.window = realWindow; });
    mockAll(t);
    vaultBridge.getStatus.mock.mockImplementation(async () => ({ ok: true, vault: OPEN_VAULT }));
    const stage = makeStage();
    const cleanup = await renderMangaDexFollowsView(stage);
    try {
        await settle();
        const hide = stage.querySelector('#md-hide-saved');
        hide.checked = false;
        hide.fire('change');
        assert.ok(stage.cardIds().includes(ID_D));

        vaultBridge.getStatus.mock.mockImplementation(async () => ({ ok: true, vault: LOCKED_VAULT }));
        listeners['tachimeowmi:vault-changed']({});
        await settle();
        assert.equal(stage.cardIds().includes(ID_D), false);
        assert.equal(stage.innerHTML.includes('Delta'), false);
    } finally { cleanup(); }
    assert.equal(listeners['tachimeowmi:vault-changed'], undefined);
});

test('Browse offers import even before installation and only the real source gets the extra shortcut', async (t) => {
    const calls = mockAll(t, { fetchSourceManga: async () => ({ mangas: [] }) });
    let sources = [];
    t.mock.method(api, 'getSources', async () => sources);
    const browse = async (sourceId) => {
        const body = makeStage();
        const stage = { querySelector: (s) => s === '#browse-tab-body' ? body : null, querySelectorAll: () => [] };
        const cleanup = await renderBrowseView(stage, { sourceId });
        cleanup();
        return body.innerHTML;
    };
    const empty = await browse();
    assert.match(empty, /Connected accounts/);
    assert.match(empty, /href="#browse\/mangadex"/);
    assert.match(empty, /Import MangaDex follows/);
    assert.match(empty, /Open Extensions/);
    sources = [
        { ...SOURCE_EN, extension: { pkgName: MANGADEX_PACKAGE } },
        { ...OTHER, name: 'MangaDex', extension: { pkgName: MANGADEX_PACKAGE + 'copy' } },
    ];
    const list = await browse();
    assert.ok(list.includes('Import MangaDex follows') && list.indexOf('Import MangaDex follows') < list.indexOf('data-open-source'));
    assert.match(await browse('900'), /href="#browse\/mangadex\/900"[^>]*>Import follows/);
    assert.doesNotMatch(await browse('77'), /#browse\/mangadex/);
    assert.equal(calls.library, 0);
});

test('the importer has a contextual return link and never trusts arbitrary return URLs', async (t) => {
    mockAll(t);
    for (const [params, expected] of [
        [{}, '#more'],
        [{ fromBrowse: true }, '#browse'],
        [{ fromBrowse: true, sourceId: '900' }, '#browse/source/900'],
        [{ fromBrowse: true, sourceId: 'x" onclick="oops' }, '#browse'],
    ]) {
        const stage = makeStage();
        const cleanup = await renderMangaDexFollowsView(stage, params);
        try {
            await settle();
            assert.ok(stage.innerHTML.includes(`href="${expected}"`));
            assert.doesNotMatch(stage.innerHTML, /oops/);
        } finally { cleanup(); }
    }
});

test('the More page links to MangaDex Follows and the route is wired', async (t) => {
    t.mock.method(vaultBridge, 'getStatus', async () => ({ ok: false }));
    const container = { innerHTML: '', querySelector: () => null, querySelectorAll: () => [] };
    const cleanup = await renderMoreView(container, { section: '' });
    try {
        await settle();
        assert.ok(container.innerHTML.includes(`id="more-mangadex-link" href="${MANGADEX_ROUTE}"`));
    } finally { cleanup(); }

    const app = fs.readFileSync(path.join(webuiRoot, 'js', 'app.js'), 'utf8');
    assert.match(app, /segments\[1\] === 'mangadex'/);
    assert.match(app, /case 'mangadex':\s+cleanup = await renderMangaDexFollowsView\(/);
    assert.equal(MANGADEX_ROUTE, '#more/mangadex');
});

test('public MDList import card appears on Sign-In, Error, and List screens and preserves Vault privacy', async (t) => {
    const calls = mockAll(t);
    mangaDexBridge.getStatus.mock.mockImplementation(async () => ({ ok: true, signedIn: false, clientSaved: false }));
    t.mock.method(mangaDexBridge, 'fetchPublicList', async (listId) => ({
        ok: true,
        listId,
        listName: 'Top <Sci-Fi> Picks',
        titles: [title(ID_A, 'Alpha'), title(ID_C, 'Gamma'), title(ID_D, 'Delta')],
    }));

    const stage = makeStage();
    const cleanup = await renderMangaDexFollowsView(stage);
    try {
        await settle();
        // Import card appears on Sign-In screen with collapsible guide.
        assert.ok(stage.innerHTML.includes('Import without API login (recommended while MangaDex fixes new personal clients)'));
        assert.ok(stage.innerHTML.includes('Where do I get this JSON file?'));
        assert.ok(stage.innerHTML.includes('id="md-copy-script-btn"'));

        // Invalid URL is caught locally without hitting the backend.
        stage.querySelector('#md-public-list-input').value = 'https://evil.example/list/nope';
        stage.querySelector('#md-public-list-form').fire('submit');
        await settle();
        assert.equal(mangaDexBridge.fetchPublicList.mock.callCount(), 0);
        assert.ok(stage.innerHTML.includes('Enter a valid MangaDex list URL or list ID.'));

        // Valid URL calls fetchPublicList, escapes banner, hides saved (Gamma) and Vault (Delta).
        stage.querySelector('#md-public-list-input').value = `https://mangadex.org/list/${ID_B}/sci-fi`;
        stage.querySelector('#md-public-list-form').fire('submit');
        await settle();
        assert.equal(mangaDexBridge.fetchPublicList.mock.callCount(), 1);
        assert.equal(mangaDexBridge.fetchPublicList.mock.calls[0].arguments[0], ID_B);
        assert.ok(stage.innerHTML.includes('Public list: Top &lt;Sci-Fi&gt; Picks'));
        assert.equal(stage.innerHTML.includes('<Sci-Fi>'), false);
        assert.deepEqual(stage.cardIds(), [ID_A]);
        assert.equal(stage.innerHTML.includes('Delta'), false);
        assert.ok(stage.innerHTML.includes('id="md-open-import"'));

        // Toggle Import List / JSON panel on loaded List screen.
        stage.querySelector('#md-open-import').fire('click');
        assert.ok(stage.innerHTML.includes('id="md-import-card"'));
    } finally { cleanup(); }

    // Error screen also shows the import card.
    mangaDexBridge.getStatus.mock.mockImplementation(async () => ({ ok: true, signedIn: true, clientSaved: true }));
    mangaDexBridge.getLibrary.mock.mockImplementation(async () => ({
        ok: false, code: 'SERVER_ERROR', upstreamStatus: 400, upstreamDetail: 'Invalid token sub format',
    }));
    const errStage = makeStage();
    const errCleanup = await renderMangaDexFollowsView(errStage);
    try {
        await settle();
        assert.ok(errStage.innerHTML.includes('Import without API login'));
        assert.ok(errStage.innerHTML.includes('id="md-public-list-form"'));
        assert.ok(errStage.innerHTML.includes('id="md-json-file-input"'));
    } finally { errCleanup(); }
    assert.equal(mangaDexBridge.getLibrary.mock.callCount(), 1);
});

test('JSON file import fetches missing details, enforces Vault privacy, and copies export script', async (t) => {
    const calls = mockAll(t);
    mangaDexBridge.getStatus.mock.mockImplementation(async () => ({ ok: true, signedIn: false, clientSaved: false }));
    t.mock.method(mangaDexBridge, 'fetchPublicDetails', async (ids) => ({
        ok: true,
        titles: [
            title(ID_A, 'Alpha'),
            title(ID_D, 'Delta'),
        ].filter((item) => ids.includes(item.id)),
    }));
    const realNavigator = globalThis.navigator;
    let copiedText = null;
    Object.defineProperty(globalThis, 'navigator', {
        configurable: true,
        value: {
            clipboard: {
                writeText: async (text) => { copiedText = text; },
            },
        },
    });
    t.after(() => {
        Object.defineProperty(globalThis, 'navigator', { configurable: true, value: realNavigator });
    });

    const stage = makeStage();
    const cleanup = await renderMangaDexFollowsView(stage);
    try {
        await settle();
        stage.querySelector('#md-copy-script-btn').fire('click');
        await settle();
        assert.equal(copiedText, MANGADEX_BROWSER_EXPORT_SCRIPT);
        assert.deepEqual(calls.toasts.at(-1), ['Export script copied.', 'success']);

        // Invalid JSON shows clean error.
        stage.querySelector('#md-json-file-input').fire('change', {
            target: { files: [{ name: 'bad.json', size: 10, text: async () => '{oops' }] },
        });
        await settle();
        assert.ok(stage.innerHTML.includes('Could not read JSON file.'));

        // Format 4 custom list triggers fetchPublicDetails, escapes filename/label, hides Vault (Delta).
        const customListJson = JSON.stringify({
            data: {
                type: 'custom_list',
                attributes: { name: 'My <List>' },
                relationships: [{ id: ID_A, type: 'manga' }, { id: ID_D, type: 'manga' }],
            },
        });
        stage.querySelector('#md-json-file-input').fire('change', {
            target: { files: [{ name: 'export<b>.json', size: customListJson.length, text: async () => customListJson }] },
        });
        await settle();
        assert.equal(mangaDexBridge.fetchPublicDetails.mock.callCount(), 1);
        assert.deepEqual(mangaDexBridge.fetchPublicDetails.mock.calls[0].arguments[0], [ID_A, ID_D]);
        assert.ok(stage.innerHTML.includes('Imported file: export&lt;b&gt;.json (My &lt;List&gt;)'));
        assert.deepEqual(stage.cardIds(), [ID_A]);
        assert.equal(stage.innerHTML.includes('Delta'), false);
    } finally { cleanup(); }
});

test('mangaDexBridge public endpoints post without Authorization header', async () => {
    const calls = [];
    const realFetch = globalThis.fetch;
    globalThis.fetch = async (url, init) => {
        calls.push({ url, init });
        if (url.startsWith('/sync-config.json')) {
            return new Response(JSON.stringify({
                apiBase: 'http://127.0.0.1:4568',
                token: 'bridge-tok-md',
            }), { status: 200, headers: { 'Content-Type': 'application/json' } });
        }
        return new Response(JSON.stringify({ ok: true, titles: [] }), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
        });
    };
    try {
        await syncBridge.loadConfig(true);
        calls.length = 0;
        await mangaDexBridge.fetchPublicList(`https://mangadex.org/list/${ID_A}`);
        await mangaDexBridge.fetchPublicDetails([ID_A, ID_B]);
        assert.equal(calls.length, 2);
        assert.equal(calls[0].url, 'http://127.0.0.1:4568/mangadex/public-list');
        assert.equal(calls[0].init.method, 'POST');
        assert.equal(calls[0].init.headers.Authorization, undefined);
        assert.deepEqual(JSON.parse(calls[0].init.body), { listIdOrUrl: `https://mangadex.org/list/${ID_A}` });

        assert.equal(calls[1].url, 'http://127.0.0.1:4568/mangadex/public-details');
        assert.equal(calls[1].init.method, 'POST');
        assert.equal(calls[1].init.headers.Authorization, undefined);
        assert.deepEqual(JSON.parse(calls[1].init.body), { ids: [ID_A, ID_B] });
    } finally {
        globalThis.fetch = realFetch;
    }
});
