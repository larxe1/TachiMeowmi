import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { api, driveBridge, syncBridge, vaultBridge } from '../js/graphql.js';
import { isDecimalChapter } from '../js/chapter-groups.js';
import { store } from '../js/state.js';
import { renderMangaView } from '../js/views/manga.js';
import { renderReaderView } from '../js/views/reader.js';
import {
    buildDisambiguatedSourceNames,
    extractChapterSummaryFromManga,
    formatOtherSourcesSummary,
    formatSearchChapterBadge,
    isBotOrRateLimitError,
    partitionSearchResults,
    renderBrowseView,
    resetBrowseSearchCache,
    resolveOtherDrawerOpen,
    selectTopMatchPerSource,
} from '../js/views/browse.js';
import {
    MAX_VISIBLE_CHAPTERS_PER_CARD,
    compareUpdateChapters,
    getCalendarDayInfo,
    getChapterUpdateMs,
    groupUpdatesByDayAndManga,
    renderUpdatesView,
} from '../js/views/updates.js';

const webuiRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const readSource = (relative) => fs.readFileSync(path.join(webuiRoot, relative), 'utf8');

const settle = async () => {
    for (let i = 0; i < 6; i += 1) await new Promise((resolve) => setImmediate(resolve));
};

function createStage(t) {
    const elements = new Map();
    const routes = [];
    const backing = new Map();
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
        resetBrowseSearchCache();
        for (const [name, desc] of originals) {
            if (desc) Object.defineProperty(globalThis, name, desc);
            else delete globalThis[name];
        }
    });
    t.mock.method(store, 'navigate', (hash) => { routes.push(hash); });
    t.mock.method(store, 'showToast', () => {});
    t.mock.method(vaultBridge, 'getStatus', async () => ({ ok: false }));

    const queryAllMap = new Map();
    const el = (key) => {
        if (!elements.has(key)) {
            elements.set(key, Object.assign(new EventTarget(), {
                innerHTML: '',
                value: '',
                textContent: '',
                disabled: false,
                hidden: false,
                style: {},
                dataset: {},
                classList: {
                    _set: new Set(),
                    toggle(cls, force) {
                        if (force === undefined) {
                            if (this._set.has(cls)) this._set.delete(cls);
                            else this._set.add(cls);
                        } else if (force) {
                            this._set.add(cls);
                        } else {
                            this._set.delete(cls);
                        }
                    },
                    add(cls) { this._set.add(cls); },
                    remove(cls) { this._set.delete(cls); },
                    contains(cls) { return this._set.has(cls); },
                },
                querySelector: el,
                querySelectorAll: (sel) => queryAllMap.get(sel) || [],
                setAttribute(k, v) { this[k] = v; },
                focus() {},
                setSelectionRange() {},
            }));
        }
        return elements.get(key);
    };
    const setQueryAll = (sel, list) => { queryAllMap.set(sel, list); };
    const fire = (key, type, extra = {}) => {
        const evt = new Event(type);
        Object.assign(evt, extra);
        el(key).dispatchEvent(evt);
    };
    const fireDelegated = (containerKey, matchSelector, dataset = {}) => {
        const matched = {
            dataset,
            getAttribute: (attr) => {
                const key = attr.replace(/^data-/, '').replace(/-([a-z])/g, (_, c) => c.toUpperCase());
                return dataset[key] ?? null;
            },
        };
        const target = {
            closest: (sel) => (sel === matchSelector ? matched : null),
        };
        const evt = new Event('click', { bubbles: true });
        Object.defineProperty(evt, 'target', { value: target });
        el(containerKey).dispatchEvent(evt);
    };
    return {
        el,
        setQueryAll,
        fire,
        fireDelegated,
        routes,
        track: (cleanup) => { cleanups.push(cleanup); return cleanup; },
    };
}

test('buildDisambiguatedSourceNames appends language tag only for duplicate names', () => {
    const map = buildDisambiguatedSourceNames([
        { source: { id: '1', name: 'MangaDex', lang: 'en' } },
        { source: { id: '2', name: 'mangadex', lang: 'pt-BR' } },
        { source: { id: '3', name: 'MangaDex', lang: 'all' } },
        { source: { id: '4', name: 'Inkwell', lang: 'en' } },
        { source: { id: '5', name: 'Archive', lang: 'localsourcelang' } },
    ]);
    assert.equal(map.get('1'), 'MangaDex (EN)');
    assert.equal(map.get('2'), 'mangadex (PT-BR)');
    assert.equal(map.get('3'), 'MangaDex (MULTI)');
    assert.equal(map.get('4'), 'Inkwell');
    assert.equal(map.get('5'), 'Archive');
});

test('partitionSearchResults groups matched, loading, errors, empty and respects visibility filter', () => {
    const results = [
        { source: { id: '1' }, status: 'done', mangas: [{ id: 10, hidden: false }, { id: 11, hidden: true }] },
        { source: { id: '2' }, status: 'loading', mangas: [] },
        { source: { id: '3' }, status: 'error', mangas: [], error: 'HTTP 403' },
        { source: { id: '4' }, status: 'done', mangas: [{ id: 12, hidden: true }] },
        { source: { id: '5' }, status: 'done', mangas: [] },
    ];
    const part = partitionSearchResults(results, (list) => list.filter((m) => !m.hidden));
    assert.deepEqual(part.matched.map((e) => e.source.id), ['1']);
    assert.deepEqual(part.matched[0].visibleMangas.map((m) => m.id), [10]);
    assert.deepEqual(part.loading.map((e) => e.source.id), ['2']);
    assert.deepEqual(part.errors.map((e) => e.source.id), ['3']);
    assert.deepEqual(part.empty.map((e) => e.source.id), ['4', '5']);
});

test('formatOtherSourcesSummary uses proper singular/plural and omits zero parts', () => {
    assert.equal(formatOtherSourcesSummary(2, 7), '9 other sources · 2 errors, 7 no match');
    assert.equal(formatOtherSourcesSummary(1, 0), '1 other source · 1 error');
    assert.equal(formatOtherSourcesSummary(0, 1), '1 other source · 1 no match');
    assert.equal(formatOtherSourcesSummary(0, 3), '3 other sources · 3 no match');
    assert.equal(formatOtherSourcesSummary(2, 0), '2 other sources · 2 errors');
});

test('resolveOtherDrawerOpen handles defaults, auto-open on 0 matches, and explicit lock', () => {
    assert.equal(resolveOtherDrawerOpen(null, { isSearching: true, matchedCount: 0, otherCount: 3 }), false);
    assert.equal(resolveOtherDrawerOpen(null, { isSearching: false, matchedCount: 1, otherCount: 3 }), false);
    assert.equal(resolveOtherDrawerOpen(null, { isSearching: false, matchedCount: 0, otherCount: 3 }), true);
    assert.equal(resolveOtherDrawerOpen(null, { isSearching: false, matchedCount: 0, otherCount: 0 }), false);
    assert.equal(resolveOtherDrawerOpen(true, { isSearching: false, matchedCount: 2, otherCount: 3 }), true);
    assert.equal(resolveOtherDrawerOpen(false, { isSearching: false, matchedCount: 0, otherCount: 3 }), false);
});

