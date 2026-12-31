import {
    REVIEW_SCORES_META_KEY,
    TRACKER_TAGS_META_KEY,
    api,
    filterCategoriesByVault,
    filterMangasByVault,
    getAllMangaTags,
    hasRequiredCategorySelection,
    isMangaHiddenByVault,
    resolveAssetUrl,
    supabaseBridge,
    syncBridge,
    synopsisBridge,
    tagsBridge,
    trackerTagsFromMeta,
    vaultBridge,
} from '../graphql.js';
import {
    SORT_OPTIONS,
    VALID_SORT_KEYS,
    defaultSortDirection,
    normalizeSortDir,
    store,
} from '../state.js';
import {
    buildSmartShelfQuery,
    compileShelfQuery,
    isDownloaded,
    isSourceSearchableQuery,
    parseSmartShelfRules,
    PROGRESS_SHELVES,
    readSmartShelves,
    toEpochMs,
    writeSmartShelves,
} from '../smart-shelves.js';
import {
    REVIEW_SCORES_SCHEMA_VERSION,
    classifyLibraryScoreCoverage,
    fetchAndCacheMangaScores,
    formatScoreBadge,
    getMangaReviewScores,
    getReviewScoreValue,
    isReviewSortKey,
    normalizeReviewScoresData,
    normalizeScoreCacheTitleKey,
    reviewSortSiteKey,
    writeCachedReviewScores,
} from '../review-scores.js';

const CAT_BOOK_IMG = `
<img src="/icons/icon-192.png" width="84" height="84" style="border-radius:18px;margin-bottom:8px;object-fit:cover;" alt="" aria-hidden="true">`;

const DL_CHECK_ICON = `
<svg viewBox="0 0 16 16" width="12" height="12" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M3.5 8.5l3 3 6-6.5"/>
</svg>`;

const PLAY_ICON = `
<svg viewBox="0 0 16 16" width="14" height="14" fill="currentColor" aria-hidden="true">
  <path d="M4.5 2.8l8.5 5.2-8.5 5.2V2.8z"/>
</svg>`;

const SEARCH_ICON = `
<svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true">
  <circle cx="9" cy="9" r="5.5"/>
  <path d="M13.2 13.2L17 17"/>
</svg>`;

const SYNC_ICON = `
<svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M21 12a9 9 0 0 0-9-9 9.75 9.75 0 0 0-6.74 2.74L3 8"/>
  <path d="M3 3v5h5"/>
  <path d="M3 12a9 9 0 0 0 9 9 9.75 9.75 0 0 0 6.74-2.74L21 16"/>
  <path d="M16 16h5v5"/>
</svg>`;

const SORT_ASC_ICON = `
<svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M8 13V3"/>
  <path d="M4.2 6.8L8 3l3.8 3.8"/>
</svg>`;

const SORT_DESC_ICON = `
<svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M8 3v10"/>
  <path d="M4.2 9.2L8 13l3.8-3.8"/>
</svg>`;

const VAULT_UNVERIFIED_TITLE = 'Vault status not verified — click to reconnect to TachiMeowmi.exe';

function formatSyncRelativeTime(rawValue) {
    if (!rawValue) return '';
    if (typeof rawValue === 'number') {
        return store.formatRelativeTime(rawValue);
    }
    const asNum = Number(rawValue);
    if (Number.isFinite(asNum) && asNum > 0) {
        return store.formatRelativeTime(asNum);
    }
    const parsed = Date.parse(String(rawValue));
    return Number.isFinite(parsed) && parsed > 0 ? store.formatRelativeTime(parsed) : '';
}

function getSyncTooltip(status) {
    if (!status?.available) return 'Desktop sync bridge offline';
    if (!status?.isSignedIn) return 'Set up Google Drive Sync';
    const rel = formatSyncRelativeTime(status.lastSyncedAt);
    if (rel) return `Sync with Android via Google Drive (last synced ${rel})`;
    return 'Sync with Android via Google Drive';
}

const VALID_DENSITIES = new Set(['compact', 'comfortable', 'spacious']);
const VALID_SORTS = VALID_SORT_KEYS;

export function getLatestChapterBadgeInfo(manga, settings = { showUnreadBadge: true }) {
    if (settings?.showUnreadBadge === false) return null;
    const rawHi = manga?.highestNumberedChapter?.chapterNumber;
    const rawLatest = manga?.latestUploadedChapter?.chapterNumber;
    const hiNum = rawHi !== null && rawHi !== undefined ? Number(rawHi) : Number.NaN;
    const latestNum = rawLatest !== null && rawLatest !== undefined ? Number(rawLatest) : Number.NaN;
    const latestChapterNum = Number.isFinite(hiNum) && hiNum >= 0
        ? hiNum
        : (Number.isFinite(latestNum) && latestNum >= 0 ? latestNum : null);
    const totalChapters = Number(manga?.libraryChapters?.totalCount) || 0;
    if (totalChapters <= 0 && latestChapterNum === null) return null;
    const unread = Math.max(0, Number(manga?.unreadCount) || 0);
    const label = latestChapterNum !== null
        ? `Ch. ${store.formatChapterNum(latestChapterNum)}`
        : `${totalChapters} ch`;
    const isUnread = unread > 0;
    const title = isUnread
        ? `Latest: ${label} (${unread} unread)`
        : `Latest: ${label} (all read)`;
    return {
        label,
        title,
        isUnread,
        unread,
        latestChapterNum,
        totalChapters,
    };
}

function extractTrackerIdsFromRecords(manga) {
    const records = manga?.trackRecords?.nodes || manga?.trackRecords || [];
    let malId = 0;
    let anilistId = 0;
    let muId = 0;
    if (!Array.isArray(records)) return { malId, anilistId, muId };
    for (const rec of records) {
        const tid = Number(rec?.trackerId);
        const rid = Math.trunc(Number(rec?.remoteId));
        if (!Number.isFinite(rid) || rid <= 0) continue;
        if (tid === 1 && !malId) malId = rid;
        else if (tid === 2 && !anilistId) anilistId = rid;
        else if (tid === 7 && !muId) muId = rid;
    }
    return { malId, anilistId, muId };
}

