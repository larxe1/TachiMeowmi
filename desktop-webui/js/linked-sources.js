// TachiMeowmi Desktop v2 — one title read from several sources.
//
// A title can be linked to the same series on other sources. The first source is the title's own entry
// in the library; the others are backups. Their chapters are merged into one list by chapter number,
// so a chapter the first source lacks is read from a backup. The Android app follows the same rules in
// app/src/main/java/app/tachimeowmi/data/MeowmiMultiSourceRepository.kt; keep the two in step.
//
// The links live in the library entry's notes on the engine, so that sync can carry them to the phone.
// The sync bridge reads and writes the same note (tools/windows-sync-bridge/suwayomi_client.py).

export const LINKED_SOURCES_META_KEY = 'meowmi.linkedSources';

/** Download each chapter from the first source that has it. */
export const DOWNLOAD_MODE_PRIORITY = 'WATERFALL_FAILOVER';
/** Share a batch of downloads between the sources, so no single source is asked for all of it. */
export const DOWNLOAD_MODE_SPREAD = 'SPREAD_ANTI_THROTTLE';

export const MAX_LINKED_SOURCES = 8;

// The engine keeps a note in a short text column. A note that would not fit is saved without the titles,
// which are only a display aid.
const MAX_NOTE_LENGTH = 3500;
const MAX_RETIRED = 12;

function text(value) {
    return String(value ?? '').trim();
}

// Source ids are 64-bit numbers, which do not survive as JavaScript numbers. They stay strings.
function sourceIdOf(value) {
    const id = text(value);
    return /^-?\d+$/.test(id) ? id : '';
}

function stamp(value) {
    const n = Number(value);
    return Number.isFinite(n) && n > 0 ? Math.trunc(n) : 0;
}

/** What identifies a title on every device: its source and its address on that source. */
export function sourceKey(sourceId, url) {
    return `${sourceIdOf(sourceId)}|${String(url ?? '')}`;
}

function keyOf(entry) {
    return sourceKey(entry?.sourceId, entry?.url);
}

function cleanSource(raw) {
    const sourceId = sourceIdOf(raw?.sourceId ?? raw?.s);
    const url = String(raw?.url ?? raw?.u ?? '');
    if (!sourceId || !url) return null;
    return { sourceId, url, title: text(raw?.title ?? raw?.t) };
}

function cleanSources(list) {
    const seen = new Set();
    const sources = [];
    for (const raw of Array.isArray(list) ? list : []) {
        const source = cleanSource(raw);
        if (!source || seen.has(keyOf(source))) continue;
        seen.add(keyOf(source));
        sources.push(source);
    }
    return sources;
}

function cleanRetired(list) {
    const latest = new Map();
    for (const raw of Array.isArray(list) ? list : []) {
        const source = cleanSource(raw);
        const at = stamp(raw?.at);
        if (!source || !at) continue;
        const key = keyOf(source);
        if (!latest.has(key) || latest.get(key).at < at) {
            latest.set(key, { sourceId: source.sourceId, url: source.url, at });
        }
    }
    return [...latest.values()].sort((a, b) => b.at - a.at).slice(0, MAX_RETIRED);
}

function cleanMode(mode) {
    return mode === DOWNLOAD_MODE_SPREAD ? DOWNLOAD_MODE_SPREAD : DOWNLOAD_MODE_PRIORITY;
}

function emptyWork() {
    return {
        updatedAt: 0,
        downloadMode: DOWNLOAD_MODE_PRIORITY,
        checkAllSources: false,
        sources: [],
        retired: [],
    };
}

/**
 * Reads a saved note. Returns null when there is none or it cannot be read.
 *
 * @returns {{updatedAt: number, downloadMode: string, checkAllSources: boolean,
 *   sources: {sourceId: string, url: string, title: string}[],
 *   retired: {sourceId: string, url: string, at: number}[]}|null}
 */
export function parseWork(value) {
    if (typeof value !== 'string' || value.trim() === '') return null;
    let raw;
    try {
        raw = JSON.parse(value);
    } catch {
        return null;
    }
    if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
    return {
        updatedAt: stamp(raw.at),
        downloadMode: cleanMode(raw.mode),
        checkAllSources: raw.all === true,
        sources: cleanSources(raw.src),
        retired: cleanRetired(raw.gone),
    };
}

/** The links saved for a title, read from the `meta { key value }` list the engine returns for it. */
export function workFromMeta(meta) {
    if (!Array.isArray(meta)) return null;
    const entry = meta.find((item) => item?.key === LINKED_SOURCES_META_KEY);
    return parseWork(entry?.value);
}

