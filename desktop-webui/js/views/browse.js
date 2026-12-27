import {
    api,
    filterMangasByVault,
    getMangaVaultKey,
    isMangaHiddenByVault,
    resolveAssetUrl,
    vaultBridge,
} from '../graphql.js';
import { store } from '../state.js';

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

export async function renderBrowseView(container, params = {}) {
    let destroyed = false;
    let activeTab = (params?.tab === 'extensions' || params?.tab === 'migrate' || params?.tab === 'sources')
        ? params.tab
        : 'sources';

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
        const apply = (nextVault) => {
            vaultState = nextVault;
            if (migrateManga && isMangaHiddenByVault(migrateManga, vaultState)) {
                migrateManga = null;
                migrateResults = [];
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

    // Extensions tab state
    const initialSettings = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
    let contentFilterMode = ['safe', 'mixed', 'all'].includes(initialSettings?.contentFilterMode)
        ? initialSettings.contentFilterMode
        : 'safe';
    let extFilter = '';
    const rawPrefLang = String(initialSettings?.preferredLanguage || 'all').trim();
    let extLang = rawPrefLang && rawPrefLang.toLowerCase() !== 'all' ? rawPrefLang.toUpperCase() : 'all';

    function matchesContentFilter(ext) {
        const warning = String(ext?.contentWarning || '').toUpperCase();
        if (contentFilterMode === 'all') return true;
        if (contentFilterMode === 'mixed') return warning !== 'NSFW';
        // 'safe': hide NSFW and MIXED
        return warning !== 'NSFW' && warning !== 'MIXED';
    }

    function onSettingsChanged() {
        if (destroyed) return;
        const next = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
        contentFilterMode = ['safe', 'mixed', 'all'].includes(next?.contentFilterMode)
            ? next.contentFilterMode
            : 'safe';
        const nextLang = String(next?.preferredLanguage || 'all').trim();
        extLang = nextLang && nextLang.toLowerCase() !== 'all' ? nextLang.toUpperCase() : 'all';
        if (activeTab === 'extensions') {
            void renderExtensionsTab(false);
        }
    }

    // Migrate tab state
    let migrateSourceId = '';
    let migrateManga = null;
    let migrateQuery = '';
    let migrateResults = [];
    let migrateSearching = false;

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
                if (destroyed) return;
                sources = Array.isArray(res) ? res : (res?.nodes || []);
            } catch (err) {
                body.innerHTML = `<div class="empty-state"><p style="color:var(--ink-muted);">${store.escapeHtml(err?.message || 'Could not load sources.')}</p></div>`;
                return;
            }
        }

        const q = sourceFilter.trim().toLowerCase();
        const filtered = sources.filter((s) => {
            if (!q) return true;
            return `${s.displayName || ''} ${s.name || ''} ${s.lang || ''}`.toLowerCase().includes(q);
        });

        const byLang = new Map();
        for (const s of filtered) {
            const lang = (s.lang || 'other').toUpperCase();
            if (!byLang.has(lang)) byLang.set(lang, []);
            byLang.get(lang).push(s);
        }
        const sortedLangs = Array.from(byLang.entries()).sort((a, b) => a[0].localeCompare(b[0]));

        body.innerHTML = `
          <section class="section-card" style="padding:16px 18px;margin-bottom:16px;">
            <form id="global-search-form" style="display:flex;gap:8px;flex-wrap:wrap;align-items:center;">
              <label style="position:relative;flex:1;min-width:220px;display:flex;align-items:center;">
                <span style="position:absolute;left:12px;display:inline-flex;color:var(--ink-muted);pointer-events:none;">${SEARCH_ICON}</span>
                <input id="global-search-input" class="search-input" type="search" placeholder="Global search across installed sources" value="${store.escapeHtml(globalSearchQuery)}" style="width:100%;padding-left:36px;"/>
              </label>
              <button type="submit" class="btn-primary"${globalSearching ? ' disabled' : ''}>${globalSearching ? 'Searching...' : 'Search All'}</button>
              ${globalResults.length > 0 ? `<button type="button" class="btn-ghost" id="global-search-clear">Clear</button>` : ''}
            </form>
            <div id="global-search-results" style="margin-top:${globalResults.length > 0 || globalSearching ? '14px' : '0'};">
              ${renderGlobalResultsHtml()}
            </div>
          </section>

          <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;margin-bottom:12px;flex-wrap:wrap;">
            <h2 style="margin:0;font-size:16px;font-weight:600;">Installed Sources <span class="tnum" style="color:var(--ink-muted);font-weight:500;">(${filtered.length})</span></h2>
            <input id="source-filter-input" class="search-input" type="search" placeholder="Filter sources" value="${store.escapeHtml(sourceFilter)}" style="min-width:200px;"/>
          </div>

          ${filtered.length === 0
              ? `<div class="empty-state">
                  <h3 style="margin:0 0 6px;font-size:17px;font-weight:600;">No sources installed</h3>
                  <p style="margin:0 0 14px;color:var(--ink-muted);font-size:14px;">Install extensions from the Extensions tab to start browsing.</p>
                  <button type="button" class="btn-primary" id="goto-extensions-btn">Open Extensions</button>
                </div>`
              : sortedLangs.map(([lang, list]) => `
                  <section class="section-card" style="padding:8px 0;margin-bottom:14px;">
                    <div style="padding:8px 16px;font-size:12px;font-weight:600;letter-spacing:0.04em;color:var(--ink-muted);">${store.escapeHtml(lang)}</div>
                    <div class="divider"></div>
                    ${list.map((s, idx) => {
                        const icon = resolveAssetUrl(s.iconUrl);
                        return `
                          <div class="list-row" style="display:flex;align-items:center;gap:12px;padding:10px 16px;cursor:pointer;" data-open-source="${store.escapeHtml(String(s.id))}">
                            ${icon
                                ? `<img src="${store.escapeHtml(icon)}" alt="" loading="lazy" style="width:36px;height:36px;border-radius:8px;object-fit:cover;flex:0 0 auto;background:var(--surface-highest);"/>`
                                : `<div style="width:36px;height:36px;border-radius:8px;background:var(--surface-highest);flex:0 0 auto;"></div>`}
                            <div style="flex:1;min-width:0;">
                              <div style="font-size:14px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${store.escapeHtml(s.displayName || s.name || 'Source')}</div>
                              <div style="font-size:12px;color:var(--ink-muted);">${store.escapeHtml((s.lang || '').toUpperCase())}${s.supportsLatest ? ' · Latest supported' : ''}</div>
                            </div>
                            <button type="button" class="btn-secondary" style="padding:6px 12px;">Browse</button>
                          </div>
                          ${idx < list.length - 1 ? '<div class="divider"></div>' : ''}`;
                    }).join('')}
                  </section>`).join('')}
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

        body.querySelector('#global-search-clear')?.addEventListener('click', () => {
            globalSearchQuery = '';
            globalResults = [];
            renderSourcesTab();
        });

        body.querySelector('#global-search-form')?.addEventListener('submit', async (e) => {
            e.preventDefault();
            const qVal = body.querySelector('#global-search-input')?.value.trim() || '';
            if (!qVal || sources.length === 0) return;
            globalSearchQuery = qVal;
            globalSearching = true;
            globalResults = sources.map((s) => ({ source: s, status: 'loading', mangas: [], error: null }));
            const resBox = body.querySelector('#global-search-results');
            if (resBox) resBox.innerHTML = renderGlobalResultsHtml();

            await Promise.allSettled(sources.map(async (s, i) => {
                try {
                    const data = await api.fetchSourceManga(String(s.id), 'SEARCH', 1, qVal);
                    if (destroyed) return;
                    globalResults[i] = {
                        source: s,
                        status: 'done',
                        mangas: (data?.mangas || []).slice(0, 8),
                        error: null,
                    };
                } catch (err) {
                    if (destroyed) return;
                    globalResults[i] = {
                        source: s,
                        status: 'error',
                        mangas: [],
                        error: err?.message || 'Failed',
                    };
                }
                const box = container.querySelector('#global-search-results');
                if (box && !selectedSource && activeTab === 'sources') {
                    box.innerHTML = renderGlobalResultsHtml();
                }
            }));
            globalSearching = false;
            if (!destroyed && !selectedSource && activeTab === 'sources') {
                const submitBtn = container.querySelector('#global-search-form button[type="submit"]');
                if (submitBtn) {
                    submitBtn.disabled = false;
                    submitBtn.textContent = 'Search All';
                }
            }
        });

        body.querySelectorAll('[data-open-source]').forEach((row) => {
            row.addEventListener('click', () => {
                const id = row.dataset.openSource;
                const found = sources.find((s) => String(s.id) === String(id));
                if (!found) return;
                selectedSource = found;
                sourceMode = 'POPULAR';
                sourceQuery = '';
                sourcePage = 1;
                sourceItems = [];
                sourceHasNext = false;
                loadSourcePage(true);
            });
        });
    }

    function renderGlobalResultsHtml() {
        if (!globalResults.length) return '';
        return globalResults.map((entry) => {
            const name = store.escapeHtml(entry.source.displayName || entry.source.name || 'Source');
            if (entry.status === 'loading') {
                return `<div style="padding:10px 0;border-top:1px solid var(--outline-variant);font-size:13px;color:var(--ink-muted);">${name} · Searching...</div>`;
            }
            if (entry.status === 'error') {
                return `<div style="padding:10px 0;border-top:1px solid var(--outline-variant);font-size:13px;color:var(--error);">${name} · ${store.escapeHtml(entry.error)}</div>`;
            }
            if (!entry.mangas.length) {
                return `<div style="padding:10px 0;border-top:1px solid var(--outline-variant);font-size:13px;color:var(--ink-muted);">${name} · No matches</div>`;
            }
            const visibleMangas = filterVisibleSourceMangas(entry.mangas);
            if (!visibleMangas.length) {
                return `<div style="padding:10px 0;border-top:1px solid var(--outline-variant);font-size:13px;color:var(--ink-muted);">${name} · No matches</div>`;
            }
            return `
              <div style="padding:12px 0;border-top:1px solid var(--outline-variant);">
                <div style="font-size:13px;font-weight:600;margin-bottom:10px;">${name} <span class="tnum" style="color:var(--ink-muted);font-weight:400;">(${visibleMangas.length})</span></div>
                <div class="manga-grid">${visibleMangas.map(renderSourceMangaCard).join('')}</div>
              </div>`;
        }).join('');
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
            store.showToast(err?.message || 'Could not load source entries.', 'error');
        } finally {
            sourceLoading = false;
            const b = getSubContainer();
            if (b && activeTab === 'sources' && selectedSource) renderSourceBrowser(b);
        }
    }

    function renderSourceBrowser(body) {
        const src = selectedSource;
        const srcName = store.escapeHtml(src.displayName || src.name || 'Source');
        const visibleSourceItems = filterVisibleSourceMangas(sourceItems);
        body.innerHTML = `
          <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;margin-bottom:14px;">
            <div style="display:flex;align-items:center;gap:10px;min-width:0;">
              <button type="button" class="btn-secondary" id="source-back-btn" style="display:inline-flex;align-items:center;gap:4px;padding:7px 12px;">
                ${BACK_ICON}<span>Sources</span>
              </button>
              <h2 style="margin:0;font-size:18px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${srcName}</h2>
            </div>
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

    function renderExtRow(ext, idx, total) {
        const icon = resolveAssetUrl(ext.iconUrl);
        const pkg = store.escapeHtml(ext.pkgName || '');
        const name = store.escapeHtml(ext.name || ext.pkgName || 'Extension');
        const lang = store.escapeHtml((ext.lang || '').toUpperCase());
        const ver = store.escapeHtml(ext.versionName || '');
        const isInstalled = Boolean(ext.isInstalled);
        const hasUpdate = Boolean(ext.hasUpdate);
        const isObsolete = Boolean(ext.isObsolete);

        return `
          <div class="list-row" style="display:flex;align-items:center;gap:12px;padding:10px 16px;">
            ${icon
                ? `<img src="${store.escapeHtml(icon)}" alt="" loading="lazy" style="width:36px;height:36px;border-radius:8px;object-fit:cover;flex:0 0 auto;background:var(--surface-highest);"/>`
                : `<div style="width:36px;height:36px;border-radius:8px;background:var(--surface-highest);flex:0 0 auto;"></div>`}
            <div style="flex:1;min-width:0;">
              <div style="display:flex;align-items:center;gap:8px;min-width:0;">
                <span style="font-size:14px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${name}</span>
                ${isObsolete ? `<span style="font-size:11px;font-weight:600;color:var(--error);flex:0 0 auto;">Obsolete</span>` : ''}
                ${ext.contentWarning === 'NSFW' ? `<span style="font-size:11px;font-weight:600;color:var(--primary);flex:0 0 auto;">18+</span>` : ''}
              </div>
              <div class="tnum" style="font-size:12px;color:var(--ink-muted);">${lang}${ver ? ` · v${ver}` : ''}</div>
            </div>
            <div style="flex:0 0 auto;display:flex;gap:8px;">
              ${hasUpdate ? `<button type="button" class="btn-primary" data-ext-action="update" data-pkg="${pkg}" style="padding:6px 12px;">Update</button>` : ''}
              ${isInstalled
                  ? `<button type="button" class="btn-secondary" data-ext-action="uninstall" data-pkg="${pkg}" style="padding:6px 12px;">Uninstall</button>`
                  : `<button type="button" class="btn-primary" data-ext-action="install" data-pkg="${pkg}" style="padding:6px 12px;">Install</button>`}
            </div>
          </div>
          ${idx < total - 1 ? '<div class="divider"></div>' : ''}`;
    }

    async function renderExtensionsTab(forceReload = false) {
        const body = getSubContainer();
        if (!body || destroyed) return;

        if (forceReload || (extensions.length === 0 && stores.length === 0)) {
            body.innerHTML = `<div class="section-card" style="padding:28px;text-align:center;color:var(--ink-muted);">Loading extensions...</div>`;
            try {
                await loadExtensionsData(false);
                if (destroyed) return;
            } catch (err) {
                body.innerHTML = `<div class="empty-state"><p style="color:var(--ink-muted);">${store.escapeHtml(err?.message || 'Could not load extensions.')}</p></div>`;
                return;
            }
        }

        const hasKeiyoushi = stores.some((s) => (s.indexUrl || '').includes('keiyoushi/extensions'));
        const langs = Array.from(new Set(extensions.map((e) => (e.lang || 'other').toUpperCase()))).sort();
        const q = extFilter.trim().toLowerCase();

        const filtered = extensions.filter((e) => {
            if (!matchesContentFilter(e)) return false;
            if (extLang !== 'all' && (e.lang || 'other').toUpperCase() !== extLang) return false;
            if (q && !`${e.name || ''} ${e.pkgName || ''} ${e.lang || ''}`.toLowerCase().includes(q)) return false;
            return true;
        });
        const hiddenByContentCount = extensions.filter((e) => !matchesContentFilter(e)).length;

        const updatesList = filtered.filter((e) => e.isInstalled && e.hasUpdate);
        const installedList = filtered.filter((e) => e.isInstalled && !e.hasUpdate);
        const availableList = filtered.filter((e) => !e.isInstalled);

        body.innerHTML = `
          <section class="section-card" style="padding:16px 18px;margin-bottom:16px;">
            <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;margin-bottom:12px;">
              <div>
                <div style="font-size:15px;font-weight:600;">Extension Stores</div>
                <div style="font-size:12px;color:var(--ink-muted);margin-top:2px;">Add a store URL to browse and install sources.</div>
              </div>
              <div style="display:flex;gap:8px;flex-wrap:wrap;">
                ${!hasKeiyoushi ? `<button type="button" class="btn-primary" id="add-keiyoushi-btn">Add Keiyoushi Store</button>` : ''}
                <button type="button" class="btn-secondary" id="refresh-extensions-btn" style="display:inline-flex;align-items:center;gap:6px;">${REFRESH_ICON}<span>Refresh</span></button>
              </div>
            </div>
            ${stores.length === 0
                ? `<div style="font-size:13px;color:var(--ink-muted);margin-bottom:12px;">No extension stores configured yet.</div>`
                : `<div style="margin-bottom:12px;">
                    ${stores.map((st, idx) => `
                      <div style="display:flex;align-items:center;gap:10px;padding:8px 0;${idx < stores.length - 1 ? 'border-bottom:1px solid var(--outline-variant);' : ''}">
                        <div style="flex:1;min-width:0;">
                          <div style="font-size:13px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${store.escapeHtml(st.name || st.badgeLabel || 'Extension Store')}</div>
                          <div style="font-size:12px;color:var(--ink-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${store.escapeHtml(st.indexUrl || '')}</div>
                        </div>
                        <button type="button" class="btn-ghost" data-remove-store="${store.escapeHtml(st.indexUrl || '')}">Remove</button>
                      </div>`).join('')}
                  </div>`}
            <form id="add-store-form" style="display:flex;gap:8px;flex-wrap:wrap;">
              <input id="custom-store-url" class="search-input" type="url" placeholder="https://example.com/repo/index.pb" style="flex:1;min-width:240px;" required/>
              <button type="submit" class="btn-secondary">Add Store</button>
            </form>
          </section>

          <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap;margin-bottom:14px;">
            <input id="ext-filter-input" class="search-input" type="search" placeholder="Search extensions" value="${store.escapeHtml(extFilter)}" style="flex:1;min-width:200px;"/>
            <select id="ext-lang-select" class="search-input" style="min-width:130px;cursor:pointer;" aria-label="Filter by language">
              <option value="all"${extLang === 'all' ? ' selected' : ''}>All Languages</option>
              ${langs.map((l) => `<option value="${store.escapeHtml(l)}"${extLang === l ? ' selected' : ''}>${store.escapeHtml(l)}</option>`).join('')}
            </select>
          </div>
          ${hiddenByContentCount > 0 ? `<div style="font-size:12px;color:var(--ink-muted);margin:-6px 0 12px;">Hiding ${hiddenByContentCount} extension${hiddenByContentCount === 1 ? '' : 's'} by content filter (${store.escapeHtml(contentFilterMode)}). <a href="#more/settings" style="color:var(--primary);text-decoration:underline;">Change in Settings</a></div>` : ''}

          ${updatesList.length > 0 ? `
            <section class="section-card" style="padding:8px 0;margin-bottom:14px;">
              <div style="padding:8px 16px;font-size:12px;font-weight:600;letter-spacing:0.04em;text-transform:uppercase;color:var(--primary);">Updates (${updatesList.length})</div>
              <div class="divider"></div>
              ${updatesList.map((e, i) => renderExtRow(e, i, updatesList.length)).join('')}
            </section>` : ''}

          ${installedList.length > 0 ? `
            <section class="section-card" style="padding:8px 0;margin-bottom:14px;">
              <div style="padding:8px 16px;font-size:12px;font-weight:600;letter-spacing:0.04em;text-transform:uppercase;color:var(--ink-muted);">Installed (${installedList.length})</div>
              <div class="divider"></div>
              ${installedList.map((e, i) => renderExtRow(e, i, installedList.length)).join('')}
            </section>` : ''}

          <section class="section-card" style="padding:8px 0;">
            <div style="padding:8px 16px;font-size:12px;font-weight:600;letter-spacing:0.04em;text-transform:uppercase;color:var(--ink-muted);">Available (${availableList.length})</div>
            <div class="divider"></div>
            ${availableList.length === 0
                ? `<div style="padding:18px 16px;font-size:13px;color:var(--ink-muted);">No extensions match your filter.</div>`
                : availableList.slice(0, 120).map((e, i) => renderExtRow(e, i, Math.min(availableList.length, 120))).join('')}
          </section>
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
        if (!body || destroyed) return;

        if (library.length === 0 || sources.length === 0) {
            body.innerHTML = `<div class="section-card" style="padding:28px;text-align:center;color:var(--ink-muted);">Loading library sources...</div>`;
            try {
                const [libRes, srcRes] = await Promise.all([
                    api.getLibrary(),
                    api.getSources(),
                ]);
                if (destroyed) return;
                library = Array.isArray(libRes) ? libRes : (libRes?.nodes || []);
                indexLibrary(library);
                sources = Array.isArray(srcRes) ? srcRes : (srcRes?.nodes || []);
            } catch (err) {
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
                renderMigrateTab();
                runMigrateSearch();
            });
        });

        body.querySelector('#migrate-search-form')?.addEventListener('submit', (e) => {
            e.preventDefault();
            migrateQuery = body.querySelector('#migrate-query-input')?.value.trim() || '';
            runMigrateSearch();
        });
    }

    function renderMigrateResultsHtml() {
        if (!migrateResults.length) {
            return `<div style="font-size:13px;color:var(--ink-muted);">Results from other installed sources will appear here.</div>`;
        }
        return migrateResults.map((entry) => {
            const name = store.escapeHtml(entry.source.displayName || entry.source.name || 'Source');
            if (entry.status === 'loading') {
                return `<div style="padding:10px 0;border-top:1px solid var(--outline-variant);font-size:13px;color:var(--ink-muted);">${name} · Searching...</div>`;
            }
            if (entry.status === 'error') {
                return `<div style="padding:10px 0;border-top:1px solid var(--outline-variant);font-size:13px;color:var(--error);">${name} · ${store.escapeHtml(entry.error)}</div>`;
            }
            const visibleMatches = filterVisibleSourceMangas(entry.mangas);
            if (!visibleMatches.length) {
                return `<div style="padding:10px 0;border-top:1px solid var(--outline-variant);font-size:13px;color:var(--ink-muted);">${name} · No match</div>`;
            }
            return `
              <div style="padding:12px 0;border-top:1px solid var(--outline-variant);">
                <div style="font-size:13px;font-weight:600;margin-bottom:8px;">${name}</div>
                <div style="display:flex;flex-direction:column;gap:8px;">
                  ${visibleMatches.slice(0, 4).map((m) => {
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
              </div>`;
        }).join('');
    }

    async function runMigrateSearch() {
        if (!migrateManga || !migrateQuery.trim()) return;
        const targets = sources.filter((s) => String(s.id) !== String(migrateManga.sourceId));
        if (!targets.length) {
            store.showToast('Install another source to search alternatives.', 'info');
            return;
        }
        migrateSearching = true;
        migrateResults = targets.map((s) => ({ source: s, status: 'loading', mangas: [], error: null }));
        const box = container.querySelector('#migrate-results');
        if (box) box.innerHTML = renderMigrateResultsHtml();

        await Promise.allSettled(targets.map(async (s, i) => {
            try {
                const res = await api.fetchSourceManga(String(s.id), 'SEARCH', 1, migrateQuery.trim());
                if (destroyed) return;
                migrateResults[i] = { source: s, status: 'done', mangas: res?.mangas || [], error: null };
            } catch (err) {
                if (destroyed) return;
                migrateResults[i] = { source: s, status: 'error', mangas: [], error: err?.message || 'Failed' };
            }
            const cur = container.querySelector('#migrate-results');
            if (cur && activeTab === 'migrate') cur.innerHTML = renderMigrateResultsHtml();
        }));
        migrateSearching = false;
        const btn = container.querySelector('#migrate-search-form button[type="submit"]');
        if (btn) {
            btn.disabled = false;
            btn.textContent = 'Search Sources';
        }
    }

    // Main Shell
    container.innerHTML = `
      <div class="page-header" style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;">
        <h1 style="margin:0;">Browse</h1>
        <div class="pill-tabs" id="browse-main-tabs" role="tablist" aria-label="Browse sections">
          <button type="button" class="pill-tab${activeTab === 'sources' ? ' active' : ''}" data-tab="sources">Sources</button>
          <button type="button" class="pill-tab${activeTab === 'extensions' ? ' active' : ''}" data-tab="extensions">Extensions</button>
          <button type="button" class="pill-tab${activeTab === 'migrate' ? ' active' : ''}" data-tab="migrate">Migrate</button>
        </div>
      </div>
      <div id="browse-tab-body"></div>
    `;

    container.querySelector('#browse-main-tabs')?.addEventListener('click', (e) => {
        const btn = e.target.closest('.pill-tab');
        if (!btn) return;
        activeTab = btn.dataset.tab || 'sources';
        selectedSource = null;
        setActiveTabUI();
        if (activeTab === 'sources') renderSourcesTab();
        else if (activeTab === 'extensions') renderExtensionsTab();
        else renderMigrateTab();
    });

    const [initVaultRes, initLibRes] = await Promise.all([
        vaultBridge.getStatus().catch(() => ({ vault: vaultState })),
        api.getLibrary().catch(() => []),
    ]);
    if (destroyed) return () => {};
    if (initVaultRes?.vault) vaultState = initVaultRes.vault;
    const initLib = Array.isArray(initLibRes) ? initLibRes : (initLibRes?.nodes || []);
    if (initLib.length > 0) {
        library = initLib;
        indexLibrary(library);
    }

    if (activeTab === 'extensions') {
        await renderExtensionsTab(true);
    } else if (activeTab === 'migrate') {
        await renderMigrateTab();
    } else {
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
        }
    }

    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        window.addEventListener('tachimeowmi:settings-changed', onSettingsChanged);
        window.addEventListener('tachimeowmi:vault-changed', onVaultChanged);
    }

    return () => {
        destroyed = true;
        if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
            window.removeEventListener('tachimeowmi:settings-changed', onSettingsChanged);
            window.removeEventListener('tachimeowmi:vault-changed', onVaultChanged);
        }
    };
}
