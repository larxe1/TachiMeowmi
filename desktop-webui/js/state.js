// TachiMeowmi Desktop v2 — Client State Store & Formatting Helpers

export const SORT_OPTIONS = Object.freeze([
    { value: 'lastUpdated', label: 'Last Updated', defaultDir: 'desc' },
    { value: 'lastRead', label: 'Last Read', defaultDir: 'desc' },
    { value: 'reviewAvg', label: 'Review Score (Avg)', defaultDir: 'desc' },
    { value: 'reviewAnilist', label: 'AniList Score', defaultDir: 'desc' },
    { value: 'reviewMal', label: 'MyAnimeList Score', defaultDir: 'desc' },
    { value: 'reviewMu', label: 'MangaUpdates Score', defaultDir: 'desc' },
    { value: 'reviewMangadex', label: 'MangaDex Score', defaultDir: 'desc' },
    { value: 'title', label: 'Title', defaultDir: 'asc' },
    { value: 'unread', label: 'Unread Count', defaultDir: 'desc' },
    { value: 'added', label: 'Recently Added', defaultDir: 'desc' },
    { value: 'totalChapters', label: 'Total Chapters', defaultDir: 'desc' },
    { value: 'downloaded', label: 'Downloaded', defaultDir: 'desc' },
]);

export const VALID_SORT_KEYS = new Set(SORT_OPTIONS.map((opt) => opt.value));

export function defaultSortDirection(sortBy) {
    return sortBy === 'title' ? 'asc' : 'desc';
}

export function normalizeSortKey(value, fallback = 'lastUpdated') {
    const key = String(value ?? '');
    return VALID_SORT_KEYS.has(key) ? key : fallback;
}

export function normalizeSortDir(value, sortBy = 'lastUpdated') {
    const dir = String(value ?? '').toLowerCase();
    if (dir === 'asc' || dir === 'desc') return dir;
    return defaultSortDirection(sortBy);
}

const VALID_THEMES = new Set(['charcoal', 'oled', 'paper']);
const VALID_MODES = new Set(['webtoon', 'paged-rtl', 'paged-ltr', 'double']);
const VALID_FITS = new Set(['width', 'height', 'original']);
const VALID_PAGE_SOURCES = new Set(['auto', 'drive', 'local_online']);
const VALID_GRID_COLUMNS = new Set(['compact', 'comfortable', 'spacious']);
const VALID_LIBRARY_SORTS = VALID_SORT_KEYS;
const VALID_CONTENT_FILTERS = new Set(['safe', 'mixed', 'all', 'mature', 'nsfw', 'strict']);

const THEME_STORAGE_KEY = 'tachimeowmi.theme';
const READER_PREFS_STORAGE_KEY = 'tachimeowmi.readerPrefs';
const APP_SETTINGS_STORAGE_KEY = 'tachimeowmi.appSettings';
const SESSION_LIBRARY_SORT_KEY = 'tachimeowmi.sessionLibrarySort.v1';
const HIDE_DECIMAL_CHAPTERS_STORAGE_KEY = 'tachimeowmi.hideDecimalChapters.v1';
const SYNOPSES_CACHE_STORAGE_KEY = 'tachimeowmi.synopsesCache';
const SEARCH_CHAPTER_CACHE_STORAGE_KEY = 'tachimeowmi.searchChapterCache.v1';
const SYNOPSES_CACHE_MAX_ENTRIES = 300;

const DEFAULT_READER_PREFS = Object.freeze({
    mode: 'webtoon',
    fit: 'width',
    brightness: 100,
    warmTint: 0,
    autoScrollSpeed: 0,
    pageSource: 'auto',
});

