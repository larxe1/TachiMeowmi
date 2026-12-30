import { LINKED_SOURCES_META_KEY, parseWork, sourceKey } from './linked-sources.js';

// Each installation owns one counter pair per local day and title. Only the
// counters travel with manga metadata; the writer's identity stays local.
export const ACTIVITY_KEY = 'tachimeowmi.activityV1';
const GOAL_KEY = 'tachimeowmi:dailyMinutes';
const DEVICE_KEY = 'tachimeowmi:activityDevice';
const DEVICE = /^[0-9a-f]{32}$/;
const MAX_BYTES = 262144;
const MAX_ROWS = 2048;
const DAY_MS = 86400000;
const MAX_COMPLETIONS = 100000;
const IDLE_MS = 120000;

const keyOf = entry => sourceKey(entry?.sourceId ?? entry?.source?.id, entry?.url);

function verifiable(entry, vault) {
    return /^-?\d+\|/.test(keyOf(entry)) && Boolean(String(entry?.url ?? '').trim()) &&
        (!vault.hiddenCategoryNames?.length || Array.isArray(entry?.categories?.nodes ?? entry?.categories));
}

function linkedKeys(manga) {
    const links = new Set();
    for (const item of Array.isArray(manga?.meta) ? manga.meta : []) {
        if (item?.key !== LINKED_SOURCES_META_KEY) continue;
        const sources = parseWork(item.value)?.sources;
        if (!sources?.length || keyOf(sources[0]) !== keyOf(manga)) continue;
        for (const backup of sources.slice(1)) links.add(keyOf(backup));
    }
    return links;
}

// Links live on the primary, not its backups. Resolve privacy from the whole
// library, including mixed-category membership and direct backup deep links.
export function readingVault(library, vault, hidden) {
    const locked = { ...vault, isUnlocked: false };
    const excluded = new Set(locked.hiddenMangaKeys ?? []);
    if (!excluded.size && !locked.hiddenCategoryNames?.length) return locked;
    const links = new Map();
    for (const entry of library) {
        const own = keyOf(entry);
        if (!verifiable(entry, locked) || hidden(entry, locked)) excluded.add(own);
        for (const backup of linkedKeys(entry)) {
            if (!links.has(own)) links.set(own, new Set());
            if (!links.has(backup)) links.set(backup, new Set());
            links.get(own).add(backup);
            links.get(backup).add(own);
        }
    }
    // Set iteration also visits newly discovered neighbors, including nested links.
    for (const key of excluded) {
        for (const neighbor of links.get(key) ?? []) excluded.add(neighbor);
    }
    return { ...locked, hiddenMangaKeys: [...excluded] };
}

export function isPublicReadingRoute(library, source, primary, workId, vault, hidden) {
    if (!Array.isArray(library) || !source || !vault || Number((primary || source).id) !== Number(workId)) return false;
    const owner = library.find(m => Number(m.id) === Number(workId));
    if (!owner || keyOf(owner) !== keyOf(primary || source)) return false;
    if (![source, primary || source, owner].every(entry => verifiable(entry, vault))) return false;
    if (Number(source.id) !== Number(workId) && !linkedKeys(owner).has(keyOf(source))) return false;
    const locked = readingVault(library, vault, hidden);
    return !hidden(owner, locked) && !hidden(source, locked) && !hidden(primary || source, locked);
}

export function localDay(date) {
    return [String(date.getFullYear()).padStart(4, '0'), String(date.getMonth() + 1).padStart(2, '0'),
        String(date.getDate()).padStart(2, '0')].join('-');
}

function validDay(day) {
    if (typeof day !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(day) || day.startsWith('0000')) return false;
    const date = new Date(day + 'T00:00:00Z');
    return Number.isFinite(date.valueOf()) && date.toISOString().slice(0, 10) === day;
}

function rowsFrom(raw) {
    if (typeof raw !== 'string' || raw.length > MAX_BYTES || new TextEncoder().encode(raw).length > MAX_BYTES) return [];
    try {
        // JSON numbers written as floats/exponents are not integers on the
        // other clients, even when JS would round them to an integer.
        const rows = JSON.parse(raw, (_key, value, context) =>
            typeof value === 'number' && context?.source && !/^-?\d+$/.test(context.source) ? null : value);
        return Array.isArray(rows) ? rows : [];
    } catch {
        return [];
    }
}

