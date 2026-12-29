// TachiMeowmi Desktop v2 — which sources and extensions Browse lists for the language chosen in Settings.
//
// An extension can add one source per language (one aggregator alone adds about sixty), so listing
// every source buries the few a reader uses. Browse lists one language, plus the sources that are
// not tied to a language.

/** The choice that lists every language. */
export const ALL_LANGUAGES = 'all';
export const DEFAULT_SOURCE_LANGUAGE = 'en';

// A source or extension reports "all" when it carries several languages. As a choice the same word
// means "list every language", so the two are never compared with each other.
const MULTI_LANGUAGE = 'all';
const LOCAL_SOURCE = 'localsourcelang';

function normalizeCode(code) {
    return String(code ?? '').trim().toLowerCase().replace(/_/g, '-');
}

/** "pt-BR" and "pt" are the same language; so are "zh", "zh-Hans" and "zh-Hant". */
function baseLanguage(code) {
    return normalizeCode(code).split('-')[0];
}

/** The saved choice as a usable value. Nothing saved means English, never "everything". */
export function normalizeLanguageChoice(choice) {
    return normalizeCode(choice) || DEFAULT_SOURCE_LANGUAGE;
}

/** True when a source or extension in `lang` belongs in the lists for the chosen language. */
export function matchesLanguageChoice(lang, choice) {
    const picked = normalizeLanguageChoice(choice);
    if (picked === ALL_LANGUAGES) return true;
    const code = normalizeCode(lang);
    if (!code) return false;
    if (code === MULTI_LANGUAGE || code === LOCAL_SOURCE) return true;
    return baseLanguage(code) === baseLanguage(picked);
}

/** Splits the installed sources into the ones Browse lists and a count of the rest. */
export function filterSourcesByLanguage(sources, choice) {
    const list = Array.isArray(sources) ? sources : [];
    const shown = list.filter((source) => matchesLanguageChoice(source?.lang, choice));
    return { shown, hiddenCount: list.length - shown.length };
}

/**
 * The languages a reader can choose between: one entry per language that has an installed source,
 * with regional forms folded in. The current choice is kept even when no source uses it, so the
 * picker always shows what is selected.
 */
export function sourceLanguageChoices(sources, choice) {
    const codes = new Set();
    for (const source of Array.isArray(sources) ? sources : []) {
        const code = normalizeCode(source?.lang);
        if (!code || code === MULTI_LANGUAGE || code === LOCAL_SOURCE) continue;
        codes.add(baseLanguage(code));
    }
    const picked = normalizeLanguageChoice(choice);
    if (picked !== ALL_LANGUAGES) codes.add(baseLanguage(picked));
    return [...codes].sort();
}

/** Where a language group sits in the list: the languages first, then multi-language, then local. */
export function languageGroupRank(lang) {
    const code = normalizeCode(lang);
    if (code === LOCAL_SOURCE) return 2;
    if (code === MULTI_LANGUAGE) return 1;
    return 0;
}
