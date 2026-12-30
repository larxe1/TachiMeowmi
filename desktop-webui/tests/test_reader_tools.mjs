import assert from 'node:assert/strict';
import test from 'node:test';
import { api, driveBridge } from '../js/graphql.js';
import { store } from '../js/state.js';
import { READING_ANCHOR_KEY, encodeReadingAnchor, parseReadingAnchor } from '../js/reader-tools.js';
import { computePreloadPageIndices, flushReaderProgress, renderReaderView } from '../js/views/reader.js';

const anchor = { chapterUrl: '/ch/7', page: 1, pageCount: 3, offsetPpm: 250000, updatedAt: 1234 };
const raw = JSON.stringify(anchor);

test('only a bounded, exact chapter, page and count can restore', () => {
    const read = value => parseReadingAnchor(value, '/ch/7', 1, 3);
    assert.deepEqual(read(raw), anchor);
    for (const value of [null, {}, [], '{', 'null', ' '.repeat(8192) + raw]) assert.equal(read(value), null);
    for (const patch of [
        { chapterUrl: '/ch/8' }, { pageCount: 2 }, { page: 0 }, { page: '1' }, { pageCount: '3' },
        { offsetPpm: -1 }, { offsetPpm: 1000001 }, { offsetPpm: 0.5 }, { offsetPpm: null },
        { updatedAt: 0 }, { updatedAt: '1234' }, { updatedAt: Number.MAX_SAFE_INTEGER + 1 },
    ]) assert.equal(read(JSON.stringify({ ...anchor, ...patch })), null);
    assert.equal(encodeReadingAnchor(' ', 1, 3, 0), null);
    assert.equal(encodeReadingAnchor('猫'.repeat(3000), 1, 3, 0), null);
    assert.equal(encodeReadingAnchor('/ch/7', 3, 3, 0), null);
    for (const ppm of [0, 1000000]) assert.equal(read(encodeReadingAnchor('/ch/7', 1, 3, ppm)).offsetPpm, ppm);
});

test('anchor page counts fit the signed 32-bit Android and bridge limit', () => {
    const read = pageCount => parseReadingAnchor(JSON.stringify({ ...anchor, pageCount }), '/ch/7', 1, pageCount);
    assert.equal(read(2_147_483_647).pageCount, 2_147_483_647);
    assert.equal(read(2_147_483_648), null);
});

test('GraphQL writes a single unchanged metadata string to the selected manga', async t => {
    const fetch = t.mock.method(globalThis, 'fetch', async () => ({ ok: true, json: async () => ({ data: {} }) }));
    await api.setReadingAnchor(23, raw);
    const body = JSON.parse(fetch.mock.calls[0].arguments[1].body);
    assert.match(body.query, /setMangaMeta\(input: \$input\)/);
    assert.deepEqual(body.variables.input.meta, { mangaId: 23, key: 'tachimeowmi.readingAnchor', value: raw });
});

