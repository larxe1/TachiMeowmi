import {
    api,
    filterCategoriesByVault,
    filterMangasByVault,
    resolveAssetUrl,
    vaultBridge,
} from '../graphql.js';
import { store } from '../state.js';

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

const VALID_DENSITIES = new Set(['compact', 'comfortable', 'spacious']);
const VALID_SORTS = new Set(['lastRead', 'title', 'unread', 'added']);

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

function toEpochMs(value) {
    if (!value) return 0;
    const n = Number(value);
    if (!Number.isFinite(n) || n <= 0) return 0;
    // Suwayomi returns unix seconds on some timestamps and ms on others.
    return n < 1e12 ? n * 1000 : n;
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
    const lastPage = Number(ch.lastPageRead) || 0;
    const chLabel = ch.chapterNumber > 0
        ? `Ch. ${store.formatChapterNum(ch.chapterNumber)}`
        : (ch.name || 'Latest chapter');
    if (pageCount > 0) {
        const current = Math.min(pageCount, Math.max(1, lastPage + 1));
        const pct = Math.round((current / pageCount) * 100);
        return { pct, label: `${chLabel} · ${pct}%` };
    }
    return { pct: 0, label: chLabel };
}

function readSettings() {
    const raw = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
    return {
        downloadedOnly: Boolean(raw?.downloadedOnly),
        libraryGridColumns: VALID_DENSITIES.has(raw?.libraryGridColumns) ? raw.libraryGridColumns : 'comfortable',
        libraryDefaultSort: VALID_SORTS.has(raw?.libraryDefaultSort) ? raw.libraryDefaultSort : 'lastRead',
        showUnreadBadge: raw?.showUnreadBadge !== false,
        showDownloadBadge: raw?.showDownloadBadge !== false,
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
            ? `<img class="continue-cover" src="${store.escapeHtml(cover)}" alt="${escTitle}" loading="eager"/>`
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
        <span>Resume</span>
      </button>
    </section>`;
}

function renderMangaCard(manga, settings) {
    const cover = resolveAssetUrl(manga.thumbnailUrl);
    const title = store.escapeHtml(manga.title || 'Untitled');
    const unread = Number(manga.unreadCount) || 0;
    const downloaded = Number(manga.downloadCount) || 0;
    const showUnread = settings.showUnreadBadge && unread > 0;
    const showDownload = settings.showDownloadBadge && downloaded > 0;

    return `
    <a class="manga-card" href="#manga/${encodeURIComponent(manga.id)}" data-manga-id="${manga.id}" title="${title}" style="text-decoration:none;color:inherit;min-width:0;">
      <div class="manga-cover-wrap">
        ${cover
            ? `<img class="manga-cover" src="${store.escapeHtml(cover)}" alt="" loading="lazy"/>`
            : `<div class="manga-cover-placeholder">No Cover</div>`}
        ${showUnread
            ? `<span class="badge-unread tnum" title="${unread} unread">${unread}</span>`
            : ''}
        ${showDownload
            ? `<span class="badge-downloaded" title="${downloaded} downloaded" aria-label="${downloaded} downloaded">${DL_CHECK_ICON}</span>`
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

export async function renderHomeView(container) {
    let destroyed = false;
    let appSettings = readSettings();
    let activeCategoryId = 'all';
    let searchQuery = '';
    let sortBy = appSettings.libraryDefaultSort;
    let mangas = [];
    let categories = [];
    let vaultAvailable = false;
    let vaultState = {
        enabled: false,
        hasPin: false,
        isUnlocked: false,
        acceptedLocalDbCaveat: false,
        hiddenCategoryNames: [],
        hiddenMangaKeys: [],
    };

    function dispatchVaultChanged(nextVault) {
        if (nextVault && typeof nextVault === 'object') {
            vaultState = nextVault;
        }
        if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function') {
            window.dispatchEvent(new CustomEvent('tachimeowmi:vault-changed', { detail: vaultState }));
        }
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
        if (appSettings.libraryDefaultSort !== prevDefaultSort) {
            sortBy = appSettings.libraryDefaultSort;
        }
        renderFull();
    }

    function onVaultChanged(event) {
        if (destroyed) return;
        if (event?.detail && typeof event.detail === 'object') {
            vaultState = event.detail;
            const visibleCatIds = new Set(
                filterCategoriesByVault(categories, vaultState).map((c) => String(c.id)),
            );
            if (activeCategoryId !== 'all' && !visibleCatIds.has(String(activeCategoryId))) {
                activeCategoryId = 'all';
            }
            renderFull();
        } else {
            void vaultBridge.getStatus().then((res) => {
                if (destroyed) return;
                vaultState = res.vault;
                const visibleCatIds = new Set(
                    filterCategoriesByVault(categories, vaultState).map((c) => String(c.id)),
                );
                if (activeCategoryId !== 'all' && !visibleCatIds.has(String(activeCategoryId))) {
                    activeCategoryId = 'all';
                }
                renderFull();
            });
        }
    }

    container.innerHTML = `
      <div class="page-header">
        <h1>Home</h1>
      </div>
      <div class="section-card" style="padding:28px;text-align:center;color:var(--ink-muted);">Loading library...</div>
    `;

    try {
        const [libRes, catRes, vaultRes] = await Promise.all([
            api.getLibrary(),
            api.getCategories(),
            vaultBridge.getStatus().catch(() => ({ vault: vaultState })),
        ]);
        if (destroyed) return () => {};
        mangas = Array.isArray(libRes) ? libRes : (libRes?.nodes || []);
        categories = Array.isArray(catRes) ? catRes : (catRes?.nodes || []);
        if (vaultRes?.vault) vaultState = vaultRes.vault;
        vaultAvailable = vaultRes?.ok === true;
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
            renderHomeView(container);
        });
        return () => { destroyed = true; };
    }

    function getVisibleLibrary() {
        return filterMangasByVault(mangas, vaultState);
    }

    function getBaseLibrary() {
        const visible = getVisibleLibrary();
        if (appSettings.downloadedOnly) {
            return visible.filter((m) => (Number(m.downloadCount) || 0) > 0);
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

    function getFilteredAndSorted() {
        const q = searchQuery.trim().toLowerCase();
        const baseList = getBaseLibrary();
        const filtered = baseList.filter((m) => {
            if (activeCategoryId !== 'all') {
                const nodes = m.categories?.nodes || m.categories || [];
                const inDefault = nodes.length === 0 && Number(activeCategoryId) === 0;
                const inCat = nodes.some((c) => String(c.id) === String(activeCategoryId));
                if (!inDefault && !inCat) return false;
            }
            if (q) {
                const hay = [m.title, m.author, m.artist, m.source?.displayName]
                    .filter(Boolean)
                    .join(' ')
                    .toLowerCase();
                if (!hay.includes(q)) return false;
            }
            return true;
        });

        filtered.sort((a, b) => {
            switch (sortBy) {
                case 'title':
                    return (a.title || '').localeCompare(b.title || '');
                case 'unread':
                    return (Number(b.unreadCount) || 0) - (Number(a.unreadCount) || 0)
                        || (a.title || '').localeCompare(b.title || '');
                case 'added':
                    return toEpochMs(b.inLibraryAt) - toEpochMs(a.inLibraryAt)
                        || (a.title || '').localeCompare(b.title || '');
                case 'lastRead':
                default: {
                    const ta = toEpochMs(a.lastReadChapter?.lastReadAt);
                    const tb = toEpochMs(b.lastReadChapter?.lastReadAt);
                    if (tb !== ta) return tb - ta;
                    return (a.title || '').localeCompare(b.title || '');
                }
            }
        });
        return filtered;
    }

    // The search box filters the library as it is typed in. The same words can be sent to the sources,
    // which is how a title that is not in the library yet is found and added.
    function searchSources() {
        const q = searchQuery.trim();
        if (!q) return;
        store.navigate(`#browse?q=${encodeURIComponent(q)}`);
    }

    function updateFindRow() {
        const row = container.querySelector('#home-find-row');
        if (!row) return;
        const q = searchQuery.trim();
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

    function updateGrid() {
        const gridEl = container.querySelector('#home-grid-container');
        if (!gridEl) return;
        const list = getFilteredAndSorted();
        if (list.length === 0) {
            const visibleCount = getVisibleLibrary().length;
            const downloadedEmpty = appSettings.downloadedOnly && getBaseLibrary().length === 0;
            const q = searchQuery.trim();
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
                    <p style="margin:0 0 14px;color:var(--ink-muted);font-size:14px;">${q ? 'Search your sources to find it and add it.' : 'Try a different shelf or search term.'}</p>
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
                searchQuery = '';
                const input = container.querySelector('#home-search');
                if (input) input.value = '';
                updateChips();
                updateFindRow();
                updateGrid();
            });
            return;
        }
        const densityClass = `density-${appSettings.libraryGridColumns}`;
        gridEl.innerHTML = `<div class="manga-grid ${densityClass}">${list.map((m) => renderMangaCard(m, appSettings)).join('')}</div>`;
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

    function renderFull() {
        if (destroyed) return;
        const visibleLibrary = getVisibleLibrary();
        const homeVaultBtnHtml = renderHomeVaultButton();

        if (visibleLibrary.length === 0) {
            container.innerHTML = `
              <div class="page-header" style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;">
                <h1 style="margin:0;">Home</h1>
                ${homeVaultBtnHtml}
              </div>
              ${renderEmptyLibrary()}`;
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
                <input id="home-search" class="search-input" type="search" placeholder="Search library or find new manga" value="${store.escapeHtml(searchQuery)}" aria-label="Search library. Press Enter to search your sources for new manga." aria-keyshortcuts="Control+k Meta+k /"/>
                <kbd aria-hidden="true">Ctrl K</kbd>
              </label>
              <select id="home-sort" class="settings-select" aria-label="Sort library">
                <option value="lastRead"${sortBy === 'lastRead' ? ' selected' : ''}>Last Read</option>
                <option value="title"${sortBy === 'title' ? ' selected' : ''}>Title A-Z</option>
                <option value="unread"${sortBy === 'unread' ? ' selected' : ''}>Unread Count</option>
                <option value="added"${sortBy === 'added' ? ' selected' : ''}>Recently Added</option>
              </select>
              ${homeVaultBtnHtml}
          </div>

          <div id="home-find-row" class="home-find-row" aria-live="polite"></div>

          ${continueManga ? renderContinueHero(continueManga) : ''}

          <div class="library-options">
            <div class="chip-row" id="home-chip-row" role="group" aria-label="Shelves">${chipsHtml}</div>
            ${renderDensityControls(appSettings.libraryGridColumns)}
          </div>

          ${dlOnlyNote}

          <div id="home-grid-container"></div>
        `;

        container.querySelector('[data-resume-manga]')?.addEventListener('click', (e) => {
            const btn = e.currentTarget;
            store.navigate(`#reader/${btn.dataset.resumeManga}/${btn.dataset.resumeChapter}`);
        });

        container.querySelector('#home-search')?.addEventListener('input', (e) => {
            searchQuery = e.target.value || '';
            updateFindRow();
            updateGrid();
        });
        container.querySelector('#home-search')?.addEventListener('keydown', (e) => {
            if (e.key !== 'Enter' || e.isComposing) return;
            e.preventDefault();
            searchSources();
        });

        container.querySelector('#home-sort')?.addEventListener('change', (e) => {
            sortBy = e.target.value || 'lastRead';
            updateGrid();
        });

        container.querySelector('#home-chip-row')?.addEventListener('click', (e) => {
            const chip = e.target.closest('.chip');
            if (!chip) return;
            activeCategoryId = chip.dataset.catId || 'all';
            updateChips();
            updateGrid();
        });

        container.querySelector('.cover-density')?.addEventListener('click', (event) => {
            const density = event.target.closest('[data-density]')?.dataset.density;
            if (!VALID_DENSITIES.has(density) || density === appSettings.libraryGridColumns) return;
            store.setAppSettings({ libraryGridColumns: density });
            container.querySelector(`[data-density="${density}"]`)?.focus({ preventScroll: true });
        });
        bindHomeVaultButton();
        updateChips();
        updateFindRow();
        updateGrid();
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
    }

    renderFull();

    return () => {
        destroyed = true;
        if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
            window.removeEventListener('tachimeowmi:settings-changed', onSettingsChanged);
            window.removeEventListener('tachimeowmi:vault-changed', onVaultChanged);
        }
    };
}
