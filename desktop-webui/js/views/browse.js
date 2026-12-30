import {
    api,
    filterMangasByVault,
    formatSourceError,
    getMangaVaultKey,
    isMangaHiddenByVault,
    resolveAssetUrl,
    vaultBridge,
} from '../graphql.js';
import { MANGADEX_PACKAGE } from '../mangadex-follows.js';
import {
    ALL_LANGUAGES,
    filterSourcesByLanguage,
    languageGroupRank,
    matchesLanguageChoice,
    normalizeLanguageChoice,
    sourceLanguageChoices,
} from '../source-languages.js';
import { store } from '../state.js';
import { renderDiscover } from '../discover.js';

const KEIYOUSHI_STORE_URL = 'https://github.com/keiyoushi/extensions/raw/repo/index.pb';
const GLOBAL_SEARCH_CONCURRENCY = 4;
const GLOBAL_SEARCH_CACHE_TTL_MS = 15 * 60 * 1000;
const SEARCH_CHAPTER_CACHE_TTL_MS = 60 * 60 * 1000;
const SEARCH_CHAPTER_CACHE_MAX_ENTRIES = 300;
const CHAPTER_CHECK_DEFAULT_DELAY_MS = 1800;
const CHAPTER_RATE_LIMIT_COOLDOWN_MS = 10 * 60 * 1000;

let lastGlobalSearchCache = null;
const searchChapterMemoryCache = new Map();
let searchChapterStorageLoaded = false;
const sourceRateLimitCooldowns = new Map();

function parseEpochMs(value) {
    if (value === null || value === undefined || value === '') return 0;
    const n = Number(value);
    if (!Number.isFinite(n) || n <= 0) return 0;
    return n < 1e12 ? Math.trunc(n * 1000) : Math.trunc(n);
}

function formatChapterNumberShort(num) {
    const n = Number(num);
    if (!Number.isFinite(n) || n < 0) return '';
    if (Number.isInteger(n)) return String(n);
    return String(Number(n.toFixed(2)));
}

function formatRelativeShort(epochMs, now = Date.now()) {
    const ms = parseEpochMs(epochMs);
    if (!ms) return '';
    const diffSec = Math.max(0, Math.floor((now - ms) / 1000));
    if (diffSec < 60) return 'just now';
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
}

function getSearchChapterCacheKey(manga, sourceId = '') {
    const sid = String(sourceId ?? manga?.sourceId ?? '').trim();
    const url = String(manga?.url ?? '').trim();
    if (sid && url) return `${sid}|${url}`;
    if (manga?.id !== undefined && manga?.id !== null && String(manga.id) !== '') {
        return `id:${manga.id}`;
    }
    return '';
}

function loadChapterCacheFromStorage() {
    if (searchChapterStorageLoaded) return;
    searchChapterStorageLoaded = true;
    try {
        if (typeof store.getSearchChapterCache !== 'function') return;
        const parsed = store.getSearchChapterCache();
        if (!parsed || typeof parsed !== 'object') return;
        const now = Date.now();
        for (const [key, entry] of Object.entries(parsed)) {
            if (!entry || typeof entry !== 'object' || !entry.summary) continue;
            const savedAt = Number(entry.savedAt);
            if (!Number.isFinite(savedAt) || now - savedAt > SEARCH_CHAPTER_CACHE_TTL_MS) continue;
            searchChapterMemoryCache.set(key, { summary: entry.summary, savedAt });
        }
    } catch {
        // Ignore corrupt or unavailable cache data.
    }
}

function persistChapterCacheToStorage() {
    try {
        if (typeof store.setSearchChapterCache !== 'function') return;
        const now = Date.now();
        const entries = [];
        for (const [key, entry] of searchChapterMemoryCache.entries()) {
            if (!entry || now - entry.savedAt > SEARCH_CHAPTER_CACHE_TTL_MS) {
                searchChapterMemoryCache.delete(key);
                continue;
            }
            entries.push([key, entry]);
        }
        entries.sort((a, b) => a[1].savedAt - b[1].savedAt);
        while (entries.length > SEARCH_CHAPTER_CACHE_MAX_ENTRIES) {
            const [oldestKey] = entries.shift();
            searchChapterMemoryCache.delete(oldestKey);
        }
        const obj = {};
        for (const [key, entry] of entries) {
            obj[key] = entry;
        }
        store.setSearchChapterCache(obj);
    } catch {
        // Ignore quota or unavailable cache errors.
    }
}

function getCachedChapterSummary(manga, sourceId = '') {
    loadChapterCacheFromStorage();
    const key = getSearchChapterCacheKey(manga, sourceId);
    if (!key) return null;
    const entry = searchChapterMemoryCache.get(key);
    if (!entry) return null;
    if (Date.now() - entry.savedAt > SEARCH_CHAPTER_CACHE_TTL_MS) {
        searchChapterMemoryCache.delete(key);
        return null;
    }
    return entry.summary ?? null;
}

function setCachedChapterSummary(manga, sourceId, summary) {
    loadChapterCacheFromStorage();
    const key = getSearchChapterCacheKey(manga, sourceId);
    if (!key || !summary) return;
    searchChapterMemoryCache.set(key, { summary, savedAt: Date.now() });
    if (searchChapterMemoryCache.size > SEARCH_CHAPTER_CACHE_MAX_ENTRIES) {
        const sorted = Array.from(searchChapterMemoryCache.entries())
            .sort((a, b) => a[1].savedAt - b[1].savedAt);
        while (sorted.length > SEARCH_CHAPTER_CACHE_MAX_ENTRIES) {
            const [oldestKey] = sorted.shift();
            searchChapterMemoryCache.delete(oldestKey);
        }
    }
    persistChapterCacheToStorage();
}

function isSourceInCooldown(sourceId) {
    const key = String(sourceId ?? '');
    if (!key) return false;
    const until = sourceRateLimitCooldowns.get(key);
    if (!until) return false;
    if (Date.now() >= until) {
        sourceRateLimitCooldowns.delete(key);
        return false;
    }
    return true;
}

function markSourceCooldown(sourceId) {
    const key = String(sourceId ?? '');
    if (!key) return;
    sourceRateLimitCooldowns.set(key, Date.now() + CHAPTER_RATE_LIMIT_COOLDOWN_MS);
}

export function resetBrowseSearchCache() {
    lastGlobalSearchCache = null;
    searchChapterMemoryCache.clear();
    searchChapterStorageLoaded = false;
    sourceRateLimitCooldowns.clear();
    try {
        if (typeof store.clearSearchChapterCache === 'function') {
            store.clearSearchChapterCache();
        }
    } catch {
        // Ignore unavailable cache errors.
    }
}

export function extractChapterSummaryFromManga(manga) {
    if (!manga || typeof manga !== 'object') return null;
    const rawTotal = manga.chapters?.totalCount;
    const totalNum = rawTotal === null || rawTotal === undefined || rawTotal === '' ? NaN : Number(rawTotal);
    const totalCount = Number.isFinite(totalNum) && totalNum > 0 ? Math.trunc(totalNum) : 0;

    const validNum = (value) => {
        if (value === null || value === undefined || value === '') return null;
        const n = Number(value);
        return Number.isFinite(n) && n >= 0 ? n : null;
    };

    const highestNum = validNum(manga.highestNumberedChapter?.chapterNumber);
    const latestNum = validNum(manga.latestUploadedChapter?.chapterNumber);
    const latestChapterNumber = highestNum !== null ? highestNum : latestNum;
    const latestChapterName = String(
        manga.latestUploadedChapter?.name || manga.highestNumberedChapter?.name || '',
    ).trim();
    const latestUploadDate = parseEpochMs(manga.latestUploadedChapter?.uploadDate);

    const hasLatest = latestChapterNumber !== null || Boolean(latestChapterName) || latestUploadDate > 0;
    if (totalCount <= 0 && !hasLatest) return null;

    return {
        totalCount,
        latestChapterNumber,
        latestChapterName,
        latestUploadDate,
    };
}

export function formatSearchChapterBadge(summary, now = Date.now()) {
    if (!summary || typeof summary !== 'object') return null;
    const rawTotal = summary.totalCount;
    const totalNum = rawTotal === null || rawTotal === undefined || rawTotal === '' ? NaN : Number(rawTotal);
    const totalCount = Number.isFinite(totalNum) && totalNum > 0 ? Math.trunc(totalNum) : 0;

    const rawChapterNum = summary.latestChapterNumber;
    const hasValidChapterNum = rawChapterNum !== null
        && rawChapterNum !== undefined
        && rawChapterNum !== ''
        && Number.isFinite(Number(rawChapterNum))
        && Number(rawChapterNum) >= 0;
    const chapterNumText = hasValidChapterNum ? formatChapterNumberShort(rawChapterNum) : '';
    const rel = formatRelativeShort(summary.latestUploadDate, now);

    const pillText = chapterNumText
        ? `Ch. ${chapterNumText}`
        : totalCount > 0
            ? `${totalCount} ch`
            : '';

    const metaText = totalCount > 0 && rel
        ? `${totalCount} ch · ${rel}`
        : totalCount > 0
            ? `${totalCount} ch`
            : rel
                ? `Updated ${rel}`
                : '';

    if (!pillText && !metaText) return null;

    const ariaParts = [];
    if (chapterNumText) ariaParts.push(`Latest Ch. ${chapterNumText}`);
    if (totalCount > 0) ariaParts.push(`${totalCount} ${totalCount === 1 ? 'chapter' : 'chapters'}`);
    if (rel) ariaParts.push(`updated ${rel}`);

    return {
        pillText,
        metaText,
        ariaLabel: ariaParts.join(', '),
    };
}

function normalizeMatchText(text) {
    return String(text || '')
        .toLowerCase()
        .replace(/[^\p{L}\p{N}]+/gu, ' ')
        .trim();
}

export function selectTopMatchPerSource(matchedEntries, query) {
    const list = Array.isArray(matchedEntries) ? matchedEntries : [];
    const normQuery = normalizeMatchText(query);
    const queryTokens = normQuery ? normQuery.split(' ').filter(Boolean) : [];
    const uniqueQueryTokens = Array.from(new Set(queryTokens));

    const scoreCandidate = (title) => {
        if (!normQuery) return { tier: 0, overlap: 0 };
        const normTitle = normalizeMatchText(title);
        if (!normTitle) return { tier: 0, overlap: 0 };
        if (normTitle === normQuery) return { tier: 4, overlap: 1 };
        if (normTitle.startsWith(normQuery)) return { tier: 3, overlap: 1 };
        const titleTokenSet = new Set(normTitle.split(' ').filter(Boolean));
        let matchedCount = 0;
        for (const tok of uniqueQueryTokens) {
            if (titleTokenSet.has(tok)) matchedCount += 1;
        }
        const overlap = uniqueQueryTokens.length > 0 ? matchedCount / uniqueQueryTokens.length : 0;
        if (uniqueQueryTokens.length > 0 && matchedCount === uniqueQueryTokens.length) {
            return { tier: 2, overlap: 1 };
        }
        if (overlap > 0) return { tier: 1, overlap };
        return { tier: 0, overlap: 0 };
    };

    const picks = [];
    for (const entry of list) {
        if (!entry) continue;
        const mangas = Array.isArray(entry.visibleMangas)
            ? entry.visibleMangas
            : (Array.isArray(entry.mangas) ? entry.mangas : []);
        if (mangas.length === 0) continue;

        let bestManga = mangas[0];
        let bestScore = scoreCandidate(bestManga?.title);
        for (let i = 1; i < mangas.length; i += 1) {
            const candidate = mangas[i];
            const score = scoreCandidate(candidate?.title);
            if (
                score.tier > bestScore.tier
                || (score.tier === bestScore.tier && score.overlap > bestScore.overlap)
            ) {
                bestManga = candidate;
                bestScore = score;
            }
        }

        const sourceId = String(entry.source?.id ?? entry.sourceId ?? bestManga?.sourceId ?? '');
        const sourceName = String(
            entry.displayName || entry.source?.name || entry.source?.displayName || entry.sourceName || 'Source',
        );
        picks.push({ sourceId, sourceName, manga: bestManga });
    }
    return picks;
}