function parseIncomingTagParam(params) {
    if (typeof params?.tag === 'string' && params.tag.trim()) {
        return params.tag.trim();
    }
    const rawHash = typeof globalThis.location?.hash === 'string' ? globalThis.location.hash : '';
    const qIdx = rawHash.indexOf('?');
    if (qIdx < 0) return '';
    const pathPart = rawHash.slice(0, qIdx).replace(/^#\/?/, '').trim();
    if (pathPart && pathPart !== 'home') return '';
    try {
        const search = new URLSearchParams(rawHash.slice(qIdx + 1));
        return (search.get('tag') || '').trim();
    } catch {
        return '';
    }
}

function renderDensityControls(selected) {
    const buttons = [...VALID_DENSITIES].map((value, i) => {
        const label = ['Compact', 'Comfortable', 'Spacious'][i] + ' covers';
        const columns = 4 - i;
        const size = 24 / columns;
        const squares = Array.from({ length: columns * columns }, (_, n) =>
            `<rect x="${(n % columns) * size + 1}" y="${Math.floor(n / columns) * size + 1}" width="${size - 2}" height="${size - 2}" rx="1"/>`,
        ).join('');
        return `<button type="button" data-density="${value}" title="${label}" aria-label="${label}" aria-pressed="${value === selected}">
            <svg viewBox="0 0 24 24" width="16" height="16" fill="currentColor" aria-hidden="true">${squares}</svg>
        </button>`;
    });
    return `<div class="cover-density" role="group" aria-label="Cover size">${buttons.join('')}</div>`;
}

function getContinueReadingManga(mangas) {
    let best = null;
    let bestTs = 0;
    for (const manga of mangas) {
        const ch = manga.lastReadChapter;
        if (!ch || !ch.id) continue;
        const ts = toEpochMs(ch.lastReadAt);
        if (ts > bestTs) {
            bestTs = ts;
            best = manga;
        }
    }
    return best;
}

function getChapterProgress(ch) {
    if (!ch) return { pct: 0, label: '' };
    const pageCount = Number(ch.pageCount) || 0;
    const lastPage = Math.max(0, Number(ch.lastPageRead) || 0);
    const chLabel = ch.chapterNumber > 0
        ? `Ch. ${store.formatChapterNum(ch.chapterNumber)}`
        : (ch.name || 'Latest chapter');
    if (pageCount > 0) {
        const current = Math.min(pageCount, Math.max(1, lastPage + 1));
        const pct = Math.round((current / pageCount) * 100);
        return { pct, label: `${chLabel} · Page ${current} / ${pageCount}` };
    }
    if (lastPage > 0) {
        return { pct: 0, label: `${chLabel} · Page ${lastPage + 1}` };
    }
    return { pct: 0, label: chLabel };
}

function readSettings() {
    const raw = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
    return {
        downloadedOnly: Boolean(raw?.downloadedOnly),
        libraryGridColumns: VALID_DENSITIES.has(raw?.libraryGridColumns) ? raw.libraryGridColumns : 'comfortable',
        libraryDefaultSort: VALID_SORTS.has(raw?.libraryDefaultSort) ? raw.libraryDefaultSort : 'lastUpdated',
        showUnreadBadge: raw?.showUnreadBadge !== false,
        showDownloadBadge: raw?.showDownloadBadge !== false,
        showContinueReading: raw?.showContinueReading !== false,
        homeHoverPreview: raw?.homeHoverPreview !== false,
    };
}

function renderContinueHero(manga) {
    if (!manga || !manga.lastReadChapter) return '';
    const ch = manga.lastReadChapter;
    const cover = resolveAssetUrl(manga.thumbnailUrl);
    const { pct, label } = getChapterProgress(ch);
    const readTime = store.formatRelativeTime(toEpochMs(ch.lastReadAt));
    const escTitle = store.escapeHtml(manga.title || 'Untitled');
    const escSub = store.escapeHtml(readTime ? `${label} · ${readTime}` : label);
    const chTitle = ch.name ? store.escapeHtml(ch.name) : '';

    return `
    <section class="continue-hero" aria-label="Continue reading">
      <a href="#manga/${encodeURIComponent(manga.id)}" style="display:block;">
        ${cover
            ? `<img class="continue-cover" src="${store.escapeHtml(cover)}" alt="${escTitle}" loading="eager" decoding="async"/>`
            : `<div class="continue-cover"></div>`}
      </a>
      <div style="flex:1;min-width:0;display:flex;flex-direction:column;gap:6px;">
        <a href="#manga/${encodeURIComponent(manga.id)}" style="color:inherit;text-decoration:none;min-width:0;">
          <div style="font-size:19px;font-weight:600;line-height:1.25;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${escTitle}</div>
        </a>
        <div class="tnum" style="font-size:13px;color:var(--ink-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">
          ${escSub}${chTitle && !label.includes(ch.name) ? ` · ${chTitle}` : ''}
        </div>
        <div class="progress-bar" style="margin-top:4px;max-width:340px;">
          <div class="progress-bar-fill" style="width:${Math.max(4, Math.min(100, pct))}%;"></div>
        </div>
      </div>
      <button type="button" class="btn-primary" data-resume-manga="${manga.id}" data-resume-chapter="${ch.id}" style="flex:0 0 auto;display:inline-flex;align-items:center;gap:6px;">
        ${PLAY_ICON}
        <span>Continue where I left off</span>
      </button>
    </section>`;
}

function renderMangaCard(manga, settings, { selectionMode = false, isSelected = false, sortBy = 'lastUpdated' } = {}) {
    const cover = resolveAssetUrl(manga.thumbnailUrl);
    const title = store.escapeHtml(manga.title || 'Untitled');
    const downloaded = Number(manga.downloadCount) || 0;
    const downloadLabel = downloaded > 0 ? `${downloaded} downloaded` : 'Local';
    const badge = getLatestChapterBadgeInfo(manga, settings);
    const showDownload = settings.showDownloadBadge && isDownloaded(manga);
    const scoreBadgeSortKey = isReviewSortKey(sortBy) ? sortBy : 'reviewAvg';
    const scoreBadge = !selectionMode
        ? formatScoreBadge(getMangaReviewScores(manga), scoreBadgeSortKey)
        : null;
    const suppressTitles = settings.homeHoverPreview !== false;
    const classes = ['manga-card'];
    if (selectionMode) classes.push('is-selectable');
    if (isSelected) classes.push('is-selected');

    return `
    <a class="${classes.join(' ')}" href="#manga/${encodeURIComponent(manga.id)}" data-manga-id="${manga.id}"${selectionMode ? ` aria-selected="${isSelected ? 'true' : 'false'}"` : ''} style="text-decoration:none;color:inherit;min-width:0;">
      <div class="manga-cover-wrap">
        ${cover
            ? `<img class="manga-cover" src="${store.escapeHtml(cover)}" alt="" loading="lazy" decoding="async"/>`
            : `<div class="manga-cover-placeholder">No Cover</div>`}
        ${selectionMode
            ? `<span class="manga-select-check${isSelected ? ' is-checked' : ''}" aria-hidden="true">${isSelected ? DL_CHECK_ICON : ''}</span>`
            : (badge
                ? `<span class="badge-chapter ${badge.isUnread ? 'is-unread' : 'is-read'} tnum"${suppressTitles ? '' : ` title="${store.escapeHtml(badge.title)}"`} aria-label="${store.escapeHtml(badge.title)}">${store.escapeHtml(badge.label)}</span>`
                : '')}
        ${showDownload && !selectionMode
            ? `<span class="badge-downloaded"${suppressTitles ? '' : ` title="${downloadLabel}"`} aria-label="${downloadLabel}">${DL_CHECK_ICON}</span>`
            : ''}
        ${scoreBadge
            ? `<span class="badge-score tnum"${suppressTitles ? '' : ` title="${store.escapeHtml(scoreBadge.title)}"`} aria-label="${store.escapeHtml(scoreBadge.title)}">${store.escapeHtml(scoreBadge.text)}</span>`
            : ''}
      </div>
      <div class="manga-title">${title}</div>
    </a>`;
}

function renderEmptyLibrary() {
    return `
    <div class="empty-state">
      ${CAT_BOOK_IMG}
      <h2 style="margin:8px 0 4px;font-size:22px;font-weight:600;">Your library is empty</h2>
      <p style="margin:0 0 16px;color:var(--ink-muted);font-size:14px;">Install an extension store and add your first series.</p>
      <a class="btn-primary" href="#browse/extensions" style="text-decoration:none;">Browse Extensions</a>
    </div>`;
}

export async function renderHomeView(container, params = {}) {
    let destroyed = false;
    let appSettings = readSettings();
    let activeCategoryId = 'all';
    let searchQuery = '';
    let smart = readSmartShelves();
    let activeShelf = null;
    let editorOpen = false;
    const sessionSort = typeof store.getSessionLibrarySort === 'function' ? store.getSessionLibrarySort() : null;
    let sortBy = sessionSort && VALID_SORTS.has(sessionSort.sortBy)
        ? sessionSort.sortBy
        : appSettings.libraryDefaultSort;
    let sortDir = sessionSort && VALID_SORTS.has(sessionSort.sortBy)
        ? normalizeSortDir(sessionSort.sortDir, sortBy)
        : defaultSortDirection(sortBy);
    let mangas = [];
    let categories = [];
    let vaultAvailable = false;
    let vaultRevision = 0;
    let vaultOfflineRetryTimer = null;
    let vaultVerifyPromise = null;
    let initialVaultOffline = false;
    let syncStatus = null;
    let syncing = false;
    let syncChecking = false;
    let scoresFetchState = null; // { done, total, updated, cancelled }
    let vaultState = {
        enabled: false,
        hasPin: false,
        isUnlocked: false,
        acceptedLocalDbCaveat: false,
        hiddenCategoryNames: [],
        hiddenMangaKeys: [],
    };

    // Multi-select state
    let selectionMode = false;
    let selectedIds = new Set();
    let lastSelectedId = null;
    let batchBusy = false;

    // Context menu state
    let activeContextMenuEl = null;

    // Netflix-style hover preview state
    let hoverOpenTimer = null;
    let hoverCloseTimer = null;
    let hoverPreviewEl = null;
    let hoverMangaId = null;
    let hoverAnchorEl = null;
    let hoverToken = 0;

    // Tracker tag filter state
    let tagPanelOpen = false;
    let tagSearchQuery = '';
    let tagMatchMode = 'all'; // 'all' (AND) | 'any' (OR)
    const includedTags = new Set();
    const excludedTags = new Set();
    const tagDisplayLabels = new Map();
    let tagFetchState = null; // { done, total, updated, cancelled }

    const incomingTag = parseIncomingTagParam(params);
    if (incomingTag) {
        const key = incomingTag.toLowerCase();
        includedTags.add(key);
        tagDisplayLabels.set(key, incomingTag);
    }

    function dispatchVaultChanged(nextVault) {
        if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function') {
            window.dispatchEvent(new CustomEvent('tachimeowmi:vault-changed', { detail: nextVault }));
        }
    }

    function verifiedVaultStatus(res) {
        const v = res?.vault;
        return res?.ok === true && !res.offline && res.visibilityVerified !== false
            && v?.visibilityVerified !== false && typeof v?.isUnlocked === 'boolean'
            && typeof v.enabled === 'boolean' && Array.isArray(v.hiddenCategoryNames)
            && Array.isArray(v.hiddenMangaKeys);
    }

    function clearVaultRetryTimer() {
        if (vaultOfflineRetryTimer !== null) {
            clearTimeout(vaultOfflineRetryTimer);
            vaultOfflineRetryTimer = null;
        }
    }

    function cancelScoresFetch() {
        if (scoresFetchState) {
            scoresFetchState.cancelled = true;
        }
    }

    function clearHoverTimers() {
        if (hoverOpenTimer !== null) {
            clearTimeout(hoverOpenTimer);
            hoverOpenTimer = null;
        }
        if (hoverCloseTimer !== null) {
            clearTimeout(hoverCloseTimer);
            hoverCloseTimer = null;
        }
    }

    function closeHoverPreview() {
        clearHoverTimers();
        hoverToken += 1;
        hoverMangaId = null;
        hoverAnchorEl = null;
        if (hoverPreviewEl) {
            if (typeof hoverPreviewEl.remove === 'function') {
                hoverPreviewEl.remove();
            }
            hoverPreviewEl = null;
        }
    }

    function closeContextMenu() {
        if (activeContextMenuEl) {
            if (typeof activeContextMenuEl.remove === 'function') {
                activeContextMenuEl.remove();
            }
            activeContextMenuEl = null;
        }
    }

    function exitSelectionMode({ rerender = true } = {}) {
        selectionMode = false;
        selectedIds = new Set();
        lastSelectedId = null;
        if (rerender) {
            updateToolbarToggles();
            updateSelectionBar();
            updateGrid();
        }
    }

    function cancelTagFetch() {
        if (tagFetchState) {
            tagFetchState.cancelled = true;
        }
    }

    function updateSmartShelfButtonStates(visibleListLength = null) {
        const shelfToggle = container.querySelector('#smart-shelf-toggle');
        const random = container.querySelector('#smart-shelf-random');
        if (shelfToggle) {
            shelfToggle.disabled = false;
            if (!vaultAvailable) {
                shelfToggle.setAttribute?.('data-vault-unverified', 'true');
                shelfToggle.setAttribute?.('title', VAULT_UNVERIFIED_TITLE);
            } else {
                shelfToggle.removeAttribute?.('data-vault-unverified');
                shelfToggle.setAttribute?.('title', 'Create or edit local smart shelves');
            }
        }
        if (random) {
            const count = visibleListLength === null ? getFilteredAndSorted().length : visibleListLength;
            if (!vaultAvailable) {
                random.disabled = false;
                random.setAttribute?.('data-vault-unverified', 'true');
                random.setAttribute?.('title', VAULT_UNVERIFIED_TITLE);
            } else {
                random.removeAttribute?.('data-vault-unverified');
                random.setAttribute?.('title', count === 0 ? 'No matching titles' : 'Open a random title from the current view');
                random.disabled = count === 0;
            }
        }
    }

    async function ensureVaultAvailable({ showToast = true } = {}) {
        if (vaultAvailable) return true;
        if (vaultVerifyPromise) return vaultVerifyPromise;
        const revision = vaultRevision;
        vaultVerifyPromise = (async () => {
            try {
                if (typeof syncBridge.loadConfig === 'function') {
                    await syncBridge.loadConfig(true).catch(() => null);
                }
                const res = await vaultBridge.getStatus().catch(() => ({ ok: false, offline: true }));
                if (destroyed || revision !== vaultRevision) return false;
                if (verifiedVaultStatus(res)) {
                    vaultAvailable = true;
                    vaultState = res.vault;
                    updateSmartShelves();
                    updateSmartShelfButtonStates();
                    updateScoresBar();
                    return true;
                }
                if (showToast && !destroyed) {
                    const msg = res?.error && !res?.offline
                        ? res.error
                        : 'Desktop bridge is offline — launch TachiMeowmi.exe to verify Vault and use Smart Shelves / Random.';
                    store.showToast(msg, 'warning');
                }
                return false;
            } finally {
                vaultVerifyPromise = null;
            }
        })();
        return vaultVerifyPromise;
    }

    function openHomeVaultUnlockModal() {
        store.openModal(`
          <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Unlock Windows Vault</h2>
          <p style="margin:0 0 12px;font-size:13px;color:var(--ink-muted);">Enter your Vault PIN to show hidden shelves and series in this session.</p>
          <form id="home-vault-unlock-form" style="display:flex;flex-direction:column;gap:10px;">
            <input type="password" id="home-vault-pin" class="search-input" placeholder="Vault PIN" autocomplete="off" required/>
            <div style="display:flex;justify-content:flex-end;gap:8px;">
              <button type="button" class="btn-secondary" id="home-vault-cancel">Cancel</button>
              <button type="submit" class="btn-primary" id="home-vault-submit">Unlock</button>
            </div>
          </form>
        `, (modal) => {
            const pinInput = modal.querySelector('#home-vault-pin');
            pinInput?.focus();
            modal.querySelector('#home-vault-cancel')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#home-vault-unlock-form')?.addEventListener('submit', async (ev) => {
                ev.preventDefault();
                const pin = pinInput?.value || '';
                const submitBtn = modal.querySelector('#home-vault-submit');
                if (submitBtn) submitBtn.disabled = true;
                try {
                    const res = await vaultBridge.unlock(pin);
                    if (!res?.ok) throw new Error(res?.error || 'Incorrect Vault PIN.');
                    store.closeModal();
                    store.showToast('Vault unlocked for this session.', 'success');
                    dispatchVaultChanged(res.vault);
                } catch (err) {
                    store.showToast(err?.message || 'Could not unlock Vault.', 'error');
                    if (submitBtn) submitBtn.disabled = false;
                }
            });
        });
    }

    function renderHomeSyncButton() {
        const tooltip = store.escapeHtml(getSyncTooltip(syncStatus));
        const label = syncing ? 'Syncing...' : 'Sync';
        const cls = syncing ? 'btn-secondary is-syncing' : 'btn-secondary';
        return `<button type="button" class="${cls}" id="home-sync-btn" title="${tooltip}" aria-label="${tooltip}"${syncing ? ' disabled aria-busy="true"' : ''}>${SYNC_ICON}<span class="home-sync-label">${label}</span></button>`;
    }

    function updateSyncButton() {
        const btn = container.querySelector('#home-sync-btn');
        if (!btn) return;
        const tooltip = getSyncTooltip(syncStatus);
        btn.disabled = syncing;
        btn.classList?.toggle?.('is-syncing', syncing);
        btn.setAttribute?.('title', tooltip);
        btn.setAttribute?.('aria-label', tooltip);
        if (syncing) btn.setAttribute?.('aria-busy', 'true');
        else btn.removeAttribute?.('aria-busy');
        const labelEl = btn.querySelector?.('.home-sync-label') || null;
        if (labelEl) {
            labelEl.textContent = syncing ? 'Syncing...' : 'Sync';
        } else {
            btn.innerHTML = `${SYNC_ICON}<span class="home-sync-label">${syncing ? 'Syncing...' : 'Sync'}</span>`;
        }
    }

    function renderHomeVaultButton() {
        const enabled = vaultAvailable && vaultState?.enabled;
        const unlocked = enabled && vaultState?.isUnlocked;
        const icon = `<svg class="line-icon" viewBox="0 0 24 24" aria-hidden="true"><use href="${unlocked ? '#vault-open' : '#vault-closed'}"/></svg>`;
        if (!enabled) {
            return `<a class="btn-secondary" id="home-vault-btn" href="#more/vault">${icon}Vault</a>`;
        }
        return unlocked
            ? `<button type="button" class="btn-secondary" id="home-vault-btn" data-vault-action="lock">${icon}Lock Vault</button>`
            : `<button type="button" class="btn-tonal" id="home-vault-btn" data-vault-action="unlock">${icon}Unlock Vault</button>`;
    }

    function onSettingsChanged() {
        if (destroyed) return;
        const prevDefaultSort = appSettings.libraryDefaultSort;
        appSettings = readSettings();
        if (!appSettings.homeHoverPreview) {
            closeHoverPreview();
        }
        if (appSettings.libraryDefaultSort !== prevDefaultSort) {
            const nextSession = typeof store.getSessionLibrarySort === 'function' ? store.getSessionLibrarySort() : null;
            if (nextSession && VALID_SORTS.has(nextSession.sortBy)) {
                sortBy = nextSession.sortBy;
                sortDir = normalizeSortDir(nextSession.sortDir, sortBy);
            } else {
                sortBy = appSettings.libraryDefaultSort;
                sortDir = defaultSortDirection(sortBy);
            }
        }
        renderFull();
    }

    function refreshVaultView(next, available) {
        // Never carry an unlocked session's search, selection, tags, or draft into a locked view.
        closeContextMenu();
        closeHoverPreview();
        cancelTagFetch();
        cancelScoresFetch();
        selectionMode = false;
        selectedIds = new Set();
        lastSelectedId = null;
        searchQuery = '';
        activeShelf = null;
        editorOpen = false;
        tagPanelOpen = false;
        tagSearchQuery = '';
        includedTags.clear();
        excludedTags.clear();
        vaultState = next;
        vaultAvailable = available;
        const visibleCats = filterCategoriesByVault(categories, vaultState);
        if (!visibleCats.some((category) => String(category.id) === String(activeCategoryId))) {
            activeCategoryId = 'all';
        }
        renderFull();
    }

    function onVaultChanged() {
        if (destroyed) return;
        const revision = ++vaultRevision;
        // A lock event may carry an offline fallback with empty exclusions, not a verified snapshot.
        refreshVaultView({ ...vaultState, isUnlocked: false }, false);
        void vaultBridge.getStatus().then((res) => {
            if (destroyed || revision !== vaultRevision || !verifiedVaultStatus(res)) return;
            refreshVaultView(res.vault, true);
        }).catch(() => { /* Keep the last known exclusions. */ });
    }

    function onGlobalKeyDown(event) {
        if (destroyed) return;
        if (event?.key !== 'Escape') return;
        if (hoverPreviewEl) {
            closeHoverPreview();
            return;
        }
        if (activeContextMenuEl) {
            closeContextMenu();
            return;
        }
        if (selectionMode) {
            exitSelectionMode();
        }
    }

    function onGlobalPointerDown(event) {
        if (destroyed) return;
        if (activeContextMenuEl) {
            if (!(typeof activeContextMenuEl.contains === 'function' && activeContextMenuEl.contains(event?.target))) {
                closeContextMenu();
            }
        }
        if (hoverPreviewEl) {
            if (!(typeof hoverPreviewEl.contains === 'function' && hoverPreviewEl.contains(event?.target))) {
                closeHoverPreview();
            }
        }
    }

    function onGlobalViewportChange() {
        if (activeContextMenuEl) closeContextMenu();
        if (hoverPreviewEl) closeHoverPreview();
    }

    container.innerHTML = `
      <div class="page-header">
        <h1>Home</h1>
      </div>
      <div class="section-card" style="padding:28px;text-align:center;color:var(--ink-muted);">Loading library...</div>
    `;

    // Non-blocking sync status check alongside library load so Home never delays or fails if bridge is offline.
    const syncStatusPromise = syncBridge.getStatus().catch(() => null);
    void syncStatusPromise.then((status) => {
        if (destroyed || syncStatus !== null || syncing || syncChecking) return;
        syncStatus = status;
        updateSyncButton();
    });

    try {
        const [libRes, catRes, vaultRes] = await Promise.all([
            api.getLibrary(),
            api.getCategories(),
            vaultBridge.getStatus().catch(() => ({ vault: vaultState })),
        ]);
        if (destroyed) return () => {};
        mangas = Array.isArray(libRes) ? libRes : (libRes?.nodes || []);
        categories = Array.isArray(catRes) ? catRes : (catRes?.nodes || []);
        vaultAvailable = verifiedVaultStatus(vaultRes);
        if (vaultAvailable) {
            vaultState = vaultRes.vault;
        } else if (vaultRes?.offline === true) {
            initialVaultOffline = true;
        }
    } catch (err) {
        if (destroyed) return () => {};
        container.innerHTML = `
          <div class="page-header">
            <h1>Home</h1>
          </div>
          <div class="empty-state">
            <h2 style="margin:0 0 8px;">Could not load library</h2>
            <p style="margin:0 0 16px;color:var(--ink-muted);">${store.escapeHtml(err?.message || 'Unable to reach local server.')}</p>
            <button type="button" class="btn-primary" id="home-retry-btn">Retry</button>
          </div>`;
        container.querySelector('#home-retry-btn')?.addEventListener('click', () => {
            renderHomeView(container, params);
        });
        return () => { destroyed = true; };
    }

    function getVisibleLibrary() {
        return filterMangasByVault(mangas, vaultState);
    }

    function getVisibleIdSet() {
        return new Set(getVisibleLibrary().map((m) => Number(m.id)));
    }

    function sanitizeTargetIds(rawIds) {
        const visibleSet = getVisibleIdSet();
        const out = [];
        const seen = new Set();
        for (const raw of Array.isArray(rawIds) ? rawIds : []) {
            const id = Number(raw);
            if (!Number.isFinite(id) || id <= 0 || seen.has(id) || !visibleSet.has(id)) continue;
            seen.add(id);
            out.push(id);
        }
        return out;
    }

    function getBaseLibrary() {
        const visible = getVisibleLibrary();
        if (appSettings.downloadedOnly) {
            return visible.filter(isDownloaded);
        }
        return visible;
    }

    function getCategoryCount(catId, baseList = getBaseLibrary()) {
        if (catId === 'all') return baseList.length;
        return baseList.filter((m) => {
            const nodes = m.categories?.nodes || m.categories || [];
            if (nodes.length === 0 && Number(catId) === 0) return true;
            return nodes.some((c) => String(c.id) === String(catId));
        }).length;
    }

    function matchesActiveTags(manga) {
        if (includedTags.size === 0 && excludedTags.size === 0) return true;
        const lowerSet = new Set(getAllMangaTags(manga).map((t) => t.toLowerCase()));
        for (const ex of excludedTags) {
            if (lowerSet.has(ex)) return false;
        }
        if (includedTags.size === 0) return true;
        if (tagMatchMode === 'any') {
            for (const inc of includedTags) {
                if (lowerSet.has(inc)) return true;
            }
            return false;
        }
        for (const inc of includedTags) {
            if (!lowerSet.has(inc)) return false;
        }
        return true;
    }

    function getTagCounts(baseList = getBaseLibrary()) {
        const map = new Map(); // lowerKey -> { label, count }
        for (const manga of baseList) {
            const tags = getAllMangaTags(manga);
            for (const tag of tags) {
                const key = tag.toLowerCase();
                if (!tagDisplayLabels.has(key)) tagDisplayLabels.set(key, tag);
                const existing = map.get(key);
                if (existing) existing.count += 1;
                else map.set(key, { key, label: tagDisplayLabels.get(key) || tag, count: 1 });
            }
        }
        return [...map.values()].sort((a, b) => b.count - a.count || a.label.localeCompare(b.label));
    }

    function getFilteredAndSorted() {
        const { matches } = compileShelfQuery(searchQuery);
        const baseList = getBaseLibrary();
        const filtered = baseList.filter((m) => {
            if (activeCategoryId !== 'all') {
                const nodes = m.categories?.nodes || m.categories || [];
                const inDefault = nodes.length === 0 && Number(activeCategoryId) === 0;
                const inCat = nodes.some((c) => String(c.id) === String(activeCategoryId));
                if (!inDefault && !inCat) return false;
            }
            if (!matchesActiveTags(m)) return false;
            return matches(m);
        });

        const dirMul = sortDir === 'asc' ? 1 : -1;
        const cmpTitle = (a, b) => (a.title || '').localeCompare(b.title || '');
        const cmpNullableNumeric = (va, vb, missingA, missingB) => {
            if (missingA && missingB) return 0;
            if (missingA) return 1;
            if (missingB) return -1;
            if (va === vb) return 0;
            return (va - vb) * dirMul;
        };

        filtered.sort((a, b) => {
            switch (sortBy) {
                case 'title':
                    return cmpTitle(a, b) * dirMul;
                case 'lastUpdated': {
                    const ta = toEpochMs(a.latestUploadedChapter?.uploadDate);
                    const tb = toEpochMs(b.latestUploadedChapter?.uploadDate);
                    const res = cmpNullableNumeric(ta, tb, ta <= 0, tb <= 0);
                    return res !== 0 ? res : cmpTitle(a, b);
                }
                case 'reviewAvg':
                case 'reviewMangadex':
                case 'reviewAnilist':
                case 'reviewMal':
                case 'reviewMu': {
                    const siteKey = reviewSortSiteKey(sortBy);
                    const va = getReviewScoreValue(a, siteKey);
                    const vb = getReviewScoreValue(b, siteKey);
                    const res = cmpNullableNumeric(va, vb, va === null, vb === null);
                    return res !== 0 ? res : cmpTitle(a, b);
                }
                case 'unread': {
                    const diff = ((Number(a.unreadCount) || 0) - (Number(b.unreadCount) || 0)) * dirMul;
                    return diff !== 0 ? diff : cmpTitle(a, b);
                }
                case 'added': {
                    const diff = (toEpochMs(a.inLibraryAt) - toEpochMs(b.inLibraryAt)) * dirMul;
                    return diff !== 0 ? diff : cmpTitle(a, b);
                }
                case 'totalChapters': {
                    const ca = Number(a.libraryChapters?.totalCount) || 0;
                    const cb = Number(b.libraryChapters?.totalCount) || 0;
                    const diff = (ca - cb) * dirMul;
                    return diff !== 0 ? diff : cmpTitle(a, b);
                }
                case 'downloaded': {
                    const da = Number(a.downloadCount) || 0;
                    const db = Number(b.downloadCount) || 0;
                    const diff = (da - db) * dirMul;
                    return diff !== 0 ? diff : cmpTitle(a, b);
                }
                case 'lastRead':
                default: {
                    const ta = toEpochMs(a.lastReadChapter?.lastReadAt);
                    const tb = toEpochMs(b.lastReadChapter?.lastReadAt);
                    if (ta !== tb) return (ta - tb) * dirMul;
                    return cmpTitle(a, b);
                }
            }
        });
        return filtered;
    }

    // The search box filters the library as it is typed in. The same words can be sent to the sources,
    // which is how a title that is not in the library yet is found and added.
    function sourceQuery() {
        const q = searchQuery.trim();
        if (!q || activeShelf) return '';
        return isSourceSearchableQuery(q) ? q : '';
    }

    function searchSources() {
        const q = sourceQuery();
        if (!q) return;
        store.navigate(`#browse?q=${encodeURIComponent(q)}`);
    }

    function updateFindRow() {
        const row = container.querySelector('#home-find-row');
        if (!row) return;
        const q = sourceQuery();
        if (!q) {
            row.innerHTML = '';
            return;
        }
        row.innerHTML = `
          <button type="button" class="btn-ghost home-find-btn" id="home-find-btn">
            ${SEARCH_ICON}
            <span class="home-find-label">Search sources for “${store.escapeHtml(q)}”</span>
            <kbd aria-hidden="true">Enter</kbd>
          </button>`;
        row.querySelector('#home-find-btn')?.addEventListener('click', searchSources);
    }

    function updateToolbarToggles() {
        const tagsBtn = container.querySelector('#home-tags-toggle');
        if (tagsBtn) {
            const activeCount = includedTags.size + excludedTags.size;
            tagsBtn.textContent = activeCount > 0 ? `Tags (${activeCount})` : 'Tags';
            tagsBtn.setAttribute('aria-expanded', String(tagPanelOpen));
            tagsBtn.classList?.toggle?.('active', tagPanelOpen || activeCount > 0);
        }
        const selectBtn = container.querySelector('#home-select-toggle');
        if (selectBtn) {
            selectBtn.textContent = selectionMode ? 'Done' : 'Select';
            selectBtn.setAttribute('aria-pressed', String(selectionMode));
            selectBtn.classList?.toggle?.('active', selectionMode);
        }
    }

    function updateActiveTagsStrip() {
        const strip = container.querySelector('#home-active-tags');
        if (!strip) return;
        const hasAny = includedTags.size > 0 || excludedTags.size > 0;
        strip.hidden = !hasAny;
        if (!hasAny) {
            strip.innerHTML = '';
            return;
        }
        const pills = [];
        for (const key of includedTags) {
            const label = tagDisplayLabels.get(key) || key;
            pills.push(`<button type="button" class="chip active-tag-chip is-included" data-clear-tag="${store.escapeHtml(key)}" title="Remove include filter">+ ${store.escapeHtml(label)} &times;</button>`);
        }
        for (const key of excludedTags) {
            const label = tagDisplayLabels.get(key) || key;
            pills.push(`<button type="button" class="chip active-tag-chip is-excluded" data-clear-tag="${store.escapeHtml(key)}" title="Remove exclude filter">&minus; ${store.escapeHtml(label)} &times;</button>`);
        }
        const modeLabel = includedTags.size > 1 ? `<span class="active-tag-mode">${tagMatchMode === 'all' ? 'AND' : 'OR'}</span>` : '';
        strip.innerHTML = `${modeLabel}${pills.join('')}<button type="button" class="btn-ghost active-tag-clear" id="tag-clear-all">Clear</button>`;
        strip.querySelectorAll?.('[data-clear-tag]')?.forEach?.((btn) => {
            btn.addEventListener('click', () => {
                const k = btn.dataset.clearTag;
                includedTags.delete(k);
                excludedTags.delete(k);
                updateToolbarToggles();
                updateActiveTagsStrip();
                updateTagPanel();
                updateGrid();
            });
        });
        strip.querySelector('#tag-clear-all')?.addEventListener('click', () => {
            includedTags.clear();
            excludedTags.clear();
            updateToolbarToggles();
            updateActiveTagsStrip();
            updateTagPanel();
            updateGrid();
        });
    }

    function updateTagPanel() {
        const panel = container.querySelector('#home-tag-panel');
        if (!panel) return;
        panel.hidden = !tagPanelOpen;
        if (!tagPanelOpen) {
            panel.innerHTML = '';
            return;
        }
        const baseList = getBaseLibrary();
        const untaggedCount = baseList.filter((m) => trackerTagsFromMeta(m.meta).tags.length === 0).length;
        const allTagCounts = getTagCounts(baseList);
        const needle = tagSearchQuery.trim().toLowerCase();
        const visibleTags = needle
            ? allTagCounts.filter((entry) => entry.label.toLowerCase().includes(needle))
            : allTagCounts;

        const fetchControlsHtml = tagFetchState
            ? `<div class="tag-fetch-progress tnum">
                 <span>Fetching ${tagFetchState.done} / ${tagFetchState.total}...</span>
                 <button type="button" class="btn-ghost" id="tag-fetch-cancel-btn">Cancel</button>
               </div>`
            : `<button type="button" class="btn-secondary" id="tag-fetch-all-btn"${untaggedCount === 0 ? ' disabled' : ''}>Fetch Tags${untaggedCount > 0 ? ` (${untaggedCount})` : ''}</button>`;

        panel.innerHTML = `
          <div class="tag-panel-head">
            <input id="tag-filter-search" class="input-field" type="search" autocomplete="off" placeholder="Filter tags..." aria-label="Filter tags" value="${store.escapeHtml(tagSearchQuery)}"/>
            <div class="tag-match-toggle" role="group" aria-label="Tag match mode">
              <button type="button" class="btn-ghost${tagMatchMode === 'all' ? ' is-active' : ''}" data-tag-mode="all" aria-pressed="${tagMatchMode === 'all'}">Match All (AND)</button>
              <button type="button" class="btn-ghost${tagMatchMode === 'any' ? ' is-active' : ''}" data-tag-mode="any" aria-pressed="${tagMatchMode === 'any'}">Match Any (OR)</button>
            </div>
            ${fetchControlsHtml}
          </div>
          <p class="tag-panel-hint">Click once to include, twice to exclude, three times to clear.</p>
          <div class="tag-chip-list" id="home-tag-list">
            ${visibleTags.length === 0
                ? `<div class="tag-panel-empty">${allTagCounts.length === 0 ? 'No tags yet. Click Fetch Tags to enrich your library from AniList, MangaUpdates, and MyAnimeList.' : 'No tags match that filter.'}</div>`
                : visibleTags.map((entry) => {
                    const isInc = includedTags.has(entry.key);
                    const isExc = excludedTags.has(entry.key);
                    const stateClass = isInc ? ' is-included' : (isExc ? ' is-excluded' : '');
                    const stateLabel = isInc ? 'included' : (isExc ? 'excluded' : 'neutral');
                    return `<button type="button" class="chip tag-chip${stateClass}" data-tag-key="${store.escapeHtml(entry.key)}" aria-label="${store.escapeHtml(entry.label)} (${entry.count}), ${stateLabel}">${store.escapeHtml(entry.label)} <span class="tnum">${entry.count}</span></button>`;
                }).join('')}
          </div>
        `;

        const searchEl = panel.querySelector('#tag-filter-search');
        searchEl?.addEventListener('input', (e) => {
            tagSearchQuery = e.target?.value || '';
            const nextList = panel.querySelector('#home-tag-list');
            if (!nextList) {
                updateTagPanel();
                return;
            }
            const nextNeedle = tagSearchQuery.trim().toLowerCase();
            const filtered = nextNeedle
                ? getTagCounts(getBaseLibrary()).filter((entry) => entry.label.toLowerCase().includes(nextNeedle))
                : getTagCounts(getBaseLibrary());
            nextList.innerHTML = filtered.length === 0
                ? `<div class="tag-panel-empty">No tags match that filter.</div>`
                : filtered.map((entry) => {
                    const isInc = includedTags.has(entry.key);
                    const isExc = excludedTags.has(entry.key);
                    const stateClass = isInc ? ' is-included' : (isExc ? ' is-excluded' : '');
                    return `<button type="button" class="chip tag-chip${stateClass}" data-tag-key="${store.escapeHtml(entry.key)}">${store.escapeHtml(entry.label)} <span class="tnum">${entry.count}</span></button>`;
                }).join('');
            bindTagChips(nextList);
        });

        panel.querySelectorAll?.('[data-tag-mode]')?.forEach?.((btn) => {
            btn.addEventListener('click', () => {
                const mode = btn.dataset.tagMode === 'any' ? 'any' : 'all';
                if (mode === tagMatchMode) return;
                tagMatchMode = mode;
                updateTagPanel();
                updateActiveTagsStrip();
                updateGrid();
            });
        });

        panel.querySelector('#tag-fetch-all-btn')?.addEventListener('click', () => {
            const untaggedIds = getBaseLibrary()
                .filter((m) => trackerTagsFromMeta(m.meta).tags.length === 0)
                .map((m) => Number(m.id));
            if (untaggedIds.length === 0) {
                store.showToast('All visible titles already have tracker tags.', 'info');
                return;
            }
            void runFetchTags(untaggedIds);
        });

        panel.querySelector('#tag-fetch-cancel-btn')?.addEventListener('click', () => {
            cancelTagFetch();
        });

        bindTagChips(panel.querySelector('#home-tag-list'));
    }

    function bindTagChips(listEl) {
        if (!listEl || typeof listEl.querySelectorAll !== 'function') return;
        listEl.querySelectorAll('[data-tag-key]').forEach((btn) => {
            btn.addEventListener('click', () => {
                const key = btn.dataset.tagKey;
                if (!key) return;
                if (includedTags.has(key)) {
                    includedTags.delete(key);
                    excludedTags.add(key);
                } else if (excludedTags.has(key)) {
                    excludedTags.delete(key);
                } else {
                    includedTags.add(key);
                }
                updateToolbarToggles();
                updateActiveTagsStrip();
                updateTagPanel();
                updateGrid();
            });
        });
    }

    function updateSelectionBar() {
        const bar = container.querySelector('#home-selection-bar');
        if (!bar) return;
        bar.hidden = !selectionMode;
        if (!selectionMode) {
            bar.innerHTML = '';
            return;
        }
        const visibleSet = getVisibleIdSet();
        for (const id of [...selectedIds]) {
            if (!visibleSet.has(id)) selectedIds.delete(id);
        }
        const count = selectedIds.size;
        const disabledAttr = batchBusy || count === 0 ? ' disabled' : '';
        bar.innerHTML = `
          <div class="selection-bar-count tnum">${count} selected</div>
          <div class="selection-bar-actions">
            <button type="button" class="btn-secondary" id="sel-select-all"${batchBusy ? ' disabled' : ''}>Select All Visible</button>
            <button type="button" class="btn-secondary" id="sel-mark-read"${disabledAttr}>Mark All Read</button>
            <button type="button" class="btn-secondary" id="sel-mark-unread"${disabledAttr}>Mark All Unread</button>
            <button type="button" class="btn-secondary" id="sel-change-shelves"${disabledAttr}>Change Shelves</button>
            <button type="button" class="btn-secondary" id="sel-fetch-tags"${disabledAttr}>Fetch Tags</button>
            <button type="button" class="btn-ghost" id="sel-cancel">Cancel</button>
          </div>
        `;

        bar.querySelector('#sel-select-all')?.addEventListener('click', () => {
            const visibleIds = sanitizeTargetIds(getFilteredAndSorted().map((m) => m.id));
            selectedIds = new Set(visibleIds);
            updateSelectionBar();
            updateGrid();
        });
        bar.querySelector('#sel-mark-read')?.addEventListener('click', () => {
            void runMarkMangasRead([...selectedIds], true);
        });
        bar.querySelector('#sel-mark-unread')?.addEventListener('click', () => {
            void runMarkMangasRead([...selectedIds], false);
        });
        bar.querySelector('#sel-change-shelves')?.addEventListener('click', () => {
            openBulkShelvesModal([...selectedIds]);
        });
        bar.querySelector('#sel-fetch-tags')?.addEventListener('click', () => {
            void runFetchTags([...selectedIds]);
        });
        bar.querySelector('#sel-cancel')?.addEventListener('click', () => {
            exitSelectionMode();
        });
    }

    async function runMarkMangasRead(rawIds, isRead) {
        if (batchBusy || destroyed) return;
        const ids = sanitizeTargetIds(rawIds);
        if (ids.length === 0) return;
        batchBusy = true;
        updateSelectionBar();
        try {
            const result = await api.markMangasRead(ids, isRead);
            if (destroyed) return;
            const idSet = new Set(ids);
            if (isRead) {
                for (const m of mangas) {
                    if (idSet.has(Number(m.id))) {
                        m.unreadCount = 0;
                    }
                }
            } else {
                const fresh = await api.getLibrary().catch(() => null);
                if (Array.isArray(fresh) && !destroyed) {
                    mangas = fresh;
                }
            }
            const verb = isRead ? 'read' : 'unread';
            if (result.updatedChapters === 0) {
                store.showToast(`All chapters already marked ${verb}.`, 'info');
            } else {
                store.showToast(
                    `Marked ${result.updatedChapters} chapter${result.updatedChapters === 1 ? '' : 's'} ${verb} across ${result.updatedMangas} series.`,
                    'success',
                );
            }
            updateSelectionBar();
            updateGrid();
        } catch (err) {
            if (!destroyed) {
                store.showToast(err?.message || 'Could not update chapters.', 'error');
            }
        } finally {
            batchBusy = false;
            if (!destroyed) updateSelectionBar();
        }
    }

    function openBulkShelvesModal(rawIds) {
        const ids = sanitizeTargetIds(rawIds);
        if (ids.length === 0) return;
        const heading = ids.length === 1 ? 'Change Shelves' : `Change Shelves (${ids.length} series)`;
        const firstManga = ids.length === 1
            ? mangas.find((m) => Number(m.id) === ids[0])
            : null;
        const selectedCatIds = new Set(
            (firstManga?.categories?.nodes || firstManga?.categories || [])
                .map((c) => Number(c.id))
                .filter((cid) => Number.isFinite(cid) && cid > 0),
        );

        const renderBulkModal = () => {
            const customCats = filterCategoriesByVault(categories, vaultState).filter((c) => Number(c.id) > 0);
            const hasSelection = hasRequiredCategorySelection([...selectedCatIds]);
            store.openModal(`
              <h2 style="margin:0 0 12px;font-size:18px;font-weight:600;">${store.escapeHtml(heading)}</h2>
              <form id="bulk-cat-form" style="display:flex;flex-direction:column;gap:10px;">
                ${ids.length > 1 ? `<p style="margin:0;font-size:12px;color:var(--ink-muted);">Replaces shelves on all ${ids.length} selected visible series.</p>` : ''}
                <div class="cat-picker-list" style="display:flex;flex-direction:column;gap:4px;max-height:42vh;overflow-y:auto;">
                  ${customCats.length === 0
                      ? `<p style="margin:0;font-size:13px;color:var(--ink-muted);">No custom categories yet. Create one below.</p>`
                      : customCats.map((c) => `
                        <label style="display:flex;align-items:center;gap:10px;padding:6px 4px;cursor:pointer;font-size:14px;">
                          <input type="checkbox" name="catIds" value="${c.id}"${selectedCatIds.has(Number(c.id)) ? ' checked' : ''}/>
                          <span>${store.escapeHtml(c.name || 'Shelf')}</span>
                        </label>`).join('')}
                </div>
                <div class="cat-create-row">
                  <input id="bulk-cat-new-name" class="input-field" type="text" maxlength="60" placeholder="+ Create new category" aria-label="New category name"/>
                  <button type="button" class="btn-secondary" id="bulk-cat-new-add">Add</button>
                </div>
                <p class="cat-picker-helper" id="bulk-cat-helper"${hasSelection ? ' hidden' : ''}>Select at least one category</p>
                <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:4px;">
                  <button type="button" class="btn-secondary" id="bulk-cat-close">Cancel</button>
                  <button type="submit" class="btn-primary" id="bulk-cat-save"${hasSelection ? '' : ' disabled'}>Save</button>
                </div>
              </form>
            `, (modal) => {
                const syncSaveState = () => {
                    const checked = Array.from(modal.querySelectorAll('input[name="catIds"]:checked'))
                        .map((el) => Number(el.value));
                    selectedCatIds.clear();
                    for (const cid of checked) {
                        if (Number.isFinite(cid) && cid > 0) selectedCatIds.add(cid);
                    }
                    const valid = hasRequiredCategorySelection(checked);
                    const saveBtn = modal.querySelector('#bulk-cat-save');
                    const helper = modal.querySelector('#bulk-cat-helper');
                    if (saveBtn) saveBtn.disabled = !valid;
                    if (helper) helper.hidden = valid;
                };
                modal.querySelectorAll('input[name="catIds"]').forEach((el) => {
                    el.addEventListener('change', syncSaveState);
                });
                const createNewCat = async () => {
                    const input = modal.querySelector('#bulk-cat-new-name');
                    const addBtn = modal.querySelector('#bulk-cat-new-add');
                    const name = String(input?.value || '').trim();
                    if (!name) {
                        store.showToast('Enter a category name.', 'warning');
                        input?.focus();
                        return;
                    }
                    if (categories.some((c) => String(c.name || '').trim().toLowerCase() === name.toLowerCase())) {
                        store.showToast('A category with that name already exists.', 'warning');
                        return;
                    }
                    if (addBtn) addBtn.disabled = true;
                    try {
                        const created = await api.createCategory(name);
                        if (!created || !(Number(created.id) > 0)) {
                            throw new Error('Could not create category.');
                        }
                        categories = [...categories, created];
                        selectedCatIds.add(Number(created.id));
                        store.showToast(`Created "${created.name || name}".`, 'success');
                        renderBulkModal();
                    } catch (err) {
                        store.showToast(err?.message || 'Could not create category.', 'error');
                        if (addBtn) addBtn.disabled = false;
                    }
                };
                modal.querySelector('#bulk-cat-new-add')?.addEventListener('click', () => { void createNewCat(); });
                modal.querySelector('#bulk-cat-new-name')?.addEventListener('keydown', (ev) => {
                    if (ev.key === 'Enter') {
                        ev.preventDefault();
                        void createNewCat();
                    }
                });
                modal.querySelector('#bulk-cat-close')?.addEventListener('click', () => store.closeModal());
                modal.querySelector('#bulk-cat-form')?.addEventListener('submit', async (ev) => {
                    ev.preventDefault();
                    const safeIds = sanitizeTargetIds(ids);
                    const allowedCatIds = new Set(
                        filterCategoriesByVault(categories, vaultState)
                            .map((c) => Number(c.id))
                            .filter((cid) => Number.isFinite(cid) && cid > 0),
                    );
                    const chosenCatIds = Array.from(modal.querySelectorAll('input[name="catIds"]:checked'))
                        .map((el) => Number(el.value))
                        .filter((cid) => Number.isFinite(cid) && cid > 0 && allowedCatIds.has(cid));
                    if (!hasRequiredCategorySelection(chosenCatIds)) {
                        syncSaveState();
                        return;
                    }
                    const saveBtn = modal.querySelector('#bulk-cat-save');
                    if (saveBtn) saveBtn.disabled = true;
                    try {
                        let okCount = 0;
                        for (const id of safeIds) {
                            const updated = await api.setMangaCategories(id, chosenCatIds);
                            const target = mangas.find((m) => Number(m.id) === id);
                            if (target && updated?.categories) {
                                target.categories = updated.categories;
                            }
                            okCount += 1;
                        }
                        store.closeModal();
                        store.showToast(`Updated shelves for ${okCount} series.`, 'success');
                        updateChips();
                        updateGrid();
                    } catch (err) {
                        store.showToast(err?.message || 'Could not update shelves.', 'error');
                        if (saveBtn) saveBtn.disabled = false;
                    }
                });
            });
        };

        renderBulkModal();
    }

    function openBulkRemoveConfirmModal(rawIds) {
        const ids = sanitizeTargetIds(rawIds);
        if (ids.length === 0) return;
        const single = ids.length === 1 ? mangas.find((m) => Number(m.id) === ids[0]) : null;
        const promptText = single
            ? `Remove "${single.title || 'this series'}" from your library?`
            : `Remove ${ids.length} selected series from your library?`;
        store.openModal(`
          <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Remove from Library</h2>
          <p style="margin:0 0 18px;font-size:14px;color:var(--ink-muted);">${store.escapeHtml(promptText)}</p>
          <div style="display:flex;justify-content:flex-end;gap:8px;">
            <button type="button" class="btn-secondary" id="bulk-remove-cancel">Cancel</button>
            <button type="button" class="btn-danger" id="bulk-remove-confirm">Remove</button>
          </div>
        `, (modal) => {
            modal.querySelector('#bulk-remove-cancel')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#bulk-remove-confirm')?.addEventListener('click', async (ev) => {
                const btn = ev.currentTarget;
                btn.disabled = true;
                const safeIds = sanitizeTargetIds(ids);
                try {
                    const removed = new Set();
                    for (const id of safeIds) {
                        await api.updateManga(id, { inLibrary: false });
                        removed.add(id);
                    }
                    mangas = mangas.filter((m) => !removed.has(Number(m.id)));
                    for (const id of removed) selectedIds.delete(id);
                    store.closeModal();
                    store.showToast(`Removed ${removed.size} series from library.`, 'info');
                    renderFull();
                } catch (err) {
                    store.showToast(err?.message || 'Could not remove from library.', 'error');
                    btn.disabled = false;
                }
            });
        });
    }

    async function runFetchTags(rawIds) {
        if (tagFetchState || destroyed) return;
        const ids = sanitizeTargetIds(rawIds);
        if (ids.length === 0) return;

        tagFetchState = { done: 0, total: ids.length, updated: 0, cancelled: false };
        if (!tagPanelOpen) {
            tagPanelOpen = true;
            updateToolbarToggles();
        }
        updateTagPanel();
        updateSelectionBar();

        let offlineStopped = false;
        try {
            for (const id of ids) {
                if (destroyed || tagFetchState?.cancelled) break;
                if (!getVisibleIdSet().has(id)) {
                    tagFetchState.done += 1;
                    continue;
                }
                const target = mangas.find((m) => Number(m.id) === id);
                if (!target) {
                    tagFetchState.done += 1;
                    continue;
                }
                const { anilistId, malId, muId } = extractTrackerIdsFromRecords(target);
                const res = await tagsBridge.lookup({
                    title: target.title || '',
                    anilistId,
                    malId,
                    muId,
                }).catch(() => null);
                if (destroyed || tagFetchState?.cancelled) break;
                if (res?.offline) {
                    offlineStopped = true;
                    break;
                }
                if (res?.ok && Array.isArray(res.tags) && res.tags.length > 0 && getVisibleIdSet().has(id)) {
                    const saved = await api.setMangaTrackerTags(id, {
                        tags: res.tags,
                        sources: Array.isArray(res.sources) ? res.sources : [],
                        updatedAt: Date.now(),
                    }).catch(() => null);
                    if (saved) {
                        const existingMeta = Array.isArray(target.meta)
                            ? target.meta.filter((m) => m?.key !== TRACKER_TAGS_META_KEY)
                            : [];
                        target.meta = [
                            ...existingMeta,
                            { key: TRACKER_TAGS_META_KEY, value: JSON.stringify(saved) },
                        ];
                        tagFetchState.updated += 1;
                    }
                }
                tagFetchState.done += 1;
                updateTagPanel();
            }
            if (!destroyed) {
                if (offlineStopped) {
                    store.showToast('Tag lookup needs the TachiMeowmi desktop app running.', 'error');
                } else if (tagFetchState.cancelled) {
                    store.showToast(`Tag fetch cancelled (${tagFetchState.done} / ${tagFetchState.total}, ${tagFetchState.updated} updated).`, 'info');
                } else {
                    store.showToast(`Fetched tags for ${tagFetchState.updated} of ${tagFetchState.total} series.`, tagFetchState.updated > 0 ? 'success' : 'info');
                }
            }
        } finally {
            tagFetchState = null;
            if (!destroyed) {
                updateTagPanel();
                updateSelectionBar();
                updateActiveTagsStrip();
                updateGrid();
            }
        }
    }

    function openContextMenu(event, clickedId) {
        if (destroyed || typeof document === 'undefined' || !document.createElement) return;
        const visibleSet = getVisibleIdSet();
        if (!visibleSet.has(clickedId)) return;
        event.preventDefault();
        closeContextMenu();

        const useSelection = selectionMode && selectedIds.has(clickedId);
        const targetIds = useSelection ? sanitizeTargetIds([...selectedIds]) : [clickedId];
        if (targetIds.length === 0) return;

        const menu = document.createElement('div');
        menu.className = 'context-menu';
        menu.id = 'home-context-menu';
        menu.setAttribute('role', 'menu');
        const label = targetIds.length > 1 ? `<div class="context-menu-label tnum">${targetIds.length} selected</div>` : '';
        menu.innerHTML = `
          ${label}
          <button type="button" class="context-menu-item" role="menuitem" data-ctx-action="mark-read">Mark all chapters read</button>
          <button type="button" class="context-menu-item" role="menuitem" data-ctx-action="mark-unread">Mark all chapters unread</button>
          <button type="button" class="context-menu-item" role="menuitem" data-ctx-action="shelves">Change shelves...</button>
          <button type="button" class="context-menu-item" role="menuitem" data-ctx-action="fetch-tags">Fetch tags (AniList / MU / MAL)</button>
          <div class="context-menu-sep" role="separator"></div>
          <button type="button" class="context-menu-item is-danger" role="menuitem" data-ctx-action="remove">Remove from library</button>
        `;

        menu.addEventListener('click', (ev) => {
            const btn = ev.target?.closest?.('[data-ctx-action]');
            if (!btn) return;
            const action = btn.dataset.ctxAction;
            closeContextMenu();
            if (action === 'mark-read') {
                void runMarkMangasRead(targetIds, true);
            } else if (action === 'mark-unread') {
                void runMarkMangasRead(targetIds, false);
            } else if (action === 'shelves') {
                openBulkShelvesModal(targetIds);
            } else if (action === 'fetch-tags') {
                void runFetchTags(targetIds);
            } else if (action === 'remove') {
                openBulkRemoveConfirmModal(targetIds);
            }
        });

        const host = document.body || container;
        host.appendChild(menu);
        activeContextMenuEl = menu;

        const vw = Number(globalThis.innerWidth) || 1280;
        const vh = Number(globalThis.innerHeight) || 720;
        const mw = menu.offsetWidth || 240;
        const mh = menu.offsetHeight || 220;
        const x = Math.max(8, Math.min(Number(event.clientX) || 0, vw - mw - 8));
        const y = Math.max(8, Math.min(Number(event.clientY) || 0, vh - mh - 8));
        menu.style.left = `${x}px`;
        menu.style.top = `${y}px`;
    }

    function updateSortControls() {
        const sortEl = container.querySelector('#home-sort');
        if (sortEl) sortEl.value = sortBy;
        const dirBtn = container.querySelector('#home-sort-dir');
        if (dirBtn) {
            const label = sortDir === 'asc' ? 'Sort ascending (click to reverse)' : 'Sort descending (click to reverse)';
            dirBtn.innerHTML = sortDir === 'asc' ? SORT_ASC_ICON : SORT_DESC_ICON;
            dirBtn.setAttribute?.('data-sort-dir', sortDir);
            dirBtn.setAttribute?.('title', label);
            dirBtn.setAttribute?.('aria-label', label);
        }
    }

    function updateScoresBar() {
        const bar = container.querySelector('#home-scores-bar');
        if (!bar) return;
        const showForSort = isReviewSortKey(sortBy);
        if (!showForSort && !scoresFetchState) {
            bar.hidden = true;
            bar.innerHTML = '';
            return;
        }
        const visibleList = getFilteredAndSorted();
        const coverage = classifyLibraryScoreCoverage(visibleList);
        if (!scoresFetchState && (coverage.total === 0 || (coverage.unchecked === 0 && coverage.checkedUnrated === 0))) {
            bar.hidden = true;
            bar.innerHTML = '';
            return;
        }
        bar.hidden = false;
        let statusText = '';
        let actionHtml = '';
        if (scoresFetchState) {
            const label = scoresFetchState.forceRefresh ? 'Retrying unrated scores' : 'Fetching review scores';
            statusText = `${label} ${scoresFetchState.done} / ${scoresFetchState.total} (${scoresFetchState.updated} updated)...`;
            actionHtml = '<button type="button" class="btn-ghost" id="home-scores-cancel-btn">Cancel</button>';
        } else if (coverage.unchecked > 0) {
            statusText = `${coverage.scored} / ${coverage.total} scored · ${coverage.unchecked} unchecked`;
            actionHtml = '<button type="button" class="btn-secondary" id="home-scores-fetch-btn">Fetch missing scores</button>';
        } else {
            statusText = `${coverage.scored} / ${coverage.total} scored · ${coverage.checkedUnrated} unrated`;
            actionHtml = '<button type="button" class="btn-ghost" id="home-scores-retry-btn">Retry unrated</button>';
        }
        bar.innerHTML = `
          <div class="home-scores-bar-info tnum">
            <span>${store.escapeHtml(statusText)}</span>
          </div>
          <div class="home-scores-bar-actions">
            ${actionHtml}
          </div>`;
        bar.querySelector('#home-scores-fetch-btn')?.addEventListener('click', async () => {
            if (!vaultAvailable) {
                const ok = await ensureVaultAvailable();
                if (!ok || destroyed) return;
            }
            const { uncheckedIds } = classifyLibraryScoreCoverage(getFilteredAndSorted());
            void runFetchReviewScores(uncheckedIds, { forceRefresh: false });
        });
        bar.querySelector('#home-scores-retry-btn')?.addEventListener('click', async () => {
            if (!vaultAvailable) {
                const ok = await ensureVaultAvailable();
                if (!ok || destroyed) return;
            }
            const { unratedIds } = classifyLibraryScoreCoverage(getFilteredAndSorted());
            void runFetchReviewScores(unratedIds, { forceRefresh: true });
        });
        bar.querySelector('#home-scores-cancel-btn')?.addEventListener('click', () => {
            cancelScoresFetch();
        });
    }

    function patchMangaCardScoreBadge(mangaId) {
        if (destroyed || typeof document === 'undefined' || typeof document.createElement !== 'function') {
            return false;
        }
        const gridEl = container.querySelector('#home-grid-container');
        if (!gridEl || typeof gridEl.querySelector !== 'function') return false;
        const card = gridEl.querySelector(`[data-manga-id="${mangaId}"]`);
        const wrap = card?.querySelector?.('.manga-cover-wrap');
        if (!wrap || typeof wrap.appendChild !== 'function' || typeof wrap.querySelector !== 'function') {
            return false;
        }
        const manga = mangas.find((m) => Number(m.id) === Number(mangaId));
        if (!manga) return false;
        const scoreBadgeSortKey = isReviewSortKey(sortBy) ? sortBy : 'reviewAvg';
        const scoreBadge = !selectionMode
            ? formatScoreBadge(getMangaReviewScores(manga), scoreBadgeSortKey)
            : null;
        const existing = wrap.querySelector('.badge-score');
        if (!scoreBadge) {
            existing?.remove?.();
            return true;
        }
        const suppressTitles = appSettings.homeHoverPreview !== false;
        const badgeEl = existing || document.createElement('span');
        if (!existing) {
            badgeEl.className = 'badge-score tnum';
        }
        badgeEl.textContent = scoreBadge.text;
        badgeEl.setAttribute?.('aria-label', scoreBadge.title);
        if (suppressTitles) {
            badgeEl.removeAttribute?.('title');
        } else {
            badgeEl.setAttribute?.('title', scoreBadge.title);
        }
        if (!existing) {
            wrap.appendChild(badgeEl);
        }
        return true;
    }

    function canUseSharedScoreCache(target) {
        if (!target || !vaultAvailable || vaultState?.visibilityVerified === false) return false;
        const currentSettings = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
        if (currentSettings?.incognitoMode) return false;
        const lockedVault = { ...vaultState, isUnlocked: false };
        return !isMangaHiddenByVault(target, lockedVault);
    }

    async function runFetchReviewScores(rawIds, { forceRefresh = false } = {}) {
        if (scoresFetchState || destroyed) return;
        if (!vaultAvailable) {
            const ok = await ensureVaultAvailable();
            if (!ok || destroyed) return;
        }
        const ids = sanitizeTargetIds(rawIds);
        if (ids.length === 0) return;

        const state = {
            done: 0,
            total: ids.length,
            updated: 0,
            cancelled: false,
            forceRefresh: Boolean(forceRefresh),
        };
        scoresFetchState = state;
        updateScoresBar();

        let offlineStopped = false;
        let anyUnpatched = false;
        let nextIdx = 0;
        const CONCURRENCY = 2;

        async function worker() {
            while (!destroyed && !state.cancelled && !offlineStopped) {
                const idx = nextIdx;
                if (idx >= ids.length) break;
                nextIdx += 1;
                const id = ids[idx];

                // Re-check Vault availability and visibility before every external score lookup.
                if (!vaultAvailable || !getVisibleIdSet().has(id)) {
                    state.done += 1;
                    updateScoresBar();
                    continue;
                }
                const target = mangas.find((m) => Number(m.id) === id);
                if (!target) {
                    state.done += 1;
                    updateScoresBar();
                    continue;
                }
                const res = await fetchAndCacheMangaScores(target, {
                    includeReview: false,
                    saveMeta: true,
                    forceRefresh: state.forceRefresh,
                    allowSharedCache: canUseSharedScoreCache(target),
                });
                if (destroyed || state.cancelled) break;
                if (res?.offline) {
                    offlineStopped = true;
                    break;
                }
                if (res?.ok && res?.data) {
                    state.updated += 1;
                }
                state.done += 1;
                updateScoresBar();
                const patched = patchMangaCardScoreBadge(id);
                if (!patched) {
                    anyUnpatched = true;
                    updateGrid();
                }
            }
        }

        try {
            const workerCount = Math.min(CONCURRENCY, ids.length);
            await Promise.all(Array.from({ length: workerCount }, () => worker()));
            if (!destroyed) {
                if (offlineStopped) {
                    store.showToast('Review score lookup needs TachiMeowmi.exe running.', 'warning');
                } else if (state.cancelled) {
                    store.showToast(`Score fetch cancelled (${state.done} / ${state.total}, ${state.updated} updated).`, 'info');
                } else {
                    store.showToast(`Fetched review scores for ${state.updated} of ${state.total} series.`, state.updated > 0 ? 'success' : 'info');
                }
            }
        } finally {
            scoresFetchState = null;
            if (!destroyed) {
                updateScoresBar();
                if (isReviewSortKey(sortBy) || anyUnpatched) {
                    updateGrid();
                }
            }
        }
    }

    function updateHoverPreviewToggle() {
        const btn = container.querySelector('#home-hover-preview-toggle');
        if (!btn) return;
        const enabled = appSettings.homeHoverPreview !== false;
        btn.setAttribute?.('aria-pressed', String(enabled));
        btn.classList?.toggle?.('is-active', enabled);
        btn.setAttribute?.('title', enabled ? 'Disable hover preview cards' : 'Enable hover preview cards');
        btn.textContent = enabled ? 'Preview: On' : 'Preview: Off';
    }

    function buildHoverPreviewHtml(manga, { scoresLoading = false, scoresEmpty = false, synopsisLoading = false } = {}) {
        const cover = resolveAssetUrl(manga.thumbnailUrl);
        const title = store.escapeHtml(manga.title || 'Untitled');
        const author = store.escapeHtml(manga.author || manga.artist || '');
        const statusRaw = String(manga.status || '').replace(/_/g, ' ').trim();
        const status = statusRaw ? store.escapeHtml(statusRaw.charAt(0).toUpperCase() + statusRaw.slice(1).toLowerCase()) : '';
        const sourceName = store.escapeHtml(manga.source?.displayName || manga.source?.name || '');

        const scores = getMangaReviewScores(manga);
        const scorePills = [];
        if (scores && scores.averageScore !== null) {
            scorePills.push(`<span class="hover-preview-pill is-avg tnum">\u2605 ${scores.averageScore.toFixed(1)}</span>`);
        }
        if (scores?.sites?.anilist?.score) {
            scorePills.push(`<span class="hover-preview-pill tnum">AniList ${scores.sites.anilist.score.toFixed(1)}</span>`);
        }
        if (scores?.sites?.mal?.score) {
            scorePills.push(`<span class="hover-preview-pill tnum">MAL ${scores.sites.mal.score.toFixed(1)}</span>`);
        }
        if (scores?.sites?.mangaupdates?.score) {
            scorePills.push(`<span class="hover-preview-pill tnum">MU ${scores.sites.mangaupdates.score.toFixed(1)}</span>`);
        }
        if (scores?.sites?.mangadex?.score) {
            scorePills.push(`<span class="hover-preview-pill tnum">MD ${scores.sites.mangadex.score.toFixed(1)}</span>`);
        }

        const review = scores?.review;
        const reviewHtml = review?.summary
            ? `<div class="hover-preview-review">
                 <div class="hover-preview-review-meta">
                   <span>${store.escapeHtml(review.source || 'AniList')} Review${review.author ? ` · ${store.escapeHtml(review.author)}` : ''}</span>
                   ${review.rating ? `<span class="tnum">${store.escapeHtml(String(review.rating))}/100</span>` : ''}
                 </div>
                 <p class="hover-preview-review-text">${store.escapeHtml(review.summary)}</p>
               </div>`
            : '';

        const latestBadge = getLatestChapterBadgeInfo(manga, { showUnreadBadge: true });
        const latestTs = toEpochMs(manga.latestUploadedChapter?.uploadDate);
        const updatedRel = latestTs > 0 ? store.formatRelativeTime(latestTs) : '';
        const unreadCount = Math.max(0, Number(manga.unreadCount) || 0);
        const progressLabel = unreadCount > 0 ? `${unreadCount} unread` : (latestBadge ? 'All read' : '');
        const chapterLine = latestBadge
            ? `${latestBadge.label}${updatedRel ? ` · Updated ${updatedRel}` : ''}`
            : (updatedRel ? `Updated ${updatedRel}` : 'No chapters yet');

        const synopsisKey = manga.sourceId && manga.url ? `${manga.sourceId}|${manga.url}` : String(manga.id);
        const cachedSyn = typeof store.getCachedSynopsis === 'function' ? store.getCachedSynopsis(synopsisKey) : null;
        const rawSynopsis = String(manga.description || cachedSyn?.synopsis || '').trim();
        const synopsisHtml = rawSynopsis
            ? `<p class="hover-preview-synopsis">${store.escapeHtml(rawSynopsis)}</p>`
            : (synopsisLoading ? '<p class="hover-preview-synopsis">Loading synopsis...</p>' : '');

        const topTags = getAllMangaTags(manga).slice(0, 4);
        const tagsHtml = topTags.length > 0
            ? `<div class="hover-preview-tags">${topTags.map((t) => `<span class="hover-preview-tag">${store.escapeHtml(t)}</span>`).join('')}</div>`
            : '';

        const resumeChapterId = manga.lastReadChapter?.id || manga.latestUploadedChapter?.id || null;
        const resumeLabel = manga.lastReadChapter?.id ? 'Continue' : 'Start Reading';

        return `
          <div class="hover-preview-head">
            ${cover
                ? `<img class="hover-preview-cover" src="${store.escapeHtml(cover)}" alt="" loading="eager"/>`
                : `<div class="hover-preview-cover"></div>`}
            <div class="hover-preview-meta">
              <div class="hover-preview-title">${title}</div>
              ${author ? `<div class="hover-preview-sub">${author}</div>` : ''}
              <div class="hover-preview-pills">
                ${status ? `<span class="hover-preview-pill">${status}</span>` : ''}
                ${sourceName ? `<span class="hover-preview-pill">${sourceName}</span>` : ''}
              </div>
            </div>
          </div>
          ${scorePills.length > 0
              ? `<div class="hover-preview-scores">${scorePills.join('')}</div>`
              : (scoresLoading
                  ? '<div class="hover-preview-scores-loading">Loading review scores...</div>'
                  : (scores !== null || scoresEmpty
                      ? '<div class="hover-preview-scores-empty">No review scores found</div>'
                      : ''))}
          ${reviewHtml}
          <div class="hover-preview-chapter tnum">
            <span>${store.escapeHtml(chapterLine)}</span>
            ${progressLabel ? `<span class="hover-preview-chapter-muted">${store.escapeHtml(progressLabel)}</span>` : ''}
          </div>
          ${synopsisHtml}
          ${tagsHtml}
          <div class="hover-preview-actions">
            ${resumeChapterId ? `<a class="btn-primary" data-hover-read href="#reader/${encodeURIComponent(manga.id)}/${encodeURIComponent(resumeChapterId)}">${resumeLabel}</a>` : ''}
            <a class="btn-secondary" data-hover-details href="#manga/${encodeURIComponent(manga.id)}">Open Details</a>
          </div>
        `;
    }

    function positionHoverPreview(pop, anchorEl) {
        if (!pop || !pop.style) return;
        const vw = Number(globalThis.innerWidth) || 1280;
        const vh = Number(globalThis.innerHeight) || 720;
        const rect = typeof anchorEl?.getBoundingClientRect === 'function'
            ? anchorEl.getBoundingClientRect()
            : { left: 120, right: 280, top: 120, bottom: 340 };
        const pw = Number(pop.offsetWidth) || 380;
        const ph = Number(pop.offsetHeight) || 320;
        let left = rect.right + 12;
        if (left + pw + 12 > vw) {
            left = rect.left - pw - 12;
        }
        if (left < 12) {
            left = Math.max(12, Math.min(vw - pw - 12, rect.left));
        }
        const top = Math.max(12, Math.min(vh - ph - 12, rect.top));
        pop.style.left = `${Math.round(left)}px`;
        pop.style.top = `${Math.round(top)}px`;
    }

    function openHoverPreview(cardEl, mangaId) {
        if (destroyed || !appSettings.homeHoverPreview || selectionMode || activeContextMenuEl) return;
        if (typeof document === 'undefined' || !document.createElement) return;
        if (!getVisibleIdSet().has(mangaId)) return;
        const manga = mangas.find((m) => Number(m.id) === mangaId);
        if (!manga) return;

        closeHoverPreview();
        const myToken = ++hoverToken;
        hoverMangaId = mangaId;
        hoverAnchorEl = cardEl;

        const existingScores = getMangaReviewScores(manga);
        const needsScoreFetch = vaultAvailable && (!existingScores || !existingScores.reviewFetched);
        const synopsisKey = manga.sourceId && manga.url ? `${manga.sourceId}|${manga.url}` : String(manga.id);
        const cachedSyn = typeof store.getCachedSynopsis === 'function' ? store.getCachedSynopsis(synopsisKey) : null;
        const needsSynopsisFetch = vaultAvailable && !String(manga.description || cachedSyn?.synopsis || '').trim();
        const hoverState = {
            scoresLoading: needsScoreFetch,
            scoresEmpty: false,
            synopsisLoading: needsSynopsisFetch,
        };

        const renderActiveHover = () => {
            if (destroyed || myToken !== hoverToken || hoverMangaId !== mangaId || !hoverPreviewEl) return;
            if (!vaultAvailable || !getVisibleIdSet().has(mangaId)) {
                closeHoverPreview();
                return;
            }
            hoverPreviewEl.innerHTML = buildHoverPreviewHtml(manga, hoverState);
            positionHoverPreview(hoverPreviewEl, hoverAnchorEl);
        };

        const pop = document.createElement('div');
        pop.className = 'home-hover-preview';
        pop.id = 'home-hover-preview';
        pop.setAttribute('role', 'dialog');
        pop.setAttribute('aria-label', `${manga.title || 'Series'} preview`);
        pop.innerHTML = buildHoverPreviewHtml(manga, hoverState);

        pop.addEventListener?.('mouseenter', () => {
            if (hoverCloseTimer !== null) {
                clearTimeout(hoverCloseTimer);
                hoverCloseTimer = null;
            }
        });
        pop.addEventListener?.('mouseleave', () => {
            scheduleCloseHoverPreview();
        });
        pop.addEventListener?.('click', (ev) => {
            if (ev.target?.closest?.('a')) {
                closeHoverPreview();
            }
        });

        const host = document.body || container;
        host.appendChild(pop);
        hoverPreviewEl = pop;
        positionHoverPreview(pop, cardEl);

        if (vaultAvailable && needsScoreFetch && getVisibleIdSet().has(mangaId)) {
            void fetchAndCacheMangaScores(manga, {
                includeReview: true,
                saveMeta: true,
                allowSharedCache: canUseSharedScoreCache(manga),
                timeoutMs: 12000,
            }).then((res) => {
                hoverState.scoresLoading = false;
                if (!res?.ok && !res?.offline && !getMangaReviewScores(manga)) {
                    hoverState.scoresEmpty = true;
                }
                renderActiveHover();
                const patched = patchMangaCardScoreBadge(mangaId);
                if ((!patched || isReviewSortKey(sortBy)) && !destroyed && myToken === hoverToken) {
                    updateGrid();
                }
            }).catch(() => {
                hoverState.scoresLoading = false;
                if (!getMangaReviewScores(manga)) {
                    hoverState.scoresEmpty = true;
                }
                renderActiveHover();
            });
        }

        if (vaultAvailable && needsSynopsisFetch && getVisibleIdSet().has(mangaId) && typeof synopsisBridge?.lookup === 'function') {
            const { malId, muId } = extractTrackerIdsFromRecords(manga);
            void synopsisBridge.lookup(manga.title || '', { malId, muId }).then((res) => {
                hoverState.synopsisLoading = false;
                const text = String(res?.synopsis || '').trim();
                if (res?.ok && text && vaultAvailable && getVisibleIdSet().has(mangaId)) {
                    store.setCachedSynopsis?.(synopsisKey, { synopsis: text, source: res.source || '' });
                }
                renderActiveHover();
            }).catch(() => {
                hoverState.synopsisLoading = false;
                renderActiveHover();
            });
        }
    }

    function scheduleOpenHoverPreview(cardEl, mangaId) {
        if (!appSettings.homeHoverPreview || selectionMode || activeContextMenuEl) return;
        if (hoverCloseTimer !== null) {
            clearTimeout(hoverCloseTimer);
            hoverCloseTimer = null;
        }
        if (hoverMangaId === mangaId && hoverPreviewEl) return;
        if (hoverOpenTimer !== null) {
            clearTimeout(hoverOpenTimer);
        }
        hoverOpenTimer = setTimeout(() => {
            hoverOpenTimer = null;
            openHoverPreview(cardEl, mangaId);
        }, 280);
    }

    function scheduleCloseHoverPreview() {
        if (hoverOpenTimer !== null) {
            clearTimeout(hoverOpenTimer);
            hoverOpenTimer = null;
        }
        if (hoverCloseTimer !== null) {
            clearTimeout(hoverCloseTimer);
        }
        hoverCloseTimer = setTimeout(() => {
            hoverCloseTimer = null;
            closeHoverPreview();
        }, 180);
    }

    function updateGrid() {
        const gridEl = container.querySelector('#home-grid-container');
        if (!gridEl) return;
        const list = getFilteredAndSorted();
        updateSmartShelfButtonStates(list.length);
        updateScoresBar();
        if (list.length === 0) {
            const visibleCount = getVisibleLibrary().length;
            const downloadedEmpty = appSettings.downloadedOnly && getBaseLibrary().length === 0;
            const hasTagFilter = includedTags.size > 0 || excludedTags.size > 0;
            const q = sourceQuery();
            gridEl.innerHTML = downloadedEmpty
                ? `
                  <div class="empty-state" style="padding:48px 16px;">
                    <h3 style="margin:0 0 6px;font-size:17px;font-weight:600;">No downloaded series</h3>
                    <p style="margin:0 0 14px;color:var(--ink-muted);font-size:14px;">Downloaded Only is active, and none of your ${visibleCount} library series have local downloads.</p>
                    <button type="button" class="btn-secondary" id="home-disable-dl-only">Turn off Downloaded Only</button>
                  </div>`
                : `
                  <div class="empty-state" style="padding:48px 16px;">
                    <h3 style="margin:0 0 6px;font-size:17px;font-weight:600;">${q ? 'Not in your library' : 'No matching titles'}</h3>
                    <p style="margin:0 0 14px;color:var(--ink-muted);font-size:14px;">${q ? 'Search your sources to find it and add it.' : (hasTagFilter ? 'Try clearing or changing your tag filters.' : 'Try a different shelf or search term.')}</p>
                    <div style="display:flex;gap:8px;flex-wrap:wrap;justify-content:center;">
                      ${q ? `<button type="button" class="btn-primary" id="home-grid-find">Search Sources</button>` : ''}
                      <button type="button" class="btn-secondary" id="home-reset-filters">Reset filters</button>
                    </div>
                  </div>`;
            gridEl.querySelector('#home-disable-dl-only')?.addEventListener('click', () => {
                if (typeof store.setAppSettings === 'function') {
                    store.setAppSettings({ downloadedOnly: false });
                }
            });
            gridEl.querySelector('#home-grid-find')?.addEventListener('click', searchSources);
            gridEl.querySelector('#home-reset-filters')?.addEventListener('click', () => {
                activeCategoryId = 'all';
                includedTags.clear();
                excludedTags.clear();
                updateToolbarToggles();
                updateActiveTagsStrip();
                updateTagPanel();
                applyShelf(null);
            });
            return;
        }
        const densityClass = `density-${appSettings.libraryGridColumns}`;
        gridEl.innerHTML = `<div class="manga-grid ${densityClass}">${list.map((m) => renderMangaCard(m, appSettings, {
            selectionMode,
            isSelected: selectedIds.has(Number(m.id)),
            sortBy,
        })).join('')}</div>`;
    }

    function updateChips() {
        const row = container.querySelector('#home-chip-row');
        if (!row) return;
        row.querySelectorAll('.chip').forEach((btn) => {
            const selected = btn.dataset.catId === String(activeCategoryId);
            btn.classList.toggle('active', selected);
            btn.setAttribute('aria-pressed', String(selected));
        });
    }

    function applyShelf(shelf) {
        const prevShelf = activeShelf;
        activeShelf = shelf;
        if (shelf) {
            activeCategoryId = 'all';
            if (shelf.sortBy && VALID_SORTS.has(shelf.sortBy)) {
                sortBy = shelf.sortBy;
                sortDir = normalizeSortDir(shelf.sortDir, shelf.sortBy);
                updateSortControls();
            } else if (prevShelf?.sortBy && VALID_SORTS.has(prevShelf.sortBy)) {
                const nextSession = typeof store.getSessionLibrarySort === 'function' ? store.getSessionLibrarySort() : null;
                if (nextSession && VALID_SORTS.has(nextSession.sortBy)) {
                    sortBy = nextSession.sortBy;
                    sortDir = normalizeSortDir(nextSession.sortDir, sortBy);
                } else {
                    sortBy = appSettings.libraryDefaultSort;
                    sortDir = defaultSortDirection(sortBy);
                }
                updateSortControls();
            }
        } else if (prevShelf?.sortBy && VALID_SORTS.has(prevShelf.sortBy)) {
            const nextSession = typeof store.getSessionLibrarySort === 'function' ? store.getSessionLibrarySort() : null;
            if (nextSession && VALID_SORTS.has(nextSession.sortBy)) {
                sortBy = nextSession.sortBy;
                sortDir = normalizeSortDir(nextSession.sortDir, sortBy);
            } else {
                sortBy = appSettings.libraryDefaultSort;
                sortDir = defaultSortDirection(sortBy);
            }
            updateSortControls();
        }
        searchQuery = shelf?.query ?? '';
        const input = container.querySelector('#home-search');
        if (input) input.value = searchQuery;
        updateChips();
        updateSmartShelves();
        updateFindRow();
        updateGrid();
    }

    function canSaveShelves() {
        return vaultAvailable && !vaultState.isUnlocked;
    }

    function persistShelves(next) {
        if (destroyed || !canSaveShelves()) return false;
        if (!writeSmartShelves(next)) {
            store.showToast('Could not save smart shelves on this PC.', 'error');
            return false;
        }
        smart = next;
        return true;
    }

    function updateSmartShelves() {
        updateShelfChips();
        updateShelfEditor();
    }

    function updateShelfChips() {
        const row = container.querySelector('#smart-shelf-row');
        if (!row) return;
        if (!vaultAvailable) {
            row.innerHTML = '';
            row.hidden = true;
            return;
        }
        const base = getBaseLibrary();
        const shelves = smart.autoOrganize ? [...PROGRESS_SHELVES, ...smart.shelves] : smart.shelves;
        row.hidden = shelves.length === 0;
        row.innerHTML = shelves.map((shelf, i) => {
            const name = store.escapeHtml(shelf.name);
            const pressed = activeShelf === shelf;
            const count = base.filter(compileShelfQuery(shelf.query).matches).length;
            return `<button type="button" class="chip${pressed ? ' active' : ''}" data-smart-index="${i}"
                aria-pressed="${pressed}" title="${name}: ${store.escapeHtml(shelf.query)}">
                <span class="smart-shelf-name">${name}</span><span class="tnum">${count}</span></button>`;
        }).join('');
        row.querySelectorAll('[data-smart-index]').forEach((chip) => {
            chip.addEventListener('click', () => {
                if (destroyed || !vaultAvailable) return;
                const index = chip.dataset.smartIndex;
                const shelf = shelves[index];
                applyShelf(activeShelf === shelf ? null : shelf);
                row.querySelector(`[data-smart-index="${index}"]`)?.focus({ preventScroll: true });
            });
        });
    }

    function updateShelfEditor() {
        const panel = container.querySelector('#smart-shelf-editor');
        if (!panel) return;
        const toggle = container.querySelector('#smart-shelf-toggle');
        toggle?.setAttribute('aria-expanded', String(editorOpen));
        panel.hidden = !editorOpen;
        if (!editorOpen) {
            panel.innerHTML = '';
            return;
        }
        if (!canSaveShelves()) {
            panel.textContent = vaultAvailable ? 'Lock Vault to save shelves.' : 'Vault unavailable. Saving paused.';
            return;
        }
        const editing = smart.shelves.includes(activeShelf);
        const initialQuery = editing ? activeShelf.query : searchQuery;
        const { rules, hasCustomText } = parseSmartShelfRules(initialQuery);
        const baseLibrary = getBaseLibrary();
        const tagOptions = getTagCounts(baseLibrary);
        const renderTagOptions = (selectedKey, defaultLabel) => {
            const seen = new Set();
            const items = [`<option value="">${store.escapeHtml(defaultLabel)}</option>`];
            for (const entry of tagOptions) {
                const key = String(entry.key || '').toLowerCase();
                if (!key || seen.has(key)) continue;
                seen.add(key);
                const selected = key === selectedKey ? ' selected' : '';
                items.push(`<option value="${store.escapeHtml(key)}"${selected}>${store.escapeHtml(entry.label)} (${entry.count})</option>`);
            }
            if (selectedKey && !seen.has(selectedKey)) {
                items.push(`<option value="${store.escapeHtml(selectedKey)}" selected>${store.escapeHtml(selectedKey)}</option>`);
            }
            return items.join('');
        };
        const previewCount = (q) => {
            const trimmed = String(q || '').trim();
            if (!trimmed) return baseLibrary.length;
            const { matches } = compileShelfQuery(trimmed);
            return baseLibrary.filter(matches).length;
        };
        const initialPreviewText = `Matches ${previewCount(initialQuery)} series in your library`;

        panel.innerHTML = `
          <div class="smart-shelf-controls">
            <label class="smart-shelf-switch">
              <input type="checkbox" class="switch" role="switch" id="smart-shelf-auto"${smart.autoOrganize ? ' checked' : ''}/>
              Auto-organize
            </label>
            <span>On this PC only</span>
            ${activeShelf ? '<button type="button" class="btn-ghost" id="smart-shelf-clear">Clear shelf</button>' : ''}
          </div>
          <form class="smart-shelf-form" id="smart-shelf-form" autocomplete="off">
            <div class="smart-shelf-controls">
              <input class="input-field" id="smart-shelf-name" aria-label="Shelf name" placeholder="e.g. Binge Fantasy"
                  required maxlength="80" value="${editing ? store.escapeHtml(activeShelf.name) : ''}"/>
              <span class="smart-shelf-preview tnum" id="smart-shelf-preview" aria-live="polite">${store.escapeHtml(initialPreviewText)}</span>
              <button class="btn-primary" type="submit">${editing ? 'Save changes' : 'Save shelf'}</button>
              ${editing ? '<button type="button" class="btn-ghost" id="smart-shelf-delete">Delete</button>' : ''}
            </div>
            <div class="smart-shelf-builder-grid">
              <label class="smart-shelf-field">
                <span>Progress</span>
                <select class="settings-select" id="smart-shelf-progress">
                  <option value="">Any</option>
                  <option value="planned"${rules.progress === 'planned' ? ' selected' : ''}>Plan to read</option>
                  <option value="reading"${rules.progress === 'reading' ? ' selected' : ''}>Reading</option>
                  <option value="caughtup"${rules.progress === 'caughtup' ? ' selected' : ''}>Caught up</option>
                  <option value="completed"${rules.progress === 'completed' ? ' selected' : ''}>Completed</option>
                </select>
              </label>
              <label class="smart-shelf-field">
                <span>Series status</span>
                <select class="settings-select" id="smart-shelf-status">
                  <option value="">Any</option>
                  <option value="ongoing"${rules.status === 'ongoing' ? ' selected' : ''}>Ongoing</option>
                  <option value="completed"${rules.status === 'completed' ? ' selected' : ''}>Completed</option>
                  <option value="on_hiatus"${rules.status === 'on_hiatus' ? ' selected' : ''}>On Hiatus</option>
                </select>
              </label>
              <label class="smart-shelf-field">
                <span>Unread</span>
                <select class="settings-select" id="smart-shelf-unread">
                  <option value="">Any</option>
                  <option value=">=1"${rules.unread === '>=1' ? ' selected' : ''}>Has unread (1+)</option>
                  <option value=">=5"${rules.unread === '>=5' ? ' selected' : ''}>5+ unread</option>
                  <option value=">=10"${rules.unread === '>=10' ? ' selected' : ''}>10+ unread</option>
                  <option value="=0"${rules.unread === '=0' ? ' selected' : ''}>All read (0)</option>
                </select>
              </label>
              <label class="smart-shelf-field">
                <span>Has tag / genre</span>
                <select class="settings-select" id="smart-shelf-include-tag">
                  ${renderTagOptions(rules.includeTag, 'Any')}
                </select>
              </label>
              <label class="smart-shelf-field">
                <span>Exclude tag</span>
                <select class="settings-select" id="smart-shelf-exclude-tag">
                  ${renderTagOptions(rules.excludeTag, 'None')}
                </select>
              </label>
              <label class="smart-shelf-field">
                <span>Added</span>
                <select class="settings-select" id="smart-shelf-added">
                  <option value="">Any time</option>
                  <option value="7d"${rules.added === '7d' ? ' selected' : ''}>Last 7 days</option>
                  <option value="30d"${rules.added === '30d' ? ' selected' : ''}>Last 30 days</option>
                </select>
              </label>
              <label class="smart-shelf-field">
                <span>Default sort</span>
                <select class="settings-select" id="smart-shelf-sort">
                  <option value="">Use Home sort</option>
                  ${SORT_OPTIONS.map((opt) => `<option value="${opt.value}"${editing && activeShelf.sortBy === opt.value ? ' selected' : ''}>${store.escapeHtml(opt.label)}</option>`).join('')}
                </select>
              </label>
              <label class="smart-shelf-field">
                <span>Sort direction</span>
                <select class="settings-select" id="smart-shelf-sort-dir">
                  <option value="desc"${editing && activeShelf.sortDir === 'desc' ? ' selected' : ''}>Descending</option>
                  <option value="asc"${editing && activeShelf.sortDir === 'asc' ? ' selected' : ''}>Ascending</option>
                </select>
              </label>
            </div>
            <div class="smart-shelf-toggles">
              <label class="smart-shelf-checkbox">
                <input type="checkbox" id="smart-shelf-downloaded"${rules.downloaded ? ' checked' : ''}/>
                <span>Downloaded only</span>
              </label>
              <label class="smart-shelf-checkbox">
                <input type="checkbox" id="smart-shelf-bookmarked"${rules.bookmarked ? ' checked' : ''}/>
                <span>Bookmarked only</span>
              </label>
            </div>
            <details class="smart-shelf-advanced smart-shelf-help"${hasCustomText ? ' open' : ''}>
              <summary>Advanced rule (optional)</summary>
              <input class="input-field" id="smart-shelf-query" aria-label="Shelf query" placeholder="genre:fantasy unread:>=10"
                  value="${store.escapeHtml(initialQuery)}"/>
              <p>title:"Blue Sky" author:"A. Lee" -genre:horror artist:Kim source:Local</p>
              <p>status:completed unread:&gt;=10 downloaded:true bookmarked:false added:7d</p>
              <p>progress:planned, progress:reading, progress:caughtup, progress:completed</p>
            </details>
          </form>`;

        const updatePreview = (q) => {
            const previewEl = panel.querySelector('#smart-shelf-preview');
            if (previewEl) {
                previewEl.textContent = `Matches ${previewCount(q)} series in your library`;
            }
        };
        const syncQueryFromControls = () => {
            const nextQuery = buildSmartShelfQuery({
                progress: panel.querySelector('#smart-shelf-progress')?.value || '',
                status: panel.querySelector('#smart-shelf-status')?.value || '',
                unread: panel.querySelector('#smart-shelf-unread')?.value || '',
                includeTag: panel.querySelector('#smart-shelf-include-tag')?.value || '',
                excludeTag: panel.querySelector('#smart-shelf-exclude-tag')?.value || '',
                added: panel.querySelector('#smart-shelf-added')?.value || '',
                downloaded: Boolean(panel.querySelector('#smart-shelf-downloaded')?.checked),
                bookmarked: Boolean(panel.querySelector('#smart-shelf-bookmarked')?.checked),
            });
            const queryInput = panel.querySelector('#smart-shelf-query');
            if (queryInput) queryInput.value = nextQuery;
            updatePreview(nextQuery);
        };
        for (const controlId of [
            '#smart-shelf-progress',
            '#smart-shelf-status',
            '#smart-shelf-unread',
            '#smart-shelf-include-tag',
            '#smart-shelf-exclude-tag',
            '#smart-shelf-added',
            '#smart-shelf-downloaded',
            '#smart-shelf-bookmarked',
        ]) {
            panel.querySelector(controlId)?.addEventListener('change', syncQueryFromControls);
        }
        panel.querySelector('#smart-shelf-query')?.addEventListener('input', (event) => {
            updatePreview(event.target?.value || '');
        });
        panel.querySelector('#smart-shelf-auto')?.addEventListener('change', (event) => {
            if (!persistShelves({ ...smart, autoOrganize: event.target.checked })) {
                event.target.checked = smart.autoOrganize;
                return;
            }
            if (!smart.autoOrganize && PROGRESS_SHELVES.includes(activeShelf)) applyShelf(null);
            else updateShelfChips();
            panel.querySelector('#smart-shelf-auto')?.focus();
        });
        panel.querySelector('#smart-shelf-clear')?.addEventListener('click', () => {
            applyShelf(null);
            panel.querySelector('#smart-shelf-name')?.focus();
        });
        panel.querySelector('#smart-shelf-form')?.addEventListener('submit', (event) => {
            event.preventDefault();
            const name = panel.querySelector('#smart-shelf-name').value.trim();
            const query = panel.querySelector('#smart-shelf-query').value.trim();
            if (!name) {
                store.showToast('Enter a shelf name.', 'error');
                return;
            }
            if (!query) {
                store.showToast('Pick at least one filter for this shelf.', 'error');
                return;
            }
            const taken = smart.shelves.some((s) =>
                s !== activeShelf && s.name.toLowerCase() === name.toLowerCase());
            if (taken) {
                store.showToast('Choose another shelf name.', 'error');
                return;
            }
            const shelf = { name, query };
            const chosenSort = panel.querySelector('#smart-shelf-sort')?.value || '';
            if (chosenSort && VALID_SORTS.has(chosenSort)) {
                const chosenDir = panel.querySelector('#smart-shelf-sort-dir')?.value;
                shelf.sortBy = chosenSort;
                shelf.sortDir = normalizeSortDir(chosenDir, chosenSort);
            }
            const shelves = smart.shelves.filter((s) => s !== activeShelf);
            shelves.push(shelf);
            shelves.sort((a, b) => a.name.localeCompare(b.name));
            if (!persistShelves({ ...smart, shelves })) return;
            editorOpen = false;
            applyShelf(shelf);
            toggle?.focus();
        });
        panel.querySelector('#smart-shelf-delete')?.addEventListener('click', (event) => {
            const button = event.currentTarget;
            if (!button.dataset.confirm) {
                button.dataset.confirm = 'yes';
                button.textContent = 'Confirm delete';
                return;
            }
            const shelves = smart.shelves.filter((s) => s !== activeShelf);
            if (!persistShelves({ ...smart, shelves })) return;
            applyShelf(null);
            panel.querySelector('#smart-shelf-name')?.focus();
        });
    }

    function renderFull() {
        if (destroyed) return;
        closeContextMenu();
        const visibleLibrary = getVisibleLibrary();
        const homeVaultBtnHtml = renderHomeVaultButton();

        if (visibleLibrary.length === 0) {
            container.innerHTML = `
              <div class="page-header" style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;">
                <h1 style="margin:0;">Home</h1>
                <div class="home-toolbar-actions">
                  ${renderHomeSyncButton()}
                  ${homeVaultBtnHtml}
                </div>
              </div>
              ${renderEmptyLibrary()}`;
            bindHomeSyncButton();
            bindHomeVaultButton();
            return;
        }

        const baseList = getBaseLibrary();
        const continueManga = getContinueReadingManga(baseList);
        const visibleCats = filterCategoriesByVault(categories, vaultState)
            .filter((c) => c && (getCategoryCount(c.id, baseList) > 0 || Number(c.id) !== 0))
            .sort((a, b) => (Number(a.order) || 0) - (Number(b.order) || 0));

        const chipsHtml = [
            `<button type="button" class="chip" data-cat-id="all">All <span class="tnum">${baseList.length}</span></button>`,
            ...visibleCats.map((c) => {
                const count = getCategoryCount(c.id, baseList);
                const name = store.escapeHtml(c.name || 'Shelf');
                return `<button type="button" class="chip" data-cat-id="${store.escapeHtml(String(c.id))}" title="${name}"><span class="shelf-name">${name}</span><span class="tnum">${count}</span></button>`;
            }),
        ].join('');

        const dlOnlyNote = appSettings.downloadedOnly
            ? `<div class="tnum" style="font-size:12px;color:var(--ink-muted);margin-bottom:10px;">Showing ${baseList.length} downloaded series of ${visibleLibrary.length} total.</div>`
            : '';

        container.innerHTML = `
          <div class="page-header home-toolbar">
              <h1>Home</h1>
              <label class="library-search">
                ${SEARCH_ICON}
                <input id="home-search" class="search-input" type="search" autocomplete="off" placeholder="Search library or find new manga" value="${store.escapeHtml(searchQuery)}" aria-label="Search library. Enter searches sources for plain text." aria-keyshortcuts="Control+k Meta+k /"/>
                <kbd aria-hidden="true">Ctrl K</kbd>
              </label>
              <div class="home-sort-group">
                <select id="home-sort" class="settings-select" aria-label="Sort library">
                  ${SORT_OPTIONS.map((opt) => `<option value="${opt.value}"${sortBy === opt.value ? ' selected' : ''}>${store.escapeHtml(opt.label)}</option>`).join('')}
                </select>
                <button type="button" class="home-sort-dir-btn" id="home-sort-dir" data-sort-dir="${sortDir}" aria-label="${sortDir === 'asc' ? 'Sort ascending (click to reverse)' : 'Sort descending (click to reverse)'}" title="${sortDir === 'asc' ? 'Sort ascending (click to reverse)' : 'Sort descending (click to reverse)'}">${sortDir === 'asc' ? SORT_ASC_ICON : SORT_DESC_ICON}</button>
              </div>
              <div class="home-toolbar-actions">
                <button type="button" class="btn-secondary" id="home-tags-toggle" aria-controls="home-tag-panel" aria-expanded="${tagPanelOpen}">Tags</button>
                <button type="button" class="btn-secondary" id="home-select-toggle" aria-pressed="${selectionMode}">${selectionMode ? 'Done' : 'Select'}</button>
                ${renderHomeSyncButton()}
                ${homeVaultBtnHtml}
              </div>
          </div>

          <div id="home-find-row" class="home-find-row" aria-live="polite"></div>

          <div id="home-tag-panel" class="tag-panel" hidden></div>
          <div id="home-active-tags" class="chip-row active-tag-strip" aria-label="Active tag filters" hidden></div>

          ${appSettings.showContinueReading !== false && continueManga ? renderContinueHero(continueManga) : ''}

          <div class="library-options">
            <div class="chip-row" id="home-chip-row" role="group" aria-label="Shelves">${chipsHtml}</div>
            <div class="smart-shelf-actions">
              <button type="button" class="btn-ghost" id="smart-shelf-toggle"
                  aria-controls="smart-shelf-editor" aria-expanded="false">Smart shelves</button>
              <button type="button" class="btn-ghost" id="smart-shelf-random">Random</button>
              <button type="button" class="btn-ghost home-preview-toggle${appSettings.homeHoverPreview ? ' is-active' : ''}" id="home-hover-preview-toggle" aria-pressed="${appSettings.homeHoverPreview}" title="${appSettings.homeHoverPreview ? 'Disable hover preview cards' : 'Enable hover preview cards'}">${appSettings.homeHoverPreview ? 'Preview: On' : 'Preview: Off'}</button>
            </div>
            ${renderDensityControls(appSettings.libraryGridColumns)}
          </div>
          <div class="chip-row smart-shelf-row" id="smart-shelf-row" role="group" aria-label="Smart shelves" hidden></div>
          <div class="smart-shelf-editor" id="smart-shelf-editor" hidden></div>

          <div id="home-selection-bar" class="selection-bar" role="region" aria-label="Bulk selection actions" hidden></div>
          <div id="home-scores-bar" class="home-scores-bar" role="region" aria-label="Review score lookup" hidden></div>

          ${dlOnlyNote}

          <div id="home-grid-container"></div>
        `;

        container.querySelector('[data-resume-manga]')?.addEventListener('click', (e) => {
            const btn = e.currentTarget;
            store.navigate(`#reader/${btn.dataset.resumeManga}/${btn.dataset.resumeChapter}`);
        });

        container.querySelector('#home-search')?.addEventListener('input', (e) => {
            searchQuery = e.target.value || '';
            if (activeShelf || editorOpen) {
                activeShelf = null;
                editorOpen = false;
                updateSmartShelves();
            }
            updateFindRow();
            updateGrid();
        });
        container.querySelector('#home-tags-toggle')?.addEventListener('click', () => {
            tagPanelOpen = !tagPanelOpen;
            updateToolbarToggles();
            updateTagPanel();
        });
        container.querySelector('#home-select-toggle')?.addEventListener('click', () => {
            selectionMode = !selectionMode;
            if (selectionMode) {
                closeHoverPreview();
            } else {
                selectedIds = new Set();
                lastSelectedId = null;
            }
            updateToolbarToggles();
            updateSelectionBar();
            updateGrid();
        });
        container.querySelector('#home-hover-preview-toggle')?.addEventListener('click', () => {
            const next = !appSettings.homeHoverPreview;
            appSettings = { ...appSettings, homeHoverPreview: next };
            if (!next) closeHoverPreview();
            updateHoverPreviewToggle();
            if (typeof store.setAppSettings === 'function') {
                store.setAppSettings({ homeHoverPreview: next });
            }
        });
        const shelfToggle = container.querySelector('#smart-shelf-toggle');
        shelfToggle?.addEventListener('click', async () => {
            if (destroyed) return;
            if (!vaultAvailable) {
                const ok = await ensureVaultAvailable();
                if (!ok || destroyed) return;
            }
            editorOpen = !editorOpen;
            updateShelfEditor();
        });
        container.querySelector('#smart-shelf-random')?.addEventListener('click', async () => {
            if (destroyed) return;
            if (!vaultAvailable) {
                const ok = await ensureVaultAvailable();
                if (!ok || destroyed) return;
            }
            const list = getFilteredAndSorted();
            if (!list.length) return;
            const pick = list[Math.floor(Math.random() * list.length)];
            store.navigate(`#manga/${encodeURIComponent(pick.id)}`);
        });
        container.querySelector('#home-search')?.addEventListener('keydown', (e) => {
            if (e.key !== 'Enter' || e.isComposing) return;
            e.preventDefault();
            searchSources();
        });

        container.querySelector('#home-sort')?.addEventListener('change', (e) => {
            const nextSort = e.target.value || appSettings.libraryDefaultSort || 'lastUpdated';
            sortBy = VALID_SORTS.has(nextSort) ? nextSort : (appSettings.libraryDefaultSort || 'lastUpdated');
            sortDir = defaultSortDirection(sortBy);
            if (typeof store.setSessionLibrarySort === 'function') {
                store.setSessionLibrarySort(sortBy, sortDir);
            }
            updateSortControls();
            updateGrid();
        });
        container.querySelector('#home-sort-dir')?.addEventListener('click', () => {
            sortDir = sortDir === 'asc' ? 'desc' : 'asc';
            if (typeof store.setSessionLibrarySort === 'function') {
                store.setSessionLibrarySort(sortBy, sortDir);
            }
            updateSortControls();
            updateGrid();
        });

        container.querySelector('#home-chip-row')?.addEventListener('click', (e) => {
            const chip = e.target.closest('.chip');
            if (!chip) return;
            activeCategoryId = chip.dataset.catId || 'all';
            if (activeShelf) {
                applyShelf(null);
                return;
            }
            updateChips();
            updateGrid();
        });

        const gridContainer = container.querySelector('#home-grid-container');
        gridContainer?.addEventListener('mouseover', (e) => {
            const card = e.target?.closest?.('.manga-card');
            if (!card) return;
            const hoveredId = Number(card.dataset?.mangaId);
            if (!Number.isFinite(hoveredId)) return;
            scheduleOpenHoverPreview(card, hoveredId);
        });
        gridContainer?.addEventListener('mouseout', (e) => {
            const card = e.target?.closest?.('.manga-card');
            if (!card) return;
            const related = e.relatedTarget;
            if (related && (card.contains?.(related) || hoverPreviewEl?.contains?.(related))) {
                return;
            }
            scheduleCloseHoverPreview();
        });
        gridContainer?.addEventListener('click', (e) => {
            closeHoverPreview();
            if (!selectionMode) return;
            const card = e.target?.closest?.('.manga-card');
            if (!card) return;
            e.preventDefault();
            const clickedId = Number(card.dataset?.mangaId);
            if (!Number.isFinite(clickedId) || !getVisibleIdSet().has(clickedId)) return;
            if (e.shiftKey && lastSelectedId !== null) {
                const orderedIds = getFilteredAndSorted().map((m) => Number(m.id));
                const fromIdx = orderedIds.indexOf(lastSelectedId);
                const toIdx = orderedIds.indexOf(clickedId);
                if (fromIdx >= 0 && toIdx >= 0) {
                    const start = Math.min(fromIdx, toIdx);
                    const end = Math.max(fromIdx, toIdx);
                    for (let i = start; i <= end; i += 1) {
                        selectedIds.add(orderedIds[i]);
                    }
                } else {
                    selectedIds.add(clickedId);
                }
            } else if (selectedIds.has(clickedId)) {
                selectedIds.delete(clickedId);
            } else {
                selectedIds.add(clickedId);
            }
            lastSelectedId = clickedId;
            updateSelectionBar();
            updateGrid();
        });
        gridContainer?.addEventListener('contextmenu', (e) => {
            const card = e.target?.closest?.('.manga-card');
            if (!card) return;
            const clickedId = Number(card.dataset?.mangaId);
            if (!Number.isFinite(clickedId)) return;
            openContextMenu(e, clickedId);
        });

        container.querySelector('.cover-density')?.addEventListener('click', (event) => {
            const density = event.target.closest('[data-density]')?.dataset.density;
            if (!VALID_DENSITIES.has(density) || density === appSettings.libraryGridColumns) return;
            store.setAppSettings({ libraryGridColumns: density });
            container.querySelector(`[data-density="${density}"]`)?.focus({ preventScroll: true });
        });
        bindHomeSyncButton();
        bindHomeVaultButton();
        updateToolbarToggles();
        updateSortControls();
        updateHoverPreviewToggle();
        updateChips();
        updateSmartShelves();
        updateTagPanel();
        updateActiveTagsStrip();
        updateSelectionBar();
        updateFindRow();
        updateGrid();
    }

    async function handleSyncClick() {
        if (syncing || syncChecking || destroyed) return;
        syncChecking = true;
        let status = null;
        try {
            status = await syncBridge.getStatus().catch(() => null);
        } finally {
            syncChecking = false;
        }
        if (destroyed) return;
        syncStatus = status;
        updateSyncButton();
        if (!status?.available) {
            store.showToast('Start the TachiMeowmi desktop app to sync with Android.', 'info');
            return;
        }
        if (!status?.isSignedIn) {
            store.showToast('Sign in to Google Drive Sync first.', 'info');
            store.navigate('#more');
            return;
        }
        if (status?.isBusy) {
            store.showToast('Sync already in progress.', 'info');
            return;
        }
        syncing = true;
        updateSyncButton();
        try {
            const res = await syncBridge.runSync();
            if (destroyed) return;
            if (res?.status) {
                syncStatus = res.status;
            }
            if (res?.ok) {
                if (res?.status?.pendingRemovalReview) {
                    store.showToast('Sync paused: review pending removals under More -> Cloud Sync.', 'info');
                    store.navigate('#more');
                } else {
                    const reloadVaultRevision = vaultRevision;
                    const [libRes, catRes, vaultRes] = await Promise.all([
                        api.getLibrary().catch(() => null),
                        api.getCategories().catch(() => null),
                        vaultBridge.getStatus().catch(() => null),
                    ]);
                    if (destroyed) return;
                    if (libRes !== null) {
                        mangas = Array.isArray(libRes) ? libRes : (libRes?.nodes || []);
                    }
                    if (catRes !== null) {
                        categories = Array.isArray(catRes) ? catRes : (catRes?.nodes || []);
                    }
                    if (reloadVaultRevision === vaultRevision) {
                        if (verifiedVaultStatus(vaultRes)) {
                            vaultAvailable = true;
                            vaultState = vaultRes.vault;
                        } else {
                            vaultAvailable = false;
                            vaultState = { ...vaultState, isUnlocked: false };
                        }
                    }
                    const visibleCats = filterCategoriesByVault(categories, vaultState);
                    if (!visibleCats.some((category) => String(category.id) === String(activeCategoryId))) {
                        activeCategoryId = 'all';
                    }
                    if (!syncStatus?.lastSyncedAt) {
                        const refreshedStatus = await syncBridge.getStatus().catch(() => null);
                        if (!destroyed && refreshedStatus) syncStatus = refreshedStatus;
                    }
                    renderFull();
                    store.showToast('Synced with Google Drive.', 'success');
                }
            } else {
                store.showToast(res?.error || 'Could not sync with Google Drive.', 'error');
            }
        } catch (err) {
            if (!destroyed) {
                store.showToast(err?.message || 'Could not sync with Google Drive.', 'error');
            }
        } finally {
            syncing = false;
            if (!destroyed) updateSyncButton();
        }
    }

    function bindHomeSyncButton() {
        const btn = container.querySelector('#home-sync-btn');
        if (!btn) return;
        btn.addEventListener('click', () => {
            void handleSyncClick();
        });
    }

    function bindHomeVaultButton() {
        const btn = container.querySelector('#home-vault-btn');
        if (!btn || btn.tagName !== 'BUTTON') return;
        btn.addEventListener('click', async () => {
            const action = btn.dataset.vaultAction;
            if (action === 'unlock') {
                openHomeVaultUnlockModal();
                return;
            }
            if (action === 'lock') {
                btn.disabled = true;
                try {
                    const res = await vaultBridge.lock();
                    if (!res?.ok) throw new Error(res?.error || 'Could not lock Vault.');
                    store.showToast('Vault locked.', 'info');
                    dispatchVaultChanged(res.vault);
                } catch (err) {
                    store.showToast(err?.message || 'Could not lock Vault.', 'error');
                    btn.disabled = false;
                }
            }
        });
    }

    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        window.addEventListener('tachimeowmi:settings-changed', onSettingsChanged);
        window.addEventListener('tachimeowmi:vault-changed', onVaultChanged);
        window.addEventListener('keydown', onGlobalKeyDown);
        window.addEventListener('scroll', onGlobalViewportChange, true);
        window.addEventListener('resize', onGlobalViewportChange);
    }
    if (typeof document !== 'undefined' && typeof document.addEventListener === 'function') {
        document.addEventListener('mousedown', onGlobalPointerDown);
    }

    async function hydrateMissingScoresFromSharedCache() {
        const sStatus = await syncStatusPromise;
        if (destroyed || !sStatus || sStatus.available === false) return;
        const currentSettings = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
        if (currentSettings?.incognitoMode) return;
        // Strictly skip shared cache when Vault status is unverified or unlocked.
        if (!vaultAvailable || vaultState?.visibilityVerified === false || vaultState?.isUnlocked) return;

        const visible = getVisibleLibrary();
        if (!visible.length) return;
        const missing = visible.filter((m) => (
            !getMangaReviewScores(m) &&
            typeof m?.title === 'string' &&
            m.title.trim().length > 0
        ));
        if (!missing.length) return;

        const titles = [];
        const seen = new Set();
        for (const m of missing) {
            const t = m.title.trim();
            if (!seen.has(t)) {
                seen.add(t);
                titles.push(t);
            }
        }

        const res = await supabaseBridge.batchLookupScores(titles).catch(() => null);
        if (destroyed || !res?.ok || !res.hits || typeof res.hits !== 'object') return;
        const latestSettings = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
        if (latestSettings?.incognitoMode || !vaultAvailable || vaultState?.isUnlocked) return;

        const visibleSet = getVisibleIdSet();
        let changed = false;
        for (const manga of missing) {
            const id = Number(manga.id);
            if (!visibleSet.has(id)) continue;
            const key = normalizeScoreCacheTitleKey(manga.title);
            const rawHit = key ? res.hits[key] : null;
            if (!rawHit) continue;
            const normalized = normalizeReviewScoresData(rawHit);
            if (!normalized) continue;
            normalized.version = REVIEW_SCORES_SCHEMA_VERSION;
            writeCachedReviewScores(manga, normalized);
            const existingMeta = Array.isArray(manga.meta) ? manga.meta : [];
            manga.meta = [
                ...existingMeta.filter((entry) => entry?.key !== REVIEW_SCORES_META_KEY),
                { key: REVIEW_SCORES_META_KEY, value: JSON.stringify(normalized) },
            ];
            if (patchMangaCardScoreBadge(id)) {
                changed = true;
            }
        }
        if (changed && isReviewSortKey(sortBy) && !destroyed) {
            updateGrid();
        }
    }

    renderFull();
    void hydrateMissingScoresFromSharedCache();

    if (initialVaultOffline && !vaultAvailable && !destroyed) {
        vaultOfflineRetryTimer = setTimeout(() => {
            vaultOfflineRetryTimer = null;
            if (destroyed || vaultAvailable) return;
            void ensureVaultAvailable({ showToast: false });
        }, 1500);
    }

    return () => {
        destroyed = true;
        clearVaultRetryTimer();
        closeContextMenu();
        closeHoverPreview();
        cancelTagFetch();
        cancelScoresFetch();
        if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
            window.removeEventListener('tachimeowmi:settings-changed', onSettingsChanged);
            window.removeEventListener('tachimeowmi:vault-changed', onVaultChanged);
            window.removeEventListener('keydown', onGlobalKeyDown);
            window.removeEventListener('scroll', onGlobalViewportChange, true);
            window.removeEventListener('resize', onGlobalViewportChange);
        }
        if (typeof document !== 'undefined' && typeof document.removeEventListener === 'function') {
            document.removeEventListener('mousedown', onGlobalPointerDown);
        }
    };
}