test('Global Search shows single progress bar while loading, collapsed drawer with matches, locked toggle, and XSS escaping', async (t) => {
    const s = createStage(t);
    const pending = new Map();
    const list = [
        { id: '1', name: 'Alpha', lang: 'en' },
        { id: '2', name: 'Alpha', lang: 'all' },
        { id: '3', name: 'Bad<Src>', lang: 'en' },
        { id: '4', name: 'EmptySrc', lang: 'en' },
    ];
    t.mock.method(api, 'getSources', async () => list);
    t.mock.method(api, 'getLibrary', async () => []);
    t.mock.method(api, 'fetchSourceManga', (sourceId) => new Promise((resolve, reject) => {
        pending.set(String(sourceId), { resolve, reject });
    }));

    s.track(await renderBrowseView(s.el('root'), { tab: 'sources' }));
    await settle();

    s.el('#global-search-input').value = 'solo';
    s.fire('#global-search-form', 'submit');
    await settle();

    // All 4 loading -> ONE compact progress bar, zero individual "Searching..." lines
    let html = s.el('#global-search-results').innerHTML;
    assert.match(html, /Searching 0 of 4 sources…/);
    assert.match(html, /class="progress-bar"/);
    assert.doesNotMatch(html, /Alpha · Searching/);
    assert.doesNotMatch(html, /browse-other-sources-drawer/);

    // Complete source 1 (match) and source 3 (error with XSS payload)
    pending.get('1').resolve({ mangas: [{ id: 101, title: 'Solo <b>Hit</b>' }] });
    pending.get('3').reject(new Error('<img src=x onerror=alert(1)> blocked'));
    await settle();

    html = s.el('#global-search-results').innerHTML;
    assert.match(html, /Searching 2 of 4 sources…/);
    assert.match(html, /Alpha \(EN\)/);
    assert.match(html, /Solo &lt;b&gt;Hit&lt;\/b&gt;/);
    assert.doesNotMatch(html, /<b>Hit<\/b>/);
    // Drawer collapsed by default because matched.length === 1
    assert.match(html, /aria-expanded="false"/);
    assert.match(html, /1 other source · 1 error/);

    // User clicks toggle to OPEN drawer -> stays locked open after remaining sources finish
    s.fireDelegated('#global-search-results', '[data-toggle-other-drawer]');
    html = s.el('#global-search-results').innerHTML;
    assert.match(html, /aria-expanded="true"/);

    pending.get('2').resolve({ mangas: [] });
    pending.get('4').resolve({ mangas: [] });
    await settle();

    html = s.el('#global-search-results').innerHTML;
    assert.doesNotMatch(html, /class="browse-search-progress"/);
    assert.match(html, /aria-expanded="true"/);
    assert.match(html, /3 other sources · 1 error, 2 no match/);
    // Errors appear before No matches; XSS escaped
    const errIdx = html.indexOf('Errors');
    const noMatchIdx = html.indexOf('No matches');
    assert.ok(errIdx > 0 && noMatchIdx > errIdx);
    assert.match(html, /Bad&lt;Src&gt;/);
    assert.match(html, /&lt;img src=x onerror=alert\(1\)&gt; blocked/);
    assert.doesNotMatch(html, /<img src=x/);
    assert.match(html, /data-open-source="2"/);
    assert.match(html, /Alpha \(MULTI\)/);

    // Clicking a drawer row opens that source in the source browser
    s.fireDelegated('#global-search-results', '[data-open-source]', { openSource: '4' });
    await settle();
    assert.equal(pending.has('4'), true);
    assert.match(s.el('#browse-tab-body').innerHTML, /EmptySrc/);
});

test('Global Search auto-expands other sources drawer when search finishes with zero matches', async (t) => {
    const s = createStage(t);
    t.mock.method(api, 'getSources', async () => [
        { id: '1', name: 'One', lang: 'en' },
        { id: '2', name: 'Two', lang: 'en' },
    ]);
    t.mock.method(api, 'getLibrary', async () => []);
    t.mock.method(api, 'fetchSourceManga', async (id) => {
        if (id === '1') throw new Error('Source down');
        return { mangas: [] };
    });

    s.track(await renderBrowseView(s.el('root'), { tab: 'sources', query: 'nothing' }));
    await settle();

    const html = s.el('#global-search-results').innerHTML;
    assert.match(html, /aria-expanded="true"/);
    assert.match(html, /2 other sources · 1 error, 1 no match/);
});

test('Migrate Search uses progress bar, collapsed drawer, and opens source on drawer row click', async (t) => {
    const s = createStage(t);
    const pending = new Map();
    const lib = [{ id: 50, title: 'Target Series', sourceId: '1', categories: { nodes: [] } }];
    const srcs = [
        { id: '1', name: 'Origin', displayName: 'Origin', lang: 'en' },
        { id: '2', name: 'Mirror', displayName: 'Mirror', lang: 'en' },
        { id: '3', name: 'Mirror', displayName: 'Mirror', lang: 'all' },
        { id: '4', name: 'Broken', displayName: 'Broken', lang: 'en' },
    ];
    t.mock.method(api, 'getSources', async () => srcs);
    t.mock.method(api, 'getLibrary', async () => lib);
    t.mock.method(api, 'fetchSourceManga', (sourceId, type) => {
        if (type === 'POPULAR') return Promise.resolve({ mangas: [] });
        return new Promise((resolve, reject) => {
            pending.set(String(sourceId), { resolve, reject });
        });
    });

    s.track(await renderBrowseView(s.el('root'), { tab: 'migrate' }));
    await settle();

    s.el('#migrate-query-input').value = 'Target Series';
    // Simulate selecting manga via migrate button
    const fakeBtn = Object.assign(new EventTarget(), { dataset: { migrateManga: '50' } });
    s.setQueryAll('[data-migrate-manga]', [fakeBtn]);
    // Re-render migrate tab with the mock button list wired? No, bind occurred on render.
    // Instead, re-open migrate tab with queryAll set before renderBrowseView.
    s.setQueryAll('[data-migrate-manga]', []);

    const s2 = createStage(t);
    const pending2 = new Map();
    const migrateBtn = Object.assign(new EventTarget(), { dataset: { migrateManga: '50' } });
    s2.setQueryAll('[data-migrate-manga]', [migrateBtn]);
    t.mock.method(api, 'getSources', async () => srcs);
    t.mock.method(api, 'getLibrary', async () => lib);
    t.mock.method(api, 'fetchSourceManga', (sourceId, type) => {
        if (type === 'POPULAR') return Promise.resolve({ mangas: [{ id: 88, title: 'Popular Hit' }] });
        return new Promise((resolve, reject) => {
            pending2.set(String(sourceId), { resolve, reject });
        });
    });
    s2.track(await renderBrowseView(s2.el('root'), { tab: 'migrate' }));
    await settle();

    migrateBtn.dispatchEvent(new Event('click'));
    await settle();

    let html = s2.el('#migrate-results').innerHTML;
    assert.match(html, /Searching 0 of 3 sources…/);
    assert.doesNotMatch(html, /Mirror · Searching/);

    pending2.get('2').resolve({ mangas: [{ id: 201, title: 'Match Title' }] });
    pending2.get('3').resolve({ mangas: [] });
    pending2.get('4').reject(new Error('HTTP 500'));
    await settle();

    html = s2.el('#migrate-results').innerHTML;
    assert.match(html, /Mirror \(EN\)/);
    assert.match(html, /Match Title/);
    assert.match(html, /aria-expanded="false"/);
    assert.match(html, /2 other sources · 1 error, 1 no match/);

    s2.fireDelegated('#migrate-results', '[data-toggle-other-drawer]');
    html = s2.el('#migrate-results').innerHTML;
    assert.match(html, /aria-expanded="true"/);
    assert.match(html, /Mirror \(MULTI\)/);
    assert.match(html, /data-open-source="3"/);

    // Clicking drawer row switches to Sources tab and opens source 3
    s2.fireDelegated('#migrate-results', '[data-open-source]', { openSource: '3' });
    await settle();
    assert.match(s2.el('#browse-tab-body').innerHTML, /Mirror/);
    assert.match(s2.el('#browse-tab-body').innerHTML, /Popular Hit/);
});

