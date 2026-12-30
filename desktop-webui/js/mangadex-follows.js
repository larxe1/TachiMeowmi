// Rules for the MangaDex Follows screen on the PC. Pure logic only: nothing in this file talks to
// the network, reads a token or touches the library, so every rule here can be tested with made-up data.
//
// The screen is read-only toward MangaDex. It lists what the signed-in account follows or has a
// reading status for, and the user picks which titles to copy into a shelf. Nothing is preselected.

export const MANGADEX_ROUTE = '#more/mangadex';
export const MANGADEX_API_HOST = 'api.mangadex.org';
export const MANGADEX_AUTH_HOST = 'auth.mangadex.org';
export const MANGADEX_PAGE_SIZE = 100;

// The six reading statuses MangaDex documents. Anything else from the server is ignored.
export const MANGADEX_STATUSES = Object.freeze([
    'reading',
    'on_hold',
    'plan_to_read',
    'dropped',
    're_reading',
    'completed',
]);

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const COVER_FILE = /^[A-Za-z0-9._-]+$/;
const AUTH_HOSTS = new Set([MANGADEX_API_HOST, MANGADEX_AUTH_HOST]);

function validId(value) {
    return typeof value === 'string' && UUID.test(value) ? value.toLowerCase() : null;
}

function validStatus(value) {
    return typeof value === 'string' && MANGADEX_STATUSES.includes(value) ? value : null;
}

/**
 * The address a MangaDex title is saved under in the library, or null when [id] is not a plain
 * MangaDex ID. This string becomes a library identity, so anything that is not exactly an ID
 * (extra path pieces, query strings, stray spaces) is refused instead of cleaned up.
 */
export function mangaDexMangaUrl(id) {
    const clean = validId(id);
    return clean ? `/manga/${clean}` : null;
}

/** Small cover thumbnail for [id], or null when the ID or the file name looks wrong. */
export function mangaDexCoverUrl(id, fileName) {
    const clean = validId(id);
    if (!clean || typeof fileName !== 'string' || !COVER_FILE.test(fileName) || fileName.includes('..')) return null;
    return `https://uploads.mangadex.org/covers/${clean}/${fileName}.256.jpg`;
}

/**
 * True only for https requests to the MangaDex API and sign-in hosts. The account token must never
 * go to the image hosts or to any other site, so every request is checked against this first.
 */
export function shouldSendMangaDexAuth(url) {
    if (typeof url !== 'string' || url.length === 0) return false;
    let parsed;
    try {
        parsed = new URL(url);
    } catch {
        return false;
    }
    return parsed.protocol === 'https:'
        && parsed.username === ''
        && parsed.password === ''
        && parsed.port === ''
        && AUTH_HOSTS.has(parsed.hostname);
}

/**
 * One card per title from the followed list and the reading-status map. The two are separate facts
 * on MangaDex: a title can be followed with no status, or have a status without being followed, so
 * neither is guessed from the other. IDs or statuses that do not look right are dropped.
 */
export function mergeMangaDexLibrary(follows, statuses) {
    const cards = new Map();

    for (const item of Array.isArray(follows) ? follows : []) {
        const id = validId(item?.id);
        if (!id || cards.has(id)) continue;
        cards.set(id, {
            id,
            title: String(item.title ?? ''),
            coverFileName: typeof item.coverFileName === 'string' ? item.coverFileName : null,
            contentRating: typeof item.contentRating === 'string' ? item.contentRating : null,
            languages: Array.isArray(item.languages) ? item.languages.map(String) : [],
            followed: true,
            status: null,
            needsDetails: false,
            inLibrary: false,
        });
    }

    const entries = statuses && typeof statuses === 'object' ? Object.entries(statuses) : [];
    for (const [rawId, rawStatus] of entries) {
        const id = validId(rawId);
        const status = validStatus(rawStatus);
        if (!id || !status) continue;
        const existing = cards.get(id);
        if (existing) {
            existing.status = status;
        } else {
            cards.set(id, {
                id,
                title: '',
                coverFileName: null,
                contentRating: null,
                languages: [],
                followed: false,
                status,
                needsDetails: true,
                inLibrary: false,
            });
        }
    }

    return [...cards.values()];
}

/**
 * Fills in the name and cover of cards that were known only from the status map. Cards that already
 * have their details keep them, and nothing passed in is changed.
 */
export function applyMangaDexDetails(cards, details) {
    const byId = new Map();
    for (const item of Array.isArray(details) ? details : []) {
        const id = validId(item?.id);
        if (id && !byId.has(id)) byId.set(id, item);
    }
    return (Array.isArray(cards) ? cards : []).map((card) => {
        const detail = card ? byId.get(card.id) : undefined;
        if (!detail || !card.needsDetails) return card;
        return {
            ...card,
            title: String(detail.title ?? ''),
            coverFileName: typeof detail.coverFileName === 'string' ? detail.coverFileName : null,
            contentRating: typeof detail.contentRating === 'string' ? detail.contentRating : null,
            languages: Array.isArray(detail.languages) ? detail.languages.map(String) : [],
            needsDetails: false,
        };
    });
}