// The stage has a nonzero origin and reports image positions relative to its actual scroll.
// Use real view handlers with deferred image loads and a manually driven animation clock.
async function fixture(t, { mode = 'webtoon', loaded = true, incognito = false, drive = false,
    mangaId = 23, work = 23, savedPage = 1, fit = 'width', write } = {}) {
    const settings = { incognitoMode: incognito };
    const pages = ['/one', '/two', '/three'];
    const chapter = { id: 7, chapterNumber: 7, scanlator: 'A', url: '/ch/7', isDownloaded: true, lastPageRead: savedPage };
    const copy = { id: 70, chapterNumber: 7, scanlator: 'B', url: '/ch/70' };
    const manga = { id: mangaId, chapters: [chapter, copy], meta: [{ key: READING_ANCHOR_KEY, value: raw }] };
    const saves = [], copies = [], anchors = [], elements = new Map(), frames = new Map();
    let nextFrame = 0;
    let cleanup;
    t.after(() => cleanup?.());
    for (const [key, value] of Object.entries({
        window: new EventTarget(), document: new EventTarget(),
        requestAnimationFrame: fn => { frames.set(++nextFrame, fn); return nextFrame; },
        cancelAnimationFrame: id => frames.delete(id),
    })) {
        const desc = Object.getOwnPropertyDescriptor(globalThis, key);
        Object.defineProperty(globalThis, key, { value, configurable: true });
        t.after(() => {
            if (desc) Object.defineProperty(globalThis, key, desc);
            else delete globalThis[key];
        });
    }
    t.mock.method(store, 'getReaderPrefs', () => ({ mode, fit, autoScrollSpeed: 3, pageSource: drive ? 'drive' : 'auto' }));
    t.mock.method(store, 'getAppSettings', () => settings);
    t.mock.method(store, 'setReaderPref', () => {});
    t.mock.method(store, 'showToast', () => {});
    t.mock.method(api, 'getManga', async id => id === 23 ? manga : { id, meta: [] });
    t.mock.method(api, 'fetchChapterPages', async () => ({ pages, chapter }));
    t.mock.method(driveBridge, 'getChapterPages', async () => ({ ok: true, found: true, pages }));
    t.mock.method(api, 'updateChapter', async (id, patch) => { saves.push([id, patch]); await write?.(); });
    t.mock.method(api, 'updateChapters', async (ids, patch) => copies.push([ids, patch]));
    t.mock.method(api, 'setReadingAnchor', async (id, value) => anchors.push([id, JSON.parse(value)]));
    const el = key => {
        if (!elements.has(key)) elements.set(key, Object.assign(new EventTarget(), {
            style: {}, dataset: {}, classList: { toggle() {}, add() {}, remove() {} }, setAttribute() {},
            querySelector: el, querySelectorAll: () => [],
        }));
        return elements.get(key);
    };
    const heights = [500, 2000, 800];
    const stage = Object.assign(el('#reader-stage'), {
        scrollTop: 0, clientHeight: 400, scrollHeight: 3300, getBoundingClientRect: () => ({ top: 32 }),
    });
    const images = heights.map((height, i) => ({
        classList: Object.assign(new Set(), { remove(value) { this.delete(value); } }),
        complete: i !== 1 || loaded, naturalHeight: height,
        getBoundingClientRect() {
            const top = 32 + heights.slice(0, i).reduce((sum, n) => sum + n, 0) - stage.scrollTop;
            return { top, height: heights[i], bottom: top + heights[i] };
        },
    }));
    stage.querySelectorAll = () => images;
    const buttons = (values, name) => values.map(v => Object.assign(el(name + v), { dataset: { [name]: String(v) } }));
    const slot = el('#reader-drawer-slot');
    slot.querySelectorAll = selector => {
        if (selector === '[data-preview-page]') return buttons([0, 1, 2], 'previewPage');
        if (selector === '[data-sleep-minutes]') return buttons([0, 15, 30, 60], 'sleepMinutes');
        if (selector === '[data-page-source]') return buttons(['drive', 'auto'], 'pageSource');
        return [];
    };
    cleanup = await renderReaderView(el('root'), { mangaId: 23, chapterId: 7, work });
    const click = key => el(key).dispatchEvent(new Event('click'));
    const move = y => {
        stage.dispatchEvent(new Event('wheel'));
        stage.scrollTop = y;
        stage.dispatchEvent(new Event('scroll'));
    };
    const togglePrivacy = enabled => {
        settings.incognitoMode = enabled;
        window.dispatchEvent(new Event('tachimeowmi:settings-changed'));
    };
    return { stage, images, heights, el, move, click, togglePrivacy, slot, saves, copies, anchors, cleanup, frames };
}

for (const fit of ['height', 'original']) {
    test(fit + ' reserves space only until lazy image geometry becomes available', async t => {
        const f = await fixture(t, { fit, loaded: false });
        assert.equal(f.images[0].classList.size, 0);
        assert.ok(f.images[1].classList.has('reader-tools-awaiting'));
        f.images[1].complete = true;
        const load = Object.defineProperty(new Event('load'), 'target', { value: f.images[1] });
        f.stage.dispatchEvent(load);
        assert.equal(f.images[1].classList.size, 0);
        assert.equal(f.stage.scrollTop, 1000);
    });
}

test('restore waits for loaded geometry, follows earlier resizes, and never writes on open', async t => {
    const f = await fixture(t, { loaded: false });
    assert.equal(f.stage.scrollTop, 500);
    f.heights[1] = 2400;
    f.images[1].complete = true;
    f.stage.dispatchEvent(new Event('load'));
    assert.equal(f.stage.scrollTop, 1100);
    f.heights[0] += 100;
    f.stage.dispatchEvent(new Event('load'));
    assert.equal(f.stage.scrollTop, 1200);
    f.stage.dispatchEvent(new Event('scroll'));
    f.cleanup();
    await flushReaderProgress();
    assert.deepEqual([f.saves, f.anchors], [[], []]);
});

test('a wheel move cancels a delayed restore; stale loads after cleanup do nothing', async t => {
    const f = await fixture(t, { loaded: false });
    f.move(300);
    f.images[1].complete = true;
    f.stage.dispatchEvent(new Event('load'));
    assert.equal(f.stage.scrollTop, 300);
    f.cleanup();
    f.stage.scrollTop = 0;
    f.stage.dispatchEvent(new Event('load'));
    f.stage.dispatchEvent(new Event('scroll'));
    await flushReaderProgress();
    assert.equal(f.stage.scrollTop, 0);
    assert.deepEqual(f.saves, [[7, { lastPageRead: 0 }]]);
    assert.equal(f.anchors[0][1].offsetPpm, 600000);
});