export function mergeActivity(...ledgers) {
    const counters = new Map();
    for (const raw of ledgers) {
        for (const row of rowsFrom(raw)) {
            if (!Array.isArray(row) || row.length !== 4) continue;
            const [day, device, ms, count] = row;
            if (!validDay(day) || typeof device !== 'string' || !DEVICE.test(device) ||
                !Number.isInteger(ms) || ms < 0 || ms > DAY_MS ||
                !Number.isInteger(count) || count < 0 || count > MAX_COMPLETIONS) continue;
            const key = day + device;
            const prior = counters.get(key);
            counters.set(key, [day, device, Math.max(ms, prior?.[2] ?? 0), Math.max(count, prior?.[3] ?? 0)]);
        }
    }
    return [...counters.keys()].sort().slice(-MAX_ROWS).map(key => counters.get(key));
}

function ledgerOf(manga) {
    if (!Array.isArray(manga?.meta)) return null;
    const values = manga.meta.filter(m => m?.key === ACTIVITY_KEY).map(m => m.value);
    return values.length > 1 ? JSON.stringify(mergeActivity(...values)) : values[0];
}

export function activityDevice(storage = localStorage) {
    const existing = storage.getItem(DEVICE_KEY);
    if (DEVICE.test(existing)) return existing;
    const bytes = crypto.getRandomValues(new Uint8Array(16));
    const id = Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('');
    storage.setItem(DEVICE_KEY, id);
    return id;
}

export function dailyGoal(next) {
    try {
        if (next !== undefined) localStorage.setItem(GOAL_KEY, String(next));
        const raw = localStorage.getItem(GOAL_KEY);
        if (raw !== null && /^\d+$/.test(raw) && Number(raw) <= 180 && Number(raw) % 5 === 0) return Number(raw);
    } catch {
        if (next !== undefined) return null;
    }
    return 20;
}

function leaders(times) {
    return [...times].filter(([, ms]) => ms > 0)
        .sort(([a, left], [b, right]) => right - left || a.localeCompare(b))
        .slice(0, 5).map(([label, ms]) => ({ label, ms }));
}

export function summarizeActivity(library, now = new Date(), reviewYear = now.getFullYear()) {
    const today = localDay(now);
    const monday = new Date(now);
    monday.setDate(now.getDate() - (now.getDay() + 6) % 7);
    const start = localDay(monday);
    const days = new Map();
    const series = new Map();
    const genres = new Map();
    const seen = new Set();
    const review = { year: reviewYear, ms: 0, count: 0, days: 0, titles: 0 };
    for (const manga of library) {
        if (seen.has(manga.id)) continue;
        seen.add(manga.id);
        let titleTime = 0;
        let included = false;
        for (const [day, , ms, count] of mergeActivity(ledgerOf(manga))) {
            if (day > today || (!ms && !count)) continue;
            const total = days.get(day) || { ms: 0, count: 0 };
            total.ms += ms;
            total.count += count;
            days.set(day, total);
            if (day.slice(0, 4) === String(reviewYear)) {
                included = true;
                titleTime += ms;
            }
        }
        if (!included) continue;
        review.titles++;
        const title = String(manga.title || 'Untitled');
        series.set(title, (series.get(title) || 0) + titleTime);
        const tags = Array.isArray(manga.genre) ? manga.genre.map(g => String(g || '').trim()) : [];
        for (const genre of new Set(tags.filter(Boolean))) genres.set(genre, (genres.get(genre) || 0) + titleTime);
    }
    const totals = { today: days.get(today)?.ms ?? 0, week: 0, month: 0, year: 0 };
    for (const [day, { ms, count }] of days) {
        if (day >= start) totals.week += ms;
        if (day.startsWith(today.slice(0, 7))) totals.month += ms;
        if (day.startsWith(today.slice(0, 4))) totals.year += ms;
        if (day.startsWith(String(reviewYear) + '-')) {
            review.days++;
            review.ms += ms;
            review.count += count;
        }
    }
    const cursor = new Date(now);
    if (!days.has(today)) cursor.setDate(cursor.getDate() - 1);
    let streak = 0;
    while (days.has(localDay(cursor))) {
        streak++;
        cursor.setDate(cursor.getDate() - 1);
    }
    const speed = review.ms && review.count ? review.count * 3600000 / review.ms : null;
    return { days, totals, streak, review, speed, series: leaders(series), genres: leaders(genres) };
}