/** IDs of titles known only from the status map, whose name and cover still have to be fetched. */
export function idsNeedingDetails(cards) {
    return (Array.isArray(cards) ? cards : []).filter((c) => c?.needsDetails).map((c) => c.id);
}

/** Splits [ids] into batches. MangaDex accepts at most 100 IDs per request. */
export function chunkIds(ids, size = MANGADEX_PAGE_SIZE) {
    if (!Number.isInteger(size) || size < 1 || size > MANGADEX_PAGE_SIZE) {
        throw new RangeError(`Batch size must be between 1 and ${MANGADEX_PAGE_SIZE}.`);
    }
    const list = Array.isArray(ids) ? ids : [];
    const batches = [];
    for (let start = 0; start < list.length; start += size) batches.push(list.slice(start, start + size));
    return batches;
}

/** How many follow pages a list of [total] titles takes. Always at least one request. */
export function followPageCount(total, pageSize = MANGADEX_PAGE_SIZE) {
    const count = Number.isFinite(total) && total > 0 ? Math.ceil(total / pageSize) : 0;
    return Math.max(1, count);
}

/**
 * The cards to show. Titles already in the library are hidden unless [hideInLibrary] is false.
 * An unknown [status] shows nothing instead of quietly showing everything.
 */
export function filterMangaDexCards(cards, { status = null, followedOnly = false, query = '', hideInLibrary = true } = {}) {
    if (status !== null && status !== undefined && !validStatus(status)) return [];
    const needle = String(query ?? '').trim().toLowerCase();
    return (Array.isArray(cards) ? cards : []).filter((card) => {
        if (!card) return false;
        if (hideInLibrary && card.inLibrary) return false;
        if (status && card.status !== status) return false;
        if (followedOnly && !card.followed) return false;
        if (needle && !String(card.title ?? '').toLowerCase().includes(needle)) return false;
        return true;
    });
}

/** True when the user may tick this card: not already saved, and its details have arrived. */
export function isSelectable(card) {
    return Boolean(card) && !card.inLibrary && !card.needsDetails;
}

/**
 * IDs picked by "Select all". It only takes the cards passed in, which are the ones on screen after
 * filtering, so a hidden or filtered-out title can never be imported by accident.
 */
export function selectAllFiltered(visibleCards) {
    return new Set((Array.isArray(visibleCards) ? visibleCards : []).filter(isSelectable).map((c) => c.id));
}

/**
 * The ticks that survive a change of filter or search. A tick on a title that is no longer on
 * screen is dropped, so "Add" only ever takes titles the user can see at that moment.
 */
export function pruneSelection(selected, visibleCards) {
    const allowed = selectAllFiltered(visibleCards);
    return new Set([...(selected instanceof Set ? selected : [])].filter((id) => allowed.has(id)));
}

/** Marks the cards whose library address is already saved. Nothing passed in is changed. */
export function markMangaDexInLibrary(cards, libraryUrls) {
    const saved = libraryUrls instanceof Set ? libraryUrls : new Set();
    return (Array.isArray(cards) ? cards : []).map((card) => ({ ...card, inLibrary: saved.has(mangaDexMangaUrl(card?.id)) }));
}

/**
 * Leaves out the titles that sit in a locked Vault shelf. While the Vault is locked this screen must
 * not show them at all, not even as "in library", or it would reveal what the Vault holds.
 */
export function withoutVaultTitles(cards, vaultUrls) {
    const hidden = vaultUrls instanceof Set ? vaultUrls : new Set();
    if (hidden.size === 0) return Array.isArray(cards) ? cards : [];
    return (Array.isArray(cards) ? cards : []).filter((card) => !hidden.has(mangaDexMangaUrl(card?.id)));
}

export const MANGADEX_PACKAGE = 'eu.kanade.tachiyomi.extension.all.mangadex';

/** Every installed language version of the MangaDex extension, and nothing else. */
export function mangaDexSources(sources) {
    return (Array.isArray(sources) ? sources : []).filter((s) => s && s.pkgName === MANGADEX_PACKAGE);
}

/**
 * The MangaDex source new titles are saved under: English when it is installed, otherwise the
 * all-languages one, otherwise the first by language code so the choice is the same every time.
 * Null when the MangaDex extension is not installed.
 */
export function pickMangaDexSource(sources) {
    const own = mangaDexSources(sources);
    const byLang = (lang) => own.find((s) => s.lang === lang);
    const ordered = [...own].sort((a, b) => (
        String(a.lang).localeCompare(String(b.lang)) || String(a.id).localeCompare(String(b.id))
    ));
    return byLang('en') || byLang('all') || ordered[0] || null;
}

/**
 * Splits the saved MangaDex titles into the addresses that are in the library and the ones that are
 * hidden by the locked Vault. [visibleMangas] is the library after the Vault filter, so the Vault
 * rule itself lives in one place only.
 */