export function isBotOrRateLimitError(err) {
    const text = typeof err === 'string'
        ? err
        : `${err?.status ?? ''} ${err?.code ?? ''} ${err?.message ?? ''}`;
    return /\b(?:429|403|503)\b|cloudflare|ddos-guard|rate\s*limit|too\s+many\s+requests|captcha|challenge|access\s+denied/i.test(text);
}

function getEffectiveChapterSummary(manga, sourceId = '') {
    return getCachedChapterSummary(manga, sourceId) || extractChapterSummaryFromManga(manga);
}

function renderSearchCardChapterFooterHtml(manga, sourceId, { badge, status } = {}) {
    if (badge?.metaText) {
        return `<div class="manga-chapter-meta tnum" aria-label="${store.escapeHtml(badge.ariaLabel)}">${store.escapeHtml(badge.metaText)}</div>`;
    }
    if (status === 'checking') {
        return `<div class="manga-chapter-meta is-checking">Checking...</div>`;
    }
    const idAttr = store.escapeHtml(String(manga?.id ?? ''));
    const sidAttr = store.escapeHtml(String(sourceId ?? ''));
    if (status === 'ratelimited') {
        return `<button type="button" class="manga-check-ch-btn is-warning" data-check-card-chapters="${idAttr}" data-source-id="${sidAttr}" disabled>Rate limited</button>`;
    }
    if (status === 'error') {
        return `<button type="button" class="manga-check-ch-btn" data-check-card-chapters="${idAttr}" data-source-id="${sidAttr}">Retry ch.</button>`;
    }
    return `<button type="button" class="manga-check-ch-btn" data-check-card-chapters="${idAttr}" data-source-id="${sidAttr}">Check ch.</button>`;
}

const SEARCH_ICON = `
<svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true">
  <circle cx="9" cy="9" r="5.5"/>
  <path d="M13.2 13.2L17 17"/>
</svg>`;

const REFRESH_ICON = `
<svg viewBox="0 0 20 20" width="15" height="15" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M16 10a6 6 0 1 1-1.7-4.2"/>
  <path d="M16 4v3.5h-3.5"/>
</svg>`;

const BACK_ICON = `
<svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M12.5 4.5L7 10l5.5 5.5"/>
</svg>`;

const CHEVRON_ICON = `
<svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M7.5 4.5L13 10l-5.5 5.5"/>
</svg>`;

let languageNames = null;
try {
    languageNames = new Intl.DisplayNames(['en'], { type: 'language' });
} catch {
    languageNames = null;
}

// Extensions report languages as raw codes ("en", "pt-BR", "all"); people read names.
function languageLabel(code) {
    const raw = String(code || '').trim();
    const lower = raw.toLowerCase();
    if (!raw || lower === 'other') return 'Other';
    if (lower === 'all') return 'Multi';
    if (lower === 'localsourcelang') return 'Local source';
    try {
        const name = languageNames?.of(raw.replace('_', '-'));
        if (name && name.toLowerCase() !== lower) return name;
    } catch {
        // Not a language tag the browser knows; fall through to the code.
    }
    return raw.toUpperCase();
}

function renderRowIcon(iconUrl) {
    const icon = resolveAssetUrl(iconUrl);
    return icon
        ? `<img class="browse-row-icon" src="${store.escapeHtml(icon)}" alt="" loading="lazy" decoding="async"/>`
        : `<div class="browse-row-icon"></div>`;
}

function renderSourceMangaCard(manga, options = {}) {
    const opts = options && typeof options === 'object' ? options : {};
    const cover = resolveAssetUrl(manga.thumbnailUrl);
    const title = store.escapeHtml(manga.title || 'Untitled');
    const inLib = Boolean(manga.inLibrary);
    const showChapterUi = Boolean(opts.showChapterUi);
    const chapterBadge = showChapterUi ? (opts.chapterBadge || null) : null;
    const chapterStatus = showChapterUi ? (opts.chapterStatus || '') : '';
    return `
      <a class="manga-card" data-manga-id="${store.escapeHtml(String(manga.id))}" href="#manga/${encodeURIComponent(manga.id)}" style="text-decoration:none;color:inherit;min-width:0;">
        <div class="manga-cover-wrap" style="position:relative;aspect-ratio:2/3;border-radius:10px;overflow:hidden;background:var(--surface);">
          ${cover
              ? `<img src="${store.escapeHtml(cover)}" alt="${title}" loading="lazy" decoding="async" style="width:100%;height:100%;object-fit:cover;display:block;${inLib ? 'opacity:0.65;' : ''}"/>`
              : `<div style="width:100%;height:100%;display:flex;align-items:center;justify-content:center;color:var(--ink-muted);font-size:12px;">No Cover</div>`}
          ${inLib
              ? `<span class="badge-unread" style="background:var(--tertiary-container);color:var(--on-tertiary-container);">In Library</span>`
              : ''}
          ${chapterBadge?.pillText
              ? `<span class="badge-search-chapter" aria-label="${store.escapeHtml(chapterBadge.ariaLabel)}" title="${store.escapeHtml(chapterBadge.ariaLabel)}">${store.escapeHtml(chapterBadge.pillText)}</span>`
              : ''}
        </div>
        <div class="manga-title">${title}</div>
        ${showChapterUi
            ? `<div class="manga-search-ch-slot">${renderSearchCardChapterFooterHtml(manga, opts.sourceId, { badge: chapterBadge, status: chapterStatus })}</div>`
            : ''}
      </a>`;
}

function formatDisambiguatedLangTag(code) {
    const raw = String(code || '').trim();
    const lower = raw.toLowerCase();
    if (!raw || lower === 'other') return '';
    if (lower === 'all') return 'MULTI';
    if (lower === 'localsourcelang') return 'LOCAL';
    return raw.replace('_', '-').toUpperCase();
}

/**
 * Computes source display names, appending ` (LANG)` only when multiple searched sources
 * share the same base name (case-insensitive).
 */
export function buildDisambiguatedSourceNames(items, { preferDisplayName = false } = {}) {
    const list = Array.isArray(items) ? items : [];
    const baseEntries = list.map((item) => {
        const src = item?.source ?? item ?? {};
        const id = String(src.id ?? '');
        const baseName = String(
            preferDisplayName
                ? (src.displayName || src.name || 'Source')
                : (src.name || src.displayName || 'Source'),
        ).trim() || 'Source';
        return { id, baseName, lang: src.lang };
    });

    const nameCounts = new Map();
    for (const entry of baseEntries) {
        const key = entry.baseName.toLowerCase();
        nameCounts.set(key, (nameCounts.get(key) || 0) + 1);
    }

    const result = new Map();
    for (const entry of baseEntries) {
        const count = nameCounts.get(entry.baseName.toLowerCase()) || 0;
        if (count > 1) {
            const tag = formatDisambiguatedLangTag(entry.lang);
            result.set(entry.id, tag ? `${entry.baseName} (${tag})` : entry.baseName);
        } else {
            result.set(entry.id, entry.baseName);
        }
    }
    return result;
}

/**
 * Partitions per-source search results into { matched, loading, errors, empty }.
 * Preserves source order inside each bucket.
 */
export function partitionSearchResults(results, getVisibleMangas = null) {
    const matched = [];
    const loading = [];
    const errors = [];
    const empty = [];
    const list = Array.isArray(results) ? results : [];
    for (const entry of list) {
        if (!entry) continue;
        if (entry.status === 'loading') {
            loading.push(entry);
            continue;
        }
        if (entry.status === 'error') {
            errors.push(entry);
            continue;
        }
        const rawMangas = Array.isArray(entry.mangas) ? entry.mangas : [];
        const visibleMangas = typeof getVisibleMangas === 'function'
            ? getVisibleMangas(rawMangas)
            : rawMangas;
        if (visibleMangas.length > 0) {
            matched.push({ ...entry, visibleMangas });
        } else {
            empty.push(entry);
        }
    }
    return { matched, loading, errors, empty };
}

/**
 * Formats the collapsible bottom drawer toggle label for non-matching search sources.
 */
export function formatOtherSourcesSummary(errorCount, emptyCount) {
    const errs = Math.max(0, Math.trunc(Number(errorCount) || 0));
    const empties = Math.max(0, Math.trunc(Number(emptyCount) || 0));
    const total = errs + empties;
    const head = `${total} other ${total === 1 ? 'source' : 'sources'}`;
    const parts = [];
    if (errs > 0) parts.push(`${errs} ${errs === 1 ? 'error' : 'errors'}`);
    if (empties > 0) parts.push(`${empties} no match`);
    return parts.length > 0 ? `${head} · ${parts.join(', ')}` : head;
}

/**
 * Resolves whether the "other sources" drawer should render expanded.
 * Explicit user toggle (boolean) wins; null defaults closed and auto-opens only
 * once search finishes with zero matches and at least one other source.
 */
export function resolveOtherDrawerOpen(explicitState, { isSearching = false, matchedCount = 0, otherCount = 0 } = {}) {
    if (otherCount <= 0) return false;
    if (typeof explicitState === 'boolean') return explicitState;
    return !isSearching && matchedCount === 0;
}

function renderSearchResultsMarkup({
    results,
    isSearching,
    otherDrawerOpen,
    getVisibleMangas,
    preferDisplayName = false,
    renderMatchBlock,
}) {
    if (!Array.isArray(results) || results.length === 0) return '';
    const { matched, loading, errors, empty } = partitionSearchResults(results, getVisibleMangas);
    const nameMap = buildDisambiguatedSourceNames(results, { preferDisplayName });
    const parts = [];

    for (const entry of matched) {
        const sid = String(entry.source?.id ?? '');
        const fallbackName = preferDisplayName
            ? (entry.source?.displayName || entry.source?.name || 'Source')
            : (entry.source?.name || entry.source?.displayName || 'Source');
        parts.push(renderMatchBlock(entry, nameMap.get(sid) || fallbackName));
    }

    if (loading.length > 0) {
        const total = results.length;
        const done = total - loading.length;
        const pct = total > 0 ? Math.round((done / total) * 100) : 0;
        const barPct = total > 0 ? Math.max(4, pct) : 0;
        parts.push(`
          <div class="browse-search-progress" role="status" aria-live="polite">
            <div class="browse-search-progress-line">
              <span>Searching ${done} of ${total} ${total === 1 ? 'source' : 'sources'}…</span>
            </div>
            <div class="progress-bar" role="progressbar" aria-valuemin="0" aria-valuemax="100" aria-valuenow="${pct}">
              <div class="progress-bar-fill" style="width:${barPct}%;"></div>
            </div>
          </div>`);
    }

    const otherCount = errors.length + empty.length;
    if (otherCount > 0) {
        const isOpen = resolveOtherDrawerOpen(otherDrawerOpen, {
            isSearching,
            matchedCount: matched.length,
            otherCount,
        });
        const summaryText = formatOtherSourcesSummary(errors.length, empty.length);
        const renderDrawerRow = (entry, isError) => {
            const sid = String(entry.source?.id ?? '');
            const fallbackName = preferDisplayName
                ? (entry.source?.displayName || entry.source?.name || 'Source')
                : (entry.source?.name || entry.source?.displayName || 'Source');
            const label = store.escapeHtml(nameMap.get(sid) || fallbackName);
            const detail = isError
                ? `<span class="browse-other-source-detail">${store.escapeHtml(entry.error || 'Failed to load from source.')}</span>`
                : '';
            return `
              <button type="button" class="browse-other-source-row${isError ? ' is-error' : ''}" data-open-source="${store.escapeHtml(sid)}">
                <span class="browse-other-source-name">${label}</span>
                ${detail}
                <span class="browse-row-chevron">${CHEVRON_ICON}</span>
              </button>`;
        };
        const errorRows = errors.map((entry) => renderDrawerRow(entry, true)).join('');
        const emptyRows = empty.map((entry) => renderDrawerRow(entry, false)).join('');
        parts.push(`
          <div class="browse-other-sources-drawer${isOpen ? ' is-open' : ''}">
            <button type="button" class="browse-other-sources-toggle" data-toggle-other-drawer aria-expanded="${isOpen ? 'true' : 'false'}">
              <span class="browse-other-sources-summary tnum">${store.escapeHtml(summaryText)}</span>
              <span class="browse-other-sources-chevron">${CHEVRON_ICON}</span>
            </button>
            <div class="browse-other-sources-panel"${isOpen ? '' : ' hidden'}>
              ${errors.length > 0 ? `
                <div class="browse-other-sources-group">
                  <div class="browse-other-sources-group-label is-error">Errors</div>
                  ${errorRows}
                </div>` : ''}
              ${empty.length > 0 ? `
                <div class="browse-other-sources-group">
                  <div class="browse-other-sources-group-label">No matches</div>
                  ${emptyRows}
                </div>` : ''}
            </div>
          </div>`);
    }

    return parts.join('');
}

