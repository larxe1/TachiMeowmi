import assert from 'node:assert/strict';
import test from 'node:test';
import { api, vaultBridge } from '../js/graphql.js';
import { LINKED_SOURCES_META_KEY, serializeWork } from '../js/linked-sources.js';
import { store } from '../js/state.js';
import { renderBrowseView } from '../js/views/browse.js';
import {
    discoveryIndex, eligibleSources, loadFeed, matchProfile, readDiscovery, relatedWorks,
} from '../js/discover.js';

const vault = { enabled: true, isUnlocked: true, hiddenCategoryNames: ['Private'], hiddenMangaKeys: ['1|/23'] };
const source = (id, extra = {}) => ({
    id: String(id), displayName: `Source ${id}`, supportsLatest: true, lang: 'en',
    contentWarning: 'SAFE', extension: { isInstalled: true, contentWarning: 'SAFE' }, ...extra,
});
const manga = (id, title, extra = {}) => ({ id, title, url: `/${id}`, sourceId: '1', ...extra });
const owned = manga(20, 'Paper Boat', { genre: ['Drama'], author: 'A. Writer', inLibrary: true });
const linked = (...sources) => [{ key: LINKED_SOURCES_META_KEY, value: serializeWork({ sources }) }];
const translated = manga(71, 'Translated edition', { sourceId: '2' });
const compact = manga(72, 'Previously unknown name', { sourceId: '2' });
const hiddenWork = manga(23, 'Keyed', {
    author: 'Hidden',
    meta: linked(manga(23, 'Keyed'), translated, { sourceId: '2', url: compact.url }),
});
const library = [
    owned, manga(21, 'Quiet', { categories: { nodes: [{ name: 'Private' }] }, genre: ['Secrets'] }),
    hiddenWork, manga(24, 'Disabled source', { sourceId: '40' }),
];
const index = discoveryIndex(library, [source(1), source(2)], vault);
const media = (id, english, extra = {}) => ({ id, title: { english }, type: 'MANGA', isAdult: false, ...extra });
const match = media(7, 'Paper Boat', {
    relations: { edges: [
        { relationType: 'PREQUEL', node: media(8, 'Before') },
        { relationType: 'SEQUEL', node: media(9, 'After') },
        { relationType: 'SIDE_STORY', node: media(10, 'Aside') },
        { relationType: 'ADAPTATION', node: media(11, 'Paper Boat', { type: 'ANIME' }) },
        { relationType: 'OTHER', node: media(12, 'Adults', { isAdult: true }) },
    ] },
    recommendations: { nodes: [
        { mediaRecommendation: media(9, 'After') }, { mediaRecommendation: media(13, 'Quiet') },
        { mediaRecommendation: media(14, 'Different') }, { mediaRecommendation: media(15, 'Keyed') },
    ] },
});
const ok = (data) => ({ ok: true, json: async () => ({ data }) });
const settle = () => new Promise((resolve) => setImmediate(resolve));

test('Discover requires installed enabled sources, the chosen language and known content ratings', () => {
    const sources = [
        source(1), source(2, { lang: 'all' }), source(3, { lang: 'ja' }), source(4, { contentWarning: 'MIXED' }),
        source(5, { contentWarning: 'NSFW' }), source(6, { extension: null }), source(7, { disabled: true }),
        source(8, { meta: [{ key: 'disabled', value: 'true' }] }), source(9, { contentWarning: undefined }),
        source(10, { extension: { isInstalled: false, contentWarning: 'SAFE' } }),
        source(11, { extension: { isInstalled: true, contentWarning: 'NSFW' } }),
        source(12, { extension: { isInstalled: true, contentWarning: 'MIXED' } }),
    ];
    const ids = (contentFilterMode) => eligibleSources(sources, { contentFilterMode }).map((s) => s.id);
    assert.deepEqual(ids('safe'), ['1', '2']);
    assert.deepEqual(ids('mixed'), ['1', '2']);
    assert.deepEqual(ids('all'), ['1', '2']);
    assert.deepEqual(eligibleSources(sources, { preferredLanguage: 'ja' }).map((s) => s.id), ['2', '3']);
    assert.deepEqual(eligibleSources(sources, { preferredLanguage: 'all' }).map((s) => s.id), ['1', '2', '3']);
});

