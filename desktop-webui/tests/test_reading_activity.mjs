import test from 'node:test';
import assert from 'node:assert/strict';
import {
    ACTIVITY_KEY, activityClock, activityDevice, dailyGoal, isPublicReadingRoute, localDay,
    mergeActivity, pendingActivity, summarizeActivity, trackActivity,
} from '../js/reading-activity.js';
import { api, isMangaHiddenByVault, vaultBridge } from '../js/graphql.js';
import { renderMoreView } from '../js/views/more.js';
import { flushReaderProgress, renderReaderView } from '../js/views/reader.js';
import { store } from '../js/state.js';
import { LINKED_SOURCES_META_KEY, serializeWork } from '../js/linked-sources.js';

const A = 'a'.repeat(32);
const B = 'b'.repeat(32);
const DAY = '2024-02-29';
const title = (id, rows, extra = {}) => ({
    id, sourceId: 9, url: '/series/' + id, title: 'Series ' + id, genre: ['History'], inLibrary: true, categories: [],
    meta: [{ key: ACTIVITY_KEY, value: JSON.stringify(rows) }], ...extra,
});

test('component maxima, canonical ordering and repeated sync do not duplicate counters', () => {
    const x = JSON.stringify([[DAY, B, 45, 0], [DAY, A, 11, 2]]);
    const y = JSON.stringify([[DAY, A, 17, 1], [DAY, B, 0, 1]]);
    const expected = [[DAY, A, 17, 2], [DAY, B, 45, 1]];
    assert.deepEqual(mergeActivity(x, y), expected);
    assert.deepEqual(mergeActivity(y, x, JSON.stringify(expected)), expected);
});

test('Statistics combines valid duplicate metadata keys without counting overlaps twice', () => {
    const manga = title(1, [[DAY, A, 400, 2]]);
    manga.meta.unshift({ key: ACTIVITY_KEY, value: 'invalid' });
    manga.meta.push({ key: ACTIVITY_KEY, value: JSON.stringify([[DAY, A, 500, 1], [DAY, B, 1000, 1]]) });
    const result = summarizeActivity([manga], new Date(2024, 1, 29, 12));
    assert.deepEqual(result.days.get(DAY), { ms: 1500, count: 3 });
});

test('strict dates, device, integer types, bounds and byte limit; skip malformed siblings', () => {
    const good = [['0001-01-01', A, 0, 0], [DAY, A, 86400000, 100000]];
    const rows = [...good, ['0000-01-01', B, 1, 1], ['2023-02-29', B, 1, 1], ['2024-02-30', B, 1, 1],
        ['2024-2-28', B, 1, 1], [DAY, B.toUpperCase(), 10, 1], [DAY, 'abc', 10, 1],
        [DAY, B, '42', 0], [DAY, B, 1.5, 1], [DAY, B, 1, false], [DAY, B, -1, 1],
        [DAY, B, 86400001, 0], [DAY, B, 0, 100001], [DAY, B, 0, 1, 'extra'], null, {}];
    assert.deepEqual(mergeActivity('{}', 'broken', null, JSON.stringify(rows)), good);
    const multibyte = JSON.stringify([...good, '界'.repeat(90000)]);
    assert.ok(multibyte.length < 262144);
    assert.deepEqual(mergeActivity(multibyte), []);
});

test('retains only the latest 2048 distinct keys, independent of input order', () => {
    const rows = Array.from({ length: 2050 }, (_, i) => [DAY, i.toString(16).padStart(32, '0'), i, 1]);
    assert.deepEqual(mergeActivity(JSON.stringify([...rows].reverse())), rows.slice(2));
});

test('local midnight, inactive gaps and a two-minute cap not reset by checkpoints', () => {
    const clock = activityClock();
    const start = new Date(2024, 1, 29, 23, 59, 30).getTime();
    clock.sample(start, true);
    clock.sample(start + 45000, true);
    clock.sample(start + 900000, true);
    clock.sample(start + 910000, true, true);
    clock.sample(start + 920000, false);
    clock.sample(start + 1500000, true);
    clock.sample(start + 1505000, false);
    assert.deepEqual([...clock.take()], [
        [DAY, { ms: 30000, count: 0 }], ['2024-03-01', { ms: 105000, count: 0 }],
    ]);
    assert.equal(clock.take().size, 0);
});

