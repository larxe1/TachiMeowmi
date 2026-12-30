import assert from 'node:assert/strict';
import test from 'node:test';
import { api, driveBridge, vaultBridge } from '../js/graphql.js';
import { store } from '../js/state.js';
import { LINKED_SOURCES_META_KEY, serializeWork } from '../js/linked-sources.js';
import {
    chapterEdges, driveImage, forgetVision, guidedStep, inspectPage, openVision, scrollFactor, sendReturn, stepDistance,
    takeReturn,
} from '../js/reader-vision.js';
import { flushReaderProgress, renderReaderView } from '../js/views/reader.js';

// No real pages, network, browser storage or OCR engine. The fake canvas receives
// the actual draw arguments and synthesizes a thumbnail of the requested size.
function fakeDOM(t) {
    const draws = [];
    const elements = new Map();
    const element = key => {
        if (!elements.has(key)) elements.set(key, Object.assign(new EventTarget(), {
            classList: { toggle() {}, remove() {}, add() {} },
            style: { setProperty() {} }, dataset: {}, isConnected: true,
            setAttribute() {}, querySelector: element, querySelectorAll: () => [], focus() {},
            append() {}, remove() { this.isConnected = false; },
            showModal() { this.open = true; }, close() { this.open = false; this.onclose(); },
            setPointerCapture() {}, hasPointerCapture: () => true,
            getBoundingClientRect: () => ({ top: 0, left: 0, width: 200, height: 400 }),
            getContext() {
                return {
                    drawImage(image, ...args) {
                        this.image = image;
                        draws.push(args);
                    },
                    getImageData(x, y, width, height) {
                        const data = new Uint8ClampedArray(width * height * 4);
                        for (let i = 0; i < width * height; i++) {
                            const col = i % width;
                            const row = Math.floor(i / width);
                            const ink = 30 + (col < width / 2 ? 110 : 0) + (i % 5 === 0 ? 40 : 0);
                            const gutter = Math.abs(row - height / 2) < 5 || Math.abs(col - width / 2) < 5;
                            data.fill(gutter ? 255 : ink, i * 4, i * 4 + 3);
                            data[i * 4 + 3] = 255;
                        }
                        return { data, width, height };
                    },
                };
            },
        }));
        return elements.get(key);
    };
    const doc = Object.assign(new EventTarget(), { createElement: element, hidden: false });
    for (const [name, value] of Object.entries({ document: doc, window: new EventTarget() })) {
        const original = Object.getOwnPropertyDescriptor(globalThis, name);
        Object.defineProperty(globalThis, name, { configurable: true, value });
        t.after(() => {
            if (original) Object.defineProperty(globalThis, name, original);
            else delete globalThis[name];
        });
    }
    forgetVision();
    t.after(forgetVision);
    return { element, draws };
}

function image(index = 0) {
    return Object.assign(new EventTarget(), {
        complete: true, naturalWidth: 3200, naturalHeight: 6400, dataset: { pageIdx: String(index) },
        getBoundingClientRect: () => ({ top: 0, bottom: 1600, height: 1600 }),
    });
}

test('inspection never loads an image and does not reread its bitmap during adaptive scrolling', t => {
    const { draws } = fakeDOM(t);
    const img = image();
    img.complete = false;
    assert.equal(inspectPage(img), null);
    assert.equal(draws.length, 0);
    img.complete = true;
    const stage = { clientHeight: 1000, getBoundingClientRect: () => ({ top: 0 }) };
    assert.equal(stepDistance(stage, [img], 0, 1), 800);
    assert.ok(scrollFactor(stage, [img], 0) < 1);
    assert.equal(inspectPage(img).bands.length, 2);
    assert.deepEqual(draws, [[0, 0, 256, 512]]);
});