/** The note to save for `work`. */
export function serializeWork(work) {
    const build = (withTitles) => JSON.stringify({
        v: 1,
        at: stamp(work?.updatedAt),
        mode: cleanMode(work?.downloadMode),
        all: work?.checkAllSources === true,
        src: cleanSources(work?.sources).map((s) => (
            withTitles && s.title ? { s: s.sourceId, u: s.url, t: s.title } : { s: s.sourceId, u: s.url }
        )),
        gone: cleanRetired(work?.retired).map((r) => ({ s: r.sourceId, u: r.url, at: r.at })),
    });
    const full = build(true);
    return full.length <= MAX_NOTE_LENGTH ? full : build(false);
}

/** True when the title is read from more than one source. */
export function isLinked(work) {
    return Array.isArray(work?.sources) && work.sources.length > 1;
}

/** True when `entry` is one of the sources of `work`. */
export function hasSource(work, entry) {
    const key = keyOf(cleanSource(entry) || {});
    return Boolean(work?.sources?.some((s) => keyOf(s) === key));
}

function next(work, now, change) {
    const base = work ? { ...emptyWork(), ...work } : emptyWork();
    const changed = { ...base, ...change };
    // A later stamp than the one it replaces, even when this PC's clock is behind the device that set it.
    changed.updatedAt = Math.max(stamp(now), stamp(base.updatedAt) + 1);
    changed.sources = cleanSources(changed.sources);
    changed.retired = cleanRetired(changed.retired);
    return changed;
}

/**
 * Adds `candidate` as the last backup of the title whose own entry is `primary`.
 * Returns the work unchanged when the candidate is already linked or the list is full.
 */
export function linkSource(work, primary, candidate, now) {
    const own = cleanSource(primary);
    const added = cleanSource(candidate);
    if (!own || !added) return work || null;
    const sources = isLinked(work) && keyOf(work.sources[0]) === keyOf(own)
        ? [...work.sources]
        : [own];
    if (sources.some((s) => keyOf(s) === keyOf(added))) return work || null;
    if (sources.length >= MAX_LINKED_SOURCES) return work || null;
    sources[0] = { ...sources[0], title: sources[0].title || own.title };
    return next(work, now, { sources: [...sources, added] });
}

/**
 * Removes a backup. A title left with only its own entry is no longer linked: the note then records
 * when the links ended, which is what tells the other devices to drop them.
 */
export function unlinkSource(work, entry, now) {
    if (!work) return null;
    const key = keyOf(cleanSource(entry) || {});
    const remaining = work.sources.filter((s) => keyOf(s) !== key);
    if (remaining.length === work.sources.length) return work;
    return next(work, now, { sources: remaining.length > 1 ? remaining : [] });
}

/**
 * Moves the source at `index` up (-1) or down (+1). Moving a backup to the top makes it the title's
 * own entry; the caller then moves the library entry, and the old one is recorded as retired.
 */
export function moveSource(work, index, delta, now) {
    if (!isLinked(work)) return work || null;
    const target = index + delta;
    if (index < 0 || target < 0 || index >= work.sources.length || target >= work.sources.length) return work;
    const sources = [...work.sources];
    const [moved] = sources.splice(index, 1);
    sources.splice(target, 0, moved);
    const oldPrimary = work.sources[0];
    const primaryChanged = keyOf(sources[0]) !== keyOf(oldPrimary);
    const stampNow = Math.max(stamp(now), stamp(work.updatedAt) + 1);
    return next(work, now, {
        sources,
        // An entry that is the title's own again is no longer retired.
        retired: primaryChanged
            ? [
                ...work.retired.filter((r) => keyOf(r) !== keyOf(sources[0])),
                { sourceId: oldPrimary.sourceId, url: oldPrimary.url, at: stampNow },
            ]
            : work.retired,
    });
}

export function setDownloadMode(work, mode, now) {
    if (!work || cleanMode(mode) === work.downloadMode) return work || null;
    return next(work, now, { downloadMode: cleanMode(mode) });
}

export function setCheckAllSources(work, enabled, now) {
    if (!work || Boolean(enabled) === work.checkAllSources) return work || null;
    return next(work, now, { checkAllSources: Boolean(enabled) });
}

/**
 * The note for the new entry after a migration replaced `oldPrimary` with `newPrimary`. The old source
 * is dropped entirely; the other backups stay. The old entry is recorded as retired so the other
 * devices drop the links they hold under it.
 */
