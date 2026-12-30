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
        ? `<img class="browse-row-icon" src="${store.escapeHtml(icon)}" alt="" loading="lazy"/>`
        : `<div class="browse-row-icon"></div>`;
}

function renderSourceMangaCard(manga) {
    const cover = resolveAssetUrl(manga.thumbnailUrl);
    const title = store.escapeHtml(manga.title || 'Untitled');
    const inLib = Boolean(manga.inLibrary);
    return `
      <a class="manga-card" href="#manga/${encodeURIComponent(manga.id)}" style="text-decoration:none;color:inherit;min-width:0;">
        <div class="manga-cover-wrap" style="position:relative;aspect-ratio:2/3;border-radius:10px;overflow:hidden;background:var(--surface);">
          ${cover
              ? `<img src="${store.escapeHtml(cover)}" alt="${title}" loading="lazy" style="width:100%;height:100%;object-fit:cover;display:block;${inLib ? 'opacity:0.65;' : ''}"/>`
              : `<div style="width:100%;height:100%;display:flex;align-items:center;justify-content:center;color:var(--ink-muted);font-size:12px;">No Cover</div>`}
          ${inLib
              ? `<span class="badge-unread" style="background:var(--tertiary-container);color:var(--on-tertiary-container);">In Library</span>`
              : ''}
        </div>
        <div class="manga-title">${title}</div>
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
    const boundSearchContainers = new WeakSet();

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

    function bindSearchResultsDelegation(el, { getIsOpen, setOpen, repaint }) {
        if (!el || boundSearchContainers.has(el)) return;
        boundSearchContainers.add(el);
        el.addEventListener('click', (e) => {
            const target = e.target;
            if (!target || typeof target.closest !== 'function') return;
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
            setOpen: (next) => { globalOtherDrawerOpen = Boolean(next); },
            repaint: paintGlobalSearch,
        });

        body.querySelectorAll('[data-open-source]').forEach((row) => {
            row.addEventListener('click', () => {
                openSourceById(row.dataset.openSource);
            });
        });
    }

    function paintGlobalSearch() {
        if (destroyed || selectedSource || activeTab !== 'sources') return;
        const box = container.querySelector('#global-search-results');
        if (box) box.innerHTML = renderGlobalResultsHtml();
        const submitBtn = container.querySelector('#global-search-form button[type="submit"]');
        if (submitBtn) {
            submitBtn.disabled = globalSearching;
            submitBtn.textContent = globalSearching ? 'Searching...' : 'Search All';
        }
        const clearBtn = container.querySelector('#global-search-clear');
        if (clearBtn) clearBtn.hidden = globalResults.length === 0;
    }

    /** Searches every listed source for a title. Home sends its search box here too. */
    async function runGlobalSearch(rawQuery) {
        const qVal = String(rawQuery || '').trim();
        const targets = getListedSources().shown;
        if (!qVal || targets.length === 0) return;
        const seq = ++globalSearchSeq;
        globalSearchQuery = qVal;
        globalSearching = true;
        globalOtherDrawerOpen = null;
        globalResults = targets.map((s) => ({ source: s, status: 'loading', mangas: [], error: null }));
        paintGlobalSearch();

        await Promise.allSettled(targets.map(async (s, i) => {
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
            paintGlobalSearch();
        }));
        if (destroyed || seq !== globalSearchSeq) return;
        globalSearching = false;
        paintGlobalSearch();
    }

    function renderGlobalResultsHtml() {
        return renderSearchResultsMarkup({
            results: globalResults,
            isSearching: globalSearching,
            otherDrawerOpen: globalOtherDrawerOpen,
            getVisibleMangas: filterVisibleSourceMangas,
            preferDisplayName: false,
            renderMatchBlock: (entry, displayName) => `
              <div class="browse-result-block">
                <div class="browse-result-title">${store.escapeHtml(displayName)} <span class="tnum">${entry.visibleMangas.length}</span></div>
                <div class="manga-grid">${entry.visibleMangas.map(renderSourceMangaCard).join('')}</div>
              </div>`,
        });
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
        // Set first, so the search box is drawn already holding what Home sent.
        if (openingQuery) globalSearchQuery = openingQuery;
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
        } else if (openingQuery) {
            // Home sends what was typed in its search box here. Not awaited: results fill in as they arrive.
            void runGlobalSearch(openingQuery);
        }
    }

    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        window.addEventListener('tachimeowmi:settings-changed', onSettingsChanged);
    }

    return () => {
        destroyed = true;
        discoverController?.abort();
        if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
            window.removeEventListener('tachimeowmi:settings-changed', onSettingsChanged);
            window.removeEventListener('tachimeowmi:vault-changed', onVaultChanged);
        }
    };
}