test('panel navigation wraps to adjacent pages but never exits the chapter', () => {
    assert.equal(guidedStep(0, 0, 3, 5, -1), null);
    assert.deepEqual(guidedStep(1, 0, 3, 5, -1), { page: 0, panel: -1 });
    assert.deepEqual(guidedStep(1, 1, 3, 5, 1), { page: 1, panel: 2 });
    assert.deepEqual(guidedStep(1, 2, 3, 5, 1), { page: 2, panel: 0 });
    assert.equal(guidedStep(4, 0, 1, 5, 1), null);
});

test('RTL zoom crops use page pixels; lens drag refines the active panel and host failure is actionable', async t => {
    const { element, draws } = fakeDOM(t);
    const img = image();
    let closed = false;
    const dialog = openVision({
        shell: element('shell'), page: 0, count: 1, rtl: true, lens: false,
        getImage: () => img, turn: () => assert.fail('unexpected page turn'), onClose: () => { closed = true; },
    });
    assert.deepEqual(draws.at(-1), [1600, 0, 1600, 3200, 0, 0, 1024, 2048]);
    element('[data-next]').onclick();
    assert.equal(draws.at(-1)[0], 0);
    element('[data-toggle]').onclick();
    const canvas = element('canvas');
    canvas.onpointerdown({ button: 0, isPrimary: true, pointerId: 1, clientX: 50, clientY: 100 });
    canvas.onpointerup({ pointerId: 1, clientX: 150, clientY: 300 });
    assert.deepEqual(draws.at(-1), [400, 800, 800, 1600, 0, 0, 800, 1600]);
    await element('[data-read]').onclick();
    assert.match(element('p').textContent, /Windows app/);
    assert.equal(element('[data-copy]').disabled, true);
    dialog.close();
    assert.equal(closed, true);
    assert.equal(element('textarea').value, '');
});

test('long-strip lens reads the viewport only, offers the result as text, then clears on page turn', async t => {
    const { element, draws } = fakeDOM(t);
    const pages = [image(), image(1)];
    const host = new EventTarget();
    window.chrome = { webview: host };
    const messages = [];
    host.postMessage = data => {
        messages.push(data);
        const id = data.split(':')[1];
        host.dispatchEvent(Object.assign(new Event('message'), { data: 'ocr:' + id + ':ok:<sample>' }));
    };
    const canvas = element('canvas');
    canvas.toBlob = callback => callback({ type: 'image/png', size: 8 });
    class Reader {
        readAsDataURL() {
            this.result = 'data:image/png;base64,AAAA';
            this.onload();
        }
    }
    for (const [name, value] of Object.entries({ HTMLCanvasElement: EventTarget, FileReader: Reader })) {
        const old = Object.getOwnPropertyDescriptor(globalThis, name);
        Object.defineProperty(globalThis, name, { configurable: true, value });
        t.after(() => {
            if (old) Object.defineProperty(globalThis, name, old);
            else delete globalThis[name];
        });
    }
    const turns = [];
    const dialog = openVision({
        shell: element('shell'), page: 0, count: 2, rtl: false, lens: true,
        viewport: { top: 400, bottom: 800, height: 400 }, getImage: i => pages[i],
        turn: page => turns.push(page), onClose() {},
    });
    assert.deepEqual(draws.at(-1), [0, 1600, 3200, 1600, 0, 0, 2048, 1024]);
    element('[data-language]').value = 'ja';
    await element('[data-read]').onclick();
    assert.equal(messages.length, 1);
    assert.match(messages[0], /^ocr:[a-f0-9]{32}:ja:AAAA$/);
    assert.equal(element('textarea').value, '<sample>');
    assert.equal(element('[data-copy]').disabled, false);
    element('[data-next]').onclick();
    assert.deepEqual(turns, [1]);
    assert.equal(element('textarea').value, '');
    assert.equal(element('[data-copy]').disabled, true);
    dialog.close();
});