test('Vault remains isolated while unlocked, including hidden duplicates and withheld profile terms', () => {
    assert.deepEqual([...index.visible.values()], [owned]);
    for (const row of [
        ...library, manga(35, 'Quiet!', { sourceId: '2' }), manga(23, 'Revised title'),
        manga(36, 'Alternate', { url: '/23' }), manga(37, 'PAPER-BOAT', { sourceId: '2' }),
        manga(38, 'Private', { incognito: true }), manga(39, 'Hidden', { hidden: true }),
        manga(40, 'Explicit', { genre: ['Adult'] }),
    ]) assert.equal(index.candidate(row), false);
    const score = matchProfile(index.visible.values());
    assert.equal(score({ genre: ['Secrets'], author: 'Hidden' }).score, 0);
    assert.ok(score({ author: 'A Writer' }).score > score({ genre: ['Drama'] }).score);
    assert.equal(matchProfile([]), null);
    const context = manga(55, 'Open title');
    const contextual = discoveryIndex(library, [source(1), source(2)], vault, context);
    assert.equal(contextual.candidate(manga(56, 'Open title', { sourceId: '2' })), false);
    assert.equal(contextual.visible.has('opentitle'), false);
});

test('source fan-out has three workers, stable rank ordering, de-duplication and isolated errors', async (t) => {
    const sources = [1, 2, 3, 4, 5].map((id) => source(id));
    let active = 0;
    let peak = 0;
    t.mock.method(globalThis, 'fetch', async (_, request) => {
        const { source: id } = JSON.parse(request.body).variables;
        peak = Math.max(peak, ++active);
        await settle();
        active--;
        if (id === '3') throw new Error('offline');
        return ok({ fetchSourceManga: { mangas: [
            manga(100 + Number(id), 'Title ' + id, { sourceId: id }),
            manga(200 + Number(id), 'Shared', { sourceId: id }),
            manga(300 + Number(id), 'Paper Boat', { sourceId: id }),
        ] } });
    });
    const result = await loadFeed({
        sources, type: 'POPULAR', index: discoveryIndex(library, sources, vault), signal: new AbortController().signal,
    });
    assert.equal(peak, 3);
    assert.deepEqual(result.errors, ['Source 3']);
    assert.deepEqual(result.results.map((r) => r.manga.id), [101, 102, 104, 105, 201]);
});

test('linked aliases stay private by title or address before metadata lookups, regardless of library order', async (t) => {
    const third = manga(73, 'Third edition');
    const duplicate = { ...compact, meta: linked(compact, third), genre: ['Not public'] };
    const lookup = discoveryIndex([duplicate, hiddenWork], [source(1), source(2)], vault);
    assert.equal(lookup.visible.size, 0);
    assert.equal(lookup.isBlocked('Third edition'), true);
    assert.equal(lookup.isBlocked('Previously unknown name'), true);
    assert.equal(index.isBlocked('Translated-edition'), true);
    assert.equal(index.candidate(manga(79, 'Different title', { sourceId: '2', url: compact.url })), false);
    assert.equal(index.candidate(manga(80, 'Translated Edition')), false);
    assert.equal(index.candidate(manga(81, 'Distinct source', { url: compact.url })), true);
    const requests = [];
    t.mock.method(globalThis, 'fetch', async (_, { body }) => {
        requests.push(JSON.parse(body));
        return ok({ fetchSourceManga: { mangas: [compact, translated] } });
    });
    const { results } = await loadFeed({
        sources: [source(2)], type: 'POPULAR', index, profile: matchProfile([owned]), signal: new AbortController().signal,
    });
    assert.deepEqual(results, []);
    assert.equal(requests.length, 1);
});

