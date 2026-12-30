// Rules for titles where several translation groups upload the same chapter.
//
// Some sources list every group's upload as its own entry, so a title with 29 chapters and ten groups
// arrives as close to 300 entries. These rules fold the uploads of one chapter into a single row and
// decide which upload that row shows. The Android app follows the same rules in
// app/src/main/java/app/tachimeowmi/chapters/MeowmiChapterGroups.kt; keep the two in step.

/** Per-title choice that turns folding off and lists every upload. */
export const SHOW_EVERY_UPLOAD = '__all__';

/** Per-title choice that folds uploads and lets the app pick the group. */
export const BEST_AVAILABLE = '';

// A title's choice lives in the entry's notes on the engine, with the time it was made, so that sync can
// carry the latest choice to the phone. The sync bridge reads and writes the same two keys
// (tools/windows-sync-bridge/suwayomi_client.py).
export const CHOICE_META_KEY = 'meowmi.chapterGroupChoice';
export const CHOICE_AT_META_KEY = 'meowmi.chapterGroupChoiceAt';

function groupKey(chapter) {
    return String(chapter?.scanlator ?? '').trim();
}

function chapterNumber(chapter) {
    const n = Number(chapter?.chapterNumber);
    return Number.isFinite(n) ? n : -1;
}

function compareNames(a, b) {
    const la = a.toLowerCase();
    const lb = b.toLowerCase();
    if (la !== lb) return la < lb ? -1 : 1;
    if (a !== b) return a < b ? -1 : 1;
    return 0;
}

// Uploads are folded only when they share a recognized chapter number and every one of them comes from
// a different group. Two uploads of one number by the same group (or two without a group) may be
// different chapters, such as a numbering that restarts each season, so they are left alone.
function foldableSets(chapters) {
    const byNumber = new Map();
    for (const ch of chapters) {
        const n = chapterNumber(ch);
        if (n < 0) continue;
        if (!byNumber.has(n)) byNumber.set(n, []);
        byNumber.get(n).push(ch);
    }
    return [...byNumber.values()].filter((set) => (
        set.length > 1 && new Set(set.map(groupKey)).size === set.length
    ));
}

function coverageByGroup(chapters) {
    const numbers = new Map();
    for (const ch of chapters) {
        const n = chapterNumber(ch);
        if (n < 0) continue;
        const key = groupKey(ch);
        if (!numbers.has(key)) numbers.set(key, new Set());
        numbers.get(key).add(n);
    }
    return new Map([...numbers].map(([key, set]) => [key, set.size]));
}

function compareGroups(coverage) {
    return (a, b) => ((coverage.get(b) || 0) - (coverage.get(a) || 0)) || compareNames(a, b);
}

/**
 * Folds `chapters` into one row per chapter.
 *
 * The upload shown for a chapter is, in order: `pinnedId` if it is one of them, one already read, one
 * partly read, one from the chosen group, one that is downloaded, one that is bookmarked, then the
 * group with the most chapters.
 *
 * @param {Array<object>} chapters Chapters as the server returns them.
 * @param {string} choice BEST_AVAILABLE, SHOW_EVERY_UPLOAD, or the name of the preferred group.
 * @param {number|string|null} pinnedId The upload being read, kept on its row.
 * @returns {{shown: object[], uploadsByShownId: Map<number, object[]>, groups: {name: string, chapters: number}[],
 *   uploadCount: number, hasGroupDuplicates: boolean, folded: boolean}}
 */
export function arrangeChapters(chapters, choice = BEST_AVAILABLE, pinnedId = null) {
    const list = Array.isArray(chapters) ? chapters : [];
    const sets = foldableSets(list);
    const coverage = coverageByGroup(list);
    const byRank = compareGroups(coverage);
    const groups = [...coverage.keys()]
        .filter((name) => name !== '')
        .sort(byRank)
        .map((name) => ({ name, chapters: coverage.get(name) }));

    if (sets.length === 0 || choice === SHOW_EVERY_UPLOAD) {
        return {
            shown: [...list],
            uploadsByShownId: new Map(),
            groups,
            uploadCount: list.length,
            hasGroupDuplicates: sets.length > 0,
            folded: false,
        };
    }

    const preferred = String(choice ?? '').trim();
    const pinned = pinnedId === null || pinnedId === undefined ? null : Number(pinnedId);
    const flags = (ch) => [
        Number(ch.id) === pinned,
        Boolean(ch.isRead),
        !ch.isRead && Number(ch.lastPageRead) > 0,
        preferred !== '' && groupKey(ch) === preferred,
        Boolean(ch.isDownloaded),
        Boolean(ch.isBookmarked),
    ];
    const order = (a, b) => {
        const fa = flags(a);
        const fb = flags(b);
        for (let i = 0; i < fa.length; i += 1) {
            if (fa[i] !== fb[i]) return fa[i] ? -1 : 1;
        }
        return byRank(groupKey(a), groupKey(b)) || (Number(a.id) - Number(b.id));
    };

    const hidden = new Set();
    const uploadsByShownId = new Map();
    for (const set of sets) {
        const sorted = [...set].sort(order);
        uploadsByShownId.set(Number(sorted[0].id), sorted);
        for (const ch of sorted.slice(1)) hidden.add(Number(ch.id));
    }
    return {
        shown: list.filter((ch) => !hidden.has(Number(ch.id))),
        uploadsByShownId,
        groups,
        uploadCount: list.length,
        hasGroupDuplicates: true,
        folded: true,
    };
}