export function migrateWork(work, oldPrimary, newPrimary, now) {
    const from = cleanSource(oldPrimary);
    const to = cleanSource(newPrimary);
    if (!from || !to) return work || null;
    const others = (work?.sources || []).filter((s) => keyOf(s) !== keyOf(from) && keyOf(s) !== keyOf(to));
    const sources = others.length > 0 ? [to, ...others] : [];
    const stampNow = Math.max(stamp(now), stamp(work?.updatedAt) + 1);
    // Only a title that was linked has anything on the other devices to retire.
    const kept = (work?.retired || []).filter((r) => keyOf(r) !== keyOf(to));
    const retired = isLinked(work)
        ? [...kept, { sourceId: from.sourceId, url: from.url, at: stampNow }]
        : kept;
    if (sources.length === 0 && retired.length === 0) return null;
    return next(work, now, { sources, retired });
}

/** The note left on an entry that stopped being a title's own entry: no links, as of `now`. */
export function clearedWork(work, now) {
    return next(work, now, { sources: [], retired: [] });
}

function chapterNumber(chapter) {
    const n = Number(chapter?.chapterNumber);
    return Number.isFinite(n) ? n : -1;
}

function byOrder(a, b) {
    return (Number(a.sourceOrder) || 0) - (Number(b.sourceOrder) || 0) || (Number(a.id) - Number(b.id));
}

/**
 * Merges the chapters of a title's sources into one list.
 *
 * Chapters with the same recognized number are one chapter. The copy listed for it is, in order: the
 * one being read (`pinnedId`), a downloaded copy, then the first source that has it. Chapters without
 * a recognized number are kept as they are, so nothing silently disappears. So are numbers a single
 * source lists more than once (a numbering that restarts each season), which cannot be matched safely.
 *
 * @param {{chapters: object[], uploadsByShownId?: Map<number, object[]>}[]} sources In priority order.
 *   `chapters` are the rows each source shows on its own; `uploadsByShownId` its folded uploads.
 * @param {number|string|null} pinnedId
 * @returns {{shown: object[], copiesByShownId: Map<number, object[]>, orderById: Map<number, number>}}
 *   `copiesByShownId` lists every copy of a merged chapter, the listed one first. `orderById` is the
 *   reading order of the listed chapters, oldest first.
 */
export function mergeLinkedChapters(sources, pinnedId = null) {
    const list = Array.isArray(sources) ? sources : [];
    const pinned = pinnedId === null || pinnedId === undefined ? null : Number(pinnedId);
    const rankOf = new Map();
    const numbered = new Map();
    const loose = [];

    // A number one source lists twice is ambiguous for every source, so nothing is merged under it.
    const ambiguous = new Set();
    for (const source of list) {
        const seen = new Set();
        for (const ch of Array.isArray(source?.chapters) ? source.chapters : []) {
            const n = chapterNumber(ch);
            if (n < 0) continue;
            if (seen.has(n)) ambiguous.add(n);
            seen.add(n);
        }
    }

    list.forEach((source, rank) => {
        for (const ch of Array.isArray(source?.chapters) ? source.chapters : []) {
            rankOf.set(Number(ch.id), rank);
            const n = chapterNumber(ch);
            if (n < 0 || ambiguous.has(n)) {
                loose.push(ch);
                continue;
            }
            if (!numbered.has(n)) numbered.set(n, []);
            numbered.get(n).push(ch);
        }
    });

    const uploadsOf = (ch) => {
        const rank = rankOf.get(Number(ch.id));
        return list[rank]?.uploadsByShownId?.get(Number(ch.id)) || [ch];
    };
    const isPinned = (ch) => uploadsOf(ch).some((c) => Number(c.id) === pinned);
    const isDownloaded = (ch) => uploadsOf(ch).some((c) => Boolean(c.isDownloaded));
    const prefer = (a, b) => (
        (Number(isPinned(b)) - Number(isPinned(a)))
        || (Number(isDownloaded(b)) - Number(isDownloaded(a)))
        || (rankOf.get(Number(a.id)) - rankOf.get(Number(b.id)))
        || byOrder(a, b)
    );

    const shown = [];
    const copiesByShownId = new Map();
    const orderById = new Map();

    const looseSorted = [...loose].sort((a, b) => (
        (rankOf.get(Number(a.id)) - rankOf.get(Number(b.id))) || byOrder(a, b)
    ));
    // Unnumbered chapters sort before the numbered ones, so they sit at the end of a newest-first list.
    looseSorted.forEach((ch, i) => {
        shown.push(ch);
        orderById.set(Number(ch.id), i - looseSorted.length);
        const uploads = uploadsOf(ch);
        if (uploads.length > 1) copiesByShownId.set(Number(ch.id), uploads);
    });

    [...numbered.keys()].sort((a, b) => a - b).forEach((n, i) => {
        const copies = [...numbered.get(n)].sort(prefer);
        // Within the listed source, the upload its own folding picked stays first, unless another is pinned.
        const all = copies.flatMap((ch) => {
            const uploads = uploadsOf(ch);
            const lead = uploads.find((c) => Number(c.id) === pinned) || ch;
            return [lead, ...uploads.filter((c) => c !== lead)];
        });
        const listed = all[0];
        shown.push(listed);
        orderById.set(Number(listed.id), i);
        if (all.length > 1) copiesByShownId.set(Number(listed.id), all);
    });

    return { shown, copiesByShownId, orderById };
}

