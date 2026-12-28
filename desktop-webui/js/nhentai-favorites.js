// Rules for the NHentai Favorites screen on the PC. Mirrors the phone's MeowmiNhentaiFavorites.kt.
//
// The app never talks to nhentai itself. It asks the installed NHentai extension, through the
// engine, for a normal search with the extension's own "Show favorites only" box ticked. Signing in
// is the extension's business too: either its "API key" setting or the engine's built-in browser.

export const NHENTAI_PACKAGE = 'eu.kanade.tachiyomi.extension.all.nhentai';
export const NHENTAI_LOGIN_URL = 'https://nhentai.net/login/';
export const NHENTAI_API_KEYS_URL = 'https://nhentai.net/user/settings#apikeys';
export const NHENTAI_ROUTE = '#more/vault/nhentai';

// Most useful first: all languages, English, Japanese, Chinese. Favorites ignore the language.
export const NHENTAI_KNOWN_SOURCE_IDS = [
    '7309872737163460316',
    '3122156392225024195',
    '4726175775739752699',
    '2203215402871965477',
];

const FAVORITES_FILTER_NAME = 'show favorites only';
const FAVORITES_FILTER_KEYWORD = 'favorite';
const SIGN_IN_HINTS = ['log in via webview', 'api key', 'http error 401', 'unauthorized'];

function rank(source) {
    const known = NHENTAI_KNOWN_SOURCE_IDS.indexOf(String(source.id));
    if (known >= 0) return known;
    if (source.lang === 'all') return NHENTAI_KNOWN_SOURCE_IDS.length;
    if (source.lang === 'en') return NHENTAI_KNOWN_SOURCE_IDS.length + 1;
    return NHENTAI_KNOWN_SOURCE_IDS.length + 2;
}

/**
 * Picks the installed nhentai.net source, or null when the extension is not installed. Look-alike
 * sites (NHentai.to, NHentai.xxx) come from other packages, so they never match.
 */
export function pickNhentaiSource(sources) {
    const matches = (Array.isArray(sources) ? sources : []).filter((s) => s && (
        s.pkgName === NHENTAI_PACKAGE
        || (!s.pkgName && NHENTAI_KNOWN_SOURCE_IDS.includes(String(s.id)))
    ));
    if (matches.length === 0) return null;
    return matches.reduce((best, s) => (rank(s) < rank(best) ? s : best));
}

function listCheckBoxes(filters) {
    const found = [];
    (Array.isArray(filters) ? filters : []).forEach((filter, position) => {
        if (filter?.__typename === 'CheckBoxFilter') {
            found.push({ name: String(filter.name || ''), change: { position, checkBoxState: true } });
        } else if (filter?.__typename === 'GroupFilter') {
            (Array.isArray(filter.filters) ? filter.filters : []).forEach((inner, innerPosition) => {
                if (inner?.__typename === 'CheckBoxFilter') {
                    found.push({
                        name: String(inner.name || ''),
                        change: { position, groupChange: { position: innerPosition, checkBoxState: true } },
                    });
                }
            });
        }
    });
    return found;
}

/**
 * The filter change that ticks the extension's favorites box, or null when this version of the
 * extension has no such box. Every other filter keeps its default.
 */
export function buildFavoritesFilterChange(filters) {
    const boxes = listCheckBoxes(filters);
    const exact = boxes.find((b) => b.name.trim().toLowerCase() === FAVORITES_FILTER_NAME);
    if (exact) return [exact.change];
    const loose = boxes.filter((b) => b.name.toLowerCase().includes(FAVORITES_FILTER_KEYWORD));
    return loose.length === 1 ? [loose[0].change] : null;
}

/** True when the extension's error means "nobody is signed in" rather than a network problem. */
export function isNhentaiSignInError(message) {
    const text = String(message ?? '').toLowerCase();
    return text.length > 0 && SIGN_IN_HINTS.some((hint) => text.includes(hint));
}

/**
 * The engine reports extension errors as "Exception while fetching data (/x) : message" followed by
 * a Java stack trace. Keeps only the message a person can read.
 */
export function cleanEngineError(message, fallback = 'Something went wrong.') {
    const firstLine = String(message ?? '').split(/\r?\n/)[0].trim();
    const text = firstLine.replace(/^Exception while fetching data \([^)]*\)\s*:\s*/i, '').trim();
    return text || fallback;
}

/** The extension's "API key" setting, or null when this version has none. */
export function findApiKeyPreference(preferences) {
    const texts = (Array.isArray(preferences) ? preferences : []).filter((p) => p?.type === 'EditTextPreference');
    return texts.find((p) => p.key === 'api_key')
        || texts.find((p) => /api\s*key/i.test(p.title || ''))
        || null;
}

/** Shelves the Vault hides. Imported favorites may only go to one of these. */
export function pickVaultShelves(categories, vaultState) {
    const hidden = new Set(
        (Array.isArray(vaultState?.hiddenCategoryNames) ? vaultState.hiddenCategoryNames : [])
            .map((name) => String(name ?? '').trim().toLowerCase())
            .filter(Boolean),
    );
    return (Array.isArray(categories) ? categories : []).filter((c) => (
        c && Number(c.id) > 0 && hidden.has(String(c.name ?? '').trim().toLowerCase())
    ));
}

/** Address of the engine's built-in browser opened on [url]. */
export function engineWebViewUrl(url) {
    return `/api/v1/webview#${encodeURIComponent(String(url))}`;
}

/**
 * Adds the chosen favorites to the Vault shelf. The shelf is set before the title is marked as in
 * the library, so a title never sits in the visible library even for a moment. Titles already in
 * the library are left exactly as they are.
 */
export async function importFavorites(mangas, shelfId, { api } = {}) {
    const result = { added: [], alreadyInLibrary: 0, failed: 0 };
    const shelf = Number(shelfId);
    if (!Number.isInteger(shelf) || shelf <= 0) throw new Error('Choose a Vault shelf first.');
    for (const manga of Array.isArray(mangas) ? mangas : []) {
        if (!manga || manga.id === undefined || manga.id === null) continue;
        if (manga.inLibrary) {
            result.alreadyInLibrary += 1;
            continue;
        }
        try {
            await api.setMangaCategories(manga.id, [shelf]);
            await api.updateManga(manga.id, { inLibrary: true });
            result.added.push(String(manga.id));
        } catch {
            result.failed += 1;
        }
    }
    return result;
}

export function describeImportResult(result, shelfName) {
    const parts = [];
    const added = result?.added?.length || 0;
    if (added > 0) parts.push(`Added ${added} to ${shelfName}.`);
    if (result?.alreadyInLibrary > 0) parts.push(`${result.alreadyInLibrary} already in your library.`);
    if (result?.failed > 0) parts.push(`${result.failed} could not be added.`);
    return parts.length > 0 ? parts.join(' ') : 'Nothing was added.';
}