test('a late load cannot replace a newer guided page', t => {
    const { element } = fakeDOM(t);
    const pages = [image(), image(1)];
    pages[0].complete = false;
    const dialog = openVision({
        shell: element('shell'), page: 0, count: 2, rtl: false, lens: false,
        getImage: i => pages[i], turn() {}, onClose() {},
    });
    assert.equal(element('canvas').hidden, true);
    element('[data-next]').onclick();
    element('[data-next]').onclick();
    pages[0].complete = true;
    pages[0].dispatchEvent(new Event('load'));
    assert.match(element('[data-counter]').textContent, /Page 2 . Panel 2/);
    dialog.close();
});

test('switching to Text lens and Whole page during a slow image load still paints on completion', t => {
    const { element } = fakeDOM(t);
    const img = image();
    img.complete = false;
    const dialog = openVision({
        shell: element('shell'), page: 0, count: 1, rtl: false, lens: false,
        getImage: () => img, turn() {}, onClose() {},
    });
    element('[data-toggle]').onclick();
    element('[data-reset]').onclick();
    assert.equal(element('canvas').hidden, true);
    img.complete = true;
    img.dispatchEvent(new Event('load'));
    assert.equal(element('canvas').hidden, false);
    assert.equal(element('[data-read]').disabled, false);
    assert.equal(element('h2').textContent, 'Text lens');
    dialog.close();
});

test('Drive uses only a separate anonymous loopback image and falls back on a CORS error', t => {
    const { element } = fakeDOM(t);
    const img = image();
    img.currentSrc = 'http://127.0.0.1:4568/drive/chapter/page/fixture/0';
    img.complete = false;
    assert.equal(driveImage(img), img);
    assert.equal(element('img').src, undefined);
    img.complete = true;
    const copy = driveImage(img);
    assert.notEqual(copy, img);
    assert.equal(copy.crossOrigin, 'anonymous');
    assert.equal(copy.src, img.currentSrc);
    assert.equal(img.crossOrigin, undefined);
    assert.equal(driveImage(img), copy);
    copy.complete = true;
    copy.naturalWidth = 0;
    assert.equal(driveImage(img), img);
    const other = Object.assign(image(), { src: 'https://example.invalid/drive/chapter/page/fixture/0' });
    assert.equal(driveImage(other), other);
});

test('only the immediately preceding chapter of the same title can suggest a skip', t => {
    fakeDOM(t);
    const print = inspectPage(image()).print;
    const chapter = chapterEdges(6, 80, 75, 10);
    chapter.add(9, print);
    const unrelated = chapterEdges(7, 81, 80, 5);
    unrelated.add(0, print);
    assert.equal(unrelated.suggestion(0, true), null);
    const adjacent = chapterEdges(6, 81, 80, 5);
    adjacent.add(0, print);
    assert.equal(adjacent.suggestion(0, true).page, 1);
    const omitted = chapterEdges(6, 83, 82, 5);
    omitted.add(0, print);
    assert.equal(omitted.suggestion(0, true), null);
    forgetVision();
    const cleared = chapterEdges(6, 84, 83, 5);
    cleared.add(0, print);
    assert.equal(cleared.suggestion(0, true), null);
});

test('Return tickets are scoped to a single matching route and erased by privacy changes', () => {
    const position = { page: 8, offsetPpm: 85000, fromId: 30 };
    sendReturn(4, 31, position);
    assert.equal(takeReturn(5, 31), null);
    assert.equal(takeReturn(4, 31), null);
    sendReturn(4, 31, position);
    assert.deepEqual(takeReturn(4, 31), position);
    assert.equal(takeReturn(4, 31), null);
    sendReturn(4, 31, position);
    forgetVision();
    assert.equal(takeReturn(4, 31), null);
});

