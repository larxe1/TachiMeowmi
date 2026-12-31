import test from 'node:test';
import assert from 'node:assert/strict';
import { api, driveBridge } from '../js/graphql.js';
import { store } from '../js/state.js';
import * as reader from '../js/views/reader.js';

// Exercise real reader handlers with an isolated fake stage, never a running server.
async function fixture(t, { drive = false, privateMode = false, mode = 'paged-ltr', write } = {}) {
    const calls = [], routes = [], elements = new Map();
    let cleanup;
    const pages = Array(10).fill('/fixture.png');
    const chapters = [6, 7, 8].map(id => ({ id, name: 'Ch ' + id, sourceOrder: id, isDownloaded: true }));
    const settings = { incognitoMode: privateMode };
    const originals = new Map();
    for (const [name, value] of Object.entries({
        window: new EventTarget(), document: Object.assign(new EventTarget(), { hidden: false }),
        localStorage: { getItem: () => null, setItem: (key, val) => calls.push([key, val]) },
    })) {
        originals.set(name, Object.getOwnPropertyDescriptor(globalThis, name));
        Object.defineProperty(globalThis, name, { configurable: true, value });
    }
    t.after(() => {
        cleanup?.();
        for (const [name, desc] of originals) {
            if (desc) Object.defineProperty(globalThis, name, desc);
            else delete globalThis[name];
        }
    });
    t.mock.method(store, 'getReaderPrefs', () => ({ mode }));
    t.mock.method(store, 'getAppSettings', () => settings);
    t.mock.method(store, 'navigate', hash => { routes.push(hash); cleanup(); });
    t.mock.method(api, 'getManga', async () => ({ title: 'Test', chapters }));
    t.mock.method(api, 'fetchChapterPages', async () => ({ pages }));
    t.mock.method(api, 'updateChapter', async (id, patch) => { calls.push([id, patch]); await write?.(); });
    t.mock.method(driveBridge, 'getChapterPages', async () => ({ ok: true, found: true, pages }));
    const el = key => {
        if (!elements.has(key)) elements.set(key, Object.assign(new EventTarget(), {
            style: {}, dataset: {}, classList: { toggle() {}, add() {}, remove() {} },
            querySelector: el, querySelectorAll: () => [], setAttribute() {},
        }));
        return elements.get(key);
    };
    cleanup = await reader.renderReaderView(el('root'), drive ? { driveFileId: 'demo' } : { mangaId: 1, chapterId: 7 });
    const scrub = page => {
        el('#reader-scrubber').value = String(page);
        el('#reader-scrubber').dispatchEvent(new Event('input'));
    };
    const click = key => el(key).dispatchEvent(new Event('click'));
    return { calls, routes, settings, scrub, click, cleanup };
}

const tick = () => new Promise(resolve => setImmediate(resolve));
for (const [button, hash] of [['#reader-back-btn', '#manga/1'], ['Escape', '#manga/1'],
    ['#reader-prev-ch', '#reader/1/6'], ['#reader-next-ch', '#reader/1/8']]) {
    test('fast ' + button + ' saves the outgoing chapter once with partial-read completion', async t => {
        const f = await fixture(t);
        f.scrub(4);
        f.scrub(6);
        if (button === 'Escape') window.dispatchEvent(Object.assign(new Event('keydown'), { key: 'Escape' }));
        else f.click(button);
        f.cleanup();
        await tick();
        assert.deepEqual(f.routes, [hash]);
        assert.deepEqual(f.calls, [[7, { lastPageRead: 5, isRead: true }]]);
    });
}

test('Drive-only pagehide then cleanup saves exactly once to the existing local key', async t => {
    const f = await fixture(t, { drive: true });
    f.scrub(6);
    window.dispatchEvent(new Event('pagehide'));
    assert.deepEqual(f.calls, [['tachimeowmi:driveProgress:demo', '5']]);
    f.cleanup();
    assert.equal(f.calls.length, 1);
});

for (const drive of [true, false]) {
    test('incognito movement cannot leak when toggled off before exit, drive=' + drive, async t => {
        const f = await fixture(t, { drive, privateMode: true });
        f.scrub(6);
        f.settings.incognitoMode = false;
        window.dispatchEvent(new Event('tachimeowmi:settings-changed'));
        f.cleanup();
        await tick();
        assert.deepEqual(f.calls, []);
    });
}

test('normal debounce finishes the last spread, exit does not repeat it', async t => {
    const f = await fixture(t, { mode: 'double' });
    f.scrub(9);
    await new Promise(resolve => setTimeout(resolve, 525));
    f.cleanup();
    assert.deepEqual(f.calls, [[7, { lastPageRead: 9, isRead: true }]]);
});