test('AniList filters every synonym and routes publicly owned aliases to their primary only once', () => {
    const edition = manga(74, 'Translated public title', { sourceId: '2' });
    const primary = { ...owned, meta: linked(owned, edition) };
    const lookup = discoveryIndex([primary, hiddenWork], [source(1), source(2)], vault);
    assert.equal(lookup.candidate(edition), false);
    assert.equal(lookup.candidate(manga(75, 'Translated public title')), false);
    assert.deepEqual([...lookup.visible.values()], [primary]);
    const root = media(1, 'Seed', {
        relations: { edges: [
            { relationType: 'PREQUEL', node: media(2, 'First', { synonyms: ['Translated edition'] }) },
            { relationType: 'SEQUEL', node: media(3, 'Second', { synonyms: ['Translated public title'] }) },
        ] },
        recommendations: { nodes: [
            { mediaRecommendation: media(4, 'Unrelated name', { synonyms: ['Other', 'Keyed'] }) },
        ] },
    });
    const rows = relatedWorks([root], 'Seed', lookup);
    assert.deepEqual(rows.map((r) => r.title), ['Second']);
    assert.equal(rows[0].owned.id, primary.id);
    assert.equal(relatedWorks([{ ...root, synonyms: ['Keyed'] }], 'Seed', lookup), null);
});

test('cold source results hydrate a bounded sample without chapters, private terms or owned lookups', async (t) => {
    const requests = [];
    t.mock.method(globalThis, 'fetch', async (_, { body }) => {
        const { query, variables } = JSON.parse(body);
        requests.push({ query, variables });
        if (query.includes('DiscoverPage')) {
            const cold = Array.from({ length: 22 }, (_, i) => manga(50 + i, 'Title ' + i));
            return ok({ fetchSourceManga: { mangas: [...library, ...cold] } });
        }
        return ok({ fetchMangaAndChapters: {
            manga: manga(variables.id, 'New ' + variables.id, { genre: variables.id === 53 ? ['Drama'] : ['Other'] }),
        } });
    });
    const { results } = await loadFeed({
        sources: [source(1)], type: 'POPULAR', index, profile: matchProfile([owned]), signal: new AbortController().signal,
    });
    assert.deepEqual(results.map((r) => r.manga.id), [53]);
    assert.equal(requests.length, 13);
    assert.equal(requests.slice(1).every((r) => r.variables.id >= 50 && r.query.includes('fetchChapters: false')), true);
    assert.doesNotMatch(JSON.stringify(requests), /Paper Boat|Hidden|Writer|Secrets/);
});

test('AniList requires an unambiguous match and returns distinct non-adult works with library targets', () => {
    const lookup = discoveryIndex([...library, manga(61, 'Before', { inLibrary: true })], [source(1)], vault);
    assert.equal(relatedWorks([match], 'Paper', lookup), null);
    assert.equal(relatedWorks([match, media(99, 'Paper Boat')], 'Paper Boat', lookup), null);
    const rows = relatedWorks([match], 'Paper-Boat', lookup);
    assert.deepEqual(rows.map((r) => r.relation), ['Prequel', 'Sequel', 'Side story', 'Adaptation', 'Recommended']);
    assert.equal(rows[0].owned.id, 61);
    assert.equal(rows[3].anime, true);
    assert.equal(rows[3].owned, false);
});

