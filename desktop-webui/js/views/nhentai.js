// NHentai Favorites: shows the signed-in nhentai account's favorites and adds the chosen ones to a
// Vault shelf. Lives inside the Vault and shows nothing unless the Vault is unlocked.

import { api, hasRequiredCategorySelection, resolveAssetUrl, vaultBridge } from '../graphql.js';
import {
    NHENTAI_API_KEYS_URL,
    NHENTAI_LOGIN_URL,
    buildFavoritesFilterChange,
    cleanEngineError,
    describeImportResult,
    engineWebViewUrl,
    findApiKeyPreference,
    importFavorites,
    isNhentaiSignInError,
    pickNhentaiSource,
    pickVaultShelves,
} from '../nhentai-favorites.js';
import { store } from '../state.js';

const esc = (value) => store.escapeHtml(String(value ?? ''));

function renderCard(manga, isSelected) {
    const cover = resolveAssetUrl(manga.thumbnailUrl);
    const title = esc(manga.title || 'Untitled');
    const inLib = Boolean(manga.inLibrary);
    return `
      <button type="button" class="manga-card nh-card" data-nh-id="${esc(manga.id)}" aria-pressed="${isSelected ? 'true' : 'false'}"${inLib ? ' disabled' : ''}>
        <div class="manga-cover-wrap" style="position:relative;aspect-ratio:2/3;border-radius:10px;overflow:hidden;background:var(--surface);">
          ${cover
              ? `<img src="${esc(cover)}" alt="" loading="lazy" style="width:100%;height:100%;object-fit:cover;display:block;${inLib ? 'opacity:0.55;' : ''}"/>`
              : `<div style="width:100%;height:100%;display:flex;align-items:center;justify-content:center;color:var(--ink-muted);font-size:12px;">No Cover</div>`}
          ${inLib
              ? `<span class="badge-unread" style="background:var(--tertiary-container);color:var(--on-tertiary-container);">In Library</span>`
              : `<span class="nh-check" aria-hidden="true">&#10003;</span>`}
        </div>
        <div class="manga-title">${title}</div>
      </button>`;
}

export async function renderNhentaiFavoritesView(container) {
    let destroyed = false;
    let requestId = 0;
    let vaultState = null;
    let source = null;
    let filterChange = null;
    let apiKeyPref = null;
    let screen = 'loading';
    let errorText = '';
    let items = [];
    let page = 1;
    let hasNext = false;
    let loading = false;
    let adding = false;
    const selected = new Set();

    const isVaultOpen = (vault) => Boolean(vault?.enabled && vault?.isUnlocked);
    const selectable = () => items.filter((m) => !m.inLibrary);

    function header() {
        return `
          <div class="page-header" style="display:flex;align-items:center;gap:12px;flex-wrap:wrap;">
            <a class="btn-secondary" href="#more/vault" style="text-decoration:none;">Back to Vault</a>
            <h1 style="margin:0;">NHentai Favorites</h1>
          </div>`;
    }

    function message(title, body, actionsHtml = '') {
        return `
          <div class="empty-state">
            <h2 class="empty-state-title">${esc(title)}</h2>
            <p class="empty-state-body">${esc(body)}</p>
            ${actionsHtml ? `<div style="display:flex;gap:8px;flex-wrap:wrap;justify-content:center;">${actionsHtml}</div>` : ''}
          </div>`;
    }

    function signInPanel() {
        const hasKey = Boolean(apiKeyPref?.hasValue);
        return `
          <div class="section-card nh-signin" style="padding:22px;max-width:680px;">
            <h2 style="margin:0 0 6px;font-size:18px;font-weight:600;">Sign in to nhentai</h2>
            <p style="margin:0 0 16px;font-size:13px;line-height:1.5;color:var(--ink-muted);">
              ${hasKey
                  ? 'The saved API key was not accepted, or it has been removed on the site. Save a new one below.'
                  : 'The NHentai extension needs your nhentai account to read your favorites. TachiMeowmi never sees your password.'}
            </p>
            ${apiKeyPref ? `
              <h3 style="margin:0 0 6px;font-size:14px;font-weight:600;">Use an API key (works best on the PC)</h3>
              <ol style="margin:0 0 10px;padding-left:20px;font-size:13px;line-height:1.6;color:var(--ink-muted);">
                <li><a href="${esc(NHENTAI_API_KEYS_URL)}" target="_blank" rel="noopener noreferrer" style="color:var(--primary);text-decoration:underline;">Open your nhentai API keys page</a> in your web browser and sign in.</li>
                <li>Create a key and copy it.</li>
                <li>Paste it here and choose Save Key.</li>
              </ol>
              <form id="nh-key-form" style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:6px;" autocomplete="off">
                <input id="nh-key-input" class="input-field" type="password" placeholder="Paste your API key" autocomplete="off" spellcheck="false" style="flex:1;min-width:220px;" required/>
                <button type="submit" class="btn-primary" id="nh-key-save">Save Key</button>
                ${hasKey ? '<button type="button" class="btn-ghost" id="nh-key-remove" style="color:var(--error);">Remove Saved Key</button>' : ''}
              </form>
              <p style="margin:0 0 18px;font-size:12px;color:var(--ink-muted);">The key is kept in the NHentai extension's own settings on this PC. It is not synced.</p>
            ` : ''}
            <h3 style="margin:0 0 6px;font-size:14px;font-weight:600;">${apiKeyPref ? 'Or sign in on the site' : 'Sign in on the site'}</h3>
            <p style="margin:0 0 10px;font-size:13px;line-height:1.5;color:var(--ink-muted);">Opens nhentai's sign-in page in the engine's built-in browser. The site's robot check can block this; if it does, use an API key instead.</p>
            <div style="display:flex;gap:8px;flex-wrap:wrap;">
              <button type="button" class="btn-secondary" id="nh-webview-btn">Open Sign-In Page</button>
              <button type="button" class="btn-secondary" id="nh-retry">Try Again</button>
            </div>
          </div>`;
    }

    function toolbar() {
        const count = selected.size;
        const canPick = selectable().length > 0;
        return `
          <div class="nh-toolbar">
            <div id="nh-count" role="status" style="font-size:13px;color:var(--ink-muted);">${count > 0 ? `${count} selected` : 'Choose the favorites to add to a Vault shelf.'}</div>
            <div style="display:flex;gap:8px;flex-wrap:wrap;">
              <button type="button" class="btn-ghost" id="nh-account">Sign-In Options</button>
              <button type="button" class="btn-secondary" id="nh-select-all"${canPick ? '' : ' disabled'}>Select All</button>
              <button type="button" class="btn-secondary" id="nh-clear"${count > 0 ? '' : ' disabled'}>Clear</button>
              <button type="button" class="btn-primary" id="nh-add"${count > 0 && !adding ? '' : ' disabled'}>${adding ? 'Adding...' : 'Add to Vault Shelf'}</button>
            </div>
          </div>`;
    }

    function listScreen() {
        if (items.length === 0) {
            return message('No favorites yet', 'This nhentai account has no favorites. Add some on the site, then come back.',
                '<button type="button" class="btn-secondary" id="nh-retry">Refresh</button><button type="button" class="btn-ghost" id="nh-account">Sign-In Options</button>');
        }
        return `
          ${toolbar()}
          <div class="manga-grid">${items.map((m) => renderCard(m, selected.has(String(m.id)))).join('')}</div>
          <div style="display:flex;justify-content:center;padding:22px 0;">
            ${loading
                ? '<span style="font-size:13px;color:var(--ink-muted);">Loading...</span>'
                : hasNext ? '<button type="button" class="btn-secondary" id="nh-load-more">Load More</button>' : ''}
          </div>`;
    }

    function render() {
        if (destroyed) return;
        let body;
        switch (screen) {
            case 'locked':
                body = message('Vault is locked', 'NHentai Favorites is part of the Vault. Unlock the Vault to see it.',
                    '<a class="btn-primary" href="#more/vault" style="text-decoration:none;">Go to Vault</a>');
                break;
            case 'missing':
                body = message('NHentai extension not installed', 'Install the NHentai extension (the one for nhentai.net), then come back.',
                    '<a class="btn-primary" href="#browse/extensions" style="text-decoration:none;">Open Extensions</a>');
                break;
            case 'nofilter':
                body = message('Favorites are not available', 'This version of the NHentai extension has no "Show favorites only" option. Update the extension, then try again.',
                    '<a class="btn-primary" href="#browse/extensions" style="text-decoration:none;">Open Extensions</a>');
                break;
            case 'signin':
                body = signInPanel();
                break;
            case 'error':
                body = message('Could not load favorites', errorText || 'Something went wrong.',
                    '<button type="button" class="btn-primary" id="nh-retry">Try Again</button><button type="button" class="btn-ghost" id="nh-account">Sign-In Options</button>');
                break;
            case 'list':
                body = listScreen();
                break;
            default:
                body = '<div class="section-card" role="status" style="padding:28px;text-align:center;color:var(--ink-muted);">Loading your favorites...</div>';
        }
        container.innerHTML = `${header()}${body}`;
        bind();
    }

    function updateSelectionUi() {
        if (destroyed) return;
        container.querySelectorAll('[data-nh-id]').forEach((card) => {
            card.setAttribute('aria-pressed', selected.has(card.dataset.nhId) ? 'true' : 'false');
        });
        const count = selected.size;
        const countEl = container.querySelector('#nh-count');
        if (countEl) countEl.textContent = count > 0 ? `${count} selected` : 'Choose the favorites to add to a Vault shelf.';
        const clearEl = container.querySelector('#nh-clear');
        if (clearEl) clearEl.disabled = count === 0;
        const addEl = container.querySelector('#nh-add');
        if (addEl) addEl.disabled = count === 0 || adding;
    }

    function bind() {
        container.querySelectorAll('[data-nh-id]').forEach((card) => {
            card.addEventListener('click', () => {
                const id = card.dataset.nhId;
                if (selected.has(id)) selected.delete(id);
                else selected.add(id);
                updateSelectionUi();
            });
        });
        container.querySelector('#nh-select-all')?.addEventListener('click', () => {
            selectable().forEach((m) => selected.add(String(m.id)));
            updateSelectionUi();
        });
        container.querySelector('#nh-clear')?.addEventListener('click', () => {
            selected.clear();
            updateSelectionUi();
        });
        container.querySelector('#nh-add')?.addEventListener('click', () => { void chooseShelf(); });
        container.querySelector('#nh-load-more')?.addEventListener('click', () => { void loadPage(false); });
        container.querySelector('#nh-retry')?.addEventListener('click', () => { void loadPage(true); });
        container.querySelector('#nh-account')?.addEventListener('click', () => {
            screen = 'signin';
            render();
        });
        container.querySelector('#nh-webview-btn')?.addEventListener('click', openWebViewSignIn);
        container.querySelector('#nh-key-form')?.addEventListener('submit', (event) => {
            event.preventDefault();
            const input = container.querySelector('#nh-key-input');
            const key = (input?.value || '').trim();
            if (input) input.value = '';
            if (key) void saveApiKey(key);
        });
        container.querySelector('#nh-key-remove')?.addEventListener('click', () => { void saveApiKey(''); });
    }

    async function saveApiKey(key) {
        if (!source || !apiKeyPref) return;
        try {
            await api.setSourceTextPreference(source.id, apiKeyPref.position, key);
        } catch (err) {
            store.showToast(cleanEngineError(err?.message, 'Could not save the key.'), 'error');
            return;
        }
        if (destroyed) return;
        apiKeyPref = { ...apiKeyPref, hasValue: key.length > 0 };
        store.showToast(key ? 'API key saved.' : 'Saved key removed.', 'success');
        await loadPage(true);
    }

    function openWebViewSignIn() {
        store.openModal(`
          <div class="nh-webview">
            <h2 style="margin:0 0 6px;font-size:18px;font-weight:600;">Sign in to nhentai</h2>
            <p style="margin:0 0 12px;font-size:13px;color:var(--ink-muted);">Sign in on the page below, then choose Done. If the page stays on a robot check, close this and use an API key.</p>
            <iframe class="nh-webview-frame" src="${esc(engineWebViewUrl(NHENTAI_LOGIN_URL))}" title="nhentai sign-in page"></iframe>
            <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:12px;">
              <button type="button" class="btn-secondary" id="nh-webview-cancel">Close</button>
              <button type="button" class="btn-primary" id="nh-webview-done">Done</button>
            </div>
          </div>
        `, (modal) => {
            modal.querySelector('#nh-webview-cancel')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#nh-webview-done')?.addEventListener('click', () => {
                store.closeModal();
                void loadPage(true);
            });
        });
    }

    async function chooseShelf() {
        const chosen = items.filter((m) => selected.has(String(m.id)) && !m.inLibrary);
        if (chosen.length === 0 || adding) return;
        let categories;
        try {
            categories = await api.getCategories();
        } catch (err) {
            store.showToast(err?.message || 'Could not load your shelves.', 'error');
            return;
        }
        if (destroyed || !isVaultOpen(vaultState)) return;
        const shelves = pickVaultShelves(categories, vaultState).filter((s) => Number(s.id) > 0);
        if (shelves.length === 0) {
            store.openModal(`
              <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">No Vault shelf on this PC yet</h2>
              <p style="margin:0 0 14px;font-size:13px;line-height:1.5;color:var(--ink-muted);">Favorites can only be added to a shelf the Vault hides. Vault shelves are created on your phone and reach this PC through sync. Create one on the phone, sync both devices, then try again.</p>
              <div style="display:flex;justify-content:flex-end;"><button type="button" class="btn-primary" id="nh-noshelf-ok">OK</button></div>
            `, (modal) => {
                modal.querySelector('#nh-noshelf-ok')?.addEventListener('click', () => store.closeModal());
            });
            return;
        }
        store.openModal(`
          <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Add ${chosen.length} to a Vault shelf</h2>
          <p style="margin:0 0 12px;font-size:13px;color:var(--ink-muted);">They stay hidden whenever the Vault is locked.</p>
          <form id="nh-shelf-form" style="display:flex;flex-direction:column;gap:8px;">
            ${shelves.map((shelf, index) => `
              <label style="display:flex;align-items:center;gap:10px;font-size:14px;cursor:pointer;">
                <input type="radio" name="nh-shelf" value="${esc(shelf.id)}"${index === 0 ? ' checked' : ''}/>
                <span>${esc(shelf.name)}</span>
              </label>`).join('')}
            <p class="cat-picker-helper" id="nh-shelf-helper" hidden>Select at least one category to add to library</p>
            <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:10px;">
              <button type="button" class="btn-secondary" id="nh-shelf-cancel">Cancel</button>
              <button type="submit" class="btn-primary" id="nh-shelf-submit">Add</button>
            </div>
          </form>
        `, (modal) => {
            const syncValid = () => {
                const picked = modal.querySelector('input[name="nh-shelf"]:checked')?.value;
                const valid = hasRequiredCategorySelection(picked ? [picked] : []);
                const submitBtn = modal.querySelector('#nh-shelf-submit');
                const helper = modal.querySelector('#nh-shelf-helper');
                if (submitBtn) submitBtn.disabled = !valid;
                if (helper) helper.hidden = valid;
            };
            (modal.querySelectorAll?.('input[name="nh-shelf"]') || []).forEach((el) => {
                el.addEventListener('change', syncValid);
            });
            modal.querySelector('#nh-shelf-cancel')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#nh-shelf-form')?.addEventListener('submit', (event) => {
                event.preventDefault();
                const picked = modal.querySelector('input[name="nh-shelf"]:checked')?.value;
                const shelf = shelves.find((s) => String(s.id) === String(picked) && Number(s.id) > 0);
                if (!shelf || !hasRequiredCategorySelection([shelf.id])) {
                    syncValid();
                    return;
                }
                store.closeModal();
                void runImport(chosen, shelf);
            });
        });
    }

    async function runImport(chosen, shelf) {
        if (adding || destroyed || !hasRequiredCategorySelection([shelf?.id])) return;
        adding = true;
        updateSelectionUi();
        let result;
        try {
            result = await importFavorites(chosen, shelf.id, { api });
        } catch (err) {
            result = null;
            store.showToast(err?.message || 'Could not add the favorites.', 'error');
        }
        adding = false;
        if (destroyed) return;
        if (result) {
            const added = new Set(result.added);
            items = items.map((m) => (added.has(String(m.id)) ? { ...m, inLibrary: true } : m));
            selected.clear();
            store.showToast(describeImportResult(result, shelf.name), result.failed > 0 ? 'error' : 'success');
        }
        if (screen === 'list') render();
    }

    async function loadPage(reset) {
        if (!source || !filterChange) return;
        if (loading && !reset) return;
        const request = ++requestId;
        const nextPage = reset ? 1 : page + 1;
        loading = true;
        if (reset) {
            items = [];
            selected.clear();
            hasNext = false;
            screen = 'loading';
        }
        render();
        try {
            const res = await api.fetchSourceManga(source.id, 'SEARCH', nextPage, '', filterChange);
            if (destroyed || request !== requestId) return;
            const seen = new Set(items.map((m) => String(m.id)));
            const fresh = (res?.mangas || []).filter((m) => m && !seen.has(String(m.id)));
            items = [...items, ...fresh];
            page = nextPage;
            hasNext = Boolean(res?.hasNextPage);
            screen = 'list';
        } catch (err) {
            if (destroyed || request !== requestId) return;
            if (isNhentaiSignInError(err?.message)) {
                items = [];
                selected.clear();
                screen = 'signin';
            } else if (items.length === 0) {
                errorText = cleanEngineError(err?.message, 'Could not reach nhentai.');
                screen = 'error';
            } else {
                store.showToast(cleanEngineError(err?.message, 'Could not load more favorites.'), 'error');
            }
        } finally {
            if (request === requestId) {
                loading = false;
                render();
            }
        }
    }

    function lockScreen() {
        requestId++;
        loading = false;
        items = [];
        selected.clear();
        store.closeModal();
        screen = 'locked';
        render();
    }

    async function start() {
        const request = ++requestId;
        screen = 'loading';
        render();
        const status = await vaultBridge.getStatus().catch(() => null);
        if (destroyed || request !== requestId) return;
        vaultState = status?.ok === true ? status.vault : null;
        if (!isVaultOpen(vaultState)) {
            lockScreen();
            return;
        }
        try {
            source = pickNhentaiSource(await api.getSourcesWithPackage());
            if (destroyed || request !== requestId) return;
            if (!source) {
                screen = 'missing';
                render();
                return;
            }
            const [filters, preferences] = await Promise.all([
                api.getSourceFilters(source.id),
                api.getSourcePreferences(source.id).catch(() => []),
            ]);
            if (destroyed || request !== requestId) return;
            filterChange = buildFavoritesFilterChange(filters);
            apiKeyPref = findApiKeyPreference(preferences);
            if (!filterChange) {
                screen = 'nofilter';
                render();
                return;
            }
        } catch (err) {
            if (destroyed || request !== requestId) return;
            errorText = cleanEngineError(err?.message, 'Could not reach the reading engine.');
            source = null;
            screen = 'error';
            render();
            return;
        }
        await loadPage(true);
    }

    function onVaultChanged(event) {
        if (destroyed) return;
        const apply = (vault) => {
            if (destroyed) return;
            const wasOpen = isVaultOpen(vaultState);
            vaultState = vault && typeof vault === 'object' ? vault : null;
            if (!isVaultOpen(vaultState)) lockScreen();
            else if (!wasOpen) void start();
        };
        if (event?.detail && typeof event.detail === 'object') {
            apply(event.detail);
        } else {
            void vaultBridge.getStatus().then((res) => apply(res?.ok === true ? res.vault : null)).catch(() => apply(null));
        }
    }

    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        window.addEventListener('tachimeowmi:vault-changed', onVaultChanged);
    }

    // Return straight away so a slow reply cannot paint over a later screen.
    void start();

    return () => {
        destroyed = true;
        requestId++;
        if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
            window.removeEventListener('tachimeowmi:vault-changed', onVaultChanged);
        }
    };
}