export function mangaDexLibraryUrls(libraryMangas, visibleMangas, sourceIds) {
    const ids = new Set((Array.isArray(sourceIds) ? sourceIds : []).map(String));
    const own = (list) => (Array.isArray(list) ? list : [])
        .filter((m) => m && ids.has(String(m.sourceId)) && typeof m.url === 'string');
    const libraryUrls = new Set(own(libraryMangas).map((m) => m.url));
    const visibleIds = new Set(own(visibleMangas).map((m) => String(m.id)));
    const vaultUrls = new Set(own(libraryMangas).filter((m) => !visibleIds.has(String(m.id))).map((m) => m.url));
    return { libraryUrls, vaultUrls };
}

/**
 * Where a title may be added: the built-in Default shelf first, then the user's shelves.
 * [visibleCategories] is the shelf list after the Vault filter, so a locked Vault shelf is never
 * offered or named. [hiddenNames] only labels a Vault shelf while it is shown.
 */
export function pickDestinationShelves(visibleCategories, hiddenNames) {
    const hidden = new Set((Array.isArray(hiddenNames) ? hiddenNames : []).map((n) => String(n ?? '').trim().toLowerCase()));
    const named = (Array.isArray(visibleCategories) ? visibleCategories : [])
        .filter((c) => c && Number.isInteger(Number(c.id)) && Number(c.id) > 0)
        .map((c) => ({
            id: Number(c.id),
            name: String(c.name ?? ''),
            isDefault: false,
            isVault: hidden.has(String(c.name ?? '').trim().toLowerCase()),
        }));
    return [{ id: 0, name: 'Default', isDefault: true, isVault: false }, ...named];
}

/**
 * True when a title is known to have no English chapters while the English source is the one in
 * use. Other languages are not judged, because the extension and MangaDex name them differently.
 */
export function lacksEnglishChapters(card, sourceLang) {
    return sourceLang === 'en' && Boolean(card) && !card.needsDetails
        && !(Array.isArray(card.languages) ? card.languages : []).includes('en');
}

export function isAdultRating(rating) {
    return rating === 'erotica' || rating === 'pornographic';
}

/** Plain words for a failure code from the launcher. Unknown codes get the general message. */
export function mangaDexProblemText(code, upstreamStatus, upstreamDetail = '') {
    switch (code) {
        case 'INVALID_CREDENTIALS':
            return 'MangaDex did not accept these details. Check every field. A new API client may still be waiting for approval.';
        case 'RATE_LIMITED':
            return 'MangaDex asked the app to slow down. Wait a minute, then try again.';
        case 'SERVER_ERROR': {
            if (!Number.isInteger(upstreamStatus)) return 'MangaDex returned an error.';
            const detail = typeof upstreamDetail === 'string'
                ? upstreamDetail.replace(/[\u0000-\u001F\u007F]+/g, ' ').replace(/\s+/g, ' ').trim()
                : '';
            if (!detail) return `MangaDex returned an error (${upstreamStatus}).`;
            const base = `MangaDex returned an error (${upstreamStatus}): ${detail}`;
            if (/invalid token sub format|token sub/i.test(detail)) {
                return `${base} This is a known MangaDex issue with newly created personal clients. Try signing out and back in, waiting a few minutes, or creating a fresh personal client on MangaDex.`;
            }
            return base;
        }
        case 'BAD_RESPONSE':
            return 'MangaDex sent a reply the app could not read.';
        case 'NETWORK':
            return 'Could not reach MangaDex. Check your connection.';
        case 'STORE_FAILED':
            return 'This PC could not keep the sign-in safely, so it was not saved.';
        case 'SIGN_IN_REQUIRED':
            return 'Sign in to MangaDex again.';
        default:
            return 'Something went wrong. Try again.';
    }
}

/**
 * Adds the ticked titles to [shelf]. Each title is looked up through the MangaDex extension by its
 * ID, and only an exact address match is accepted. The shelf is set before the title is marked as
 * in the library, so a title meant for a Vault shelf never shows outside it, and a title already in
 * the library is left exactly as it is.
 */
export async function importMangaDexTitles(cards, shelf, { api, sourceId } = {}) {
    const result = { added: [], alreadyInLibrary: 0, failed: 0 };
    const shelfId = Number(shelf?.id);
    if (!Number.isInteger(shelfId) || shelfId < 0) throw new Error('Choose a shelf first.');
    for (const card of Array.isArray(cards) ? cards : []) {
        const url = mangaDexMangaUrl(card?.id);
        if (!url || !isSelectable(card)) {
            result.failed += 1;
            continue;
        }
        try {
            const found = await api.fetchSourceManga(sourceId, 'SEARCH', 1, `id:${card.id}`);
            const manga = (found?.mangas || []).find((m) => m && m.url === url && String(m.sourceId) === String(sourceId));
            if (!manga) {
                result.failed += 1;
            } else if (manga.inLibrary) {
                result.alreadyInLibrary += 1;
            } else {
                await api.setMangaCategories(manga.id, shelfId > 0 ? [shelfId] : []);
                await api.updateManga(manga.id, { inLibrary: true });
                result.added.push(card.id);
            }
        } catch {
            result.failed += 1;
        }
    }
    return result;
}