function increment(base, deltas, device) {
    const rows = mergeActivity(base);
    for (const [day, { ms, count }] of deltas) {
        const row = rows.find(r => r[0] === day && r[1] === device);
        if (row) {
            row[2] = Math.min(DAY_MS, row[2] + ms);
            row[3] = Math.min(MAX_COMPLETIONS, row[3] + count);
        } else rows.push([day, device, Math.min(DAY_MS, ms), Math.min(MAX_COMPLETIONS, count)]);
    }
    return JSON.stringify(mergeActivity(JSON.stringify(rows)));
}

// Cap unattended pages even if the periodic checkpoint keeps firing. Split at
// local midnight, not at multiples of 24 hours (DST and non-UTC time zones).
export function activityClock() {
    let cursor = null;
    let deadline = 0;
    let deltas = new Map();
    function add(day, ms, count) {
        const current = deltas.get(day) || { ms: 0, count: 0 };
        current.ms += ms;
        current.count += count;
        deltas.set(day, current);
    }
    function sample(now, active, interaction = false) {
        const end = Math.min(now, deadline);
        while (cursor !== null && cursor < end) {
            const date = new Date(cursor);
            const boundary = new Date(cursor);
            boundary.setHours(24, 0, 0, 0);
            const until = Math.min(end, boundary.getTime());
            add(localDay(date), until - cursor, 0);
            cursor = until;
        }
        if (active && (cursor === null || interaction || now < cursor)) deadline = now + IDLE_MS;
        cursor = active ? now : null;
    }
    return {
        sample,
        reset() { cursor = null; deltas.clear(); },
        take() {
            const batch = deltas;
            deltas = new Map();
            return batch;
        },
    };
}

// A URL, a lazy placeholder and a failed image can all occupy the viewport.
// Only decode the displayed page; a late decode on a discarded stage is inert.
export function observeReadingPage(stage, currentImage, changed) {
    const states = new WeakMap();
    let stopped = false;
    function ready() {
        const img = currentImage();
        if (stopped || !img?.complete || !(img.naturalHeight > 0) || img.naturalWidth === 0 ||
            img.isConnected === false || !img.getBoundingClientRect) return false;
        const page = img.getBoundingClientRect();
        const box = stage.getBoundingClientRect();
        const bottom = box.bottom ?? box.top + stage.clientHeight;
        if (!(Math.min(page.bottom, bottom, window.innerHeight ?? Infinity) > Math.max(page.top, box.top, 0)) ||
            (page.right != null && Math.min(page.right, box.right, window.innerWidth ?? Infinity) <=
                Math.max(page.left, box.left, 0))) {
            return false;
        }
        if (!img.decode) return states.get(img) !== false;
        if (!states.has(img)) {
            const attempt = {};
            states.set(img, attempt);
            function settle(ok) {
                if (stopped || states.get(img) !== attempt) return;
                states.set(img, ok);
                if (img === currentImage()) changed();
            }
            img.decode().then(() => settle(true), () => settle(false));
        }
        return states.get(img) === true;
    }
    const imageEvent = event => {
        if (event.type === 'error') states.set(event.target, false);
        else if (states.get(event.target) === false) states.delete(event.target);
        if (!stopped && event.target === currentImage()) changed();
    };
    stage.addEventListener('load', imageEvent, true);
    stage.addEventListener('error', imageEvent, true);
    stage.addEventListener('scroll', changed, { passive: true });
    window.addEventListener('resize', changed);
    return {
        ready,
        stop() {
            stopped = true;
            stage.removeEventListener('load', imageEvent, true);
            stage.removeEventListener('error', imageEvent, true);
            stage.removeEventListener('scroll', changed);
            window.removeEventListener('resize', changed);
        },
    };
}