// Keep these view tests offline. The stage records the same delegated clicks and form submissions
// as the desktop view, without relying on a running reader, WebView or extension process.
async function stage(t, {
    params = { tab: 'discover' }, settings = {}, offline = false, pending = null,
    vaultStatus = { ok: !offline, vault }, context = compact,
} = {}) {
    const calls = [];
    const data = new Map();
    const elements = new Map();
    const sources = [source(1), source(2, { supportsLatest: false }), source(3, { lang: 'ja' })];
    const el = (selector) => {
        if (!elements.has(selector)) elements.set(selector, Object.assign(new EventTarget(), {
            innerHTML: '', dataset: {}, querySelector: el, querySelectorAll: () => [], focus() {},
            closest() { return this; },
        }));
        return elements.get(selector);
    };
    const globals = {
        window: Object.assign(new EventTarget(), { confirm: () => true }),
        localStorage: { getItem: (k) => data.get(k), setItem: (k, v) => data.set(k, v) },
        FormData: class {
            constructor(form) { this.values = form.values; }
            getAll(k) { return this.values[k]; }
            get(k) { return this.values[k]; }
        },
    };
    for (const [name, value] of Object.entries(globals)) {
        const original = Object.getOwnPropertyDescriptor(globalThis, name);
        Object.defineProperty(globalThis, name, { configurable: true, value });
        t.after(() => {
            if (original) Object.defineProperty(globalThis, name, original);
            else delete globalThis[name];
        });
    }
    t.mock.method(store, 'getAppSettings', () => settings);
    t.mock.method(api, 'getSources', async () => sources);
    t.mock.method(api, 'getLibrary', async () => library);
    t.mock.method(vaultBridge, 'getStatus', async () => vaultStatus);
    t.mock.method(globalThis, 'fetch', async (url, options) => {
        const { query, variables } = JSON.parse(options.body);
        calls.push({ url, options, query, variables });
        if (query.includes('DiscoverSources')) return ok({ sources: { nodes: sources } });
        if (query.includes('DiscoverContext')) return ok({ manga: await context });
        if (url === 'https://graphql.anilist.co') return ok({ Page: { media: [match] } });
        if (pending && variables.type === 'LATEST') return pending;
        return ok({ fetchSourceManga: { mangas: [
            manga(91, 'New & better', { sourceId: variables.source, genre: ['Drama'] }),
        ] } });
    });
    const cleanup = await renderBrowseView(el('root'), params);
    t.after(cleanup);
    await settle();
    const click = async (command) => {
        const root = el('.discover');
        root.dataset.discover = command;
        root.dispatchEvent(new Event('click'));
        await settle();
    };
    const submit = async (edit, values) => {
        const root = el('.discover');
        root.dataset.edit = edit;
        root.values = values;
        root.dispatchEvent(new Event('submit'));
        await settle();
    };
    return { el, click, submit, calls, data };
}

test('opening normal Browse adds the fourth tab but makes no Discover requests', async (t) => {
    const { calls, el } = await stage(t, { params: {} });
    assert.equal(calls.length, 0);
    assert.deepEqual([...el('root').innerHTML.matchAll(/data-tab="(\w+)"/g)].map((m) => m[1]),
        ['sources', 'extensions', 'migrate', 'discover']);
});

for (const [name, options] of [
    ['Incognito', { settings: { incognitoMode: true } }],
    ['Downloaded only', { settings: { downloadedOnly: true } }],
    ['Vault unavailable', { offline: true }],
    ['Vault missing its key list', { vaultStatus: { ok: true, vault: { ...vault, hiddenMangaKeys: null } } }],
    ['Vault invalid category', { vaultStatus: { ok: true, vault: { ...vault, hiddenCategoryNames: [{}] } } }],
    ['Vault offline fallback', { vaultStatus: { ok: true, offline: true, vault } }],
]) test(`${name} blocks discovery and saved searches`, async (t) => {
    const { calls, el } = await stage(t, options);
    assert.equal(calls.length, 0);
    assert.doesNotMatch(el('#browse-tab-body').innerHTML, /discover-toolbar/);
});