/**
 * What to change so every copy of a chapter agrees: read when any copy is read, bookmarked when any
 * is, and at the furthest page any unread copy reached.
 *
 * @param {Iterable<object[]>} copySets The copies of each merged chapter.
 * @returns {{read: object[], bookmark: object[], pages: {chapter: object, lastPageRead: number}[]}}
 */
export function progressMirrorPlan(copySets) {
    const plan = { read: [], bookmark: [], pages: [] };
    for (const copies of copySets || []) {
        if (!Array.isArray(copies) || copies.length < 2) continue;
        const read = copies.some((c) => Boolean(c.isRead));
        const bookmarked = copies.some((c) => Boolean(c.isBookmarked));
        const furthest = Math.max(...copies.map((c) => Number(c.lastPageRead) || 0));
        for (const c of copies) {
            if (read && !c.isRead) plan.read.push(c);
            if (bookmarked && !c.isBookmarked) plan.bookmark.push(c);
            if (!read && furthest > (Number(c.lastPageRead) || 0)) {
                plan.pages.push({ chapter: c, lastPageRead: furthest });
            }
        }
    }
    return plan;
}

/**
 * What to set on the chapters of the entry a title is migrated to, so it carries the progress of the
 * entry it replaces. Chapters are matched by recognized chapter number.
 *
 * @returns {{read: object[], bookmark: object[], pages: {chapter: object, lastPageRead: number}[]}}
 */
export function migrationProgressPlan(fromChapters, toChapters) {
    const byNumber = new Map();
    for (const ch of Array.isArray(fromChapters) ? fromChapters : []) {
        const n = chapterNumber(ch);
        if (n < 0) continue;
        if (!byNumber.has(n)) byNumber.set(n, []);
        byNumber.get(n).push(ch);
    }
    const sets = [];
    for (const ch of Array.isArray(toChapters) ? toChapters : []) {
        const from = byNumber.get(chapterNumber(ch));
        if (from) sets.push({ target: ch, from });
    }
    const plan = { read: [], bookmark: [], pages: [] };
    for (const { target, from } of sets) {
        const read = from.some((c) => Boolean(c.isRead));
        const furthest = Math.max(...from.map((c) => Number(c.lastPageRead) || 0));
        if (read && !target.isRead) plan.read.push(target);
        if (from.some((c) => Boolean(c.isBookmarked)) && !target.isBookmarked) plan.bookmark.push(target);
        if (!read && !target.isRead && furthest > (Number(target.lastPageRead) || 0)) {
            plan.pages.push({ chapter: target, lastPageRead: furthest });
        }
    }
    return plan;
}

/**
 * The copy of each chapter to download.
 *
 * In priority mode that is the listed copy. In spread mode a batch is shared between the sources that
 * have each chapter, so one source is not asked for the whole batch.
 *
 * @param {object[]} chapters The listed chapters to download.
 * @param {Map<number, object[]>} copiesByShownId
 * @param {(chapter: object) => number} sourceOf The position of a chapter's source in the title's list.
 */
export function pickDownloadCopies(chapters, copiesByShownId, mode, sourceOf) {
    const list = Array.isArray(chapters) ? chapters : [];
    if (mode !== DOWNLOAD_MODE_SPREAD) return [...list];
    const taken = new Map();
    return list.map((ch) => {
        const perSource = new Map();
        for (const copy of copiesByShownId?.get(Number(ch.id)) || [ch]) {
            const rank = sourceOf(copy);
            if (!perSource.has(rank)) perSource.set(rank, copy);
        }
        // The source with the fewest downloads so far; the earlier source on a tie.
        const [rank, copy] = [...perSource.entries()]
            .sort((a, b) => ((taken.get(a[0]) || 0) - (taken.get(b[0]) || 0)) || (a[0] - b[0]))[0];
        taken.set(rank, (taken.get(rank) || 0) + 1);
        return copy;
    });
}