test('linked reading writes same-page movement only to the actual source manga', async t => {
    const f = await fixture(t, { work: 9 });
    f.move(1240);
    f.move(1500);
    window.dispatchEvent(new Event('pagehide'));
    f.cleanup();
    await flushReaderProgress();
    assert.deepEqual(f.saves, [[7, { lastPageRead: 1, isRead: true }]]);
    const time = f.anchors[0][1].updatedAt;
    assert.ok(time > 0);
    assert.deepEqual(f.anchors, [[23, { ...anchor, offsetPpm: 500000, updatedAt: time }]]);
});

test('scrollbar movement cancels load correction without requiring a wheel event', async t => {
    const f = await fixture(t);
    f.stage.scrollTop = 1750;
    f.stage.dispatchEvent(new Event('scroll'));
    f.stage.dispatchEvent(new Event('load'));
    assert.equal(f.stage.scrollTop, 1750);
    f.cleanup();
    await flushReaderProgress();
    assert.equal(f.anchors[0][1].offsetPpm, 625000);
});

test('switching to Drive clears the old jump target and keeps the picker usable', async t => {
    const f = await fixture(t);
    f.click('#reader-page-counter');
    f.click('previewPage0');
    f.click('#reader-controls-btn');
    f.click('pageSourcedrive');
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(f.el('#reader-tools-return').hidden, true);
    assert.equal(f.el('#reader-page-counter').disabled, false);
    f.move(900);
    f.cleanup();
    await flushReaderProgress();
    assert.deepEqual(f.saves, [[7, { lastPageRead: 0 }], [7, { lastPageRead: 1, isRead: true }]]);
    assert.equal(f.anchors.length, 1);
    assert.equal(f.anchors[0][1].page, 0);
});

for (const opts of [{ drive: true }, { mangaId: 9 }, { incognito: true }]) {
    test('unsafe source or private session keeps only ordinary page semantics ' + JSON.stringify(opts), async t => {
        const f = await fixture(t, opts);
        assert.equal(f.stage.scrollTop, 500);
        f.move(1240);
        f.togglePrivacy(false);
        f.cleanup();
        await flushReaderProgress();
        assert.deepEqual(f.anchors, []);
        assert.equal(f.saves.length, opts.incognito ? 0 : 1);
    });
}

test('entering private mode revokes an anchor queued behind a page save', async t => {
    let resolve;
    const gate = new Promise(done => { resolve = done; });
    const f = await fixture(t, { write: () => gate });
    f.move(1300);
    window.dispatchEvent(new Event('pagehide'));
    f.togglePrivacy(true);
    f.togglePrivacy(false);
    resolve();
    await flushReaderProgress();
    assert.equal(f.saves.length, 1);
    assert.deepEqual(f.anchors, []);
});

test('lazy picker can jump and return to the precise original spot without finishing the chapter', async t => {
    const f = await fixture(t);
    assert.equal(f.stage.scrollTop, 1000);
    f.click('#reader-page-counter');
    assert.equal(f.slot.innerHTML.match(/loading="lazy"/g).length, 3);
    assert.match(f.slot.innerHTML, /aria-current="page"/);
    f.click('previewPage2');
    assert.equal(f.stage.scrollTop, 2500);
    assert.equal(f.el('#reader-tools-return').hidden, false);
    f.click('#reader-tools-return');
    assert.equal(f.stage.scrollTop, 1000);
    assert.equal(f.el('#reader-tools-return').hidden, true);
    f.cleanup();
    await flushReaderProgress();
    assert.deepEqual(f.saves, [[7, { lastPageRead: 1, isRead: true }]]);
    assert.equal(f.anchors[0][1].offsetPpm, 250000);
});

test('jumping into the long last image counts as read while preserving exact position and copies', async t => {
    const f = await fixture(t);
    t.mock.timers.enable({ apis: ['setTimeout'] });
    f.click('#reader-page-counter');
    f.click('previewPage2');
    t.mock.timers.tick(500);
    await flushReaderProgress();
    assert.deepEqual(f.saves, [[7, { lastPageRead: 2, isRead: true }]]);
    assert.deepEqual(f.copies, [[[70], { isRead: true }]]);
    f.move(2700);
    window.dispatchEvent(new Event('pagehide'));
    await flushReaderProgress();
    assert.deepEqual(f.saves[1], [7, { lastPageRead: 2, isRead: true }]);
    f.move(2900);
    f.cleanup();
    await flushReaderProgress();
    assert.deepEqual(f.saves[2], [7, { lastPageRead: 2, isRead: true }]);
});