test('RECENT_UPDATES_QUERY orders by UPLOAD_DATE DESC and filters inLibrary', () => {
    const graphqlSrc = readSource('js/graphql.js');
    assert.match(
        graphqlSrc,
        /chapters\(orderBy:\s*UPLOAD_DATE,\s*orderByType:\s*DESC,\s*first:\s*\$first,\s*filter:\s*\{\s*inLibrary:\s*\{\s*equalTo:\s*true\s*\}\s*\}\)/,
    );
});

test('getChapterUpdateMs prefers uploadDate and falls back to fetchedAt', () => {
    assert.equal(getChapterUpdateMs({ uploadDate: 1700000000, fetchedAt: 1800000000 }), 1700000000000);
    assert.equal(getChapterUpdateMs({ uploadDate: 0, fetchedAt: 1800000000 }), 1800000000000);
    assert.equal(getChapterUpdateMs({ uploadDate: null, fetchedAt: 1800000000000 }), 1800000000000);
    assert.equal(getChapterUpdateMs({ uploadDate: 0, fetchedAt: 0 }), 0);
});

test('getCalendarDayInfo formats Today, Yesterday, older weekdays, and different years', () => {
    const now = new Date(2026, 11, 30, 15, 0, 0).getTime(); // Wed, Dec 30, 2026
    assert.deepEqual(getCalendarDayInfo(new Date(2026, 11, 30, 9, 0, 0).getTime(), now), {
        key: '2026-12-30',
        label: 'Today · Dec 30',
        shortLabel: 'Today · Dec 30',
    });
    assert.deepEqual(getCalendarDayInfo(new Date(2026, 11, 29, 22, 0, 0).getTime(), now), {
        key: '2026-12-29',
        label: 'Yesterday · Dec 29',
        shortLabel: 'Dec 29',
    });
    assert.deepEqual(getCalendarDayInfo(new Date(2026, 11, 27, 12, 0, 0).getTime(), now), {
        key: '2026-12-27',
        label: 'Sun, Dec 27',
        shortLabel: 'Dec 27',
    });
    assert.deepEqual(getCalendarDayInfo(new Date(2025, 11, 27, 12, 0, 0).getTime(), now), {
        key: '2025-12-27',
        label: 'Sat, Dec 27, 2025',
        shortLabel: 'Dec 27, 2025',
    });
    assert.deepEqual(getCalendarDayInfo(0, now), {
        key: 'earlier',
        label: 'Earlier',
        shortLabel: 'Earlier',
    });
});

test('compareUpdateChapters and groupUpdatesByDayAndManga sort by uploadDate desc and tie-break', () => {
    const now = new Date(2026, 11, 30, 15, 0, 0).getTime();
    const todayTs = new Date(2026, 11, 30, 10, 0, 0).getTime();
    const ydayTs = new Date(2026, 11, 29, 10, 0, 0).getTime();

    const chapters = [
        { id: 1, chapterNumber: 1, sourceOrder: 1, uploadDate: ydayTs, fetchedAt: todayTs, manga: { id: 10, title: 'A' } },
        { id: 2, chapterNumber: 5, sourceOrder: 1, uploadDate: todayTs, fetchedAt: ydayTs, manga: { id: 10, title: 'A' } },
        { id: 3, chapterNumber: 5, sourceOrder: 3, uploadDate: todayTs, fetchedAt: ydayTs, manga: { id: 10, title: 'A' } },
        { id: 4, chapterNumber: 6, sourceOrder: 1, uploadDate: todayTs, fetchedAt: ydayTs, manga: { id: 10, title: 'A' } },
        { id: 5, chapterNumber: 2, sourceOrder: 1, uploadDate: 0, fetchedAt: todayTs - 1000, manga: { id: 20, title: 'B' } },
    ];
    const sorted = chapters.slice().sort(compareUpdateChapters);
    assert.deepEqual(sorted.map((c) => c.id), [4, 3, 2, 5, 1]);

    const grouped = groupUpdatesByDayAndManga(chapters, now);
    assert.equal(grouped.length, 2);
    assert.equal(grouped[0].key, '2026-12-30');
    assert.equal(grouped[0].chapterCount, 4);
    assert.equal(grouped[0].mangaGroups.length, 2);
    assert.deepEqual(grouped[0].mangaGroups[0].chapters.map((c) => c.id), [4, 3, 2]);
    assert.equal(grouped[1].key, '2026-12-29');
    assert.equal(grouped[1].chapterCount, 1);
});