export async function renderBrowseView(container, params = {}) {
    let destroyed = false;
    let activeTab = ['extensions', 'migrate', 'sources', 'discover'].includes(params?.tab)
        ? params.tab
        : 'sources';
    let discoverController = null;
    let libraryReady = false;
    // Keep Discover's verified status separate from legacy Browse's offline fallback and events.
    let verifiedVault = null;
    let vaultRevision = 0;

    async function renderDiscoverTab(contextId = '') {
        discoverController?.abort();
        discoverController = new AbortController();
        const { signal } = discoverController;
        const body = getSubContainer();
        if (!body || destroyed) return;
        if (libraryReady && vaultRevision > 0) {
            body.textContent = 'Checking library privacy…';
            const result = await vaultBridge.getStatus().catch(() => null);
            if (signal.aborted) return;
            verifiedVault = result?.ok === true && !result.offline ? result.vault : null;
        }
        void renderDiscover(body, {
            contextId, library, vaultState: libraryReady ? verifiedVault : null,
            renderCard: renderSourceMangaCard, signal,
        });
    }

    function invalidateDiscover() {
        if (activeTab !== 'discover') return;
        discoverController?.abort();
        getSubContainer().textContent = 'Settings changed. Reopen Discover.';
    }

    // Shared data caches
    let sources = [];
    let extensions = [];
    let stores = [];
    let library = [];
    let vaultState = {
        enabled: false,
        hasPin: false,
        isUnlocked: false,
        acceptedLocalDbCaveat: false,
        hiddenCategoryNames: [],
        hiddenMangaKeys: [],
    };
    let libraryById = new Map();
    let libraryByKey = new Map();

    function indexLibrary(items) {
        libraryById = new Map();
        libraryByKey = new Map();
        for (const m of items) {
            if (!m) continue;
            if (m.id !== undefined && m.id !== null) {
                libraryById.set(String(m.id), m);
            }
            const key = getMangaVaultKey(m);
            if (key) {
                libraryByKey.set(key, m);
            }
        }
    }

    function filterVisibleSourceMangas(list) {
        if (!Array.isArray(list)) return [];
        if (vaultState?.isUnlocked === true) return list;
        return list.filter((m) => {
            if (!m) return false;
            if (isMangaHiddenByVault(m, vaultState)) return false;
            const fullById = m.id !== undefined && m.id !== null ? libraryById.get(String(m.id)) : null;
            if (fullById && isMangaHiddenByVault(fullById, vaultState)) return false;
            const key = getMangaVaultKey(m);
            const fullByKey = key ? libraryByKey.get(key) : null;
            if (fullByKey && isMangaHiddenByVault(fullByKey, vaultState)) return false;
            return true;
        });
    }

    function onVaultChanged(event) {
        if (destroyed) return;
        verifiedVault = null;
        vaultRevision++;
        invalidateDiscover();
        const apply = (nextVault) => {
            vaultState = nextVault;
            if (migrateManga && isMangaHiddenByVault(migrateManga, vaultState)) {
                migrateManga = null;
                migrateResults = [];
                migrateOtherDrawerOpen = null;
            }
            if (activeTab === 'sources') {
                void renderSourcesTab();
            } else if (activeTab === 'migrate') {
                void renderMigrateTab();
            }
        };
        if (event?.detail && typeof event.detail === 'object') {
            apply(event.detail);
        } else {
            void vaultBridge.getStatus().then((res) => {
                if (destroyed) return;
                apply(res.vault);
            });
        }
    }

    // Sources tab state
    let sourceFilter = '';
    let selectedSource = null;
    let sourceMode = 'POPULAR';
    let sourceQuery = '';
    let sourcePage = 1;
    let sourceHasNext = false;
    let sourceItems = [];
    let sourceLoading = false;
    let globalSearchQuery = '';
    let globalResults = [];
    let globalSearching = false;
    let globalOtherDrawerOpen = null;
    // Counts searches, so an answer that arrives late is dropped once a newer search has started.
    let globalSearchSeq = 0;
    // Option A chapter check queue state
    let chapterCheckSeq = 0;
    let chapterChecking = false;
    let chapterCheckDone = 0;
    let chapterCheckTotal = 0;
    let chapterCheckTimer = null;
    let chapterCheckCancelSleep = null;
    const chapterCheckStatusById = new Map();
    const chapterCheckRateLimitedSources = new Set();
    const boundSearchContainers = new WeakSet();

    function getValidGlobalSearchCache(expectedLang) {
        if (!lastGlobalSearchCache) return null;
        if (Date.now() - lastGlobalSearchCache.savedAt > GLOBAL_SEARCH_CACHE_TTL_MS) {
            lastGlobalSearchCache = null;
            return null;
        }
        if (lastGlobalSearchCache.sourceLanguage !== expectedLang) return null;
        if (!Array.isArray(lastGlobalSearchCache.results) || lastGlobalSearchCache.results.length === 0) {
            return null;
        }
        return lastGlobalSearchCache;
    }

    function persistGlobalSearchCache() {
        if (!globalSearchQuery || globalResults.length === 0) return;
        lastGlobalSearchCache = {
            query: globalSearchQuery,
            sourceLanguage,
            results: globalResults.slice(),
            otherDrawerOpen: globalOtherDrawerOpen,
            savedAt: Date.now(),
        };
    }

    function canUseIncrementalDom(box) {
        return Boolean(
            box
            && typeof document !== 'undefined'
            && typeof document.createElement === 'function'
            && typeof box.appendChild === 'function'
            && typeof box.querySelector === 'function',
        );
    }

    function sleepWithAbort(ms, isCancelled) {
        return new Promise((resolve) => {
            if (isCancelled() || ms <= 0) {
                resolve();
                return;
            }
            const finish = () => {
                if (chapterCheckTimer !== null) {
                    clearTimeout(chapterCheckTimer);
                    chapterCheckTimer = null;
                }
                if (chapterCheckCancelSleep === finish) {
                    chapterCheckCancelSleep = null;
                }
                resolve();
            };
            chapterCheckCancelSleep = finish;
            chapterCheckTimer = setTimeout(finish, ms);
        });
    }

    function cancelChapterChecks({ repaint = true } = {}) {
        chapterCheckSeq += 1;
        chapterChecking = false;
        chapterCheckDone = 0;
        chapterCheckTotal = 0;
        if (chapterCheckTimer !== null) {
            clearTimeout(chapterCheckTimer);
            chapterCheckTimer = null;
        }
        if (typeof chapterCheckCancelSleep === 'function') {
            const wake = chapterCheckCancelSleep;
            chapterCheckCancelSleep = null;
            wake();
        }
        for (const [mid, status] of chapterCheckStatusById.entries()) {
            if (status === 'checking') {
                chapterCheckStatusById.delete(mid);
                if (repaint) patchSearchCardChapterUi(mid);
            }
        }
        if (repaint && !destroyed && !selectedSource && activeTab === 'sources') {
            const box = container.querySelector('#global-search-results');
            if (canUseIncrementalDom(box)) paintChapterToolbarOnly();
            else paintGlobalSearch();
        }
    }

    // Extensions tab state
    const initialSettings = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
    let contentFilterMode = ['safe', 'mixed', 'all'].includes(initialSettings?.contentFilterMode)
        ? initialSettings.contentFilterMode
        : 'safe';
    let extFilter = '';
    // The language chosen in Settings. It decides which sources are listed and searched, and presets
    // the Extensions dropdown.
    let sourceLanguage = normalizeLanguageChoice(initialSettings?.preferredLanguage);
    // The Extensions dropdown: 'all' lists every language, otherwise an upper-case code ('ALL' is the
    // multi-language entry).
    let extLang = sourceLanguage === ALL_LANGUAGES ? 'all' : sourceLanguage.toUpperCase();

    /** The sources listed and searched: the chosen language, multi-language ones and the local source. */
    function getListedSources() {
        return filterSourcesByLanguage(sources, sourceLanguage);
    }

    function matchesExtensionLanguage(ext) {
        if (extLang === 'all') return true;
        const code = (ext?.lang || 'other').toUpperCase();
        if (extLang === 'ALL') return code === 'ALL';
        // A multi-language extension carries the chosen language too, so it stays in the list.
        return matchesLanguageChoice(code, extLang);
    }

    function matchesContentFilter(ext) {
        const warning = String(ext?.contentWarning || '').toUpperCase();
        if (contentFilterMode === 'all') return true;
        if (contentFilterMode === 'mixed') return warning !== 'NSFW';
        // 'safe': hide NSFW and MIXED
        return warning !== 'NSFW' && warning !== 'MIXED';
    }

    function onSettingsChanged() {
        if (destroyed) return;
        invalidateDiscover();
        const next = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
        contentFilterMode = ['safe', 'mixed', 'all'].includes(next?.contentFilterMode)
            ? next.contentFilterMode
            : 'safe';
        const nextLanguage = normalizeLanguageChoice(next?.preferredLanguage);
        const languageChanged = nextLanguage !== sourceLanguage;
        if (languageChanged) {
            sourceLanguage = nextLanguage;
            extLang = sourceLanguage === ALL_LANGUAGES ? 'all' : sourceLanguage.toUpperCase();
        }
        if (activeTab === 'extensions') {
            void renderExtensionsTab(false);
        } else if (languageChanged && activeTab === 'sources' && !selectedSource) {
            // Results of a search belong to the sources that were listed when it ran.
            cancelChapterChecks({ repaint: false });
            chapterCheckStatusById.clear();
            chapterCheckRateLimitedSources.clear();
            lastGlobalSearchCache = null;
            globalSearchSeq += 1;
            globalSearching = false;
            globalSearchQuery = '';
            globalResults = [];
            globalOtherDrawerOpen = null;
            void renderSourcesTab();
        }
    }

    // Migrate tab state
    let migrateSourceId = '';
    let migrateManga = null;
    let migrateQuery = '';
    let migrateResults = [];
    let migrateSearching = false;
    let migrateOtherDrawerOpen = null;
    let migrateSearchSeq = 0;

    function openSourceById(id) {
        const found = sources.find((s) => String(s.id) === String(id));
        if (!found) return;
        cancelChapterChecks({ repaint: false });
        selectedSource = found;
        sourceMode = 'POPULAR';
        sourceQuery = '';
        sourcePage = 1;
        sourceItems = [];
        sourceHasNext = false;
        if (activeTab !== 'sources') {
            activeTab = 'sources';
            setActiveTabUI();
        }
        void loadSourcePage(true);
    }

    function bindSearchResultsDelegation(el, { getIsOpen, setOpen, repaint, allowChapterActions = false }) {
        if (!el || boundSearchContainers.has(el)) return;
        boundSearchContainers.add(el);
        el.addEventListener('click', (e) => {
            const target = e.target;
            if (!target || typeof target.closest !== 'function') return;
            if (allowChapterActions) {
                const checkCardBtn = target.closest('[data-check-card-chapters]');
                if (checkCardBtn) {
                    if (typeof e.preventDefault === 'function') e.preventDefault();
                    if (typeof e.stopPropagation === 'function') e.stopPropagation();
                    const id = checkCardBtn.dataset?.checkCardChapters ?? checkCardBtn.getAttribute?.('data-check-card-chapters');
                    const sid = checkCardBtn.dataset?.sourceId ?? checkCardBtn.getAttribute?.('data-source-id') ?? '';
                    if (id !== undefined && id !== null && id !== '') {
                        void checkSingleCardChapters(id, sid);
                    }
                    return;
                }
                const checkAllBtn = target.closest('[data-check-chapters]');
                if (checkAllBtn) {
                    if (typeof e.preventDefault === 'function') e.preventDefault();
                    if (chapterChecking) {
                        cancelChapterChecks();
                    } else {
                        void startTopMatchesChapterCheck();
                    }
                    return;
                }
            }
            const toggleBtn = target.closest('[data-toggle-other-drawer]');
            if (toggleBtn) {
                setOpen(!getIsOpen());
                repaint();
                return;
            }
            const srcBtn = target.closest('[data-open-source]');
            if (srcBtn) {
                const id = srcBtn.dataset?.openSource ?? srcBtn.getAttribute?.('data-open-source');
                if (id !== undefined && id !== null && id !== '') {
                    openSourceById(id);
                }
            }
        });
    }

    function getSubContainer() {
        return container.querySelector('#browse-tab-body');
    }

    function setActiveTabUI() {
        container.querySelectorAll('#browse-main-tabs .pill-tab').forEach((btn) => {
            btn.classList.toggle('active', btn.dataset.tab === activeTab);
        });
    }

    // --- SOURCES TAB ---
    async function renderSourcesTab() {
        const body = getSubContainer();
        if (!body || destroyed) return;

        if (selectedSource) {
            renderSourceBrowser(body);
            return;
        }

        if (sources.length === 0) {
            try {
                const res = await api.getSources();
                if (destroyed || activeTab !== 'sources') return;
                sources = Array.isArray(res) ? res : (res?.nodes || []);
            } catch (err) {
                if (destroyed || activeTab !== 'sources') return;
                body.innerHTML = `<div class="empty-state"><p style="color:var(--ink-muted);">${store.escapeHtml(err?.message || 'Could not load sources.')}</p></div>`;
                return;
            }
        }

        const { shown: listed, hiddenCount } = getListedSources();
        const q = sourceFilter.trim().toLowerCase();
        const filtered = listed.filter((s) => {
            if (!q) return true;
            return `${s.displayName || ''} ${s.name || ''} ${s.lang || ''}`.toLowerCase().includes(q);
        });

        const byLang = new Map();
        for (const s of filtered) {
            const lang = languageLabel(s.lang);
            if (!byLang.has(lang)) byLang.set(lang, { rank: languageGroupRank(s.lang), list: [] });
            byLang.get(lang).list.push(s);
        }
        const everyLanguage = sourceLanguage === ALL_LANGUAGES;
        // With one language chosen it leads, followed by the multi-language and local sources.
        const sortedLangs = Array.from(byLang.entries())
            .sort((a, b) => (everyLanguage ? 0 : a[1].rank - b[1].rank) || a[0].localeCompare(b[0]))
            .map(([lang, group]) => [lang, group.list]);
        // A filter only earns its place once the list is long enough to scan.
        const showSourceFilter = listed.length >= 8 || Boolean(q);
        const languageChoices = sourceLanguageChoices(sources, sourceLanguage);
        // The picker appears once there is something to choose between, or something it is hiding.
        const showLanguagePicker = hiddenCount > 0 || languageChoices.length > 1;
        const chosenLanguageLabel = everyLanguage ? '' : languageLabel(sourceLanguage);
        const chosenBase = sourceLanguage.split('-')[0];
        const languageOptionsHtml = languageChoices
            .map((code) => ({ code, label: languageLabel(code) }))
            .sort((a, b) => a.label.localeCompare(b.label))
            .map(({ code, label }) => {
                const selected = !everyLanguage && code === chosenBase ? ' selected' : '';
                return `<option value="${store.escapeHtml(code)}"${selected}>${store.escapeHtml(label)}</option>`;
            })
            .join('');

        body.innerHTML = `
          <form id="global-search-form" class="browse-search-bar">
            <label class="browse-search">
              <span class="browse-search-icon">${SEARCH_ICON}</span>
              <input id="global-search-input" class="search-input" type="search" placeholder="Search every source below for a manga" aria-label="Search every listed source for a manga" value="${store.escapeHtml(globalSearchQuery)}"/>
            </label>
            <button type="submit" class="btn-primary"${globalSearching ? ' disabled' : ''}>${globalSearching ? 'Searching...' : 'Search All'}</button>
            <button type="button" class="btn-ghost" id="global-search-clear"${globalResults.length > 0 ? '' : ' hidden'}>Clear</button>
          </form>
          <section class="browse-group browse-accounts" aria-labelledby="browse-accounts-heading">
            <h2 id="browse-accounts-heading" class="more-group-label">Connected accounts</h2>
            <div class="settings-group">
              <a class="browse-row" href="#browse/mangadex">
                <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="var(--primary)" stroke-width="2" stroke-linejoin="round" aria-hidden="true">
                  <path d="M12 21 3.6 12.5C-2 6.5 6 0 12 6.5 18 0 26 6.5 20.4 12.5Z"/>
                </svg>
                <span class="browse-row-text"><span class="browse-row-title">Import MangaDex follows</span></span>
                <span class="browse-row-chevron">${CHEVRON_ICON}</span>
              </a>
            </div>
          </section>
          <div id="global-search-results" class="browse-global-results">${renderGlobalResultsHtml()}</div>

          ${showSourceFilter || showLanguagePicker ? `
            <div class="browse-filter-row">
              ${showSourceFilter ? `<input id="source-filter-input" class="search-input" type="search" placeholder="Filter sources" aria-label="Filter sources" value="${store.escapeHtml(sourceFilter)}"/>` : ''}
              ${showLanguagePicker ? `
                <select id="source-language-select" class="settings-select" aria-label="Source language">
                  ${languageOptionsHtml}
                  <option value="${ALL_LANGUAGES}"${everyLanguage ? ' selected' : ''}>All languages</option>
                </select>` : ''}
            </div>` : ''}

          ${filtered.length === 0
              ? (sources.length === 0
                  ? `<div class="empty-state">
                      <h3 style="margin:0 0 6px;font-size:17px;font-weight:600;">No sources installed</h3>
                      <p style="margin:0 0 14px;color:var(--ink-muted);font-size:14px;">Sources come from extensions.</p>
                      <button type="button" class="btn-primary" id="goto-extensions-btn">Open Extensions</button>
                    </div>`
                  : listed.length === 0
                      ? `<div class="empty-state">
                          <h3 style="margin:0 0 6px;font-size:17px;font-weight:600;">No ${store.escapeHtml(chosenLanguageLabel)} sources installed</h3>
                          <p class="tnum" style="margin:0 0 14px;color:var(--ink-muted);font-size:14px;">${hiddenCount} source${hiddenCount === 1 ? '' : 's'} in other languages ${hiddenCount === 1 ? 'is' : 'are'} hidden. Pick another language above, or install an extension.</p>
                          <button type="button" class="btn-primary" id="goto-extensions-btn">Open Extensions</button>
                        </div>`
                      : `<div class="empty-state"><p style="margin:0;color:var(--ink-muted);font-size:14px;">No sources match.</p></div>`)
              : `<div class="browse-groups">${sortedLangs.map(([lang, list]) => `
                  <section class="browse-group">
                    <h2 class="more-group-label">${store.escapeHtml(lang)}</h2>
                    <div class="settings-group">
                      ${list.map((s) => `
                        <button type="button" class="browse-row" data-open-source="${store.escapeHtml(String(s.id))}">
                          ${renderRowIcon(s.iconUrl)}
                          <span class="browse-row-text">
                            <span class="browse-row-title">${store.escapeHtml(s.name || s.displayName || 'Source')}</span>
                          </span>
                          <span class="browse-row-chevron">${CHEVRON_ICON}</span>
                        </button>`).join('')}
                    </div>
                  </section>`).join('')}
                  ${hiddenCount > 0 ? `<p class="browse-note tnum">${hiddenCount} source${hiddenCount === 1 ? '' : 's'} in other languages ${hiddenCount === 1 ? 'is' : 'are'} hidden. Change the language above to see ${hiddenCount === 1 ? 'it' : 'them'}.</p>` : ''}
                </div>`}
        `;

        body.querySelector('#goto-extensions-btn')?.addEventListener('click', () => {
            activeTab = 'extensions';
            setActiveTabUI();
            renderExtensionsTab();
        });

        body.querySelector('#source-filter-input')?.addEventListener('input', (e) => {
            sourceFilter = e.target.value || '';
            renderSourcesTab();
            const inp = body.querySelector('#source-filter-input');
            if (inp) {
                inp.focus();
                inp.setSelectionRange(inp.value.length, inp.value.length);
            }
        });

        body.querySelector('#source-language-select')?.addEventListener('change', (e) => {
            const picked = normalizeLanguageChoice(e.target.value);
            if (picked === sourceLanguage) return;
            // Saved as a deliberate choice, so "All languages" stays chosen.
            store.setAppSettings({ preferredLanguage: picked, sourceLanguageChosen: true });
            // The settings event redraws the list; this covers a window that cannot deliver it.
            onSettingsChanged();
        });

        body.querySelector('#global-search-clear')?.addEventListener('click', () => {
            cancelChapterChecks({ repaint: false });
            chapterCheckStatusById.clear();
            chapterCheckRateLimitedSources.clear();
            lastGlobalSearchCache = null;
            globalSearchSeq += 1;
            globalSearching = false;
            globalSearchQuery = '';
            globalResults = [];
            globalOtherDrawerOpen = null;
            renderSourcesTab();
        });

        body.querySelector('#global-search-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            void runGlobalSearch(body.querySelector('#global-search-input')?.value || '');
        });

        bindSearchResultsDelegation(body.querySelector('#global-search-results'), {
            getIsOpen: () => {
                const part = partitionSearchResults(globalResults, filterVisibleSourceMangas);
                return resolveOtherDrawerOpen(globalOtherDrawerOpen, {
                    isSearching: globalSearching,
                    matchedCount: part.matched.length,
                    otherCount: part.errors.length + part.empty.length,
                });
            },
            setOpen: (next) => {
                globalOtherDrawerOpen = Boolean(next);
                persistGlobalSearchCache();
            },
            repaint: paintGlobalSearch,
            allowChapterActions: true,
        });

        body.querySelectorAll('[data-open-source]').forEach((row) => {
            row.addEventListener('click', () => {
                openSourceById(row.dataset.openSource);
            });
        });
    }

    function findGlobalMangaById(mangaId, sourceId = '') {
        const targetId = String(mangaId ?? '');
        const targetSourceId = String(sourceId ?? '');
        for (const entry of globalResults) {
            if (!entry || !Array.isArray(entry.mangas)) continue;
            const entrySourceId = String(entry.source?.id ?? '');
            if (targetSourceId && entrySourceId && entrySourceId !== targetSourceId) continue;
            const hit = entry.mangas.find((m) => m && String(m.id) === targetId);
            if (hit) {
                return {
                    manga: hit,
                    sourceId: entrySourceId || String(hit.sourceId ?? ''),
                    sourceName: String(entry.source?.name || entry.source?.displayName || 'Source'),
                };
            }
        }
        return null;
    }

    function renderChapterToolbarHtml(matchedEntries) {
        if (!Array.isArray(matchedEntries) || matchedEntries.length === 0) return '';
        const nameMap = buildDisambiguatedSourceNames(globalResults, { preferDisplayName: false });
        const namedMatched = matchedEntries.map((entry) => {
            const sid = String(entry.source?.id ?? '');
            return {
                ...entry,
                displayName: nameMap.get(sid) || entry.source?.name || entry.source?.displayName || 'Source',
            };
        });
        const topTargets = selectTopMatchPerSource(namedMatched, globalSearchQuery);
        let uncheckedCount = 0;
        let cooldownSkippedCount = 0;
        for (const target of topTargets) {
            if (getEffectiveChapterSummary(target.manga, target.sourceId)) continue;
            if (isSourceInCooldown(target.sourceId)) {
                cooldownSkippedCount += 1;
                continue;
            }
            uncheckedCount += 1;
        }

        const btnLabel = chapterChecking
            ? `Cancel check (${chapterCheckDone}/${chapterCheckTotal})`
            : uncheckedCount === 0 && topTargets.length > 0 && cooldownSkippedCount === 0
                ? 'All top matches checked'
                : 'Check latest chapters';
        const btnDisabled = !chapterChecking && uncheckedCount === 0 && cooldownSkippedCount === 0;

        let noteText = chapterChecking
            ? `Checking top match per source (${chapterCheckDone}/${chapterCheckTotal}) with a 1.8s gap to avoid bot detection.`
            : 'Checks the top match per source with a 1.8s gap to avoid bot detection.';
        const warned = Array.from(chapterCheckRateLimitedSources);
        if (warned.length > 0) {
            noteText += ` Skipped rate-limited: ${warned.join(', ')}.`;
        } else if (cooldownSkippedCount > 0) {
            noteText += ` ${cooldownSkippedCount} ${cooldownSkippedCount === 1 ? 'source is' : 'sources are'} cooling down after rate limiting.`;
        }
        const isWarning = warned.length > 0 || cooldownSkippedCount > 0;

        return `
          <div class="browse-chapter-toolbar">
            <button type="button" class="btn-secondary" data-check-chapters${btnDisabled ? ' disabled' : ''}>${store.escapeHtml(btnLabel)}</button>
            <span class="browse-chapter-toolbar-note${isWarning ? ' is-warning' : ''}">${store.escapeHtml(noteText)}</span>
          </div>`;
    }

    function renderGlobalProgressInnerHtml(loadingCount, totalCount) {
        if (loadingCount <= 0) return '';
        const done = totalCount - loadingCount;
        const pct = totalCount > 0 ? Math.round((done / totalCount) * 100) : 0;
        const barPct = totalCount > 0 ? Math.max(4, pct) : 0;
        return `
          <div class="browse-search-progress" role="status" aria-live="polite">
            <div class="browse-search-progress-line">
              <span>Searching ${done} of ${totalCount} ${totalCount === 1 ? 'source' : 'sources'}…</span>
            </div>
            <div class="progress-bar" role="progressbar" aria-valuemin="0" aria-valuemax="100" aria-valuenow="${pct}">
              <div class="progress-bar-fill" style="width:${barPct}%;"></div>
            </div>
          </div>`;
    }

    function renderGlobalOtherDrawerInnerHtml({ errors, empty, matchedCount, nameMap }) {
        const otherCount = errors.length + empty.length;
        if (otherCount <= 0) return '';
        const isOpen = resolveOtherDrawerOpen(globalOtherDrawerOpen, {
            isSearching: globalSearching,
            matchedCount,
            otherCount,
        });
        const summaryText = formatOtherSourcesSummary(errors.length, empty.length);
        const renderDrawerRow = (entry, isError) => {
            const sid = String(entry.source?.id ?? '');
            const fallbackName = entry.source?.name || entry.source?.displayName || 'Source';
            const label = store.escapeHtml(nameMap.get(sid) || fallbackName);
            const detail = isError
                ? `<span class="browse-other-source-detail">${store.escapeHtml(entry.error || 'Failed to load from source.')}</span>`
                : '';
            return `
              <button type="button" class="browse-other-source-row${isError ? ' is-error' : ''}" data-open-source="${store.escapeHtml(sid)}">
                <span class="browse-other-source-name">${label}</span>
                ${detail}
                <span class="browse-row-chevron">${CHEVRON_ICON}</span>
              </button>`;
        };
        const errorRows = errors.map((entry) => renderDrawerRow(entry, true)).join('');
        const emptyRows = empty.map((entry) => renderDrawerRow(entry, false)).join('');
        return `
          <div class="browse-other-sources-drawer${isOpen ? ' is-open' : ''}">
            <button type="button" class="browse-other-sources-toggle" data-toggle-other-drawer aria-expanded="${isOpen ? 'true' : 'false'}">
              <span class="browse-other-sources-summary tnum">${store.escapeHtml(summaryText)}</span>
              <span class="browse-other-sources-chevron">${CHEVRON_ICON}</span>
            </button>
            <div class="browse-other-sources-panel"${isOpen ? '' : ' hidden'}>
              ${errors.length > 0 ? `
                <div class="browse-other-sources-group">
                  <div class="browse-other-sources-group-label is-error">Errors</div>
                  ${errorRows}
                </div>` : ''}
              ${empty.length > 0 ? `
                <div class="browse-other-sources-group">
                  <div class="browse-other-sources-group-label">No matches</div>
                  ${emptyRows}
                </div>` : ''}
            </div>
          </div>`;
    }

    function renderGlobalMatchBlockInnerHtml(entry, displayName) {
        const sid = String(entry.source?.id ?? '');
        const cardsHtml = entry.visibleMangas.map((m) => {
            const summary = getEffectiveChapterSummary(m, sid);
            const badge = formatSearchChapterBadge(summary);
            const status = chapterCheckStatusById.get(String(m.id)) || '';
            return renderSourceMangaCard(m, {
                showChapterUi: true,
                sourceId: sid,
                chapterBadge: badge,
                chapterStatus: status,
            });
        }).join('');
        return `
          <div class="browse-result-title">${store.escapeHtml(displayName)} <span class="tnum">${entry.visibleMangas.length}</span></div>
          <div class="manga-grid">${cardsHtml}</div>`;
    }

    function paintChapterToolbarOnly() {
        if (destroyed || selectedSource || activeTab !== 'sources') return;
        const box = container.querySelector('#global-search-results');
        if (!canUseIncrementalDom(box)) {
            paintGlobalSearch();
            return;
        }
        const toolbarSlot = box.querySelector('.browse-chapter-toolbar-slot');
        if (!toolbarSlot) return;
        const { matched } = partitionSearchResults(globalResults, filterVisibleSourceMangas);
        toolbarSlot.innerHTML = renderChapterToolbarHtml(matched);
    }

    function patchSearchCardChapterUi(mangaId) {
        if (destroyed || selectedSource || activeTab !== 'sources') return false;
        const box = container.querySelector('#global-search-results');
        if (!canUseIncrementalDom(box)) return false;
        const targetId = String(mangaId ?? '');
        const cards = typeof box.querySelectorAll === 'function' ? box.querySelectorAll('.manga-card') : [];
        let card = null;
        for (const el of cards) {
            const elId = String(el?.dataset?.mangaId ?? el?.getAttribute?.('data-manga-id') ?? '');
            if (elId === targetId) {
                card = el;
                break;
            }
        }
        if (!card) {
            card = box.querySelector(`.manga-card[data-manga-id="${targetId}"]`);
        }
        if (!card) return false;

        const found = findGlobalMangaById(targetId);
        if (!found) return false;
        const summary = getEffectiveChapterSummary(found.manga, found.sourceId);
        const badge = formatSearchChapterBadge(summary);
        const status = chapterCheckStatusById.get(targetId) || '';

        const wrap = card.querySelector?.('.manga-cover-wrap');
        if (wrap && typeof wrap.appendChild === 'function') {
            let badgeEl = wrap.querySelector?.('.badge-search-chapter');
            if (badge?.pillText) {
                if (!badgeEl) {
                    badgeEl = document.createElement('span');
                    badgeEl.className = 'badge-search-chapter';
                    wrap.appendChild(badgeEl);
                }
                badgeEl.textContent = badge.pillText;
                if (typeof badgeEl.setAttribute === 'function') {
                    badgeEl.setAttribute('aria-label', badge.ariaLabel);
                    badgeEl.setAttribute('title', badge.ariaLabel);
                }
            } else if (badgeEl) {
                if (typeof badgeEl.remove === 'function') badgeEl.remove();
                else if (typeof wrap.removeChild === 'function') wrap.removeChild(badgeEl);
            }
        }

        const footer = card.querySelector?.('.manga-search-ch-slot');
        if (footer) {
            footer.innerHTML = renderSearchCardChapterFooterHtml(found.manga, found.sourceId, { badge, status });
        }
        return true;
    }

    function paintGlobalSearch() {
        if (destroyed || selectedSource || activeTab !== 'sources') return;
        const box = container.querySelector('#global-search-results');
        if (box) {
            if (!canUseIncrementalDom(box)) {
                box.innerHTML = renderGlobalResultsHtml();
            } else if (!Array.isArray(globalResults) || globalResults.length === 0) {
                box.innerHTML = '';
            } else {
                const { matched, loading, errors, empty } = partitionSearchResults(
                    globalResults,
                    filterVisibleSourceMangas,
                );
                const nameMap = buildDisambiguatedSourceNames(globalResults, { preferDisplayName: false });

                let toolbarSlot = box.querySelector('.browse-chapter-toolbar-slot');
                let progressSlot = box.querySelector('.browse-search-progress-slot');
                let otherSlot = box.querySelector('.browse-other-sources-slot');
                if (!toolbarSlot || !progressSlot || !otherSlot) {
                    box.innerHTML = '';
                    toolbarSlot = document.createElement('div');
                    toolbarSlot.className = 'browse-chapter-toolbar-slot';
                    progressSlot = document.createElement('div');
                    progressSlot.className = 'browse-search-progress-slot';
                    otherSlot = document.createElement('div');
                    otherSlot.className = 'browse-other-sources-slot';
                    box.appendChild(toolbarSlot);
                    box.appendChild(progressSlot);
                    box.appendChild(otherSlot);
                }

                toolbarSlot.innerHTML = renderChapterToolbarHtml(matched);

                const existingBlocks = new Map();
                if (typeof box.querySelectorAll === 'function') {
                    for (const el of box.querySelectorAll('.browse-result-block')) {
                        const key = String(el?.dataset?.sourceId ?? el?.getAttribute?.('data-source-id') ?? '');
                        if (key) existingBlocks.set(key, el);
                    }
                }
                const matchedIds = new Set();
                for (const entry of matched) {
                    const sid = String(entry.source?.id ?? '');
                    matchedIds.add(sid);
                    const fallbackName = entry.source?.name || entry.source?.displayName || 'Source';
                    const displayName = nameMap.get(sid) || fallbackName;
                    const existing = existingBlocks.get(sid);
                    if (existing) {
                        const titleEl = existing.querySelector?.('.browse-result-title');
                        if (titleEl) {
                            const nextTitleHtml = `${store.escapeHtml(displayName)} <span class="tnum">${entry.visibleMangas.length}</span>`;
                            if (titleEl.innerHTML !== nextTitleHtml) {
                                titleEl.innerHTML = nextTitleHtml;
                            }
                        }
                        continue;
                    }
                    const block = document.createElement('div');
                    block.className = 'browse-result-block';
                    if (block.dataset) block.dataset.sourceId = sid;
                    if (typeof block.setAttribute === 'function') {
                        block.setAttribute('data-source-id', sid);
                    }
                    block.innerHTML = renderGlobalMatchBlockInnerHtml(entry, displayName);
                    if (typeof box.insertBefore === 'function') {
                        box.insertBefore(block, progressSlot);
                    } else {
                        box.appendChild(block);
                    }
                }
                for (const [sid, el] of existingBlocks.entries()) {
                    if (!matchedIds.has(sid)) {
                        if (typeof el.remove === 'function') el.remove();
                        else if (typeof box.removeChild === 'function') box.removeChild(el);
                    }
                }

                progressSlot.innerHTML = renderGlobalProgressInnerHtml(loading.length, globalResults.length);
                otherSlot.innerHTML = renderGlobalOtherDrawerInnerHtml({
                    errors,
                    empty,
                    matchedCount: matched.length,
                    nameMap,
                });
            }
        }
        const submitBtn = container.querySelector('#global-search-form button[type="submit"]');
        if (submitBtn) {
            submitBtn.disabled = globalSearching;
            submitBtn.textContent = globalSearching ? 'Searching...' : 'Search All';
        }
        const clearBtn = container.querySelector('#global-search-clear');
        if (clearBtn) clearBtn.hidden = globalResults.length === 0;
    }

    async function runChapterCheckQueue(items) {
        if (!Array.isArray(items) || items.length === 0) return;
        const parsedDelay = Number(params?.chapterCheckDelayMs);
        const delayMs = params?.chapterCheckDelayMs !== undefined
            && params?.chapterCheckDelayMs !== null
            && Number.isFinite(parsedDelay)
            && parsedDelay >= 0
            ? parsedDelay
            : CHAPTER_CHECK_DEFAULT_DELAY_MS;
        const seq = ++chapterCheckSeq;
        chapterChecking = true;
        chapterCheckDone = 0;
        chapterCheckTotal = items.length;
        let madeNetworkRequest = false;

        const box = container.querySelector('#global-search-results');
        if (canUseIncrementalDom(box)) paintChapterToolbarOnly();
        else paintGlobalSearch();

        for (const item of items) {
            if (destroyed || seq !== chapterCheckSeq) return;
            const mid = String(item.manga?.id ?? '');
            if (!mid) {
                chapterCheckDone += 1;
                continue;
            }
            if (getEffectiveChapterSummary(item.manga, item.sourceId)) {
                chapterCheckDone += 1;
                continue;
            }
            if (isSourceInCooldown(item.sourceId)) {
                chapterCheckStatusById.set(mid, 'ratelimited');
                chapterCheckRateLimitedSources.add(item.sourceName || item.sourceId);
                chapterCheckDone += 1;
                if (!patchSearchCardChapterUi(mid)) paintGlobalSearch();
                else paintChapterToolbarOnly();
                continue;
            }

            if (madeNetworkRequest && delayMs > 0) {
                await sleepWithAbort(delayMs, () => destroyed || seq !== chapterCheckSeq);
                if (destroyed || seq !== chapterCheckSeq) return;
            }

            chapterCheckStatusById.set(mid, 'checking');
            if (!patchSearchCardChapterUi(mid)) paintGlobalSearch();
            else paintChapterToolbarOnly();

            madeNetworkRequest = true;
            try {
                const summary = await api.fetchMangaChaptersSummary(item.manga.id);
                if (destroyed || seq !== chapterCheckSeq) return;
                setCachedChapterSummary(item.manga, item.sourceId, summary);
                chapterCheckStatusById.delete(mid);
            } catch (err) {
                if (destroyed || seq !== chapterCheckSeq) return;
                if (isBotOrRateLimitError(err)) {
                    markSourceCooldown(item.sourceId);
                    chapterCheckStatusById.set(mid, 'ratelimited');
                    chapterCheckRateLimitedSources.add(item.sourceName || item.sourceId);
                } else {
                    chapterCheckStatusById.set(mid, 'error');
                }
            }
            chapterCheckDone += 1;
            persistGlobalSearchCache();
            if (!patchSearchCardChapterUi(mid)) paintGlobalSearch();
            else paintChapterToolbarOnly();
        }

        if (seq === chapterCheckSeq) {
            chapterChecking = false;
            if (!destroyed && !selectedSource && activeTab === 'sources') {
                const curBox = container.querySelector('#global-search-results');
                if (canUseIncrementalDom(curBox)) paintChapterToolbarOnly();
                else paintGlobalSearch();
            }
        }
    }

    async function startTopMatchesChapterCheck() {
        if (chapterChecking || globalResults.length === 0) return;
        const { matched } = partitionSearchResults(globalResults, filterVisibleSourceMangas);
        const nameMap = buildDisambiguatedSourceNames(globalResults, { preferDisplayName: false });
        const namedMatched = matched.map((entry) => {
            const sid = String(entry.source?.id ?? '');
            return {
                ...entry,
                displayName: nameMap.get(sid) || entry.source?.name || entry.source?.displayName || 'Source',
            };
        });
        const topTargets = selectTopMatchPerSource(namedMatched, globalSearchQuery);
        const queue = [];
        for (const target of topTargets) {
            if (getEffectiveChapterSummary(target.manga, target.sourceId)) continue;
            if (isSourceInCooldown(target.sourceId)) {
                const mid = String(target.manga?.id ?? '');
                if (mid) {
                    chapterCheckStatusById.set(mid, 'ratelimited');
                    chapterCheckRateLimitedSources.add(target.sourceName || target.sourceId);
                    patchSearchCardChapterUi(mid);
                }
                continue;
            }
            queue.push(target);
        }
        if (queue.length === 0) {
            const box = container.querySelector('#global-search-results');
            if (canUseIncrementalDom(box)) paintChapterToolbarOnly();
            else paintGlobalSearch();
            return;
        }
        await runChapterCheckQueue(queue);
    }

    async function checkSingleCardChapters(mangaId, sourceId = '') {
        if (chapterChecking) {
            store.showToast('Wait for the current chapter check to finish, or cancel it first.', 'info');
            return;
        }
        const found = findGlobalMangaById(mangaId, sourceId);
        if (!found) return;
        const mid = String(found.manga.id);
        if (getEffectiveChapterSummary(found.manga, found.sourceId)) {
            if (!patchSearchCardChapterUi(mid)) paintGlobalSearch();
            return;
        }
        if (isSourceInCooldown(found.sourceId)) {
            chapterCheckStatusById.set(mid, 'ratelimited');
            chapterCheckRateLimitedSources.add(found.sourceName || found.sourceId);
            if (!patchSearchCardChapterUi(mid)) paintGlobalSearch();
            else paintChapterToolbarOnly();
            return;
        }
        await runChapterCheckQueue([found]);
    }

    /** Searches every listed source for a title. Home sends its search box here too. */
    async function runGlobalSearch(rawQuery) {
        const qVal = String(rawQuery || '').trim();
        const targets = getListedSources().shown;
        if (!qVal || targets.length === 0) return;
        cancelChapterChecks({ repaint: false });
        chapterCheckStatusById.clear();
        chapterCheckRateLimitedSources.clear();
        const seq = ++globalSearchSeq;
        globalSearchQuery = qVal;
        globalSearching = true;
        globalOtherDrawerOpen = null;
        globalResults = targets.map((s) => ({ source: s, status: 'loading', mangas: [], error: null }));
        paintGlobalSearch();

        let nextIndex = 0;
        const workerCount = Math.min(GLOBAL_SEARCH_CONCURRENCY, targets.length);
        const workers = Array.from({ length: workerCount }, async () => {
            while (nextIndex < targets.length) {
                if (destroyed || seq !== globalSearchSeq) return;
                const i = nextIndex++;
                const s = targets[i];
                let entry;
                try {
                    const data = await api.fetchSourceManga(String(s.id), 'SEARCH', 1, qVal);
                    entry = { source: s, status: 'done', mangas: (data?.mangas || []).slice(0, 8), error: null };
                } catch (err) {
                    entry = { source: s, status: 'error', mangas: [], error: formatSourceError(err) };
                }
                // A newer search, or a cleared one, owns the results now.
                if (destroyed || seq !== globalSearchSeq) return;
                globalResults[i] = entry;
                persistGlobalSearchCache();
                paintGlobalSearch();
            }
        });
        await Promise.allSettled(workers);
        if (destroyed || seq !== globalSearchSeq) return;
        globalSearching = false;
        persistGlobalSearchCache();
        paintGlobalSearch();
    }

    function renderGlobalResultsHtml() {
        if (!Array.isArray(globalResults) || globalResults.length === 0) return '';
        const { matched, loading, errors, empty } = partitionSearchResults(globalResults, filterVisibleSourceMangas);
        const nameMap = buildDisambiguatedSourceNames(globalResults, { preferDisplayName: false });
        const toolbarHtml = renderChapterToolbarHtml(matched);
        const blocksHtml = matched.map((entry) => {
            const sid = String(entry.source?.id ?? '');
            const fallbackName = entry.source?.name || entry.source?.displayName || 'Source';
            const displayName = nameMap.get(sid) || fallbackName;
            return `<div class="browse-result-block" data-source-id="${store.escapeHtml(sid)}">${renderGlobalMatchBlockInnerHtml(entry, displayName)}</div>`;
        }).join('');
        const progressHtml = renderGlobalProgressInnerHtml(loading.length, globalResults.length);
        const otherHtml = renderGlobalOtherDrawerInnerHtml({
            errors,
            empty,
            matchedCount: matched.length,
            nameMap,
        });
        return `<div class="browse-chapter-toolbar-slot">${toolbarHtml}</div>${blocksHtml}<div class="browse-search-progress-slot">${progressHtml}</div><div class="browse-other-sources-slot">${otherHtml}</div>`;
    }

    async function loadSourcePage(reset) {
        if (!selectedSource || sourceLoading) return;
        sourceLoading = true;
        if (reset) {
            sourcePage = 1;
            sourceItems = [];
        }
        const body = getSubContainer();
        if (body && activeTab === 'sources') renderSourceBrowser(body);

        try {
            const res = await api.fetchSourceManga(
                String(selectedSource.id),
                sourceMode,
                sourcePage,
                sourceMode === 'SEARCH' ? sourceQuery : undefined,
            );
            if (destroyed) return;
            const list = res?.mangas || [];
            sourceItems = reset ? list : [...sourceItems, ...list];
            sourceHasNext = Boolean(res?.hasNextPage);
        } catch (err) {
            if (destroyed) return;
            store.showToast(formatSourceError(err), 'error');
        } finally {
            sourceLoading = false;
            const b = getSubContainer();
            if (b && activeTab === 'sources' && selectedSource) renderSourceBrowser(b);
        }
    }

    function renderSourceBrowser(body) {
        const src = selectedSource;
        const srcName = store.escapeHtml(src.name || src.displayName || 'Source');
        const visibleSourceItems = filterVisibleSourceMangas(sourceItems);
        body.innerHTML = `
          <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;margin-bottom:14px;">
            <div style="display:flex;align-items:center;gap:10px;min-width:0;">
              <button type="button" class="btn-secondary" id="source-back-btn" style="display:inline-flex;align-items:center;gap:4px;padding:7px 12px;">
                ${BACK_ICON}<span>Sources</span>
              </button>
              <h2 style="margin:0;font-size:18px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${srcName}</h2>
            </div>
            ${src.extension?.pkgName === MANGADEX_PACKAGE
                ? `<a class="btn-secondary browse-import" href="#browse/mangadex/${encodeURIComponent(src.id)}">Import follows</a>`
                : ''}
            <div class="pill-tabs" role="tablist">
              <button type="button" class="pill-tab${sourceMode === 'POPULAR' ? ' active' : ''}" data-smode="POPULAR">Popular</button>
              ${src.supportsLatest ? `<button type="button" class="pill-tab${sourceMode === 'LATEST' ? ' active' : ''}" data-smode="LATEST">Latest</button>` : ''}
              <button type="button" class="pill-tab${sourceMode === 'SEARCH' ? ' active' : ''}" data-smode="SEARCH">Search</button>
            </div>
          </div>

          <form id="source-search-form" style="display:flex;gap:8px;margin-bottom:16px;flex-wrap:wrap;">
            <input id="source-search-input" class="search-input" type="search" placeholder="Search ${srcName}" value="${store.escapeHtml(sourceQuery)}" style="flex:1;min-width:220px;"/>
            <button type="submit" class="btn-primary">Search</button>
          </form>

          ${visibleSourceItems.length === 0 && !sourceLoading
              ? `<div class="empty-state"><p style="color:var(--ink-muted);">No entries found.</p></div>`
              : `<div class="manga-grid">${visibleSourceItems.map(renderSourceMangaCard).join('')}</div>`}

          <div style="display:flex;justify-content:center;padding:22px 0;">
            ${sourceLoading
                ? `<span style="font-size:13px;color:var(--ink-muted);">Loading...</span>`
                : sourceHasNext
                    ? `<button type="button" class="btn-secondary" id="source-load-more">Load More</button>`
                    : ''}
          </div>
        `;

        body.querySelector('#source-back-btn')?.addEventListener('click', () => {
            selectedSource = null;
            renderSourcesTab();
        });

        body.querySelectorAll('[data-smode]').forEach((btn) => {
            btn.addEventListener('click', () => {
                sourceMode = btn.dataset.smode;
                if (sourceMode === 'SEARCH' && !sourceQuery.trim()) {
                    renderSourceBrowser(body);
                    body.querySelector('#source-search-input')?.focus();
                    return;
                }
                loadSourcePage(true);
            });
        });

        body.querySelector('#source-search-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            sourceQuery = body.querySelector('#source-search-input')?.value.trim() || '';
            sourceMode = 'SEARCH';
            loadSourcePage(true);
        });

        body.querySelector('#source-load-more')?.addEventListener('click', () => {
            sourcePage += 1;
            loadSourcePage(false);
        });
    }

    // --- EXTENSIONS TAB ---
    async function loadExtensionsData(refresh = false) {
        const [extRes, storeRes] = await Promise.all([
            refresh ? api.refreshExtensions() : api.getExtensions(),
            api.getExtensionStores(),
        ]);
        extensions = Array.isArray(extRes) ? extRes : (extRes?.nodes || extRes?.extensions || []);
        stores = Array.isArray(storeRes) ? storeRes : (storeRes?.nodes || []);
    }

    function renderExtRow(ext) {
        const pkg = store.escapeHtml(ext.pkgName || '');
        const name = store.escapeHtml(ext.name || ext.pkgName || 'Extension');
        const ver = String(ext.versionName || '').trim();
        const meta = [languageLabel(ext.lang), ver].filter(Boolean).join(' · ');
        const isInstalled = Boolean(ext.isInstalled);
        const hasUpdate = Boolean(ext.hasUpdate);
        const isObsolete = Boolean(ext.isObsolete);

        return `
          <div class="browse-row">
            ${renderRowIcon(ext.iconUrl)}
            <div class="browse-row-text">
              <div class="browse-row-title-line">
                <span class="browse-row-title">${name}</span>
                ${isObsolete ? `<span class="browse-row-flag is-error">Obsolete</span>` : ''}
                ${ext.contentWarning === 'NSFW' ? `<span class="browse-row-flag">18+</span>` : ''}
              </div>
              <div class="browse-row-meta">${store.escapeHtml(meta)}</div>
            </div>
            <div class="browse-row-actions">
              ${hasUpdate ? `<button type="button" class="btn-primary" data-ext-action="update" data-pkg="${pkg}">Update</button>` : ''}
              ${isInstalled
                  ? `<button type="button" class="btn-ghost" data-ext-action="uninstall" data-pkg="${pkg}">Uninstall</button>`
                  : `<button type="button" class="btn-secondary" data-ext-action="install" data-pkg="${pkg}">Install</button>`}
            </div>
          </div>`;
    }

    function renderExtGroup(label, list, emptyText = '', total = list.length) {
        if (list.length === 0 && !emptyText) return '';
        return `
          <section class="browse-group">
            <h2 class="more-group-label">${store.escapeHtml(label)} <span class="tnum browse-count">${total}</span></h2>
            <div class="settings-group">
              ${list.length === 0
                  ? `<div class="browse-row browse-row-empty">${store.escapeHtml(emptyText)}</div>`
                  : list.map((e) => renderExtRow(e)).join('')}
            </div>
          </section>`;
    }

    async function renderExtensionsTab(forceReload = false) {
        const body = getSubContainer();
        if (!body || destroyed || activeTab !== 'extensions') return;

        if (forceReload || (extensions.length === 0 && stores.length === 0)) {
            body.innerHTML = `<div class="browse-loading">Loading extensions...</div>`;
            try {
                await loadExtensionsData(false);
                if (destroyed || activeTab !== 'extensions') return;
            } catch (err) {
                if (destroyed || activeTab !== 'extensions') return;
                body.innerHTML = `<div class="empty-state"><p style="color:var(--ink-muted);">${store.escapeHtml(err?.message || 'Could not load extensions.')}</p></div>`;
                return;
            }
        }

        const hasKeiyoushi = stores.some((s) => (s.indexUrl || '').includes('keiyoushi/extensions'));
        const langs = Array.from(new Set(extensions.map((e) => (e.lang || 'other').toUpperCase())))
            .map((code) => ({ code, label: languageLabel(code) }))
            .sort((a, b) => a.label.localeCompare(b.label));
        const q = extFilter.trim().toLowerCase();

        const filtered = extensions.filter((e) => {
            if (!matchesContentFilter(e)) return false;
            if (q && !`${e.name || ''} ${e.pkgName || ''} ${e.lang || ''}`.toLowerCase().includes(q)) return false;
            return true;
        });
        const hiddenByContentCount = extensions.filter((e) => !matchesContentFilter(e)).length;

        // What is installed is always listed, so it can be updated or removed whatever its language.
        // The language only narrows what is offered for install.
        const updatesList = filtered.filter((e) => e.isInstalled && e.hasUpdate);
        const installedList = filtered.filter((e) => e.isInstalled && !e.hasUpdate);
        const availableList = filtered.filter((e) => !e.isInstalled && matchesExtensionLanguage(e));

        body.innerHTML = `
          <div class="browse-groups">
            <section class="browse-group">
              <div class="browse-group-head">
                <h2 class="more-group-label">Extension stores</h2>
                <button type="button" class="btn-ghost browse-head-action" id="refresh-extensions-btn">${REFRESH_ICON}<span>Refresh</span></button>
              </div>
              <div class="settings-group">
                ${stores.map((st) => `
                  <div class="browse-row">
                    <div class="browse-row-text">
                      <div class="browse-row-title">${store.escapeHtml(st.name || st.badgeLabel || 'Extension store')}</div>
                      <div class="browse-row-meta">${store.escapeHtml(st.indexUrl || '')}</div>
                    </div>
                    <div class="browse-row-actions">
                      <button type="button" class="btn-ghost" data-remove-store="${store.escapeHtml(st.indexUrl || '')}">Remove</button>
                    </div>
                  </div>`).join('')}
                <form id="add-store-form" class="browse-row browse-add-store">
                  <input id="custom-store-url" class="search-input" type="url" placeholder="https://example.com/repo/index.pb" aria-label="Store address" required/>
                  <button type="submit" class="btn-secondary">Add Store</button>
                  ${!hasKeiyoushi ? `<button type="button" class="btn-primary" id="add-keiyoushi-btn">Add Keiyoushi</button>` : ''}
                </form>
              </div>
            </section>

            <div class="browse-filter-row">
              <input id="ext-filter-input" class="search-input" type="search" placeholder="Search extensions" aria-label="Search extensions" value="${store.escapeHtml(extFilter)}"/>
              <select id="ext-lang-select" class="settings-select" aria-label="Filter by language">
                <option value="all"${extLang === 'all' ? ' selected' : ''}>All languages</option>
                ${langs.map((l) => `<option value="${store.escapeHtml(l.code)}"${extLang === l.code ? ' selected' : ''}>${store.escapeHtml(l.label)}</option>`).join('')}
              </select>
            </div>
            ${hiddenByContentCount > 0 ? `<p class="browse-note tnum">${hiddenByContentCount} hidden by the content filter. <a href="#more/settings">Change in Settings</a></p>` : ''}

            ${renderExtGroup('Updates', updatesList)}
            ${renderExtGroup('Installed', installedList)}
            ${renderExtGroup('Available', availableList.slice(0, 120), stores.length === 0 ? 'Add a store to see extensions.' : 'No extensions match.', availableList.length)}
            ${availableList.length > 120 ? `<p class="browse-note tnum">Showing 120 of ${availableList.length}. Search to narrow the list.</p>` : ''}
          </div>
        `;

        body.querySelector('#add-keiyoushi-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                await api.addExtensionStore(KEIYOUSHI_STORE_URL);
                await loadExtensionsData(true);
                sources = [];
                store.showToast('Keiyoushi store added.', 'success');
                renderExtensionsTab();
            } catch (err) {
                store.showToast(err?.message || 'Could not add store.', 'error');
                btn.disabled = false;
            }
        });

        body.querySelector('#refresh-extensions-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                await loadExtensionsData(true);
                sources = [];
                store.showToast('Extensions refreshed.', 'success');
                renderExtensionsTab();
            } catch (err) {
                store.showToast(err?.message || 'Refresh failed.', 'error');
                btn.disabled = false;
            }
        });

        body.querySelector('#add-store-form')?.addEventListener('submit', async (e) => {
            e.preventDefault();
            const inp = body.querySelector('#custom-store-url');
            const url = inp?.value.trim() || '';
            if (!url) return;
            try {
                await api.addExtensionStore(url);
                await loadExtensionsData(true);
                sources = [];
                store.showToast('Extension store added.', 'success');
                renderExtensionsTab();
            } catch (err) {
                store.showToast(err?.message || 'Could not add store.', 'error');
            }
        });

        body.querySelectorAll('[data-remove-store]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                const url = btn.dataset.removeStore;
                btn.disabled = true;
                try {
                    await api.removeExtensionStore(url);
                    await loadExtensionsData(true);
                    sources = [];
                    store.showToast('Extension store removed.', 'info');
                    renderExtensionsTab();
                } catch (err) {
                    store.showToast(err?.message || 'Could not remove store.', 'error');
                    btn.disabled = false;
                }
            });
        });

        body.querySelector('#ext-filter-input')?.addEventListener('input', (e) => {
            extFilter = e.target.value || '';
            renderExtensionsTab();
            const inp = body.querySelector('#ext-filter-input');
            if (inp) {
                inp.focus();
                inp.setSelectionRange(inp.value.length, inp.value.length);
            }
        });

        body.querySelector('#ext-lang-select')?.addEventListener('change', (e) => {
            extLang = e.target.value || 'all';
            renderExtensionsTab();
        });

        body.querySelectorAll('[data-ext-action]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                const pkg = btn.dataset.pkg;
                const action = btn.dataset.extAction;
                const patch = action === 'install'
                    ? { install: true }
                    : action === 'update'
                        ? { update: true }
                        : { uninstall: true };
                btn.disabled = true;
                btn.textContent = action === 'install' ? 'Installing...' : action === 'update' ? 'Updating...' : 'Removing...';
                try {
                    await api.updateExtension(pkg, patch);
                    await loadExtensionsData(false);
                    sources = [];
                    store.showToast(`Extension ${action === 'uninstall' ? 'removed' : action === 'update' ? 'updated' : 'installed'}.`, 'success');
                    renderExtensionsTab();
                } catch (err) {
                    store.showToast(err?.message || `Failed to ${action} extension.`, 'error');
                    btn.disabled = false;
                }
            });
        });
    }

    // --- MIGRATE TAB ---
    async function renderMigrateTab() {
        const body = getSubContainer();
        if (!body || destroyed || activeTab !== 'migrate') return;

        if (library.length === 0 || sources.length === 0) {
            body.innerHTML = `<div class="browse-loading">Loading library sources...</div>`;
            try {
                const [libRes, srcRes] = await Promise.all([
                    api.getLibrary(),
                    api.getSources(),
                ]);
                if (destroyed || activeTab !== 'migrate') return;
                library = Array.isArray(libRes) ? libRes : (libRes?.nodes || []);
                indexLibrary(library);
                sources = Array.isArray(srcRes) ? srcRes : (srcRes?.nodes || []);
            } catch (err) {
                if (destroyed || activeTab !== 'migrate') return;
                body.innerHTML = `<div class="empty-state"><p style="color:var(--ink-muted);">${store.escapeHtml(err?.message || 'Could not load migrate data.')}</p></div>`;
                return;
            }
        }

        const visibleLibrary = filterMangasByVault(library, vaultState);
        const libSourceMap = new Map();
        for (const m of visibleLibrary) {
            const sid = String(m.sourceId || m.source?.id || 'unknown');
            if (!libSourceMap.has(sid)) {
                libSourceMap.set(sid, {
                    id: sid,
                    name: m.source?.displayName || `Source ${sid}`,
                    mangas: [],
                });
            }
            libSourceMap.get(sid).mangas.push(m);
        }
        const libSources = Array.from(libSourceMap.values());
        if (!migrateSourceId && libSources.length > 0) {
            migrateSourceId = libSources[0].id;
        }
        const activeLibSource = libSourceMap.get(migrateSourceId);

        body.innerHTML = `
          <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(290px,1fr));gap:16px;align-items:start;">
            <section class="section-card" style="padding:16px;">
              <div style="font-size:15px;font-weight:600;margin-bottom:10px;">1. Pick a Library Title</div>
              ${libSources.length === 0
                  ? `<div style="font-size:13px;color:var(--ink-muted);">Your library has no titles to migrate.</div>`
                  : `
                    <select id="migrate-source-select" class="search-input" style="width:100%;margin-bottom:12px;cursor:pointer;">
                      ${libSources.map((s) => `<option value="${store.escapeHtml(s.id)}"${s.id === migrateSourceId ? ' selected' : ''}>${store.escapeHtml(s.name)} (${s.mangas.length})</option>`).join('')}
                    </select>
                    <div style="display:flex;flex-direction:column;gap:6px;max-height:460px;overflow-y:auto;">
                      ${(activeLibSource?.mangas || []).map((m) => {
                          const selected = migrateManga && String(migrateManga.id) === String(m.id);
                          const cover = resolveAssetUrl(m.thumbnailUrl);
                          return `
                            <button type="button" class="list-row" data-migrate-manga="${m.id}" style="display:flex;align-items:center;gap:10px;padding:8px 10px;border-radius:10px;border:1px solid ${selected ? 'var(--primary)' : 'transparent'};background:${selected ? 'var(--primary-container)' : 'transparent'};color:inherit;text-align:left;cursor:pointer;">
                              ${cover
                                  ? `<img src="${store.escapeHtml(cover)}" alt="" loading="lazy" style="width:32px;aspect-ratio:2/3;object-fit:cover;border-radius:6px;flex:0 0 auto;"/>`
                                  : `<div style="width:32px;aspect-ratio:2/3;border-radius:6px;background:var(--surface-highest);flex:0 0 auto;"></div>`}
                              <span style="flex:1;min-width:0;font-size:13px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${store.escapeHtml(m.title || 'Untitled')}</span>
                            </button>`;
                      }).join('')}
                    </div>`}
            </section>

            <section class="section-card" style="padding:16px;">
              <div style="font-size:15px;font-weight:600;margin-bottom:10px;">2. Find Replacement Match</div>
              ${!migrateManga
                  ? `<div style="font-size:13px;color:var(--ink-muted);">Select a title on the left to search installed sources for alternatives.</div>`
                  : `
                    <form id="migrate-search-form" style="display:flex;gap:8px;margin-bottom:14px;flex-wrap:wrap;">
                      <input id="migrate-query-input" class="search-input" type="search" value="${store.escapeHtml(migrateQuery)}" placeholder="Search title" style="flex:1;min-width:180px;"/>
                      <button type="submit" class="btn-primary"${migrateSearching ? ' disabled' : ''}>${migrateSearching ? 'Searching...' : 'Search Sources'}</button>
                    </form>
                    <div id="migrate-results">
                      ${renderMigrateResultsHtml()}
                    </div>`}
            </section>
          </div>
        `;

        body.querySelector('#migrate-source-select')?.addEventListener('change', (e) => {
            migrateSourceId = e.target.value;
            migrateManga = null;
            migrateResults = [];
            migrateOtherDrawerOpen = null;
            migrateSearchSeq += 1;
            migrateSearching = false;
            renderMigrateTab();
        });

        body.querySelectorAll('[data-migrate-manga]').forEach((btn) => {
            btn.addEventListener('click', () => {
                const id = btn.dataset.migrateManga;
                const found = library.find((m) => String(m.id) === String(id));
                if (!found) return;
                migrateManga = found;
                migrateQuery = found.title || '';
                migrateResults = [];
                migrateOtherDrawerOpen = null;
                renderMigrateTab();
                runMigrateSearch();
            });
        });

        body.querySelector('#migrate-search-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            migrateQuery = body.querySelector('#migrate-query-input')?.value.trim() || '';
            runMigrateSearch();
        });

        bindSearchResultsDelegation(body.querySelector('#migrate-results'), {
            getIsOpen: () => {
                const part = partitionSearchResults(migrateResults, filterVisibleSourceMangas);
                return resolveOtherDrawerOpen(migrateOtherDrawerOpen, {
                    isSearching: migrateSearching,
                    matchedCount: part.matched.length,
                    otherCount: part.errors.length + part.empty.length,
                });
            },
            setOpen: (next) => { migrateOtherDrawerOpen = Boolean(next); },
            repaint: paintMigrateSearch,
        });
    }

    function paintMigrateSearch() {
        if (destroyed || activeTab !== 'migrate') return;
        const cur = container.querySelector('#migrate-results');
        if (cur) cur.innerHTML = renderMigrateResultsHtml();
        const btn = container.querySelector('#migrate-search-form button[type="submit"]');
        if (btn) {
            btn.disabled = migrateSearching;
            btn.textContent = migrateSearching ? 'Searching...' : 'Search Sources';
        }
    }

    function renderMigrateResultsHtml() {
        if (!migrateResults.length) {
            return `<div style="font-size:13px;color:var(--ink-muted);">Results from other installed sources will appear here.</div>`;
        }
        return renderSearchResultsMarkup({
            results: migrateResults,
            isSearching: migrateSearching,
            otherDrawerOpen: migrateOtherDrawerOpen,
            getVisibleMangas: filterVisibleSourceMangas,
            preferDisplayName: true,
            renderMatchBlock: (entry, displayName) => `
              <div class="browse-result-block">
                <div class="browse-result-title">${store.escapeHtml(displayName)} <span class="tnum">${entry.visibleMangas.length}</span></div>
                <div style="display:flex;flex-direction:column;gap:8px;">
                  ${entry.visibleMangas.slice(0, 4).map((m) => {
                      const cover = resolveAssetUrl(m.thumbnailUrl);
                      return `
                        <div style="display:flex;align-items:center;gap:10px;">
                          ${cover
                              ? `<img src="${store.escapeHtml(cover)}" alt="" loading="lazy" style="width:36px;aspect-ratio:2/3;object-fit:cover;border-radius:6px;flex:0 0 auto;"/>`
                              : `<div style="width:36px;aspect-ratio:2/3;border-radius:6px;background:var(--surface-highest);flex:0 0 auto;"></div>`}
                          <div style="flex:1;min-width:0;font-size:13px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${store.escapeHtml(m.title || 'Untitled')}</div>
                          <a class="btn-secondary" href="#manga/${encodeURIComponent(m.id)}" style="text-decoration:none;padding:6px 12px;flex:0 0 auto;">Open</a>
                        </div>`;
                  }).join('')}
                </div>
              </div>`,
        });
    }

    async function runMigrateSearch() {
        if (!migrateManga || !migrateQuery.trim()) return;
        const targets = getListedSources().shown.filter((s) => String(s.id) !== String(migrateManga.sourceId));
        if (!targets.length) {
            store.showToast('Install another source to search alternatives.', 'info');
            return;
        }
        const seq = ++migrateSearchSeq;
        migrateSearching = true;
        migrateOtherDrawerOpen = null;
        migrateResults = targets.map((s) => ({ source: s, status: 'loading', mangas: [], error: null }));
        paintMigrateSearch();

        await Promise.allSettled(targets.map(async (s, i) => {
            let entry;
            try {
                const res = await api.fetchSourceManga(String(s.id), 'SEARCH', 1, migrateQuery.trim());
                entry = { source: s, status: 'done', mangas: res?.mangas || [], error: null };
            } catch (err) {
                entry = { source: s, status: 'error', mangas: [], error: formatSourceError(err) };
            }
            if (destroyed || seq !== migrateSearchSeq) return;
            migrateResults[i] = entry;
            paintMigrateSearch();
        }));
        if (destroyed || seq !== migrateSearchSeq) return;
        migrateSearching = false;
        paintMigrateSearch();
    }

    // Main Shell
    container.innerHTML = `
      <div class="page-header browse-header">
        <h1 style="margin:0;">Browse</h1>
        <div class="pill-tabs" id="browse-main-tabs" role="tablist" aria-label="Browse sections">
          <button type="button" class="pill-tab${activeTab === 'sources' ? ' active' : ''}" data-tab="sources">Sources</button>
          <button type="button" class="pill-tab${activeTab === 'extensions' ? ' active' : ''}" data-tab="extensions">Extensions</button>
          <button type="button" class="pill-tab${activeTab === 'migrate' ? ' active' : ''}" data-tab="migrate">Migrate</button>
          <button type="button" class="pill-tab${activeTab === 'discover' ? ' active' : ''}" data-tab="discover">Discover</button>
        </div>
      </div>
      <div id="browse-tab-body"></div>
    `;

    container.querySelector('#browse-main-tabs')?.addEventListener('click', (e) => {
        const btn = e.target.closest('.pill-tab');
        if (!btn) return;
        discoverController?.abort();
        cancelChapterChecks({ repaint: false });
        activeTab = btn.dataset.tab || 'sources';
        selectedSource = null;
        setActiveTabUI();
        if (activeTab === 'sources') renderSourcesTab();
        else if (activeTab === 'extensions') renderExtensionsTab();
        else if (activeTab === 'discover') renderDiscoverTab();
        else renderMigrateTab();
    });

    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        window.addEventListener('tachimeowmi:vault-changed', onVaultChanged);
    }
    const [initVaultRes, initLibRes] = await Promise.all([
        vaultBridge.getStatus().catch(() => ({ vault: vaultState })),
        api.getLibrary().catch(() => null),
    ]);
    if (destroyed) return () => {};
    if (vaultRevision === 0 && initVaultRes?.vault) vaultState = initVaultRes.vault;
    libraryReady = Array.isArray(initLibRes) || Array.isArray(initLibRes?.nodes);
    if (vaultRevision === 0 && initVaultRes?.ok === true && !initVaultRes.offline) verifiedVault = initVaultRes.vault;
    const initLib = Array.isArray(initLibRes) ? initLibRes : (initLibRes?.nodes || []);
    if (initLib.length > 0) {
        library = initLib;
        indexLibrary(library);
    }

    if (activeTab === 'discover') {
        if (vaultRevision === 0) renderDiscoverTab(params.tab === 'discover' ? params.query : '');
    } else if (activeTab === 'extensions') {
        await renderExtensionsTab(true);
    } else if (activeTab === 'migrate') {
        await renderMigrateTab();
    } else {
        const openingQuery = params?.sourceId ? '' : String(params?.query || '').trim();
        const cachedSearch = params?.sourceId ? null : getValidGlobalSearchCache(sourceLanguage);
        const canRestoreCached = Boolean(
            cachedSearch
            && cachedSearch.results.every((entry) => entry && entry.status !== 'loading')
            && (!openingQuery || cachedSearch.query.trim().toLowerCase() === openingQuery.toLowerCase()),
        );
        let shouldRunOpeningSearch = false;
        if (canRestoreCached) {
            globalSearchQuery = cachedSearch.query;
            globalResults = cachedSearch.results.slice();
            globalOtherDrawerOpen = cachedSearch.otherDrawerOpen;
            globalSearching = false;
        } else if (openingQuery) {
            // Set first, so the search box is drawn already holding what Home sent.
            globalSearchQuery = openingQuery;
            shouldRunOpeningSearch = true;
        }
        await renderSourcesTab();
        if (params?.sourceId && sources.length > 0) {
            const match = sources.find((s) => String(s.id) === String(params.sourceId));
            if (match) {
                selectedSource = match;
                sourceMode = 'POPULAR';
                sourceQuery = '';
                sourcePage = 1;
                sourceItems = [];
                sourceHasNext = false;
                await loadSourcePage(true);
            }
        } else if (shouldRunOpeningSearch) {
            // Home sends what was typed in its search box here. Not awaited: results fill in as they arrive.
            void runGlobalSearch(openingQuery);
        }
    }

    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        window.addEventListener('tachimeowmi:settings-changed', onSettingsChanged);
    }

    return () => {
        destroyed = true;
        cancelChapterChecks({ repaint: false });
        discoverController?.abort();
        if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
            window.removeEventListener('tachimeowmi:settings-changed', onSettingsChanged);
            window.removeEventListener('tachimeowmi:vault-changed', onVaultChanged);
        }
    };
}