const DEFAULT_APP_SETTINGS = Object.freeze({
    incognitoMode: false,
    downloadedOnly: false,
    autoFetchSynopsis: true,
    libraryGridColumns: 'comfortable',
    libraryDefaultSort: 'lastUpdated',
    libraryDefaultSortChosen: false,
    showUnreadBadge: true,
    showDownloadBadge: true,
    showContinueReading: true,
    homeHoverPreview: true,
    contentFilterMode: 'safe',
    // The language of the sources and extensions Browse lists; 'all' lists every language.
    preferredLanguage: 'en',
    // True once the language was picked by hand, so a saved 'all' is a decision and not the old default.
    sourceLanguageChosen: false,
    confirmMarkRead: false,
    updatesHideDecimalChapters: false,
});

function hasStorage() {
    try {
        return typeof localStorage !== 'undefined' && localStorage !== null;
    } catch {
        return false;
    }
}

function hasSessionStorage() {
    try {
        return typeof sessionStorage !== 'undefined' && sessionStorage !== null;
    } catch {
        return false;
    }
}

let sessionLibrarySortMemory = null;

function hasDocument() {
    return typeof document !== 'undefined' && document !== null;
}

function clampNumber(value, min, max, fallback) {
    const num = Number(value);
    if (!Number.isFinite(num)) return fallback;
    return Math.min(max, Math.max(min, num));
}

function normalizeTheme(theme) {
    const candidate = String(theme ?? '').toLowerCase();
    return VALID_THEMES.has(candidate) ? candidate : 'charcoal';
}

function normalizeReaderPrefs(raw) {
    const src = raw && typeof raw === 'object' ? raw : {};
    return {
        mode: VALID_MODES.has(src.mode) ? src.mode : DEFAULT_READER_PREFS.mode,
        fit: VALID_FITS.has(src.fit) ? src.fit : DEFAULT_READER_PREFS.fit,
        brightness: Math.round(clampNumber(src.brightness, 20, 150, DEFAULT_READER_PREFS.brightness)),
        warmTint: Math.round(clampNumber(src.warmTint, 0, 100, DEFAULT_READER_PREFS.warmTint)),
        autoScrollSpeed: Math.round(clampNumber(src.autoScrollSpeed, 0, 100, DEFAULT_READER_PREFS.autoScrollSpeed)),
        pageSource: VALID_PAGE_SOURCES.has(src.pageSource) ? src.pageSource : DEFAULT_READER_PREFS.pageSource,
    };
}

function normalizeAppSettings(raw) {
    const src = raw && typeof raw === 'object' ? raw : {};
    const cols = String(src.libraryGridColumns ?? '').toLowerCase();
    const sort = String(src.libraryDefaultSort ?? '');
    const filter = String(src.contentFilterMode ?? '').toLowerCase();
    const lang = typeof src.preferredLanguage === 'string' ? src.preferredLanguage.trim().toLowerCase() : '';
    const sourceLanguageChosen = src.sourceLanguageChosen === true;
    const libraryDefaultSortChosen = src.libraryDefaultSortChosen === true;
    // 'all' used to be the saved default and only preset the Extensions dropdown. It now decides which
    // sources are listed, so an 'all' nobody picked by hand is read as the new default.
    const savedLanguage = lang === 'all' && !sourceLanguageChosen ? '' : lang;
    // 'lastRead' used to be the saved default, so an untouched 'lastRead' migrates to 'lastUpdated'.
    const savedSort = sort === 'lastRead' && !libraryDefaultSortChosen ? '' : sort;
    return {
        incognitoMode: src.incognitoMode !== undefined
            ? Boolean(src.incognitoMode)
            : DEFAULT_APP_SETTINGS.incognitoMode,
        downloadedOnly: src.downloadedOnly !== undefined
            ? Boolean(src.downloadedOnly)
            : DEFAULT_APP_SETTINGS.downloadedOnly,
        autoFetchSynopsis: src.autoFetchSynopsis !== undefined
            ? Boolean(src.autoFetchSynopsis)
            : DEFAULT_APP_SETTINGS.autoFetchSynopsis,
        libraryGridColumns: VALID_GRID_COLUMNS.has(cols) ? cols : DEFAULT_APP_SETTINGS.libraryGridColumns,
        libraryDefaultSort: VALID_LIBRARY_SORTS.has(savedSort) ? savedSort : DEFAULT_APP_SETTINGS.libraryDefaultSort,
        libraryDefaultSortChosen,
        showUnreadBadge: src.showUnreadBadge !== undefined
            ? Boolean(src.showUnreadBadge)
            : DEFAULT_APP_SETTINGS.showUnreadBadge,
        showDownloadBadge: src.showDownloadBadge !== undefined
            ? Boolean(src.showDownloadBadge)
            : DEFAULT_APP_SETTINGS.showDownloadBadge,
        showContinueReading: src.showContinueReading !== undefined
            ? Boolean(src.showContinueReading)
            : DEFAULT_APP_SETTINGS.showContinueReading,
        homeHoverPreview: src.homeHoverPreview !== undefined
            ? Boolean(src.homeHoverPreview)
            : DEFAULT_APP_SETTINGS.homeHoverPreview,
        contentFilterMode: VALID_CONTENT_FILTERS.has(filter) ? filter : DEFAULT_APP_SETTINGS.contentFilterMode,
        preferredLanguage: savedLanguage || DEFAULT_APP_SETTINGS.preferredLanguage,
        sourceLanguageChosen,
        confirmMarkRead: src.confirmMarkRead !== undefined
            ? Boolean(src.confirmMarkRead)
            : DEFAULT_APP_SETTINGS.confirmMarkRead,
        updatesHideDecimalChapters: src.updatesHideDecimalChapters !== undefined
            ? Boolean(src.updatesHideDecimalChapters)
            : DEFAULT_APP_SETTINGS.updatesHideDecimalChapters,
    };
}