/**
 * The other uploads of the chapter `id` belongs to, or nothing when that chapter is not folded.
 * Marking a chapter read or unread applies to these too, so a hidden upload never lingers as unread.
 */
export function otherUploadsOfSameChapter(chapters, id) {
    const target = Number(id);
    const list = Array.isArray(chapters) ? chapters : [];
    const set = foldableSets(list).find((s) => s.some((ch) => Number(ch.id) === target));
    return set ? set.filter((ch) => Number(ch.id) !== target) : [];
}

/**
 * Unread uploads of chapters that were already read in another group's upload. Marking these read keeps
 * unread counts and "next chapter" from pointing at a chapter the reader has finished.
 */
export function unreadUploadsOfReadChapters(chapters) {
    const list = Array.isArray(chapters) ? chapters : [];
    return foldableSets(list)
        .filter((set) => set.some((ch) => ch.isRead))
        .flatMap((set) => set.filter((ch) => !ch.isRead));
}

/**
 * The uploads `arrangeChapters` folds away: every upload of a folded chapter except the one shown for
 * it. Lists that show chapters from many titles drop these so a chapter appears once.
 *
 * @returns {Set<number>}
 */
export function hiddenUploadIds(chapters, choice = BEST_AVAILABLE, pinnedId = null) {
    const arrangement = arrangeChapters(chapters, choice, pinnedId);
    const hidden = new Set();
    if (!arrangement.folded) return hidden;
    for (const uploads of arrangement.uploadsByShownId.values()) {
        for (const ch of uploads.slice(1)) hidden.add(Number(ch.id));
    }
    return hidden;
}

/**
 * A title's counts per chapter instead of per upload, or null when nothing is folded and the engine's
 * own counts already are per chapter. A folded chapter is read, or bookmarked, when any upload of it is.
 *
 * @returns {{chapters: number, unread: number, bookmarked: number}|null}
 */
export function foldedCounts(chapters, choice = BEST_AVAILABLE) {
    const arrangement = arrangeChapters(chapters, choice);
    if (!arrangement.folded) return null;
    let unread = 0;
    let bookmarked = 0;
    for (const ch of arrangement.shown) {
        const uploads = arrangement.uploadsByShownId.get(Number(ch.id)) || [ch];
        if (!uploads.some((c) => c.isRead)) unread += 1;
        if (uploads.some((c) => c.isBookmarked)) bookmarked += 1;
    }
    return { chapters: arrangement.shown.length, unread, bookmarked };
}

/** The label for a per-title choice, as shown on the chapter list and in the picker. */
export function choiceLabel(choice) {
    if (choice === SHOW_EVERY_UPLOAD) return 'Every upload';
    const name = String(choice ?? '').trim();
    return name === '' ? 'Best available' : name;
}

export function isDecimalChapter(chapter) {
    const n = Number(chapter?.chapterNumber);
    if (Number.isFinite(n) && n >= 0) {
        return Math.abs(n - Math.round(n)) > 1e-6;
    }
    const name = String(chapter?.name ?? '').trim();
    return name.length > 0 && /\b(?:ch(?:apter|\.)?|ep(?:isode|\.)?)\s*\d+\.\d+\b/i.test(name);
}

/**
 * The choice saved for a title, read from the `meta { key value }` list the engine returns for it.
 * A title with no saved choice folds uploads and lets the app pick the group.
 */
export function choiceFromMeta(meta) {
    if (!Array.isArray(meta)) return BEST_AVAILABLE;
    const entry = meta.find((item) => item?.key === CHOICE_META_KEY);
    return typeof entry?.value === 'string' ? entry.value : BEST_AVAILABLE;
}