test('Monday week boundary, year review, streak, genres and no backfill from history', () => {
    const rows = [
        ['2023-12-31', A, 900000, 2], ['2024-01-01', A, 300000, 1],
        ['2024-01-01', B, 300000, 0], ['2024-01-02', A, 0, 1], ['2024-01-04', A, 999, 2],
    ];
    const one = title(1, rows, { genre: ['History', 'History'] });
    const two = title(2, [['2024-01-01', B, 60000, 0]]);
    const three = title(3, [], { lastReadChapter: { lastReadAt: 900000, chapterNumber: 9 } });
    const now = new Date(2024, 0, 3, 12);
    const summary = summarizeActivity([one, two, one, three], now);
    assert.deepEqual(summary.totals, { today: 0, week: 660000, month: 660000, year: 660000 });
    assert.equal(summary.streak, 3);
    assert.equal(summary.series[0].label, 'Series 1');
    assert.deepEqual(summary.genres, [{ label: 'History', ms: 660000 }]);
    assert.deepEqual(summary.review, { year: 2024, ms: 660000, count: 2, days: 2, titles: 2 });
    assert.equal(summary.speed, 7200000 / 660000);
    assert.equal(summarizeActivity([one], now, 2023).review.ms, 900000);
    assert.equal(summarizeActivity([three], now).speed, null);
});

function globals(t) {
    const storage = new Map();
    const values = {
        document: Object.assign(new EventTarget(), { hidden: false }),
        window: new EventTarget(),
        localStorage: { getItem: key => storage.get(key) ?? null, setItem: (key, value) => storage.set(key, value) },
    };
    for (const [name, value] of Object.entries(values)) {
        const old = Object.getOwnPropertyDescriptor(globalThis, name);
        Object.defineProperty(globalThis, name, { configurable: true, value });
        t.after(() => {
            if (old) Object.defineProperty(globalThis, name, old);
            else delete globalThis[name];
        });
    }
}

test('installation ID is stable and goal can be disabled', t => {
    globals(t);
    const id = activityDevice();
    assert.match(id, /^[0-9a-f]{32}$/);
    assert.equal(activityDevice(), id);
    assert.equal(dailyGoal(), 20);
    assert.equal(dailyGoal(0), 0);
    assert.equal(dailyGoal(), 0);
    assert.equal(dailyGoal(180), 180);
});

function session(t, { vault = {}, alreadyRead = false, onRead = () => {} } = {}) {
    globals(t);
    const start = new Date(2024, 1, 29, 12).getTime();
    let time = start;
    let privateMode = false;
    const ops = [];
    const manga = title(1, []);
    const source = title(2, [], { categories: { nodes: [{ name: 'Secret shelf' }] } });
    const latest = title(1, [[DAY, B, 1700, 1], [DAY, A, 120, 2]]);
    latest.meta.push({ key: ACTIVITY_KEY, value: 'malformed' },
        { key: ACTIVITY_KEY, value: JSON.stringify([[DAY, A, 420, 1]]) });
    t.mock.method(globalThis, 'fetch', async (url, init) => {
        assert.equal(url, '/api/graphql');
        const { query, variables } = JSON.parse(init.body);
        if (query.includes('query ReadingActivity')) {
            ops.push('read');
            await onRead();
            return Response.json({ data: { manga: latest } });
        }
        assert.match(query, /mutation SetReadingActivity/);
        const { meta } = variables.input;
        assert.equal(meta.mangaId, 1);
        assert.equal(meta.key, ACTIVITY_KEY);
        ops.push('write');
        latest.meta = [meta];
        return Response.json({ data: { setMangaMeta: { meta } } });
    });
    const tracker = trackActivity({
        manga, source, api, alreadyRead, vaultBridge: { getStatus: async () => ({ ok: true, vault }) },
        incognito: () => privateMode, readable: () => true, hidden: isMangaHiddenByVault,
        device: () => A, now: () => time,
    });
    t.after(() => tracker.stop());
    return {
        tracker, ops, advance(ms) { time += ms; },
        rows: () => mergeActivity(...latest.meta.map(m => m.value)),
        privacy(enabled) {
            privateMode = enabled;
            window.dispatchEvent(new Event('tachimeowmi:settings-changed'));
        },
    };
}

test('fresh remote rows survive serialized writes to linked primary; completion counts once', async t => {
    const f = session(t);
    f.advance(4000);
    f.tracker.move(true, true);
    f.tracker.flush(Promise.resolve(true));
    f.advance(1000);
    f.tracker.move(true, true);
    f.tracker.flush(Promise.resolve(true));
    f.tracker.stop();
    assert.equal(await pendingActivity(), true);
    assert.deepEqual(f.ops, ['read', 'write', 'read', 'write']);
    assert.deepEqual(f.rows(), [[DAY, A, 5420, 3], [DAY, B, 1700, 1]]);
});

