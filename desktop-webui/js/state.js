// TachiMeowmi Desktop v2 — Client State Store & Formatting Helpers

const VALID_THEMES = new Set(['charcoal', 'oled', 'paper']);
const VALID_MODES = new Set(['webtoon', 'paged-rtl', 'paged-ltr', 'double']);
const VALID_FITS = new Set(['width', 'height', 'original']);
const VALID_PAGE_SOURCES = new Set(['auto', 'drive', 'local_online']);

const THEME_STORAGE_KEY = 'tachimeowmi.theme';
const READER_PREFS_STORAGE_KEY = 'tachimeowmi.readerPrefs';

const DEFAULT_READER_PREFS = Object.freeze({
    mode: 'webtoon',
    fit: 'width',
    brightness: 100,
    warmTint: 0,
    autoScrollSpeed: 0,
    pageSource: 'auto',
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