async function readerFixture(t, { page = 0, incognitoMode = false, work } = {}) {
    let cleanup;
    t.after(() => cleanup?.());
    const { element } = fakeDOM(t);
    const calls = [];
    const routes = [];
    const chapters = [6, 7, 8].map(id => ({
        id, name: String(id), url: '/c/' + id, sourceOrder: id, isDownloaded: true, lastPageRead: page,
    }));
    const settings = { incognitoMode };
    t.mock.method(store, 'getReaderPrefs', () => ({ mode: 'paged-ltr' }));
    t.mock.method(store, 'getAppSettings', () => settings);
    t.mock.method(store, 'setReaderPref', () => {});
    t.mock.method(store, 'showToast', () => {});
    t.mock.method(store, 'navigate', hash => routes.push(hash));
    const source = { id: 1, chapters, title: 'A', url: '/a', sourceId: '1', categories: [], meta: [] };
    const library = [{ ...source, inLibrary: true }];
    const vault = { enabled: true, isUnlocked: false, hiddenCategoryNames: [], hiddenMangaKeys: [] };
    t.mock.method(api, 'getManga', async id => {
        if (id !== source.id) throw Error('Missing primary');
        return source;
    });
    t.mock.method(api, 'getLibrary', async () => library);
    t.mock.method(api, 'fetchChapterPages', async () => ({ pages: ['/one', '/two'] }));
    t.mock.method(api, 'updateChapter', async (...args) => calls.push(args));
    t.mock.method(vaultBridge, 'getStatus', async () => ({ ok: true, vault }));
    t.mock.method(driveBridge, 'getChapterPages', async () => ({ ok: true, found: true, pages: ['/drive'] }));
    const sourceButtons = ['drive', 'local_online'].map(pageSource => {
        const button = element('#source-' + pageSource);
        button.dataset.pageSource = pageSource;
        return button;
    });
    element('#reader-drawer-slot').querySelectorAll = selector => selector === '[data-page-source]' ? sourceButtons : [];
    const stage = element('#reader-stage');
    stage.querySelector = selector => {
        const idx = Number(selector.match(/data-page-idx="(\d+)"/)?.[1]);
        return stage.innerHTML.includes(selector.slice(4, -1)) ? image(idx) : null;
    };
    chapterEdges(1, 6, 5, 4).add(3, inspectPage(image()).print);
    const open = chapterId => renderReaderView(element('root'), { mangaId: 1, chapterId, work });
    cleanup = await open(7);
    const click = selector => element(selector).dispatchEvent(new Event('click'));
    return { element, settings, open, cleanup, calls, routes, click, library, vault, source };
}

test('real Skip recap and Return handlers do not write progress or silently finish the last page', async t => {
    const f = await readerFixture(t);
    assert.equal(f.element('#reader-vision-skip').hidden, false);
    f.click('#reader-vision-skip');
    assert.equal(f.element('#reader-page-counter').textContent, 'Pages 2 / 2');
    assert.equal(f.element('#reader-tools-return').hidden, false);
    await flushReaderProgress();
    f.click('#reader-tools-return');
    assert.equal(f.element('#reader-page-counter').textContent, 'Pages 1 / 2');
    await flushReaderProgress();
    assert.deepEqual(f.calls, []);
    assert.deepEqual(f.routes, []);
});

test('a repeated closing page supports a real cross-chapter return to that page', async t => {
    const f = await readerFixture(t, { page: 1 });
    f.click('#reader-vision-skip');
    assert.deepEqual(f.routes, ['#reader/1/8']);
    f.cleanup();
    const next = await f.open(8);
    assert.equal(f.element('#reader-tools-return').textContent, 'Return');
    f.click('#reader-tools-return');
    assert.equal(f.routes.at(-1), '#reader/1/7');
    next();
    const back = await f.open(7);
    assert.equal(f.element('#reader-page-counter').textContent, 'Pages 2 / 2');
    back();
    assert.deepEqual(f.calls, [[7, { lastPageRead: 1, isRead: true }]]);
});