test('blur and background intervals excluded; an already-read chapter does not count again', async t => {
    const f = session(t, { alreadyRead: true });
    f.advance(1000);
    window.dispatchEvent(new Event('blur'));
    f.advance(120000);
    window.dispatchEvent(new Event('focus'));
    f.advance(2000);
    document.hidden = true;
    document.dispatchEvent(new Event('visibilitychange'));
    f.advance(60000);
    document.hidden = false;
    document.dispatchEvent(new Event('visibilitychange'));
    f.advance(4000);
    f.tracker.move(true, true);
    f.tracker.flush(Promise.resolve(true));
    f.tracker.stop();
    await pendingActivity();
    assert.deepEqual(f.rows()[0], [DAY, A, 7420, 2]);
});

test('failed chapter mutation never creates a completion', async t => {
    const f = session(t);
    f.advance(2000);
    f.tracker.move(true, true);
    f.tracker.flush(Promise.resolve(false));
    f.tracker.stop();
    await pendingActivity();
    assert.deepEqual(f.rows()[0], [DAY, A, 2420, 2]);
});

test('an unlocked Vault source remains excluded even when primary is public', async t => {
    const f = session(t, { vault: { isUnlocked: true, hiddenCategoryNames: ['secret shelf'] } });
    f.advance(5000);
    f.tracker.stop();
    await pendingActivity();
    assert.deepEqual(f.ops, []);
});

test('direct backup route without a work ID inherits primary privacy; unresolved work fails closed', async t => {
    globals(t);
    const primary = title(1, [], { categories: { nodes: [{ name: 'Secret' }] } });
    const backup = title(2, []);
    const plain = title(3, []);
    primary.meta.push({ key: LINKED_SOURCES_META_KEY, value: serializeWork({ sources: [primary, backup] }) });
    const library = [primary, backup, plain];
    const vault = { isUnlocked: true, hiddenCategoryNames: ['Secret'] };
    const visible = (source, owner, id) => isPublicReadingRoute(library, source, owner, id, vault, isMangaHiddenByVault);
    assert.equal(visible(plain, null, plain.id), true);
    assert.equal(visible({ ...plain, categories: undefined }, null, plain.id), false);
    assert.equal(visible({ ...plain, sourceId: 'invalid' }, null, plain.id), false);
    assert.equal(visible(backup, null, backup.id), false);
    assert.equal(visible(backup, primary, primary.id), false);
    assert.equal(visible(plain, null, primary.id), false);
    assert.equal(isPublicReadingRoute(library, backup, primary, primary.id, {}, isMangaHiddenByVault), true);
    const save = t.mock.method(api, 'setReadingActivity', async () => true);
    t.mock.method(api, 'getLibrary', async () => library);
    let time = 0;
    const opts = {
        manga: backup, source: backup, api, vaultBridge: { getStatus: async () => ({ ok: true, vault }) },
        incognito: () => false, readable: () => true, hidden: isMangaHiddenByVault, device: () => A, now: () => time,
    };
    assert.equal(trackActivity({ ...opts, workId: primary.id }), null);
    const tracker = trackActivity(opts);
    time += 10000;
    tracker.move(true, true);
    tracker.flush(Promise.resolve(true));
    tracker.stop();
    await pendingActivity();
    assert.equal(save.mock.callCount(), 0);
});

test('privacy transition during a metadata fetch invalidates queued activity even after switching back', async t => {
    const f = session(t, { onRead: () => {
        f.privacy(true);
        f.advance(42000);
        f.privacy(false);
    } });
    f.advance(8000);
    f.tracker.flush();
    await pendingActivity();
    f.tracker.stop();
    await pendingActivity();
    assert.deepEqual(f.ops, ['read']);
});