test('saved searches keep their own source selection across edits, runs and deletion', async (t) => {
    const { click, submit, calls, el, data } = await stage(t);
    assert.deepEqual(calls.slice(1).map((r) => r.variables), [{ source: '1', type: 'LATEST', query: null }]);
    assert.match(el('#discover-results').innerHTML, /#manga\/91/);
    await click('mode:POPULAR');
    await click('sources');
    await submit('sources', { sources: ['2'] });
    assert.deepEqual(readDiscovery().sources, ['2']);
    await click('mode:SAVED');
    await click('new');
    await submit('0', { label: '<Name>', query: 'ab', sources: ['1', '2'] });
    assert.match(el('#discover-pane').innerHTML, /&lt;Name&gt;/);
    await click('edit:0');
    await submit('0', { label: 'New name', query: 'changed', sources: ['1', '2'] });
    await click('run:0');
    assert.deepEqual(calls.slice(-2).map((r) => r.variables), [
        { source: '1', type: 'SEARCH', query: 'changed' }, { source: '2', type: 'SEARCH', query: 'changed' },
    ]);
    assert.deepEqual([...data.keys()], ['tachimeowmi.discover.v1']);
    assert.doesNotMatch([...data.values()][0], /Paper Boat|Quiet|New & better/);
    await click('back');
    await click('delete:0');
    assert.deepEqual(readDiscovery(), { sources: ['2'], searches: [] });
});

test('Related works only submits a title on explicit AniList action and searches eligible sources in place', async (t) => {
    const { calls, el, click } = await stage(t, { params: { tab: 'discover', query: '20' } });
    assert.ok(calls.every((r) => r.url === '/api/graphql'));
    assert.match(el('#browse-tab-body').innerHTML, /Find on AniList/);
    await click('anilist');
    const remote = calls.at(-1);
    assert.equal(remote.url, 'https://graphql.anilist.co');
    assert.deepEqual(remote.variables, { title: 'Paper Boat' });
    assert.match(remote.query, /fragment work on Media \{[^}]*synonyms/);
    assert.equal(remote.options.credentials, 'omit');
    assert.equal(remote.options.referrerPolicy, 'no-referrer');
    assert.deepEqual(Object.keys(remote.options.headers), ['Content-Type', 'Accept']);
    assert.match(el('#discover-related').innerHTML, /Prequel/);
    assert.doesNotMatch(el('#discover-related').innerHTML, /Quiet|Adults|Keyed/);
    await click('find:0');
    assert.deepEqual(calls.slice(-2).map((r) => r.variables.query), ['Before', 'Before']);
});

test('a hidden title ID cannot initiate related lookups even from a hand-written route', async (t) => {
    const { calls, el } = await stage(t, { params: { tab: 'discover', query: '21' } });
    assert.equal(calls.length, 1);
    assert.match(el('#browse-tab-body').innerHTML, /unavailable/);
    assert.doesNotMatch(el('#browse-tab-body').innerHTML, /Quiet|AniList/);
});

test('a compacted backup cannot trigger Related works, even if its displayed title changed', async (t) => {
    const { calls, el } = await stage(t, { params: { tab: 'discover', query: String(compact.id) } });
    assert.equal(calls.length, 2);
    assert.match(calls[1].query, /DiscoverContext/);
    assert.match(el('#browse-tab-body').innerHTML, /unavailable/);
    assert.doesNotMatch(el('#browse-tab-body').innerHTML, /Previously unknown name|AniList/);
});

test('a Vault revision cancels an in-flight context lookup before it can draw or start a feed', async (t) => {
    let finish;
    const context = new Promise((resolve) => { finish = resolve; });
    const { calls, el } = await stage(t, { params: { tab: 'discover', query: '83' }, context });
    assert.match(calls[1].query, /DiscoverContext/);
    window.dispatchEvent(Object.assign(new Event('tachimeowmi:vault-changed'), { detail: vault }));
    assert.equal(calls[1].options.signal.aborted, true);
    finish(manga(83, 'Late title', { genre: ['Drama'] }));
    await settle();
    assert.equal(calls.length, 2);
    assert.doesNotMatch(el('#browse-tab-body').innerHTML, /Late title|AniList/);
    assert.match(el('#browse-tab-body').textContent, /Reopen Discover/);
});

test('switching feeds aborts old requests, ignores stale results and responds to privacy changes', async (t) => {
    let finish;
    const pending = new Promise((resolve) => { finish = resolve; });
    const { calls, el, click } = await stage(t, { pending });
    await click('mode:POPULAR');
    assert.equal(calls[1].options.signal.aborted, true);
    finish(ok({ fetchSourceManga: { mangas: [manga(99, 'Stale')] } }));
    await settle();
    assert.doesNotMatch(el('#discover-results').innerHTML, /Stale/);
    assert.match(el('#discover-results').innerHTML, /New &amp; better/);
    window.dispatchEvent(new Event('tachimeowmi:settings-changed'));
    assert.equal(calls.at(-1).options.signal.aborted, true);
    assert.match(el('#browse-tab-body').textContent, /Reopen Discover/);
});