test('Incognito removes the suggestion and chapter note entry and blocks old actions', async t => {
    const f = await readerFixture(t);
    f.click('#reader-controls-btn');
    assert.match(f.element('#reader-drawer-slot').innerHTML, /id="reader-note"/);
    f.settings.incognitoMode = true;
    window.dispatchEvent(new Event('tachimeowmi:settings-changed'));
    assert.doesNotMatch(f.element('#reader-drawer-slot').innerHTML, /id="reader-note"/);
    assert.equal(f.element('#reader-vision-skip').hidden, true);
    f.click('#reader-vision-skip');
    assert.equal(f.element('#reader-page-counter').textContent, 'Pages 1 / 2');
    assert.deepEqual(f.calls, []);
});

test('failed source changes preserve suggestions; Drive suspends them and returning to local rebuilds them', async t => {
    const f = await readerFixture(t);
    const skip = f.element('#reader-vision-skip');
    f.click('#reader-controls-btn');
    assert.equal(skip.hidden, false);
    api.fetchChapterPages.mock.mockImplementationOnce(async () => { throw Error('offline'); });
    f.click('#source-local_online');
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(skip.hidden, false);
    f.click('#source-drive');
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(skip.hidden, true);
    f.click('#source-local_online');
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(skip.hidden, false);
    assert.equal(skip.textContent, 'Skip recap');
    assert.deepEqual(f.calls, []);
});

function noteStorage(t) {
    const old = Object.getOwnPropertyDescriptor(globalThis, 'localStorage');
    const reads = [];
    Object.defineProperty(globalThis, 'localStorage', {
        configurable: true, value: { getItem(key) { reads.push(key); return null; } },
    });
    t.after(() => {
        if (old) Object.defineProperty(globalThis, 'localStorage', old);
        else delete globalThis.localStorage;
    });
    t.mock.method(store, 'openModal', () => {});
    return reads;
}

test('notes leave fullscreen before checking library visibility or reading local text', async t => {
    const f = await readerFixture(t);
    const reads = noteStorage(t);
    document.fullscreenElement = f.element('.reader-shell');
    let finish;
    document.exitFullscreen = () => new Promise(resolve => {
        finish = () => { document.fullscreenElement = null; resolve(); };
    });
    f.click('#reader-controls-btn');
    f.click('#reader-note');
    assert.equal(api.getLibrary.mock.callCount(), 0);
    assert.deepEqual(reads, []);
    finish();
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(api.getLibrary.mock.callCount(), 1);
    assert.equal(store.openModal.mock.callCount(), 1);
    assert.equal(reads.length, 1);
});

test('unresolved explicit work cannot open the backup chapter note', async t => {
    const f = await readerFixture(t, { work: 42 });
    const reads = noteStorage(t);
    f.click('#reader-controls-btn');
    f.click('#reader-note');
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(reads, []);
    assert.equal(store.openModal.mock.callCount(), 0);
});

test('direct backup route cannot reveal notes from a Vault-hidden linked primary', async t => {
    const f = await readerFixture(t);
    const reads = noteStorage(t);
    const primary = { id: 8, inLibrary: true, sourceId: '9', url: '/p', categories: [{ name: 'Private' }] };
    primary.meta = [{
        key: LINKED_SOURCES_META_KEY, value: serializeWork({ sources: [primary, f.source], updatedAt: 11 }),
    }];
    f.library.push(primary);
    f.vault.hiddenCategoryNames.push('Private');
    f.click('#reader-controls-btn');
    f.click('#reader-note');
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(api.getLibrary.mock.callCount(), 1);
    assert.deepEqual(reads, []);
    assert.equal(store.openModal.mock.callCount(), 0);
});

test('a privacy change during library verification invalidates the note open request', async t => {
    const f = await readerFixture(t);
    const reads = noteStorage(t);
    let finish;
    api.getLibrary.mock.mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    f.click('#reader-controls-btn');
    f.click('#reader-note');
    window.dispatchEvent(new Event('tachimeowmi:vault-changed'));
    finish(f.library);
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(reads, []);
    assert.equal(store.openModal.mock.callCount(), 0);
});