test('host flush waits for queued writes in chapter order, even after cleanup', async t => {
    let release;
    const gate = new Promise(resolve => { release = resolve; });
    const f = await fixture(t, { write: () => gate });
    f.scrub(2);
    window.dispatchEvent(new Event('pagehide'));
    await tick();
    f.scrub(6);
    f.cleanup();
    let done = false;
    const close = reader.flushReaderProgress().then(() => { done = true; });
    await tick();
    assert.equal(done, false);
    assert.deepEqual(f.calls, [[7, { lastPageRead: 1, isRead: true }]]);
    release();
    await close;
    assert.deepEqual(f.calls, [[7, { lastPageRead: 1, isRead: true }], [7, { lastPageRead: 5, isRead: true }]]);
});

test('no movement produces no save on close', async t => {
    const f = await fixture(t);
    await reader.flushReaderProgress();
    f.cleanup();
    assert.deepEqual(f.calls, []);
});

test('enabling incognito cancels pending work even if switched off before close', async t => {
    const f = await fixture(t);
    f.scrub(6);
    f.settings.incognitoMode = true;
    window.dispatchEvent(new Event('tachimeowmi:settings-changed'));
    f.settings.incognitoMode = false;
    f.cleanup();
    await tick();
    assert.deepEqual(f.calls, []);
});

test('host gets a failed save result and no duplicate on cleanup', async t => {
    const f = await fixture(t, { write: async () => { throw Error('simulated failure'); } });
    f.scrub(6);
    assert.equal(await reader.flushReaderProgress(), false);
    f.cleanup();
    assert.equal(f.calls.length, 1);
});

test('publishReadingPulseIfAllowed skips Incognito, Drive-only, unverified Vault, and Vault-hidden manga', async () => {
    const sent = [];
    const baseArgs = {
        manga: { id: 1, title: 'Public Manga', sourceId: '10', url: '/manga/1' },
        currentChapter: { id: 5, chapterNumber: 12.5 },
        pageIndex: 4,
        pageCount: 22,
        isDriveOnlyMode: false,
        isIncognito: false,
        getVaultStatus: async () => ({
            ok: true,
            vault: { enabled: true, hasPin: true, isUnlocked: false, hiddenCategoryNames: [], hiddenMangaKeys: ['10|/manga/secret'] },
        }),
        sendPulse: async (payload) => { sent.push(payload); return { ok: true }; },
    };

    // Public manga sends pulse.
    assert.equal(await reader.publishReadingPulseIfAllowed(baseArgs), true);
    assert.equal(sent.length, 1);
    assert.deepEqual(sent[0], {
        manga_key: '10|/manga/1',
        manga_title: 'Public Manga',
        chapter_number: 12.5,
        page_index: 4,
        page_count: 22,
    });

    // Incognito strictly skipped.
    assert.equal(await reader.publishReadingPulseIfAllowed({ ...baseArgs, isIncognito: true }), false);
    // Drive-only strictly skipped.
    assert.equal(await reader.publishReadingPulseIfAllowed({ ...baseArgs, isDriveOnlyMode: true }), false);
    // Unverified Vault strictly fails closed.
    assert.equal(await reader.publishReadingPulseIfAllowed({
        ...baseArgs,
        getVaultStatus: async () => ({ ok: false, offline: true }),
    }), false);
    // Vault-hidden manga strictly skipped.
    assert.equal(await reader.publishReadingPulseIfAllowed({
        ...baseArgs,
        manga: { id: 2, title: 'Secret Manga', sourceId: '10', url: '/manga/secret' },
    }), false);
    // Linked primary hidden in Vault strictly skipped.
    assert.equal(await reader.publishReadingPulseIfAllowed({
        ...baseArgs,
        activityPrimary: { id: 2, title: 'Secret Primary', sourceId: '10', url: '/manga/secret' },
    }), false);
    // Unlocked Vault with hidden manga MUST still be strictly skipped.
    assert.equal(await reader.publishReadingPulseIfAllowed({
        ...baseArgs,
        manga: { id: 2, title: 'Secret Manga', sourceId: '10', url: '/manga/secret' },
        getVaultStatus: async () => ({
            ok: true,
            vault: { enabled: true, hasPin: true, isUnlocked: true, hiddenCategoryNames: [], hiddenMangaKeys: ['10|/manga/secret'] },
        }),
    }), false);
    // Unlocked Vault with hidden category MUST still be strictly skipped.
    assert.equal(await reader.publishReadingPulseIfAllowed({
        ...baseArgs,
        manga: {
            id: 3,
            title: 'Secret Cat Manga',
            sourceId: '10',
            url: '/manga/3',
            categories: { nodes: [{ id: 9, name: 'Private' }] },
        },
        getVaultStatus: async () => ({
            ok: true,
            vault: { enabled: true, hasPin: true, isUnlocked: true, hiddenCategoryNames: ['Private'], hiddenMangaKeys: [] },
        }),
    }), false);
    // visibilityVerified === false strictly fails closed.
    assert.equal(await reader.publishReadingPulseIfAllowed({
        ...baseArgs,
        getVaultStatus: async () => ({
            ok: true,
            visibilityVerified: false,
            vault: { enabled: true, hasPin: true, isUnlocked: false, hiddenCategoryNames: [], hiddenMangaKeys: [] },
        }),
    }), false);
    assert.equal(sent.length, 1);
});
