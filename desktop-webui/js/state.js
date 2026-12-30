// TachiMeowmi Desktop v2 — Client State Store & Formatting Helpers

const VALID_THEMES = new Set(['charcoal', 'oled', 'paper']);
const VALID_MODES = new Set(['webtoon', 'paged-rtl', 'paged-ltr', 'double']);
const VALID_FITS = new Set(['width', 'height', 'original']);
const VALID_PAGE_SOURCES = new Set(['auto', 'drive', 'local_online']);
const VALID_GRID_COLUMNS = new Set(['compact', 'comfortable', 'spacious']);
const VALID_LIBRARY_SORTS = new Set(['lastRead', 'title', 'unread', 'added']);
const VALID_CONTENT_FILTERS = new Set(['safe', 'mixed', 'all', 'mature', 'nsfw', 'strict']);

const THEME_STORAGE_KEY = 'tachimeowmi.theme';
const READER_PREFS_STORAGE_KEY = 'tachimeowmi.readerPrefs';
const APP_SETTINGS_STORAGE_KEY = 'tachimeowmi.appSettings';
const SYNOPSES_CACHE_STORAGE_KEY = 'tachimeowmi.synopsesCache';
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
    libraryDefaultSort: 'lastRead',
    showUnreadBadge: true,
    showDownloadBadge: true,
    showContinueReading: true,
    contentFilterMode: 'safe',
    // The language of the sources and extensions Browse lists; 'all' lists every language.
    preferredLanguage: 'en',
    // True once the language was picked by hand, so a saved 'all' is a decision and not the old default.
    sourceLanguageChosen: false,
    confirmMarkRead: false,
});

function hasStorage() {
    try {
        return typeof localStorage !== 'undefined' && localStorage !== null;
    } catch {
        return false;
    }
}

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
    // 'all' used to be the saved default and only preset the Extensions dropdown. It now decides which
    // sources are listed, so an 'all' nobody picked by hand is read as the new default.
    const savedLanguage = lang === 'all' && !sourceLanguageChosen ? '' : lang;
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
        libraryDefaultSort: VALID_LIBRARY_SORTS.has(sort) ? sort : DEFAULT_APP_SETTINGS.libraryDefaultSort,
        showUnreadBadge: src.showUnreadBadge !== undefined
            ? Boolean(src.showUnreadBadge)
            : DEFAULT_APP_SETTINGS.showUnreadBadge,
        showDownloadBadge: src.showDownloadBadge !== undefined
            ? Boolean(src.showDownloadBadge)
            : DEFAULT_APP_SETTINGS.showDownloadBadge,
        showContinueReading: src.showContinueReading !== undefined
            ? Boolean(src.showContinueReading)
            : DEFAULT_APP_SETTINGS.showContinueReading,
        contentFilterMode: VALID_CONTENT_FILTERS.has(filter) ? filter : DEFAULT_APP_SETTINGS.contentFilterMode,
        preferredLanguage: savedLanguage || DEFAULT_APP_SETTINGS.preferredLanguage,
        sourceLanguageChosen,
        confirmMarkRead: src.confirmMarkRead !== undefined
            ? Boolean(src.confirmMarkRead)
            : DEFAULT_APP_SETTINGS.confirmMarkRead,
    };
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