async function openReader(t, imageOverrides = []) {
    globals(t);
    const chapter = { chapterNumber: 7, isDownloaded: true, isRead: false, name: 'Seven' };
    const manga = title(1, [], { chapters: [
        { ...chapter, id: 7, scanlator: 'Team A' }, { ...chapter, id: 8, scanlator: 'Team B' },
    ] });
    let time = new Date(2024, 1, 29, 12).getTime();
    t.mock.method(Date, 'now', () => time);
    t.mock.method(store, 'getReaderPrefs', () => ({ mode: 'paged-ltr' }));
    t.mock.method(store, 'getAppSettings', () => ({ incognitoMode: false }));
    t.mock.method(api, 'getManga', async () => manga);
    t.mock.method(api, 'fetchChapterPages', async () => ({ pages: ['/1.png', '/2.png'] }));
    t.mock.method(vaultBridge, 'getStatus', async () => ({ ok: true, vault: {} }));
    const saved = [];
    t.mock.method(api, 'updateChapter', async (id, patch) => { if (patch.isRead) saved.push(id); });
    t.mock.method(api, 'updateChapters', async ids => saved.push(...ids));
    t.mock.method(api, 'setReadingActivity', async (_, derive) => {
        manga.meta[0].value = derive(manga);
        return true;
    });
    const elements = new Map();
    function el(key) {
        if (!elements.has(key)) elements.set(key, Object.assign(new EventTarget(), {
            style: {}, dataset: {}, classList: { toggle() {}, add() {}, remove() {} },
            querySelector: el, querySelectorAll: () => [], setAttribute() {},
        }));
        return elements.get(key);
    }
    const box = () => ({ top: 0, bottom: 700, left: 0, right: 400 });
    el('#reader-stage').getBoundingClientRect = box;
    const images = [0, 1].map(i => Object.assign(el('img[data-page-idx="' + i + '"]'), {
        complete: true, naturalHeight: 700, naturalWidth: 400, getBoundingClientRect: box, decode: async () => {},
    }, imageOverrides[i]));
    const close = await renderReaderView(el('root'), { mangaId: 1, chapterId: 7 });
    t.after(close);
    return {
        close, saved, images, rows: () => mergeActivity(manga.meta[0].value),
        advance(ms) { time += ms; },
        scrub(page) {
            const scrub = el('#reader-scrubber');
            scrub.value = String(page);
            scrub.dispatchEvent(new Event('input'));
        },
        stage: el('#reader-stage'),
    };
}

test('real scrubber, close and host flush count one chapter, not its other uploads', async t => {
    const f = await openReader(t);
    f.advance(15000);
    f.scrub(2);
    await Promise.resolve();
    f.close();
    assert.equal(await flushReaderProgress(), true);
    assert.deepEqual(f.saved.sort(), [7, 8]);
    assert.deepEqual(f.rows(), [[DAY, activityDevice(), 15000, 1]]);
});

test('loading and failed pages never earn activity or a mirrored completion', async t => {
    const f = await openReader(t, [{ complete: false }, { decode: async () => { throw new Error('Image error'); } }]);
    f.advance(10000);
    f.scrub(2);
    await Promise.resolve();
    f.advance(10000);
    f.close();
    await flushReaderProgress();
    assert.deepEqual(f.saved, []);
    assert.deepEqual(f.rows(), []);
});

test('late decode after a page switch cannot claim time or complete a different page', async t => {
    let finish;
    const f = await openReader(t, [{}, { decode: () => new Promise(resolve => { finish = resolve; }) }]);
    f.advance(2000);
    f.scrub(2);
    f.advance(10000);
    f.scrub(1);
    finish();
    await Promise.resolve();
    f.advance(3000);
    f.close();
    await flushReaderProgress();
    assert.deepEqual(f.saved, []);
    assert.deepEqual(f.rows(), [[DAY, activityDevice(), 5000, 0]]);
});

test('an offscreen page earns no time until visible; a slow final decode can finish after progress saved', async t => {
    let finish;
    const f = await openReader(t, [
        { getBoundingClientRect: () => ({ top: 900, bottom: 1600, left: 0, right: 400 }) },
        { decode: () => new Promise(resolve => { finish = resolve; }) },
    ]);
    f.advance(10000);
    f.images[0].getBoundingClientRect = f.stage.getBoundingClientRect;
    f.stage.dispatchEvent(new Event('scroll'));
    await Promise.resolve();
    f.advance(1500);
    f.scrub(2);
    await flushReaderProgress();
    assert.deepEqual(f.saved, []);
    f.advance(9000);
    finish();
    await Promise.resolve();
    f.advance(3000);
    f.close();
    await flushReaderProgress();
    assert.deepEqual(f.saved.sort(), [7, 8]);
    assert.deepEqual(f.rows(), [[DAY, activityDevice(), 4500, 1]]);
});