test('Updates view omits redundant h1, renders date-jump strip, groups per manga with 3-chapter cap and expand toggle', async (t) => {
    const s = createStage(t);
    const now = Date.now();
    const todayInfo = getCalendarDayInfo(now, now);
    const ydayMs = now - 86400000;
    const ydayInfo = getCalendarDayInfo(ydayMs, now);
    const mangaA = { id: 10, title: 'Manga <A>', inLibrary: true, thumbnailUrl: '/api/v1/manga/10/thumbnail' };
    const mangaB = { id: 20, title: 'Manga B', inLibrary: true, thumbnailUrl: '' };

    assert.equal(MAX_VISIBLE_CHAPTERS_PER_CARD, 3);
    t.mock.method(api, 'getRecentUpdates', async () => [
        { id: 1, name: 'Ch 1', chapterNumber: 1, sourceOrder: 1, uploadDate: now - 1000, isRead: false, isDownloaded: false, manga: mangaA },
        { id: 2, name: 'Ch 2', chapterNumber: 2, sourceOrder: 2, uploadDate: now - 1000, isRead: false, isDownloaded: true, manga: mangaA },
        { id: 3, name: 'Ch 3', chapterNumber: 3, sourceOrder: 3, uploadDate: now - 1000, isRead: true, isDownloaded: false, manga: mangaA },
        { id: 4, name: 'Ch 4', chapterNumber: 4, sourceOrder: 4, uploadDate: now - 1000, isRead: false, isDownloaded: false, manga: mangaA },
        { id: 5, name: 'Ch 5', chapterNumber: 5, sourceOrder: 5, uploadDate: now - 1000, isRead: false, isDownloaded: false, manga: mangaA },
        { id: 6, name: 'Special <X>', chapterNumber: 1, sourceOrder: 1, uploadDate: ydayMs, isRead: false, isDownloaded: false, manga: mangaB },
    ]);
    t.mock.method(api, 'getLibrary', async () => [
        {
            ...mangaB,
            lastReadChapter: { id: 6, chapterNumber: 1, lastReadAt: ydayMs, pageCount: 10, lastPageRead: 2 },
        },
    ]);
    t.mock.method(api, 'getLibraryUpdateStatus', async () => ({ isRunning: false, totalJobs: 0, finishedJobs: 0 }));

    s.track(await renderUpdatesView(s.el('root')));
    await settle();

    // Header has no redundant <h1>Updates</h1> and has accessible label
    const headerHtml = s.el('root').innerHTML;
    assert.doesNotMatch(headerHtml, /<h1>Updates<\/h1>/);
    assert.match(headerHtml, /aria-label="Updates and History"/);

    // Body has date-jump strip, per-manga grouping, XSS escaping, and 3-chapter cap
    let bodyHtml = s.el('#updates-body').innerHTML;
    assert.match(bodyHtml, /class="updates-date-strip"/);
    assert.match(bodyHtml, new RegExp(`data-jump-day="${todayInfo.key}"`));
    assert.match(bodyHtml, new RegExp(`data-jump-day="${ydayInfo.key}"`));
    assert.match(bodyHtml, new RegExp(`id="updates-day-${todayInfo.key}"`));
    assert.match(bodyHtml, /Manga &lt;A&gt;/);
    assert.doesNotMatch(bodyHtml, /Manga <A>/);
    assert.match(bodyHtml, /Special &lt;X&gt;/);
    assert.match(bodyHtml, /Ch 5/);
    assert.match(bodyHtml, /Ch 4/);
    assert.match(bodyHtml, /Ch 3/);
    assert.doesNotMatch(bodyHtml, /Ch 2/);
    assert.doesNotMatch(bodyHtml, /Ch 1/);
    assert.match(bodyHtml, /Show 2 more chapters/);
    // Manga A title appears once in its day card
    assert.equal((bodyHtml.match(/class="browse-row-title update-manga-title"/g) || []).length, 2);

    // Test jump-day smooth scroll, expand/collapse toggle, and History tab via delegated clicks
    let scrolled = false;
    const targetSection = {
        id: `updates-day-${ydayInfo.key}`,
        scrollIntoView(opts) { scrolled = opts?.behavior === 'smooth'; },
    };
    const historyTabBtn = Object.assign(new EventTarget(), {
        dataset: { tab: 'history' },
        classList: { toggle() {} },
        setAttribute() {},
    });
    const s2 = createStage(t);
    s2.setQueryAll('.updates-day-section', [targetSection]);
    s2.setQueryAll('.pill-tab', [historyTabBtn]);

    s2.track(await renderUpdatesView(s2.el('root')));
    await settle();

    s2.fireDelegated('#updates-body', '[data-jump-day]', { jumpDay: ydayInfo.key });
    assert.equal(scrolled, true);

    s2.fireDelegated('#updates-body', '[data-toggle-manga-group]', { toggleMangaGroup: `${todayInfo.key}|10` });
    bodyHtml = s2.el('#updates-body').innerHTML;
    assert.match(bodyHtml, /Ch 1/);
    assert.match(bodyHtml, /Ch 2/);
    assert.match(bodyHtml, /Show less/);

    // Collapse back
    s2.fireDelegated('#updates-body', '[data-toggle-manga-group]', { toggleMangaGroup: `${todayInfo.key}|10` });
    bodyHtml = s2.el('#updates-body').innerHTML;
    assert.doesNotMatch(bodyHtml, /Ch 1/);
    assert.match(bodyHtml, /Show 2 more chapters/);

    // History tab uses calendar day headers
    historyTabBtn.dispatchEvent(new Event('click'));
    const histHtml = s2.el('#updates-body').innerHTML;
    assert.match(histHtml, new RegExp(ydayInfo.label.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')));
    assert.match(histHtml, /Manga B/);
});

test('isDecimalChapter identifies fractional chapter numbers and name fallbacks', () => {
    assert.equal(isDecimalChapter({ chapterNumber: 0, name: 'Prologue' }), false);
    assert.equal(isDecimalChapter({ chapterNumber: 1.0, name: 'Chapter 1' }), false);
    assert.equal(isDecimalChapter({ chapterNumber: 2.0, name: 'Chapter 2' }), false);
    assert.equal(isDecimalChapter({ chapterNumber: 0.5, name: 'Chapter 0.5' }), true);
    assert.equal(isDecimalChapter({ chapterNumber: 1.1, name: 'Chapter 1.1' }), true);
    assert.equal(isDecimalChapter({ chapterNumber: 1.5, name: 'Chapter 1.5' }), true);
    assert.equal(isDecimalChapter({ chapterNumber: 2.9, name: 'Chapter 2.9' }), true);
    assert.equal(isDecimalChapter({ chapterNumber: -1.0, name: 'Chapter 1.2' }), true);
    assert.equal(isDecimalChapter({ chapterNumber: -1.0, name: 'Ch. 2.5' }), true);
    assert.equal(isDecimalChapter({ chapterNumber: -1.0, name: 'Ep. 3.1' }), true);
    assert.equal(isDecimalChapter({ chapterNumber: -1.0, name: 'Chapter 2' }), false);
    assert.equal(isDecimalChapter({ chapterNumber: -1.0, name: 'Vol. 1.5 Extra' }), false);
    assert.equal(isDecimalChapter({ chapterNumber: -1.0, name: 'Prologue' }), false);
});

test('state.js persists updatesHideDecimalChapters and per-manga decimal filter safely', (t) => {
    createStage(t);
    assert.equal(store.getAppSettings().updatesHideDecimalChapters, false);
    assert.equal(store.setAppSettings({ updatesHideDecimalChapters: true }).updatesHideDecimalChapters, true);
    assert.equal(store.getAppSettings().updatesHideDecimalChapters, true);

    assert.equal(store.isDecimalChaptersHidden(42), false);
    assert.equal(store.setDecimalChaptersHidden(42, true), true);
    assert.equal(store.isDecimalChaptersHidden(42), true);
    assert.equal(store.isDecimalChaptersHidden('42'), true);
    assert.equal(store.isDecimalChaptersHidden(99), false);
    assert.equal(store.setDecimalChaptersHidden(42, false), false);
    assert.equal(store.isDecimalChaptersHidden(42), false);

    // Corrupt JSON does not throw and resolves to false
    globalThis.localStorage.setItem('tachimeowmi.hideDecimalChapters.v1', '{not json');
    assert.equal(store.isDecimalChaptersHidden(42), false);
});

test('Manga page Hide decimals chip filters chapters alongside active filter and skips decimals in Next Unread', async (t) => {
    const s = createStage(t);
    t.mock.method(api, 'getManga', async () => ({
        id: 77,
        title: 'Split Series',
        description: 'Desc',
        initialized: true,
        inLibrary: true,
        sourceId: '5',
        url: '/split',
        meta: [],
        chapters: {
            nodes: [
                { id: 1, name: 'Chapter 1', chapterNumber: 1, sourceOrder: 1, isRead: true, url: '/c1' },
                { id: 2, name: 'Chapter 1.1', chapterNumber: 1.1, sourceOrder: 2, isRead: false, url: '/c1-1' },
                { id: 3, name: 'Chapter 1.2', chapterNumber: 1.2, sourceOrder: 3, isRead: false, url: '/c1-2' },
                { id: 4, name: 'Chapter 2', chapterNumber: 2, sourceOrder: 4, isRead: false, url: '/c2' },
            ],
        },
    }));
    t.mock.method(api, 'getCategories', async () => []);
    t.mock.method(api, 'getTrackers', async () => []);
    t.mock.method(syncBridge, 'getStatus', async () => ({ available: false, isSignedIn: false }));
    t.mock.method(driveBridge, 'getMangaBackups', async () => ({ ok: false, chapters: [] }));

    s.track(await renderMangaView(s.el('root'), { id: 77 }));
    await settle();

    // Initially decimals shown and Next Unread points at Ch 1.1
    assert.match(s.el('#manga-chapter-list').innerHTML, /Chapter 1\.1/);
    assert.match(s.el('root').innerHTML, /Next Unread \(Ch\. 1\.1\)/);

    // Activate Unread filter chip first, then toggle Hide decimals independently
    s.fireDelegated('#manga-ch-filters', '[data-cf]', { cf: 'unread' });
    s.fireDelegated('#manga-ch-filters', '#manga-hide-decimals-chip');
    assert.equal(store.isDecimalChaptersHidden(77), true);
    const filteredHtml = s.el('#manga-chapter-list').innerHTML;
    assert.doesNotMatch(filteredHtml, /Chapter 1\.1/);
    assert.doesNotMatch(filteredHtml, /Chapter 1\.2/);
    assert.doesNotMatch(filteredHtml, />Chapter 1</); // Unread filter preserved!
    assert.match(filteredHtml, /Chapter 2/);
    assert.match(s.el('root').innerHTML, /aria-pressed="true"/);
    assert.match(s.el('root').innerHTML, /Next Unread \(Ch\. 2\)/);
});

test('Reader drawer Hide decimals toggle skips decimals in Next/Prev and pins open decimal chapter', async (t) => {
    const chapters = [
        { id: 10, name: 'Chapter 1', chapterNumber: 1, sourceOrder: 1, isDownloaded: true },
        { id: 11, name: 'Chapter 2', chapterNumber: 2, sourceOrder: 2, isDownloaded: true },
        { id: 12, name: 'Chapter 2.1', chapterNumber: 2.1, sourceOrder: 3, isDownloaded: true },
        { id: 13, name: 'Chapter 2.9', chapterNumber: 2.9, sourceOrder: 4, isDownloaded: true },
        { id: 14, name: 'Chapter 3', chapterNumber: 3, sourceOrder: 5, isDownloaded: true },
    ];
    const s = createStage(t);
    t.mock.method(api, 'getManga', async () => ({ id: 88, title: 'Reader Split', chapters, meta: [] }));
    t.mock.method(api, 'fetchChapterPages', async () => ({ pages: ['/p1.png', '/p2.png'] }));
    t.mock.method(api, 'updateChapter', async () => {});
    t.mock.method(api, 'updateChapters', async () => {});

    s.track(await renderReaderView(s.el('root'), { mangaId: 88, chapterId: 11 }));
    await settle();

    // Open Chapters drawer and click Hide decimals
    s.fire('#reader-chapters-btn', 'click');
    let drawerHtml = s.el('#reader-drawer-slot').innerHTML;
    assert.match(drawerHtml, /id="reader-hide-decimals-btn" aria-pressed="false"/);
    assert.match(drawerHtml, /Chapter 2\.1/);

    s.fire('#reader-hide-decimals-btn', 'click');
    assert.equal(store.isDecimalChaptersHidden(88), true);
    drawerHtml = s.el('#reader-drawer-slot').innerHTML;
    assert.match(drawerHtml, /id="reader-hide-decimals-btn" aria-pressed="true"/);
    assert.doesNotMatch(drawerHtml, /Chapter 2\.1/);
    assert.doesNotMatch(drawerHtml, /Chapter 2\.9/);
    assert.match(drawerHtml, /Chapter 3/);

    // Next skips 2.1 and 2.9 straight to Chapter 3 (id 14)
    s.fire('#reader-next-ch', 'click');
    assert.deepEqual(s.routes, ['#reader/88/14']);

    // Opening a decimal chapter directly keeps it pinned even when hide decimals is ON
    const s2 = createStage(t);
    store.setDecimalChaptersHidden(88, true);
    t.mock.method(api, 'getManga', async () => ({ id: 88, title: 'Reader Split', chapters, meta: [] }));
    t.mock.method(api, 'fetchChapterPages', async () => ({ pages: ['/p1.png', '/p2.png'] }));
    t.mock.method(api, 'updateChapter', async () => {});
    t.mock.method(api, 'updateChapters', async () => {});

    s2.track(await renderReaderView(s2.el('root'), { mangaId: 88, chapterId: 12 }));
    await settle();
    s2.fire('#reader-chapters-btn', 'click');
    assert.match(s2.el('#reader-drawer-slot').innerHTML, /Chapter 2\.1/);
    // Prev skips to whole Ch 2 (11), Next skips 2.9 straight to whole Ch 3 (14)
    s2.fire('#reader-prev-ch', 'click');
    s2.fire('#reader-next-ch', 'click');
    assert.deepEqual(s2.routes, ['#reader/88/11', '#reader/88/14']);
});

test('Updates Hide decimals toggle filters globally, honors per-manga setting, and hides on History tab', async (t) => {
    const s = createStage(t);
    const now = Date.now();
    store.setDecimalChaptersHidden(20, true);
    const historyTabBtn = Object.assign(new EventTarget(), {
        dataset: { tab: 'history' },
        classList: { toggle() {} },
        setAttribute() {},
    });
    s.setQueryAll('.pill-tab', [historyTabBtn]);
    t.mock.method(api, 'getRecentUpdates', async () => [
        { id: 1, name: 'Ch 1', chapterNumber: 1, uploadDate: now, manga: { id: 10, title: 'Alpha', inLibrary: true } },
        { id: 2, name: 'Ch 1.5', chapterNumber: 1.5, uploadDate: now - 1000, manga: { id: 10, title: 'Alpha', inLibrary: true } },
        { id: 3, name: 'Ch 2.1', chapterNumber: 2.1, uploadDate: now - 2000, manga: { id: 20, title: 'Beta', inLibrary: true } },
        { id: 4, name: 'Ch 2', chapterNumber: 2, uploadDate: now - 3000, manga: { id: 20, title: 'Beta', inLibrary: true } },
    ]);
    t.mock.method(api, 'getLibrary', async () => []);
    t.mock.method(api, 'getLibraryUpdateStatus', async () => ({ isRunning: false, totalJobs: 0, finishedJobs: 0 }));

    s.track(await renderUpdatesView(s.el('root')));
    await settle();

    // Beta (20) has per-manga hide decimals ON, Alpha (10) does not
    let bodyHtml = s.el('#updates-body').innerHTML;
    assert.match(bodyHtml, /Ch 1\.5/);
    assert.doesNotMatch(bodyHtml, /Ch 2\.1/);
    assert.match(bodyHtml, /Ch 2/);

    // Global Hide decimals toggle hides Alpha's 1.5 too and persists setting
    s.fire('#updates-hide-decimals-btn', 'click');
    assert.equal(store.getAppSettings().updatesHideDecimalChapters, true);
    bodyHtml = s.el('#updates-body').innerHTML;
    assert.doesNotMatch(bodyHtml, /Ch 1\.5/);
    assert.doesNotMatch(bodyHtml, /Ch 2\.1/);
    assert.match(bodyHtml, /Ch 1/);
    assert.match(bodyHtml, /Ch 2/);

    // Hidden on History tab
    historyTabBtn.dispatchEvent(new Event('click'));
    assert.equal(s.el('#updates-hide-decimals-btn').hidden, true);
});

test('extractChapterSummaryFromManga handles DB fields, -1 unnumbered chapters, and empty entries', () => {
    assert.equal(extractChapterSummaryFromManga(null), null);
    assert.equal(extractChapterSummaryFromManga({ id: 1, title: 'Empty', chapters: { totalCount: 0 } }), null);

    const full = extractChapterSummaryFromManga({
        id: 2,
        chapters: { totalCount: 214 },
        highestNumberedChapter: { id: 9, name: 'Ch. 214', chapterNumber: 214.0 },
        latestUploadedChapter: { id: 10, name: 'Special Extra', chapterNumber: -1, uploadDate: 1700000000 },
    });
    assert.deepEqual(full, {
        totalCount: 214,
        latestChapterNumber: 214,
        latestChapterName: 'Special Extra',
        latestUploadDate: 1700000000000,
    });

    const unnumbered = extractChapterSummaryFromManga({
        id: 3,
        chapters: { totalCount: 5 },
        highestNumberedChapter: { id: 1, name: 'Oneshot', chapterNumber: -1 },
        latestUploadedChapter: { id: 2, name: 'Part 5', chapterNumber: -1, uploadDate: '1700000000000' },
    });
    assert.deepEqual(unnumbered, {
        totalCount: 5,
        latestChapterNumber: null,
        latestChapterName: 'Part 5',
        latestUploadDate: 1700000000000,
    });
});

test('formatSearchChapterBadge formats pill, meta, ariaLabel, and decimals cleanly', () => {
    const now = 1700000000000 + (2 * 86400000);
    assert.equal(formatSearchChapterBadge(null, now), null);
    assert.equal(formatSearchChapterBadge({ totalCount: 0, latestChapterNumber: null, latestUploadDate: 0 }, now), null);

    assert.deepEqual(
        formatSearchChapterBadge({ totalCount: 214, latestChapterNumber: 214.0, latestUploadDate: 1700000000000 }, now),
        {
            pillText: 'Ch. 214',
            metaText: '214 ch · 2d ago',
            ariaLabel: 'Latest Ch. 214, 214 chapters, updated 2d ago',
        },
    );
    assert.deepEqual(
        formatSearchChapterBadge({ totalCount: 143, latestChapterNumber: 142.5, latestUploadDate: 0 }, now),
        {
            pillText: 'Ch. 142.5',
            metaText: '143 ch',
            ariaLabel: 'Latest Ch. 142.5, 143 chapters',
        },
    );
    assert.deepEqual(
        formatSearchChapterBadge({ totalCount: 12, latestChapterNumber: null, latestUploadDate: 0 }, now),
        {
            pillText: '12 ch',
            metaText: '12 ch',
            ariaLabel: '12 chapters',
        },
    );
    assert.deepEqual(
        formatSearchChapterBadge({ totalCount: 0, latestChapterNumber: null, latestUploadDate: 1700000000000 }, now),
        {
            pillText: '',
            metaText: 'Updated 2d ago',
            ariaLabel: 'updated 2d ago',
        },
    );
});

test('selectTopMatchPerSource ranks exact > startsWith > all tokens > overlap > first visible', () => {
    const picks = selectTopMatchPerSource([
        {
            source: { id: '1', name: 'SrcOne' },
            visibleMangas: [
                { id: 1, title: 'Solo Leveling: Ragnarok' },
                { id: 2, title: 'Leveling Solo Side' },
                { id: 3, title: 'Solo Leveling' },
            ],
        },
        {
            source: { id: '2', name: 'SrcTwo' },
            visibleMangas: [
                { id: 10, title: 'The Great Solo Leveling Story' },
                { id: 11, title: 'Solo Leveling Reborn' },
            ],
        },
        {
            source: { id: '3', name: 'SrcThree' },
            visibleMangas: [
                { id: 20, title: 'Solo Adventure' },
                { id: 21, title: 'My Leveling Solo Guide' },
            ],
        },
        {
            source: { id: '4', name: 'SrcFour' },
            visibleMangas: [
                { id: 30, title: 'Solo First' },
                { id: 31, title: 'Solo Second' },
            ],
        },
    ], 'solo leveling');

    assert.deepEqual(picks.map((p) => [p.sourceId, p.manga.id]), [
        ['1', 3],  // exact normalized match
        ['2', 11], // startsWith beats all tokens
        ['3', 21], // all tokens beats partial overlap
        ['4', 30], // tie broken by first visible result
    ]);
});

test('isBotOrRateLimitError detects rate-limit and bot-protection errors only', () => {
    assert.equal(isBotOrRateLimitError(new Error('HTTP 429 Too Many Requests')), true);
    assert.equal(isBotOrRateLimitError(new Error('Request failed with status 403')), true);
    assert.equal(isBotOrRateLimitError(new Error('Service Unavailable 503')), true);
    assert.equal(isBotOrRateLimitError('Cloudflare challenge triggered'), true);
    assert.equal(isBotOrRateLimitError('DDoS-Guard protection'), true);
    assert.equal(isBotOrRateLimitError('Rate limit exceeded'), true);
    assert.equal(isBotOrRateLimitError('Please solve CAPTCHA'), true);
    assert.equal(isBotOrRateLimitError('Access denied'), true);
    assert.equal(isBotOrRateLimitError(new Error('HTTP 404 Not Found')), false);
    assert.equal(isBotOrRateLimitError(new Error('HTTP 500 Internal Server Error')), false);
    assert.equal(isBotOrRateLimitError(new Error('Network timeout')), false);
});

test('graphql fetchSourceManga requests DB chapter fields and fetchMangaChaptersSummary normalizes fallback chapters', async (t) => {
    const graphqlSrc = readSource('js/graphql.js');
    const fetchBlocks = graphqlSrc.match(/highestNumberedChapter \{ id name chapterNumber \}/g) || [];
    assert.ok(fetchBlocks.length >= 4, 'Expected DB chapter summary fields on all fetchSourceManga queries and fetchMangaChaptersSummary');
    assert.match(graphqlSrc, /async fetchMangaChaptersSummary\(id\)/);

    const origFetch = globalThis.fetch;
    t.after(() => { globalThis.fetch = origFetch; });
    globalThis.fetch = async () => ({
        ok: true,
        status: 200,
        headers: { get: () => 'application/json' },
        json: async () => ({
            data: {
                fetchMangaAndChapters: {
                    manga: {
                        id: 55,
                        chapters: { totalCount: 0 },
                        latestUploadedChapter: null,
                        highestNumberedChapter: { id: 1, name: 'Extra', chapterNumber: -1 },
                    },
                    chapters: [
                        { id: 1, name: 'Oneshot', chapterNumber: -1, uploadDate: 1700000000 },
                        { id: 2, name: 'Ch. 12.5', chapterNumber: 12.5, uploadDate: '1700086400000' },
                        { id: 3, name: 'Ch. 8', chapterNumber: 8, uploadDate: 1699900000000 },
                    ],
                },
            },
        }),
    });

    const summary = await api.fetchMangaChaptersSummary(55);
    assert.deepEqual(summary, {
        totalCount: 3,
        latestChapterNumber: 12.5,
        latestChapterName: 'Ch. 12.5',
        latestUploadDate: 1700086400000,
    });
});

test('Global Search caps concurrency at 4 in flight across 6 sources and uses decoding=async', async (t) => {
    const s = createStage(t);
    const pending = [];
    let inFlight = 0;
    let maxInFlight = 0;
    const sources = Array.from({ length: 6 }, (_, i) => ({ id: String(i + 1), name: `Source ${i + 1}`, lang: 'en', iconUrl: `/icon/${i + 1}.png` }));

    t.mock.method(api, 'getSources', async () => sources);
    t.mock.method(api, 'getLibrary', async () => []);
    t.mock.method(api, 'fetchSourceManga', (sourceId) => new Promise((resolve) => {
        inFlight += 1;
        maxInFlight = Math.max(maxInFlight, inFlight);
        pending.push({
            sourceId: String(sourceId),
            done: () => {
                inFlight -= 1;
                resolve({ mangas: [{ id: Number(sourceId) * 10, title: `Hit ${sourceId}`, thumbnailUrl: `/c/${sourceId}.jpg` }] });
            },
        });
    }));

    s.track(await renderBrowseView(s.el('root'), { tab: 'sources' }));
    await settle();
    assert.match(s.el('#browse-tab-body').innerHTML, /decoding="async"/);

    s.el('#global-search-input').value = 'hero';
    s.fire('#global-search-form', 'submit');
    await settle();

    // Only 4 started while none have resolved
    assert.equal(pending.length, 4);
    assert.equal(inFlight, 4);
    assert.equal(maxInFlight, 4);

    // Resolve first two -> next two should start
    pending.shift().done();
    pending.shift().done();
    await settle();
    assert.equal(pending.length, 4);
    assert.equal(maxInFlight, 4);

    // Finish remaining
    while (pending.length > 0) pending.shift().done();
    await settle();
    assert.equal(maxInFlight, 4);
    assert.match(s.el('#global-search-results').innerHTML, /Hit 6/);
    assert.match(s.el('#global-search-results').innerHTML, /decoding="async"/);
});

test('Global Search Back-navigation cache restores without re-fetching and Clear resets it', async (t) => {
    const s = createStage(t);
    let searchCalls = 0;
    t.mock.method(api, 'getSources', async () => [
        { id: '1', name: 'Alpha', lang: 'en' },
        { id: '2', name: 'Beta', lang: 'en' },
    ]);
    t.mock.method(api, 'getLibrary', async () => []);
    t.mock.method(api, 'fetchSourceManga', async (id) => {
        searchCalls += 1;
        return { mangas: [{ id: Number(id) * 100, title: `Result ${id}` }] };
    });

    const cleanup1 = await renderBrowseView(s.el('root'), { tab: 'sources', query: 'frieren' });
    await settle();
    assert.equal(searchCalls, 2);
    assert.match(s.el('#global-search-results').innerHTML, /Result 1/);
    cleanup1();

    // Reopen without query -> restores cached search immediately with zero new fetches
    const cleanup2 = await renderBrowseView(s.el('root'), { tab: 'sources' });
    await settle();
    assert.equal(searchCalls, 2);
    assert.match(s.el('#browse-tab-body').innerHTML, /id="global-search-input"[^>]*value="frieren"/);
    assert.match(s.el('#global-search-results').innerHTML, /Result 1/);
    assert.match(s.el('#global-search-results').innerHTML, /Result 2/);
    cleanup2();

    // Reopen with same query (case-insensitive) -> still restores without re-fetching
    const cleanup3 = await renderBrowseView(s.el('root'), { tab: 'sources', query: 'FRIEREN' });
    await settle();
    assert.equal(searchCalls, 2);
    assert.match(s.el('#global-search-results').innerHTML, /Result 1/);

    // Clear resets cache so reopening has empty results
    s.fire('#global-search-clear', 'click');
    await settle();
    assert.match(s.el('#browse-tab-body').innerHTML, /<div id="global-search-results" class="browse-global-results"><\/div>/);
    cleanup3();

    const cleanup4 = await renderBrowseView(s.el('root'), { tab: 'sources' });
    await settle();
    assert.match(s.el('#browse-tab-body').innerHTML, /<div id="global-search-results" class="browse-global-results"><\/div>/);
    assert.equal(searchCalls, 2);
    cleanup4();
});

test('Option A Check latest chapters checks top match per source, skips cached, cools down on 429, cancels, and supports per-card check', async (t) => {
    const s = createStage(t);
    const checkedIds = [];
    const callTimes = [];
    const now = Date.now();
    t.mock.method(api, 'getSources', async () => [
        { id: '1', name: 'SourceA', lang: 'en' },
        { id: '2', name: 'SourceB', lang: 'en' },
        { id: '3', name: 'SourceC', lang: 'en' },
        { id: '4', name: 'CachedSrc', lang: 'en' },
    ]);
    t.mock.method(api, 'getLibrary', async () => []);
    t.mock.method(api, 'fetchSourceManga', async (id) => {
        if (id === '1') {
            return {
                mangas: [
                    { id: 101, sourceId: '1', url: '/a-side', title: 'Dandadan Side' },
                    { id: 102, sourceId: '1', url: '/a-main', title: 'Dandadan' },
                ],
            };
        }
        if (id === '2') {
            return { mangas: [{ id: 201, sourceId: '2', url: '/b-main', title: 'Dandadan' }] };
        }
        if (id === '3') {
            return { mangas: [{ id: 301, sourceId: '3', url: '/c-main', title: 'Dandadan' }] };
        }
        return {
            mangas: [{
                id: 401,
                sourceId: '4',
                url: '/d-main',
                title: 'Dandadan',
                chapters: { totalCount: 99 },
                highestNumberedChapter: { id: 9, name: 'Ch. 99', chapterNumber: 99 },
                latestUploadedChapter: { id: 9, name: 'Ch. 99', chapterNumber: 99, uploadDate: now - 86400000 },
            }],
        };
    });
    t.mock.method(api, 'fetchMangaChaptersSummary', async (id) => {
        checkedIds.push(Number(id));
        callTimes.push(Date.now());
        if (Number(id) === 201) throw new Error('HTTP 429 Cloudflare challenge');
        return {
            totalCount: 150,
            latestChapterNumber: Number(id) === 101 ? 12 : 150,
            latestChapterName: 'Latest',
            latestUploadDate: now - 2 * 86400000,
        };
    });

    s.track(await renderBrowseView(s.el('root'), { tab: 'sources', query: 'dandadan', chapterCheckDelayMs: 30 }));
    await settle();

    // DB-cached manga 401 renders badge immediately with zero chapter fetch
    let html = s.el('#global-search-results').innerHTML;
    assert.match(html, /Ch\. 99/);
    assert.match(html, /Checks the top match per source with a 1\.8s gap to avoid bot detection\./);
    assert.equal(checkedIds.length, 0);

    // Trigger Option A check
    s.fireDelegated('#global-search-results', '[data-check-chapters]');
    await new Promise((resolve) => setTimeout(resolve, 180));
    await settle();

    // Only top matches from unchecked sources: 102 (exact title beats 101), 201 (429), 301 (continues cleanly!)
    assert.deepEqual(checkedIds, [102, 201, 301]);
    assert.ok(callTimes[1] - callTimes[0] >= 20, 'Expected pacing gap between requests');
    assert.ok(callTimes[2] - callTimes[1] >= 20, 'Expected pacing gap after 429 error');

    html = s.el('#global-search-results').innerHTML;
    assert.match(html, /Ch\. 150/);
    assert.match(html, /Rate limited/);
    assert.match(html, /Skipped rate-limited: SourceB\./);

    // Re-running Check latest chapters must NOT retry rate-limited SourceB (201)
    s.fireDelegated('#global-search-results', '[data-check-chapters]');
    await settle();
    assert.deepEqual(checkedIds, [102, 201, 301]);

    // Per-card check on non-top card 101 calls preventDefault + stopPropagation and checks ONLY 101
    let prevented = false;
    let stopped = false;
    const evt = new Event('click', { bubbles: true, cancelable: true });
    evt.preventDefault = () => { prevented = true; };
    evt.stopPropagation = () => { stopped = true; };
    Object.defineProperty(evt, 'target', {
        value: {
            closest: (sel) => (sel === '[data-check-card-chapters]' ? {
                dataset: { checkCardChapters: '101', sourceId: '1' },
                getAttribute: (a) => (a === 'data-check-card-chapters' ? '101' : a === 'data-source-id' ? '1' : null),
            } : null),
        },
    });
    s.el('#global-search-results').dispatchEvent(evt);
    await settle();
    assert.equal(prevented, true);
    assert.equal(stopped, true);
    assert.deepEqual(checkedIds, [102, 201, 301, 101]);
    assert.match(s.el('#global-search-results').innerHTML, /Ch\. 12/);

    // Cancel test with slow queue
    resetBrowseSearchCache();
    const cancelChecked = [];
    t.mock.method(api, 'fetchMangaChaptersSummary', async (id) => {
        cancelChecked.push(Number(id));
        return { totalCount: 50, latestChapterNumber: 50, latestChapterName: '50', latestUploadDate: 0 };
    });
    const s2 = createStage(t);
    s2.track(await renderBrowseView(s2.el('root'), { tab: 'sources', query: 'dandadan', chapterCheckDelayMs: 5000 }));
    await settle();
    s2.fireDelegated('#global-search-results', '[data-check-chapters]');
    await settle();
    assert.equal(cancelChecked.length, 1);
    assert.match(s2.el('#global-search-results').innerHTML, /Cancel check/);
    s2.fireDelegated('#global-search-results', '[data-check-chapters]');
    await settle();
    assert.equal(cancelChecked.length, 1);
    assert.match(s2.el('#global-search-results').innerHTML, /Check latest chapters/);
});

test('Incremental DOM keeps existing source block img identity when later sources resolve and patches chapter badge in place', async (t) => {
    const s = createStage(t);

    function makeNode(tag) {
        const listeners = new Map();
        const node = {
            tagName: tag.toUpperCase(),
            className: '',
            textContent: '',
            dataset: {},
            attrs: new Map(),
            children: [],
            parentNode: null,
            _innerHTML: '',
            _img: null,
            _titleEl: null,
            _wrap: null,
            _footer: null,
            _card: null,
            addEventListener(type, fn) {
                if (!listeners.has(type)) listeners.set(type, []);
                listeners.get(type).push(fn);
            },
            dispatchEvent(evt) {
                for (const fn of listeners.get(evt.type) || []) fn(evt);
            },
            setAttribute(k, v) {
                node.attrs.set(k, String(v));
                if (k.startsWith('data-')) {
                    const key = k.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase());
                    node.dataset[key] = String(v);
                }
            },
            getAttribute(k) { return node.attrs.get(k) ?? null; },
            appendChild(child) {
                child.parentNode = node;
                node.children.push(child);
                return child;
            },
            insertBefore(child, ref) {
                child.parentNode = node;
                const idx = node.children.indexOf(ref);
                if (idx >= 0) node.children.splice(idx, 0, child);
                else node.children.push(child);
                return child;
            },
            removeChild(child) {
                const idx = node.children.indexOf(child);
                if (idx >= 0) node.children.splice(idx, 1);
                child.parentNode = null;
            },
            remove() { node.parentNode?.removeChild(node); },
            get innerHTML() { return node._innerHTML; },
            set innerHTML(val) {
                node._innerHTML = String(val);
                if (node.className === 'browse-result-block') {
                    const idMatch = node._innerHTML.match(/data-manga-id="([^"]+)"/);
                    const imgNode = makeNode('img');
                    imgNode.className = 'cover-img';
                    const wrap = makeNode('div');
                    wrap.className = 'manga-cover-wrap';
                    wrap.appendChild(imgNode);
                    const footer = makeNode('div');
                    footer.className = 'manga-search-ch-slot';
                    const card = makeNode('a');
                    card.className = 'manga-card';
                    if (idMatch) card.setAttribute('data-manga-id', idMatch[1]);
                    card.appendChild(wrap);
                    card.appendChild(footer);
                    card._wrap = wrap;
                    card._footer = footer;
                    const titleEl = makeNode('div');
                    titleEl.className = 'browse-result-title';
                    node._img = imgNode;
                    node._wrap = wrap;
                    node._footer = footer;
                    node._card = card;
                    node._titleEl = titleEl;
                }
            },
            querySelectorAll(sel) {
                if (sel === '.browse-result-block') {
                    return node.children.filter((c) => c.className === 'browse-result-block');
                }
                if (sel === '.manga-card') {
                    const out = [];
                    for (const c of node.children) {
                        if (c._card) out.push(c._card);
                    }
                    return out;
                }
                return [];
            },
            querySelector(sel) {
                if (sel.startsWith('.')) {
                    const cls = sel.slice(1).split('[')[0];
                    if (node.className === 'browse-result-block') {
                        if (cls === 'browse-result-title') return node._titleEl;
                        if (cls === 'manga-card') return node._card;
                    }
                    if (node.className === 'manga-card') {
                        if (cls === 'manga-cover-wrap') return node._wrap;
                        if (cls === 'manga-search-ch-slot') return node._footer;
                    }
                    if (node.className === 'manga-cover-wrap') {
                        return node.children.find((c) => c.className === cls) || null;
                    }
                    const direct = node.children.find((c) => c.className === cls);
                    if (direct) return direct;
                    if (cls === 'img') return node._img;
                }
                return null;
            },
        };
        return node;
    }

    const originalDoc = globalThis.document;
    Object.defineProperty(globalThis, 'document', {
        configurable: true,
        value: Object.assign(new EventTarget(), {
            hidden: false,
            getElementById: () => null,
            createElement: makeNode,
        }),
    });
    t.after(() => {
        Object.defineProperty(globalThis, 'document', { configurable: true, value: originalDoc });
    });

    const resultsBox = makeNode('div');
    resultsBox.id = 'global-search-results';
    const root = s.el('root');
    const origQuery = root.querySelector;
    root.querySelector = (sel) => (sel === '#global-search-results' ? resultsBox : origQuery(sel));
    const bodyEl = s.el('#browse-tab-body');
    const origBodyQuery = bodyEl.querySelector;
    bodyEl.querySelector = (sel) => (sel === '#global-search-results' ? resultsBox : origBodyQuery(sel));

    const pending = new Map();
    t.mock.method(api, 'getSources', async () => [
        { id: '1', name: 'First', lang: 'en' },
        { id: '2', name: 'Second', lang: 'en' },
    ]);
    t.mock.method(api, 'getLibrary', async () => []);
    t.mock.method(api, 'fetchSourceManga', (id) => new Promise((resolve) => {
        pending.set(String(id), resolve);
    }));
    t.mock.method(api, 'fetchMangaChaptersSummary', async () => ({
        totalCount: 77,
        latestChapterNumber: 77,
        latestChapterName: 'Ch. 77',
        latestUploadDate: Date.now() - 3600000,
    }));

    s.track(await renderBrowseView(root, { tab: 'sources', query: 'orb', chapterCheckDelayMs: 0 }));
    await settle();

    // First source resolves -> block and <img> created
    pending.get('1')({ mangas: [{ id: 1001, sourceId: '1', url: '/orb-1', title: 'Orb One', thumbnailUrl: '/1.jpg' }] });
    await settle();

    const block1Before = resultsBox.querySelectorAll('.browse-result-block')[0];
    const img1Before = block1Before._img;
    assert.ok(block1Before && img1Before);

    // Second source resolves -> first block & its <img> MUST remain exact same object reference
    pending.get('2')({ mangas: [{ id: 2001, sourceId: '2', url: '/orb-2', title: 'Orb Two', thumbnailUrl: '/2.jpg' }] });
    await settle();

    const block1After = resultsBox.querySelectorAll('.browse-result-block')[0];
    assert.strictEqual(block1After, block1Before);
    assert.strictEqual(block1After._img, img1Before);
    assert.equal(resultsBox.querySelectorAll('.browse-result-block').length, 2);

    // Check chapters patches badge + footer in place without touching img1Before
    const clickEvt = new Event('click', { bubbles: true, cancelable: true });
    Object.defineProperty(clickEvt, 'target', {
        value: { closest: (sel) => (sel === '[data-check-chapters]' ? {} : null) },
    });
    resultsBox.dispatchEvent(clickEvt);
    await settle();

    assert.strictEqual(resultsBox.querySelectorAll('.browse-result-block')[0]._img, img1Before);
    const badgeEl = block1After._wrap.querySelector('.badge-search-chapter');
    assert.ok(badgeEl);
    assert.equal(badgeEl.textContent, 'Ch. 77');
    assert.match(block1After._footer.innerHTML, /77 ch/);
});
