import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { api, driveBridge, syncBridge, vaultBridge } from '../js/graphql.js';
import { store } from '../js/state.js';
import { renderBrowseView } from '../js/views/browse.js';
import { renderHomeView } from '../js/views/home.js';
import { renderMangaView } from '../js/views/manga.js';

const webuiRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const readSource = (relative) => fs.readFileSync(path.join(webuiRoot, relative), 'utf8');

const SETTINGS_KEY = 'tachimeowmi.appSettings';
const settle = async () => {
    for (let i = 0; i < 4; i += 1) await new Promise((resolve) => setImmediate(resolve));
};

// The screens are exercised on an isolated fake stage, never a running server. One element exists per
// selector, so a test can read what a screen drew into it and fire the events a person would.
function stage(t, { settings = null } = {}) {
    const elements = new Map();
    const routes = [];
    const backing = new Map();
    if (settings) backing.set(SETTINGS_KEY, JSON.stringify(settings));
    const originals = new Map();
    for (const [name, value] of Object.entries({
        window: new EventTarget(),
        document: Object.assign(new EventTarget(), { hidden: false, getElementById: () => null }),
        localStorage: {
            getItem: (key) => (backing.has(key) ? backing.get(key) : null),
            setItem: (key, value) => backing.set(key, String(value)),
            removeItem: (key) => backing.delete(key),
        },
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
    t.mock.method(store, 'navigate', (hash) => { routes.push(hash); });
    t.mock.method(store, 'showToast', () => {});
    t.mock.method(vaultBridge, 'getStatus', async () => ({ ok: false }));
    const el = (key) => {
        if (!elements.has(key)) {
            elements.set(key, Object.assign(new EventTarget(), {
                innerHTML: '', value: '', textContent: '', disabled: false, style: {}, dataset: {},
                classList: { toggle() {}, add() {}, remove() {} },
                querySelector: el, querySelectorAll: () => [],
                setAttribute() {}, focus() {}, setSelectionRange() {},
            }));
        }
        return elements.get(key);
    };
    const fire = (key, type, extra = {}) => el(key).dispatchEvent(Object.assign(new Event(type), extra));
    return { el, fire, routes, track: (cleanup) => { cleanups.push(cleanup); return cleanup; } };
}

// Invented sources: one extension that splits into a source per language, as the big aggregators do.
const sources = () => [
    { id: '1', name: 'Polyglot', lang: 'af' },
    { id: '2', name: 'Polyglot', lang: 'en' },
    { id: '3', name: 'Polyglot', lang: 'ja' },
    { id: '4', name: 'Inkwell', lang: 'en' },
    { id: '5', name: 'Everytongue', lang: 'all' },
    { id: '6', name: 'Local source', lang: 'localsourcelang' },
    { id: '7', name: 'Polyglot', lang: 'pt-BR' },
];
const listedIds = (html) => [...html.matchAll(/data-open-source="(\d+)"/g)].map((m) => m[1]).sort();

async function openBrowse(t, { settings = null, params = {}, search = null } = {}) {
    const s = stage(t, { settings });
    t.mock.method(api, 'getSources', async () => sources());
    t.mock.method(api, 'getLibrary', async () => []);
    const searched = [];
    t.mock.method(api, 'fetchSourceManga', search || (async (sourceId, type, page, query) => {
        searched.push([sourceId, type, query]);
        return { mangas: [{ id: 900 + Number(sourceId), title: `Found by ${sourceId}`, inLibrary: false }] };
    }));
    s.track(await renderBrowseView(s.el('root'), params));
    await settle();
    return { ...s, searched, body: () => s.el('#browse-tab-body').innerHTML };
}

test('an old saved "All languages" default becomes English, and a deliberate choice is kept', (t) => {
    stage(t, { settings: { preferredLanguage: 'all', libraryGridColumns: 'compact' } });
    // Before this change "all" was only the stored default of the Extensions dropdown.
    assert.equal(store.getAppSettings().preferredLanguage, 'en');
    assert.equal(store.getAppSettings().libraryGridColumns, 'compact');

    assert.equal(store.setAppSettings({ preferredLanguage: 'all', sourceLanguageChosen: true }).preferredLanguage, 'all');
    assert.equal(store.getAppSettings().preferredLanguage, 'all');
    // An unrelated setting does not undo the choice.
    assert.equal(store.setAppSettings({ incognitoMode: true }).preferredLanguage, 'all');
    assert.equal(store.setAppSettings({ preferredLanguage: 'ja', sourceLanguageChosen: true }).preferredLanguage, 'ja');
});

test('a fresh install lists English sources', (t) => {
    stage(t);
    assert.equal(store.getAppSettings().preferredLanguage, 'en');
});

test('language rules: the chosen language, its regional forms, multi-language and local always match', async () => {
    const { filterSourcesByLanguage, matchesLanguageChoice, sourceLanguageChoices } = await import('../js/source-languages.js');
    assert.equal(matchesLanguageChoice('en', 'en'), true);
    assert.equal(matchesLanguageChoice('ja', 'en'), false);
    assert.equal(matchesLanguageChoice('all', 'en'), true);
    assert.equal(matchesLanguageChoice('localsourcelang', 'en'), true);
    assert.equal(matchesLanguageChoice('pt-BR', 'pt'), true);
    assert.equal(matchesLanguageChoice('zh-Hans', 'ZH'), true);
    assert.equal(matchesLanguageChoice('pt', 'pt-BR'), true);
    assert.equal(matchesLanguageChoice('ja', 'all'), true);
    assert.equal(matchesLanguageChoice('', 'en'), false);
    // Nothing chosen behaves as English, never as "everything".
    assert.equal(matchesLanguageChoice('ja', ''), false);
    assert.equal(matchesLanguageChoice('en', undefined), true);

    const { shown, hiddenCount } = filterSourcesByLanguage(sources(), 'en');
    assert.deepEqual(shown.map((s) => s.id), ['2', '4', '5', '6']);
    assert.equal(hiddenCount, 3);
    assert.equal(filterSourcesByLanguage(sources(), 'all').hiddenCount, 0);
    assert.deepEqual(filterSourcesByLanguage(null, 'en'), { shown: [], hiddenCount: 0 });
    // Regional forms fold into their language; multi-language and local are not choices.
    assert.deepEqual(sourceLanguageChoices(sources(), 'en'), ['af', 'en', 'ja', 'pt']);
    // The current choice stays selectable even with no source in it.
    assert.deepEqual(sourceLanguageChoices(sources(), 'ko'), ['af', 'en', 'ja', 'ko', 'pt']);
    assert.deepEqual(sourceLanguageChoices(sources(), 'all'), ['af', 'en', 'ja', 'pt']);
});

// Regression: 62 of 101 sources were one aggregator repeated per language, burying the English ones.
test('Browse lists the chosen language with multi-language and local sources, and says what is hidden', async (t) => {
    const f = await openBrowse(t);
    assert.deepEqual(listedIds(f.body()), ['2', '4', '5', '6']);
    assert.match(f.body(), /<h2 class="more-group-label">English<\/h2>/);
    assert.doesNotMatch(f.body(), /<h2 class="more-group-label">Afrikaans<\/h2>/);
    assert.match(f.body(), /3 sources in other languages are hidden/);
    // The chosen language leads, then multi-language, then the local source.
    const order = [...f.body().matchAll(/<h2 class="more-group-label">([^<]+)<\/h2>/g)].map((m) => m[1]);
    assert.deepEqual(order, ['English', 'Multi', 'Local source']);
});

// Control: "All languages" still lists everything, exactly as before.
test('Browse lists every source once All languages is chosen', async (t) => {
    const f = await openBrowse(t, { settings: { preferredLanguage: 'all', sourceLanguageChosen: true } });
    assert.deepEqual(listedIds(f.body()), ['1', '2', '3', '4', '5', '6', '7']);
    assert.doesNotMatch(f.body(), /in other languages (is|are) hidden/);
});

test('the language picker on Sources saves the choice and redraws the list', async (t) => {
    const f = await openBrowse(t);
    assert.match(f.body(), /id="source-language-select"/);
    assert.match(f.body(), /<option value="en" selected>English<\/option>/);
    f.el('#source-language-select').value = 'ja';
    f.fire('#source-language-select', 'change');
    await settle();
    assert.equal(store.getAppSettings().preferredLanguage, 'ja');
    assert.deepEqual(listedIds(f.body()), ['3', '5', '6']);
    assert.match(f.body(), /<option value="ja" selected>Japanese<\/option>/);
});

// Regression: Home had no route to a source search, and "Search All" asked all 101 sources.
test('Browse opened with a search runs it on the listed sources only', async (t) => {
    const f = await openBrowse(t, { params: { tab: 'sources', query: 'versus' } });
    assert.deepEqual(f.searched.map(([id]) => id).sort(), ['2', '4', '5', '6']);
    assert.ok(f.searched.every(([, type, query]) => type === 'SEARCH' && query === 'versus'));
    assert.match(f.body(), /id="global-search-input"[^>]*value="versus"/);
    const results = f.el('#global-search-results').innerHTML;
    assert.match(results, /Found by 2/);
    assert.match(results, /href="#manga\/904"/);
});

test('a slow earlier search cannot overwrite the results of a newer one', async (t) => {
    const release = {};
    const f = await openBrowse(t, {
        search: (sourceId, type, page, query) => new Promise((resolve) => {
            const answer = () => resolve({ mangas: [{ id: Number(sourceId), title: `${query} hit` }] });
            if (query === 'old') (release.old ||= []).push(answer);
            else answer();
        }),
    });
    f.el('#global-search-input').value = 'old';
    f.fire('#global-search-form', 'submit');
    await settle();
    f.el('#global-search-input').value = 'new';
    f.fire('#global-search-form', 'submit');
    await settle();
    for (const answer of release.old) answer();
    await settle();
    const results = f.el('#global-search-results').innerHTML;
    assert.match(results, /new hit/);
    assert.doesNotMatch(results, /old hit/);
});

test('Extensions keeps installed ones in any language and offers the chosen language plus multi-language', async (t) => {
    const s = stage(t);
    t.mock.method(api, 'getLibrary', async () => []);
    t.mock.method(api, 'getExtensionStores', async () => [{ name: 'Test store', indexUrl: 'https://example.invalid/index.pb' }]);
    t.mock.method(api, 'getExtensions', async () => [
        { pkgName: 'x.en', name: 'Inkwell', lang: 'en', isInstalled: false },
        { pkgName: 'x.ja', name: 'Sakura', lang: 'ja', isInstalled: false },
        { pkgName: 'x.all', name: 'Everytongue', lang: 'all', isInstalled: false },
        { pkgName: 'x.fr.installed', name: 'Plume', lang: 'fr', isInstalled: true },
        { pkgName: 'x.all.installed', name: 'Polyglot', lang: 'all', isInstalled: true },
    ]);
    s.track(await renderBrowseView(s.el('root'), { tab: 'extensions' }));
    await settle();
    const pkgs = [...s.el('#browse-tab-body').innerHTML.matchAll(/data-pkg="([^"]+)"/g)].map((m) => m[1]).sort();
    assert.deepEqual(pkgs, ['x.all', 'x.all.installed', 'x.en', 'x.fr.installed']);
});

test('Home sends what was typed to the sources, on Enter or from the row under the search box', async (t) => {
    const s = stage(t);
    t.mock.method(api, 'getLibrary', async () => [{ id: 1, title: 'Versus', categories: { nodes: [] } }]);
    t.mock.method(api, 'getCategories', async () => []);
    s.track(await renderHomeView(s.el('root')));
    assert.match(s.el('root').innerHTML, /placeholder="Search library or find new manga"/);
    assert.equal(s.el('#home-find-row').innerHTML, '');

    // Enter with nothing typed stays on Home.
    s.fire('#home-search', 'keydown', { key: 'Enter' });
    assert.deepEqual(s.routes, []);

    s.el('#home-search').value = 'solo <b>';
    s.fire('#home-search', 'input');
    assert.match(s.el('#home-find-row').innerHTML, /Search sources for/);
    assert.match(s.el('#home-find-row').innerHTML, /solo &lt;b&gt;/);
    assert.doesNotMatch(s.el('#home-find-row').innerHTML, /<b>/);
    // Nothing in the library matches, so the empty grid offers the same search.
    assert.match(s.el('#home-grid-container').innerHTML, /id="home-grid-find"/);

    s.fire('#home-search', 'keydown', { key: 'Enter' });
    s.fire('#home-find-btn', 'click');
    s.fire('#home-grid-find', 'click');
    const target = `#browse?q=${encodeURIComponent('solo <b>')}`;
    assert.deepEqual(s.routes, [target, target, target]);

    s.el('#home-search').value = '   ';
    s.fire('#home-search', 'input');
    assert.equal(s.el('#home-find-row').innerHTML, '');
});

// Regression: each backed-up chapter carried an "In Drive" label and a "Read from Drive" button.
test('chapter rows mark a local copy with a check and a Drive copy with the Drive icon, with no Drive button', async (t) => {
    const s = stage(t);
    t.mock.method(api, 'getManga', async () => ({
        id: 1, title: 'Versus', description: 'A story.', initialized: true, inLibrary: true, sourceId: '5', url: '/m', meta: [],
        chapters: { nodes: [
            { id: 11, name: 'Ch 1', chapterNumber: 1, sourceOrder: 1, isDownloaded: true, url: '/c1' },
            { id: 12, name: 'Ch 2', chapterNumber: 2, sourceOrder: 2, isDownloaded: false, url: '/c2' },
            { id: 13, name: 'Ch 3', chapterNumber: 3, sourceOrder: 3, isDownloaded: false, url: '/c3' },
        ] },
    }));
    t.mock.method(api, 'getCategories', async () => []);
    t.mock.method(api, 'getTrackers', async () => []);
    t.mock.method(syncBridge, 'getStatus', async () => ({ available: true, isSignedIn: true }));
    t.mock.method(driveBridge, 'getMangaBackups', async () => ({ ok: true, chapters: [{ id: 'file-2', chapterNumber: 2, name: 'Ch 2.cbz' }] }));
    s.track(await renderMangaView(s.el('root'), { id: 1 }));
    // The Drive copies are looked up after the page is drawn, and matching them hashes each chapter
    // off the main thread, so the wait is for the badge rather than for a number of turns.
    for (let i = 0; i < 500 && !/data-drive-badge=/.test(s.el('#manga-chapter-list').innerHTML); i += 1) {
        await settle();
    }
    const rows = s.el('#manga-chapter-list').innerHTML;
    assert.doesNotMatch(rows, /Read from Drive/);
    assert.doesNotMatch(rows, /data-read-drive=/);
    assert.doesNotMatch(rows, />\s*In Drive\s*</);
    assert.deepEqual([...rows.matchAll(/data-drive-badge="(\d+)"/g)].map((m) => m[1]), ['12']);
    assert.deepEqual([...rows.matchAll(/data-local-badge="(\d+)"/g)].map((m) => m[1]), ['11']);
    assert.match(rows, /data-drive-badge="12"[^>]*aria-label="In Google Drive"/);
    assert.match(rows, /data-local-badge="11"[^>]*aria-label="Downloaded to this PC"/);
});

test('reading from Drive needs no special link: rows open the reader, which picks local, Drive, then online', () => {
    const mangaJs = readSource('js/views/manga.js');
    const readerJs = readSource('js/views/reader.js');
    assert.doesNotMatch(mangaJs, /source=drive/);
    assert.match(readerJs, /'auto': Local downloaded -> Google Drive \.cbz -> Online extension/);
    assert.match(readSource('js/state.js'), /pageSource:\s*'auto'/);
});

test('the Browse tabs sit beside the title and the Home search reaches Browse', () => {
    assert.match(readSource('js/views/browse.js'), /class="page-header browse-header"/);
    assert.match(readSource('styles.css'), /\.browse-header\s*\{[^}]*justify-content:\s*flex-start/);
    assert.match(readSource('js/app.js'), /queryParams\.get\('q'\)/);
});