function readHideDecimalChaptersMap() {
    if (!hasStorage()) return {};
    try {
        const raw = localStorage.getItem(HIDE_DECIMAL_CHAPTERS_STORAGE_KEY);
        if (!raw) return {};
        const parsed = JSON.parse(raw);
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
        return parsed;
    } catch {
        return {};
    }
}

function readSynopsesCacheMap() {
    if (!hasStorage()) return {};
    try {
        const raw = localStorage.getItem(SYNOPSES_CACHE_STORAGE_KEY);
        if (!raw) return {};
        const parsed = JSON.parse(raw);
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
        return parsed;
    } catch {
        return {};
    }
}

function dispatchSettingsChanged(next) {
    if (typeof window === 'undefined' || !window || typeof window.dispatchEvent !== 'function') {
        return;
    }
    try {
        if (typeof CustomEvent === 'function') {
            window.dispatchEvent(new CustomEvent('tachimeowmi:settings-changed', { detail: next }));
        }
    } catch {
        // Ignore event dispatch errors in restricted environments.
    }
}

let activeModalCleanup = null;
let navigationHistoryController = null;

function normalizeRouteHash(hash) {
    const raw = String(hash ?? '').trim();
    if (!raw || raw === '#' || raw === '#/') return '#home';
    return raw.startsWith('#') ? raw : `#${raw}`;
}