test('auto-scroll finishes a short last page at a fractional end before the last DOM scroll event', async t => {
    const f = await fixture(t);
    f.heights.splice(0, 3, 400, 700, 100);
    f.stage.scrollHeight = 1200;
    f.stage.scrollTop = 798.5;
    f.click('#reader-controls-btn');
    f.click('#reader-autoscroll-toggle');
    const step = f.frames.values().next().value;
    step(100);
    assert.equal(f.frames.size, 0);
    f.cleanup();
    await flushReaderProgress();
    assert.deepEqual(f.saves, [[7, { lastPageRead: 2, isRead: true }]]);
    assert.deepEqual(f.copies, [[[70], { isRead: true }]]);
});

test('paged picker jump keeps ordinary last-page completion and never writes webtoon data', async t => {
    const f = await fixture(t, { mode: 'paged-rtl' });
    f.click('#reader-page-counter');
    f.click('previewPage2');
    f.cleanup();
    await flushReaderProgress();
    assert.deepEqual(f.saves, [[7, { lastPageRead: 2, isRead: true }]]);
    assert.deepEqual(f.anchors, []);
});

for (const minutes of [0, 15, 30, 60]) {
    test('sleep timer stops auto-scroll only at the chosen deadline: ' + minutes, async t => {
        const f = await fixture(t);
        t.mock.timers.enable({ apis: ['setTimeout'] });
        f.click('#reader-controls-btn');
        f.click('sleepMinutes' + minutes);
        f.click('#reader-autoscroll-toggle');
        assert.equal(f.frames.size, 1);
        t.mock.timers.tick((minutes || 90) * 60000 - 1);
        assert.equal(f.frames.size, 1);
        t.mock.timers.tick(1);
        assert.equal(f.frames.size, minutes ? 0 : 1);
        f.cleanup();
        assert.equal(f.frames.size, 0);
    });
}

test('computePreloadPageIndices returns next lookahead pages per reading mode', () => {
    assert.deepEqual(computePreloadPageIndices(0, 5, 'paged-ltr'), [1, 2]);
    assert.deepEqual(computePreloadPageIndices(1, 5, 'paged-rtl'), [2, 3]);
    assert.deepEqual(computePreloadPageIndices(3, 5, 'paged-ltr'), [4]);
    assert.deepEqual(computePreloadPageIndices(4, 5, 'paged-ltr'), []);
    assert.deepEqual(computePreloadPageIndices(0, 6, 'double'), [2, 3]);
    assert.deepEqual(computePreloadPageIndices(1, 6, 'double'), [2, 3]);
    assert.deepEqual(computePreloadPageIndices(2, 5, 'double'), [4]);
    assert.deepEqual(computePreloadPageIndices(4, 5, 'double'), []);
    assert.deepEqual(computePreloadPageIndices(0, 10, 'webtoon'), []);
    assert.deepEqual(computePreloadPageIndices(0, 0, 'paged-ltr'), []);
    assert.deepEqual(computePreloadPageIndices(NaN, 5, 'paged-ltr'), []);
    assert.deepEqual(computePreloadPageIndices(0, 5, 'paged-ltr', 0), []);
});

test('renderReaderView sets decoding="async" and preloads upcoming pages in paged mode only', async t => {
    const created = [];
    const prevImage = Object.getOwnPropertyDescriptor(globalThis, 'Image');
    Object.defineProperty(globalThis, 'Image', {
        configurable: true,
        value: class FakeImage {
            constructor() {
                this.decoding = '';
                this.src = '';
                this.onload = null;
                this.onerror = null;
                created.push(this);
            }
        },
    });
    t.after(() => {
        if (prevImage) Object.defineProperty(globalThis, 'Image', prevImage);
        else delete globalThis.Image;
    });

    const fPaged = await fixture(t, { mode: 'paged-ltr', savedPage: 0 });
    assert.match(fPaged.stage.innerHTML, /<img [^>]*decoding="async"/);
    assert.deepEqual(created.map(i => [i.src, i.decoding]), [
        ['/two', 'async'],
        ['/three', 'async'],
    ]);
    fPaged.cleanup();

    created.length = 0;
    const fWebtoon = await fixture(t, { mode: 'webtoon', savedPage: 0 });
    assert.match(fWebtoon.stage.innerHTML, /<img [^>]*decoding="async"/);
    assert.equal(created.length, 0);
    fWebtoon.cleanup();
});