test('Statistics excludes hidden titles and escapes public text; controls change goal and calendar', async t => {
    globals(t);
    const day = localDay(new Date());
    t.mock.method(api, 'getLibrary', async () => [
        title(1, [[day, A, 900000, 1]], { title: '<Sample>' }),
        title(2, [[day, A, 2000000, 3]], { title: 'Secret title' }),
    ]);
    t.mock.method(vaultBridge, 'getStatus', async () => ({
        ok: true, vault: { isUnlocked: true, hiddenCategoryNames: [], hiddenMangaKeys: ['9|/series/2'] },
    }));
    const buttons = ['prev', 'next', 'increase', 'decrease'].map(activity => ({
        dataset: { activity }, focus() {}, addEventListener(_, handler) { this.click = handler; },
    }));
    const panel = { querySelectorAll: () => buttons, querySelector: () => buttons[0] };
    const root = { querySelector: name => name === '#reading-activity' ? panel : null };
    const cleanup = await renderMoreView(root, { section: 'stats' });
    t.after(cleanup);
    await new Promise(resolve => setImmediate(resolve));
    assert.match(panel.innerHTML, /&lt;Sample&gt;/);
    assert.doesNotMatch(panel.innerHTML, /Secret title|<Sample>/);
    assert.match(panel.innerHTML, /15 min/);
    buttons[2].click();
    assert.match(panel.innerHTML, /25 min/);
    buttons[0].click();
    assert.ok(!panel.innerHTML.includes('datetime="' + day + '"'));
    buttons[1].click();
    assert.ok(panel.innerHTML.includes('datetime="' + day + '"'));
});

const tick = () => new Promise(resolve => setImmediate(resolve));
const verified = {
    ok: true, vault: { enabled: true, isUnlocked: false, hiddenCategoryNames: [], hiddenMangaKeys: [] },
};
function statsRoot() {
    let html = '';
    let panel;
    return {
        set innerHTML(value) {
            html = value;
            panel = value.includes('id="reading-activity"') ? { querySelectorAll: () => [] } : null;
        },
        get innerHTML() { return html + (panel?.innerHTML || ''); },
        querySelector(key) { return key === '#reading-activity' ? panel : null; },
    };
}

function lockEvent() {
    const event = new Event('tachimeowmi:vault-changed');
    event.detail = { ...verified.vault, visibilityVerified: false };
    window.dispatchEvent(event);
}

test('Statistics clears immediately at lock and rejects offline and unverified visibility replies', async t => {
    globals(t);
    const root = statsRoot();
    const day = localDay(new Date());
    const library = t.mock.method(api, 'getLibrary', async () => [title(1, [[day, A, 60000, 1]])]);
    let reply = verified;
    t.mock.method(vaultBridge, 'getStatus', async () => reply);
    t.after(await renderMoreView(root, { section: 'stats' }));
    await tick();
    assert.match(root.innerHTML, /Series 1/);
    for (const invalid of [
        { ...verified, offline: true }, { ok: false, offline: true },
        { ...verified, vault: { ...verified.vault, visibilityVerified: false } },
    ]) {
        reply = invalid;
        lockEvent();
        assert.doesNotMatch(root.innerHTML, /Series 1|reading-activity/);
        await tick();
        assert.match(root.innerHTML, /Could not check Vault privacy/);
        assert.doesNotMatch(root.innerHTML, /Series 1|reading-activity/);
    }
    assert.equal(library.mock.callCount(), 1);
    reply = { ok: true, vault: { ...verified.vault, hiddenMangaKeys: ['9|/series/1'] } };
    window.dispatchEvent(new Event('tachimeowmi:vault-changed'));
    await tick();
    assert.match(root.innerHTML, /reading-activity/);
    assert.doesNotMatch(root.innerHTML, /Series 1/);
});

test('an old initial library response cannot repaint Statistics after a failed Vault recheck', async t => {
    globals(t);
    const root = statsRoot();
    let finish;
    t.mock.method(api, 'getLibrary', () => new Promise(resolve => { finish = resolve; }));
    let offline = false;
    t.mock.method(vaultBridge, 'getStatus', async () => {
        if (offline) throw new Error('Offline');
        return verified;
    });
    t.after(await renderMoreView(root, { section: 'stats' }));
    await tick();
    offline = true;
    lockEvent();
    await tick();
    finish([title(1, [[localDay(new Date()), A, 60000, 1]])]);
    await tick();
    assert.match(root.innerHTML, /Could not check Vault privacy/);
    assert.doesNotMatch(root.innerHTML, /Series 1|reading-activity/);
});