export function routeLabelForHash(hash) {
    const normalized = normalizeRouteHash(hash);
    const cleaned = normalized.replace(/^#\/?/, '').split('?')[0].trim().toLowerCase();
    const segments = cleaned.split('/').filter(Boolean);
    if (segments.length === 0 || segments[0] === 'home') return 'Home';
    if (segments[0] === 'browse') {
        if (segments[1] === 'mangadex') return 'MangaDex Follows';
        return 'Browse';
    }
    if (segments[0] === 'updates') return 'Updates';
    if (segments[0] === 'manga') return 'Series';
    if (segments[0] === 'reader') return 'Reader';
    if (segments[0] === 'drive') {
        return segments[1] === 'read' ? 'Reader' : 'Drive';
    }
    if (segments[0] === 'more') {
        if (segments[1] === 'bookmarks') return 'Bookmarks';
        if (segments[1] === 'stats') return 'Stats';
        if (segments[1] === 'vault') {
            return segments[2] === 'nhentai' ? 'NHentai' : 'Vault';
        }
        if (segments[1] === 'settings') return 'Settings';
        if (segments[1] === 'mangadex') return 'MangaDex Follows';
        return 'More';
    }
    if (segments[0] === 'mangadex') return 'MangaDex Follows';
    return 'Home';
}

export function createNavigationHistory(maxEntries = 80) {
    const cap = Math.max(1, Math.trunc(Number(maxEntries) || 80));
    const stack = [];
    return {
        push(hash, scrollY = 0) {
            const normalized = normalizeRouteHash(hash);
            const safeScroll = Number.isFinite(Number(scrollY))
                ? Math.max(0, Math.round(Number(scrollY)))
                : 0;
            if (stack.length > 0 && stack[stack.length - 1].hash === normalized) {
                return stack[stack.length - 1];
            }
            if (stack.length > 0) {
                stack[stack.length - 1].scrollY = safeScroll;
            }
            const entry = { hash: normalized, scrollY: 0 };
            stack.push(entry);
            if (stack.length > cap) {
                stack.splice(0, stack.length - cap);
            }
            return entry;
        },
        back() {
            if (stack.length <= 1) return null;
            stack.pop();
            const target = stack[stack.length - 1];
            return { hash: target.hash, scrollY: target.scrollY };
        },
        peekBack() {
            if (stack.length <= 1) return null;
            const target = stack[stack.length - 2];
            return { hash: target.hash, scrollY: target.scrollY };
        },
        canGoBack() {
            return stack.length > 1;
        },
        current() {
            if (stack.length === 0) return null;
            const top = stack[stack.length - 1];
            return { hash: top.hash, scrollY: top.scrollY };
        },
        reset() {
            stack.length = 0;
        },
        replaceCurrent(hash, scrollY = 0) {
            const normalized = normalizeRouteHash(hash);
            const safeScroll = Number.isFinite(Number(scrollY))
                ? Math.max(0, Math.round(Number(scrollY)))
                : 0;
            const entry = { hash: normalized, scrollY: safeScroll };
            if (stack.length === 0) {
                stack.push(entry);
            } else {
                stack[stack.length - 1] = entry;
            }
            return entry;
        },
        popWhile(predicate) {
            if (typeof predicate !== 'function') return 0;
            let count = 0;
            while (stack.length > 0 && predicate(stack[stack.length - 1].hash)) {
                stack.pop();
                count += 1;
            }
            return count;
        },
        prune(predicate) {
            if (typeof predicate !== 'function') return;
            const next = [];
            for (const entry of stack) {
                if (predicate(entry.hash)) continue;
                if (next.length > 0 && next[next.length - 1].hash === entry.hash) {
                    continue;
                }
                next.push(entry);
            }
            stack.length = 0;
            stack.push(...next);
        },
    };
}

export const store = {
    getTheme() {
        if (hasStorage()) {
            try {
                return normalizeTheme(localStorage.getItem(THEME_STORAGE_KEY));
            } catch {
                // Fall back to default theme.
            }
        }
        if (hasDocument() && document.documentElement?.dataset?.theme) {
            return normalizeTheme(document.documentElement.dataset.theme);
        }
        return 'charcoal';
    },

    setTheme(theme) {
        const next = normalizeTheme(theme);
        if (hasStorage()) {
            try {
                localStorage.setItem(THEME_STORAGE_KEY, next);
            } catch {
                // Ignore storage quota or privacy-mode errors.
            }
        }
        if (hasDocument() && document.documentElement) {
            document.documentElement.dataset.theme = next;
        }
        return next;
    },

    getReaderPrefs() {
        if (hasStorage()) {
            try {
                const raw = localStorage.getItem(READER_PREFS_STORAGE_KEY);
                if (raw) {
                    return normalizeReaderPrefs(JSON.parse(raw));
                }
            } catch {
                // Fall back to defaults.
            }
        }
        return { ...DEFAULT_READER_PREFS };
    },

    setReaderPrefs(partial = {}) {
        const current = this.getReaderPrefs();
        const next = normalizeReaderPrefs({ ...current, ...(partial && typeof partial === 'object' ? partial : {}) });
        if (hasStorage()) {
            try {
                localStorage.setItem(READER_PREFS_STORAGE_KEY, JSON.stringify(next));
            } catch {
                // Ignore storage quota or privacy-mode errors.
            }
        }
        return next;
    },

    setReaderPref(key, value) {
        return this.setReaderPrefs({ [key]: value });
    },

    getAppSettings() {
        if (hasStorage()) {
            try {
                const raw = localStorage.getItem(APP_SETTINGS_STORAGE_KEY);
                if (raw) {
                    return normalizeAppSettings(JSON.parse(raw));
                }
            } catch {
                // Fall back to defaults.
            }
        }
        return { ...DEFAULT_APP_SETTINGS };
    },

    setAppSettings(patch = {}) {
        const current = this.getAppSettings();
        const next = normalizeAppSettings({ ...current, ...(patch && typeof patch === 'object' ? patch : {}) });
        if (hasStorage()) {
            try {
                localStorage.setItem(APP_SETTINGS_STORAGE_KEY, JSON.stringify(next));
            } catch {
                // Ignore storage quota or privacy-mode errors.
            }
        }
        dispatchSettingsChanged(next);
        return next;
    },

    getSessionLibrarySort() {
        if (sessionLibrarySortMemory && VALID_SORT_KEYS.has(sessionLibrarySortMemory.sortBy)) {
            return {
                sortBy: sessionLibrarySortMemory.sortBy,
                sortDir: normalizeSortDir(sessionLibrarySortMemory.sortDir, sessionLibrarySortMemory.sortBy),
            };
        }
        if (hasSessionStorage()) {
            try {
                const raw = sessionStorage.getItem(SESSION_LIBRARY_SORT_KEY);
                if (raw) {
                    const parsed = JSON.parse(raw);
                    const sortBy = String(parsed?.sortBy ?? '');
                    if (VALID_SORT_KEYS.has(sortBy)) {
                        const entry = {
                            sortBy,
                            sortDir: normalizeSortDir(parsed?.sortDir, sortBy),
                        };
                        sessionLibrarySortMemory = entry;
                        return { ...entry };
                    }
                }
            } catch {
                // Ignore storage access or JSON errors.
            }
        }
        return null;
    },

    setSessionLibrarySort(sortBy, sortDir) {
        const normalizedSortBy = normalizeSortKey(sortBy, DEFAULT_APP_SETTINGS.libraryDefaultSort);
        const normalizedSortDir = normalizeSortDir(sortDir, normalizedSortBy);
        const entry = { sortBy: normalizedSortBy, sortDir: normalizedSortDir };
        sessionLibrarySortMemory = entry;
        if (hasSessionStorage()) {
            try {
                sessionStorage.setItem(SESSION_LIBRARY_SORT_KEY, JSON.stringify(entry));
            } catch {
                // Ignore storage quota or privacy-mode errors.
            }
        }
        return { ...entry };
    },

    clearSessionLibrarySort() {
        sessionLibrarySortMemory = null;
        if (hasSessionStorage()) {
            try {
                sessionStorage.removeItem(SESSION_LIBRARY_SORT_KEY);
            } catch {
                // Ignore storage errors.
            }
        }
    },

    isDecimalChaptersHidden(mangaId) {
        if (mangaId === null || mangaId === undefined) return false;
        const key = String(mangaId).trim();
        if (!key) return false;
        const map = readHideDecimalChaptersMap();
        return map[key] === true;
    },

    setDecimalChaptersHidden(mangaId, hidden) {
        const next = Boolean(hidden);
        if (mangaId === null || mangaId === undefined) return next;
        const key = String(mangaId).trim();
        if (!key) return next;
        if (hasStorage()) {
            try {
                const map = readHideDecimalChaptersMap();
                if (next) map[key] = true;
                else delete map[key];
                localStorage.setItem(HIDE_DECIMAL_CHAPTERS_STORAGE_KEY, JSON.stringify(map));
            } catch {
                // Ignore storage quota or privacy-mode errors.
            }
        }
        return next;
    },

    getSearchChapterCache() {
        if (!hasStorage()) return null;
        try {
            const raw = localStorage.getItem(SEARCH_CHAPTER_CACHE_STORAGE_KEY);
            if (!raw) return null;
            const parsed = JSON.parse(raw);
            return parsed && typeof parsed === 'object' ? parsed : null;
        } catch {
            return null;
        }
    },

    setSearchChapterCache(cacheObj) {
        if (!hasStorage()) return;
        try {
            localStorage.setItem(SEARCH_CHAPTER_CACHE_STORAGE_KEY, JSON.stringify(cacheObj ?? {}));
        } catch {
            // Ignore storage quota or privacy-mode errors.
        }
    },

    clearSearchChapterCache() {
        if (!hasStorage()) return;
        try {
            localStorage.removeItem(SEARCH_CHAPTER_CACHE_STORAGE_KEY);
        } catch {
            // Ignore storage quota or privacy-mode errors.
        }
    },

    getCachedSynopsis(mangaKey) {
        const key = String(mangaKey ?? '').trim();
        if (!key) return null;
        const cache = readSynopsesCacheMap();
        const entry = cache[key];
        if (!entry || typeof entry !== 'object') return null;
        if (typeof entry.synopsis !== 'string') return null;
        return {
            synopsis: entry.synopsis,
            source: typeof entry.source === 'string' ? entry.source : '',
            updatedAt: Number.isFinite(Number(entry.updatedAt)) ? Number(entry.updatedAt) : 0,
        };
    },

    setCachedSynopsis(mangaKey, { synopsis, source } = {}) {
        const key = String(mangaKey ?? '').trim();
        if (!key) return null;
        const entry = {
            synopsis: String(synopsis ?? ''),
            source: String(source ?? ''),
            updatedAt: Date.now(),
        };
        const cache = readSynopsesCacheMap();
        cache[key] = entry;
        const keys = Object.keys(cache);
        if (keys.length > SYNOPSES_CACHE_MAX_ENTRIES) {
            keys.sort((a, b) => (Number(cache[a]?.updatedAt) || 0) - (Number(cache[b]?.updatedAt) || 0));
            const removeCount = keys.length - SYNOPSES_CACHE_MAX_ENTRIES;
            for (let i = 0; i < removeCount; i += 1) {
                delete cache[keys[i]];
            }
        }
        if (hasStorage()) {
            try {
                localStorage.setItem(SYNOPSES_CACHE_STORAGE_KEY, JSON.stringify(cache));
            } catch {
                // Ignore storage quota or privacy-mode errors.
            }
        }
        return entry;
    },

    showToast(msg, tone = 'info') {
        if (!hasDocument()) return;
        const root = document.getElementById('toast-root');
        if (!root) return;

        const safeTone = ['info', 'success', 'warning', 'error'].includes(tone) ? tone : 'info';
        const el = document.createElement('div');
        el.className = `toast toast-${safeTone}`;
        el.setAttribute('role', 'status');
        el.textContent = String(msg ?? '');

        const remove = () => {
            if (el.parentNode) el.parentNode.removeChild(el);
        };
        el.addEventListener('click', remove);
        root.appendChild(el);

        setTimeout(remove, 3400);
    },

    navigate(hash) {
        if (typeof window === 'undefined' || !window.location) return;
        const target = String(hash ?? 'home').trim();
        window.location.hash = target.startsWith('#') ? target : `#${target}`;
    },

    bindNavigationHistory(controller) {
        navigationHistoryController = controller || null;
    },

    canGoBack() {
        return Boolean(navigationHistoryController?.canGoBack?.());
    },

    previousRouteLabel() {
        const prev = navigationHistoryController?.peekBack?.();
        return prev?.hash ? routeLabelForHash(prev.hash) : '';
    },

    goBack(fallbackHash = '#home') {
        if (typeof navigationHistoryController?.goBack === 'function') {
            return navigationHistoryController.goBack(fallbackHash);
        }
        const prev = navigationHistoryController?.back?.();
        if (prev?.hash) {
            this.navigate(prev.hash);
            return prev;
        }
        this.navigate(fallbackHash);
        return null;
    },

    exitReaderTo(targetHash = '#home') {
        if (typeof navigationHistoryController?.exitReaderTo === 'function') {
            return navigationHistoryController.exitReaderTo(targetHash);
        }
        this.navigate(targetHash);
        return null;
    },

    // Fills the track of a themed range input up to its current value.
    paintRange(input) {
        if (!input || !input.style || typeof input.style.setProperty !== 'function') return;
        const min = Number(input.min) || 0;
        const max = Number(input.max) || 100;
        const value = Number(input.value) || 0;
        const pct = max > min ? Math.min(100, Math.max(0, ((value - min) / (max - min)) * 100)) : 0;
        input.style.setProperty('--range-fill', `${pct}%`);
    },

    escapeHtml(str) {
        return String(str ?? '')
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
    },

    formatRelativeTime(epochMs) {
        if (epochMs === null || epochMs === undefined || epochMs === '') return '';
        let value = Number(epochMs);
        if (!Number.isFinite(value) || value <= 0) return '';
        // Suwayomi returns epoch seconds for some fields (e.g. fetchedAt, lastReadAt) and ms for others.
        if (value < 1e12) {
            value *= 1000;
        }
        const diffSec = Math.floor((Date.now() - value) / 1000);
        if (diffSec < 60) return 'Just now';
        const diffMin = Math.floor(diffSec / 60);
        if (diffMin < 60) return `${diffMin}m ago`;
        const diffHr = Math.floor(diffMin / 60);
        if (diffHr < 24) return `${diffHr}h ago`;
        const diffDay = Math.floor(diffHr / 24);
        if (diffDay < 7) return `${diffDay}d ago`;
        const diffWeek = Math.floor(diffDay / 7);
        if (diffWeek < 5) return `${diffWeek}w ago`;
        const diffMonth = Math.floor(diffDay / 30);
        if (diffMonth < 12) return `${diffMonth}mo ago`;
        const diffYear = Math.floor(diffDay / 365);
        return `${diffYear}y ago`;
    },

    formatChapterNum(num) {
        if (num === null || num === undefined || num === '') return '';
        const value = Number(num);
        if (!Number.isFinite(value) || value < 0) return '';
        if (Number.isInteger(value)) return String(value);
        return String(Number(value.toFixed(3)));
    },

    openModal(html, onBind) {
        if (!hasDocument()) return () => {};
        this.closeModal();

        const root = document.getElementById('modal-root');
        if (!root) return () => {};

        const backdrop = document.createElement('div');
        backdrop.className = 'modal-backdrop';
        backdrop.innerHTML = `<div class="modal-card" role="dialog" aria-modal="true">${html}</div>`;

        const close = () => this.closeModal();
        const onKeyDown = (event) => {
            if (event.key === 'Escape') {
                close();
            }
        };
        backdrop.addEventListener('click', (event) => {
            if (event.target === backdrop) {
                close();
            }
        });
        document.addEventListener('keydown', onKeyDown);

        activeModalCleanup = () => {
            document.removeEventListener('keydown', onKeyDown);
            if (backdrop.parentNode) backdrop.parentNode.removeChild(backdrop);
        };

        root.appendChild(backdrop);
        if (typeof onBind === 'function') {
            onBind(backdrop, close);
        }
        return close;
    },

    closeModal() {
        if (typeof activeModalCleanup === 'function') {
            const cleanup = activeModalCleanup;
            activeModalCleanup = null;
            cleanup();
        }
    },
};