// Serialize across chapter routes, including fast next/previous navigation.
const writes = new Map();

export function pendingActivity() {
    return Promise.all(writes.values()).then(results => !results.includes(false));
}

export function trackActivity({
    api, vaultBridge, hidden, manga, source, alreadyRead, incognito, readable,
    workId = manga?.id, now = Date.now, device = activityDevice,
}) {
    if (!manga?.inLibrary || !manga.id || !source?.id || Number(manga.id) !== Number(workId)) return null;
    const clock = activityClock();
    let generation = 0;
    let focused = document.hasFocus?.() ?? true;
    let stopped = false;
    let completed = alreadyRead;
    let dirtyCompletion = null;
    let privacyLibrary = null;

    function active() {
        return !stopped && focused && !document.hidden && !incognito() && readable();
    }
    function reset() {
        generation++;
        privacyLibrary = null;
        clock.reset();
        dirtyCompletion = null;
    }
    function sample(interaction = false) {
        if (incognito()) reset();
        else clock.sample(now(), active(), interaction);
    }
    function flush(progress) {
        sample();
        const batch = clock.take();
        const finish = progress ? dirtyCompletion : null;
        if (finish !== null) {
            dirtyCompletion = null;
            completed = true;
        }
        if (!batch.size && finish === null) return;
        const current = generation;
        const allowed = () => current === generation && !incognito();
        const save = async () => {
            if (!allowed()) return true;
            if (finish !== null) {
                if (await progress === true) {
                    const day = localDay(new Date(finish));
                    const row = batch.get(day) || { ms: 0, count: 0 };
                    row.count++;
                    batch.set(day, row);
                } else completed = false;
            }
            if (!batch.size || !allowed()) return true;
            const status = await vaultBridge.getStatus();
            if (!allowed() || !status?.ok || !status.vault) return true;
            const locked = { ...status.vault, isUnlocked: false };
            if (hidden(manga, locked) || hidden(source, locked)) return true;
            if (locked.hiddenMangaKeys?.length || locked.hiddenCategoryNames?.length) {
                // Fetch once per privacy epoch, not on every 30-second checkpoint.
                const library = privacyLibrary ?? await api.getLibrary();
                if (!allowed() || !isPublicReadingRoute(library, source, manga, workId, locked, hidden)) return true;
                privacyLibrary = library;
            }
            return api.setReadingActivity(manga.id, latest => {
                if (!allowed() || !latest?.inLibrary || !verifiable(latest, locked) || keyOf(latest) !== keyOf(manga) ||
                    !Array.isArray(latest.meta) || hidden(latest, locked)) return null;
                return increment(ledgerOf(latest), batch, device());
            });
        };
        const task = (writes.get(manga.id) || Promise.resolve()).then(save).catch(() => false);
        writes.set(manga.id, task);
        task.then(() => {
            if (writes.get(manga.id) === task) writes.delete(manga.id);
        });
    }

    function pause() {
        focused = false;
        flush();
    }
    function resume() {
        focused = true;
        sample();
    }
    function visibility() {
        if (document.hidden) pause();
        else if (document.hasFocus?.() ?? true) resume();
    }
    function privacy() {
        reset();
        sample();
    }
    const events = [
        [window, 'blur', pause], [window, 'focus', resume], [window, 'pagehide', pause],
        [window, 'pageshow', visibility], [document, 'visibilitychange', visibility],
        [window, 'tachimeowmi:settings-changed', privacy], [window, 'tachimeowmi:vault-changed', privacy],
    ];
    for (const [target, name, handler] of events) target.addEventListener(name, handler);
    sample();
    const checkpoint = setInterval(flush, 30000);
    return {
        sample,
        move(finished, manual) {
            sample(manual);
            if (!completed) dirtyCompletion = active() && finished ? now() : null;
        },
        flush,
        stop() {
            if (stopped) return;
            stopped = true;
            clearInterval(checkpoint);
            for (const [target, name, handler] of events) target.removeEventListener(name, handler);
            flush();
        },
    };
}
