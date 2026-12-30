// MangaDex Follows: shows what the signed-in MangaDex account follows or has a reading status for,
// and adds only the titles the user ticks to a shelf. Nothing is ticked to begin with, and nothing
// is ever changed on the MangaDex account. The launcher talks to MangaDex; this page never sees a
// token, and the password typed here is passed on once and not kept.

import { api, filterCategoriesByVault, filterMangasByVault, hasRequiredCategorySelection, mangaDexBridge, vaultBridge } from '../graphql.js';
import {
    MANGADEX_BROWSER_EXPORT_SCRIPT,
    MANGADEX_STATUSES,
    applyMangaDexDetails,
    filterMangaDexCards,
    idsNeedingDetails,
    importMangaDexTitles,
    isAdultRating,
    isSelectable,
    lacksEnglishChapters,
    mangaDexCoverUrl,
    mangaDexLibraryUrls,
    mangaDexProblemText,
    mangaDexSources,
    markMangaDexInLibrary,
    mergeMangaDexLibrary,
    parseMangaDexImportJson,
    parseMangaDexListId,
    pickDestinationShelves,
    pickMangaDexSource,
    pruneSelection,
    selectAllFiltered,
    withoutVaultTitles,
} from '../mangadex-follows.js';
import { describeImportResult } from '../nhentai-favorites.js';
import { store } from '../state.js';

const esc = (value) => store.escapeHtml(String(value ?? ''));

const STATUS_LABELS = {
    reading: 'Reading',
    on_hold: 'On hold',
    plan_to_read: 'Plan to read',
    dropped: 'Dropped',
    re_reading: 'Re-reading',
    completed: 'Completed',
};

function renderCard(card, isSelected, sourceLang) {
    const cover = mangaDexCoverUrl(card.id, card.coverFileName);
    const title = esc(card.title || 'Untitled');
    const inLib = Boolean(card.inLibrary);
    const notes = [];
    if (isAdultRating(card.contentRating)) notes.push('18+');
    if (lacksEnglishChapters(card, sourceLang)) notes.push('No English');
    return `
      <button type="button" class="manga-card nh-card" data-md-id="${esc(card.id)}" aria-pressed="${isSelected ? 'true' : 'false'}"${inLib ? ' disabled' : ''}>
        <div class="manga-cover-wrap" style="position:relative;aspect-ratio:2/3;border-radius:10px;overflow:hidden;background:var(--surface);">
          ${cover
              ? `<img src="${esc(cover)}" alt="" loading="lazy" referrerpolicy="no-referrer" style="width:100%;height:100%;object-fit:cover;display:block;${inLib ? 'opacity:0.55;' : ''}"/>`
              : `<div style="width:100%;height:100%;display:flex;align-items:center;justify-content:center;color:var(--ink-muted);font-size:12px;">No Cover</div>`}
          ${inLib
              ? `<span class="badge-unread" style="background:var(--tertiary-container);color:var(--on-tertiary-container);">In Library</span>`
              : `<span class="nh-check" aria-hidden="true">&#10003;</span>`}
        </div>
        <div class="manga-title">${title}</div>
        ${notes.length > 0 ? `<div style="font-size:11px;color:var(--ink-muted);margin-top:2px;">${esc(notes.join(' / '))}</div>` : ''}
      </button>`;
}

export async function renderMangaDexFollowsView(container, { fromBrowse = false, sourceId } = {}) {
    let destroyed = false;
    let requestId = 0;
    let screen = 'loading';
    let errorText = '';
    let signInError = '';
    let clientSaved = false;
    let isAccountSignedIn = false;
    let signingIn = false;
    let publicListInput = '';
    let importError = '';
    let loadingImport = false;
    let showImportPanel = false;
    let sourceBanner = '';
    let importedSource = null;
    let source = null;
    let sourceIds = [];
    let vaultState = null;
    let accountCards = [];
    let cards = [];
    let missingDetails = 0;
    let adding = false;
    let selected = new Set();
    const filter = { status: null, followedOnly: false, query: '', hideInLibrary: true };

    const visibleCards = () => filterMangaDexCards(cards, filter);

    function header() {
        const returnToSource = fromBrowse && /^-?\d+$/.test(sourceId);
        const backHref = returnToSource ? `#browse/source/${sourceId}` : fromBrowse ? '#browse' : '#more';
        const backLabel = returnToSource ? 'Back to source' : fromBrowse ? 'Back to Browse' : 'Back to More';
        return `
          <div class="page-header" style="display:flex;align-items:center;gap:12px;flex-wrap:wrap;">
            <a class="btn-secondary" href="${backHref}" style="text-decoration:none;">${backLabel}</a>
            <h1 style="margin:0;">MangaDex Follows</h1>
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
        const field = (id, label, type) => `
          <label style="display:flex;flex-direction:column;gap:4px;font-size:13px;">
            <span>${label}</span>
            <input id="${id}" class="input-field" type="${type}" autocomplete="off" spellcheck="false" autocapitalize="off" required${signingIn ? ' disabled' : ''}/>
          </label>`;
        return `
          <div class="section-card" style="padding:22px;max-width:520px;">
            <h2 style="margin:0 0 6px;font-size:18px;font-weight:600;">Sign in to MangaDex</h2>
            <p style="margin:0 0 16px;font-size:13px;line-height:1.5;color:var(--ink-muted);">
              ${clientSaved
                  ? 'Your session ended. Enter your username and password again.'
                  : 'Uses your own MangaDex API client. Your password goes to MangaDex once and is not saved.'}
            </p>
            <form id="md-signin-form" style="display:flex;flex-direction:column;gap:12px;" autocomplete="off">
              ${field('md-username', 'Username', 'text')}
              ${field('md-password', 'Password', 'password')}
              ${clientSaved ? '' : field('md-client-id', 'Client ID', 'text')}
              ${clientSaved ? '' : field('md-client-secret', 'Client secret', 'password')}
              ${clientSaved ? '' : '<p style="margin:0;font-size:12px;color:var(--ink-muted);">Get the client ID and secret on MangaDex under Settings, API Clients.</p>'}
              ${signInError ? `<p role="alert" style="margin:0;font-size:13px;color:var(--error);">${esc(signInError)}</p>` : ''}
              <div style="display:flex;gap:8px;flex-wrap:wrap;">
                <button type="submit" class="btn-primary"${signingIn ? ' disabled' : ''}>${signingIn ? 'Signing in...' : 'Sign In'}</button>
                ${clientSaved ? '<button type="button" class="btn-ghost" id="md-forget">Use a Different Client</button>' : ''}
              </div>
            </form>
          </div>`;
    }

    function importCard() {
        const disabledAttr = loadingImport || adding ? ' disabled' : '';
        return `
          <div id="md-import-card" class="section-card" style="padding:22px;max-width:560px;margin-top:16px;display:flex;flex-direction:column;gap:14px;">
            <div>
              <h2 style="margin:0 0 6px;font-size:17px;font-weight:600;">Import without API login (recommended while MangaDex fixes new personal clients)</h2>
              <p style="margin:0;font-size:13px;line-height:1.5;color:var(--ink-muted);">
                Load a public MangaDex list by link or ID, or import a JSON file exported from your browser. No password or API client is needed.
              </p>
            </div>
            <form id="md-public-list-form" style="display:flex;flex-direction:column;gap:8px;" autocomplete="off">
              <label for="md-public-list-input" style="font-size:13px;font-weight:500;">Public MDList URL or ID</label>
              <div style="display:flex;gap:8px;flex-wrap:wrap;">
                <input id="md-public-list-input" class="input-field" type="text" placeholder="https://mangadex.org/list/... or list UUID" autocomplete="off" spellcheck="false" autocapitalize="off" value="${esc(publicListInput)}" style="flex:1;min-width:220px;"${disabledAttr}/>
                <button type="submit" id="md-public-list-btn" class="btn-primary"${disabledAttr}>${loadingImport ? 'Loading...' : 'Load Public List'}</button>
              </div>
            </form>
            <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap;">
              <button type="button" id="md-json-file-btn" class="btn-secondary"${disabledAttr}>Import JSON File</button>
              <input id="md-json-file-input" type="file" accept=".json,application/json" style="display:none;"${disabledAttr}/>
              <span style="font-size:12px;color:var(--ink-muted);">Accepts TachiMeowmi exports, MangaDex API JSON, or ID lists.</span>
            </div>
            ${importError ? `<p id="md-import-error" role="alert" style="margin:0;font-size:13px;color:var(--error);">${esc(importError)}</p>` : ''}
            <details id="md-export-guide" style="font-size:13px;color:var(--ink-muted);border-top:1px solid var(--outline-variant);padding-top:10px;">
              <summary style="cursor:pointer;font-weight:500;color:var(--ink);">Where do I get this JSON file?</summary>
              <ol style="margin:10px 0;padding-left:20px;line-height:1.55;">
                <li>Open <strong>https://mangadex.org</strong> in your browser, sign in, and open Developer Tools Console (<strong>F12</strong> or <strong>Ctrl+Shift+J</strong>).</li>
                <li>Click <strong>Copy Export Script</strong> below, paste it into the Console, and press <strong>Enter</strong>.</li>
                <li>Your browser will download <strong>mangadex-library-export.json</strong> (no passwords, cookies, or tokens are included). Click <strong>Import JSON File</strong> above and choose that file.</li>
              </ol>
              <div style="display:flex;gap:8px;align-items:center;margin-bottom:8px;flex-wrap:wrap;">
                <button type="button" id="md-copy-script-btn" class="btn-secondary"${disabledAttr}>Copy Export Script</button>
              </div>
              <textarea id="md-export-script" class="input-field" readonly rows="5" aria-label="Browser export script" style="width:100%;font-family:monospace;font-size:11px;line-height:1.4;resize:vertical;">${esc(MANGADEX_BROWSER_EXPORT_SCRIPT)}</textarea>
            </details>
          </div>`;
    }

    function chip(label, isOn, attrs) {
        return `<button type="button" class="${isOn ? 'btn-primary' : 'btn-secondary'}" aria-pressed="${isOn ? 'true' : 'false'}" ${attrs} style="padding:6px 12px;font-size:13px;">${esc(label)}</button>`;
    }

    function chips() {
        const allOn = filter.status === null && !filter.followedOnly;
        const followedOn = filter.status === null && filter.followedOnly;
        return [
            chip('All', allOn, 'data-md-view="all"'),
            chip('Followed', followedOn, 'data-md-view="followed"'),
            ...MANGADEX_STATUSES.map((status) => chip(STATUS_LABELS[status] || status, filter.status === status, `data-md-status="${esc(status)}"`)),
        ].join('');
    }

    function countText(shown) {
        if (selected.size > 0) return `${selected.size} selected`;
        return `${shown} shown. Tick the titles to add.`;
    }

    function gridHtml(shown) {
        if (shown.length === 0) {
            return '<div class="empty-state"><h2 class="empty-state-title">Nothing here</h2><p class="empty-state-body">No titles match this view.</p></div>';
        }
        return `<div class="manga-grid">${shown.map((c) => renderCard(c, selected.has(c.id), source?.lang || '')).join('')}</div>`;
    }

    function listScreen() {
        const shown = visibleCards();
        const reloadVisible = !importedSource || importedSource.type === 'public-list';
        const exitLabel = importedSource && !isAccountSignedIn ? 'Back to Sign In' : 'Sign Out';
        return `
          ${sourceBanner ? `<div id="md-source-banner" role="status" class="section-card" style="padding:10px 14px;margin-bottom:12px;font-size:13px;color:var(--ink-muted);display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap;"><span>${esc(sourceBanner)}</span></div>` : ''}
          ${showImportPanel ? importCard() : ''}
          <div class="section-card" style="padding:14px 16px;margin-bottom:14px;margin-top:${showImportPanel ? '12px' : '0'};display:flex;flex-direction:column;gap:10px;">
            <input id="md-search" class="input-field" type="search" placeholder="Search titles" autocomplete="off" spellcheck="false" value="${esc(filter.query)}"/>
            <div id="md-chips" style="display:flex;gap:6px;flex-wrap:wrap;">${chips()}</div>
            <label style="display:flex;align-items:center;gap:8px;font-size:13px;cursor:pointer;">
              <input type="checkbox" id="md-hide-saved"${filter.hideInLibrary ? ' checked' : ''}/>
              <span>Hide titles already in library</span>
            </label>
            ${missingDetails > 0 ? `<p style="margin:0;font-size:12px;color:var(--ink-muted);">${missingDetails} could not be loaded from MangaDex.</p>` : ''}
          </div>
          <div class="nh-toolbar">
            <div id="md-count" role="status" style="font-size:13px;color:var(--ink-muted);">${esc(countText(shown.length))}</div>
            <div style="display:flex;gap:8px;flex-wrap:wrap;">
              <button type="button" class="btn-secondary" id="md-open-import">${showImportPanel ? 'Hide Import' : 'Import List / JSON'}</button>
              <button type="button" class="btn-ghost" id="md-signout">${exitLabel}</button>
              ${reloadVisible ? '<button type="button" class="btn-ghost" id="md-reload">Reload</button>' : ''}
              <button type="button" class="btn-secondary" id="md-select-all">Select All Shown</button>
              <button type="button" class="btn-secondary" id="md-clear">Clear</button>
              <button type="button" class="btn-primary" id="md-add">Add to Library</button>
            </div>
          </div>
          <div id="md-grid">${gridHtml(shown)}</div>`;
    }

    function render() {
        if (destroyed) return;
        let body;
        switch (screen) {
            case 'offline':
                body = message('Open the desktop app', 'MangaDex Follows needs the TachiMeowmi desktop app running on this PC.',
                    '<button type="button" class="btn-primary" id="md-retry">Try Again</button>');
                break;
            case 'missing':
                body = message('MangaDex extension needed', 'Install the MangaDex extension, then come back.',
                    '<a class="btn-primary" href="#browse/extensions" style="text-decoration:none;">Open Extensions</a>');
                break;
            case 'signin':
                body = `${signInPanel()}${importCard()}`;
                break;
            case 'error':
                body = `${message('Could not load your list', errorText || 'Something went wrong. Try again.',
                    '<button type="button" class="btn-primary" id="md-retry">Try Again</button><button type="button" class="btn-ghost" id="md-signout">Sign Out</button>')}${importCard()}`;
                break;
            case 'list':
                body = listScreen();
                break;
            default:
                body = '<div class="section-card" role="status" style="padding:28px;text-align:center;color:var(--ink-muted);">Loading your MangaDex list...</div>';
        }
        container.innerHTML = `${header()}${body}`;
        bind();
        updateListUi(false);
    }

    /** Refreshes the grid, chips and buttons without touching the search box, so typing keeps focus. */
    function updateListUi(redrawGrid) {
        if (destroyed || screen !== 'list') return;
        const shown = visibleCards();
        if (redrawGrid) {
            const grid = container.querySelector('#md-grid');
            if (grid) grid.innerHTML = gridHtml(shown);
            const chipsEl = container.querySelector('#md-chips');
            if (chipsEl) chipsEl.innerHTML = chips();
            bindGrid();
            bindChips();
        } else {
            container.querySelectorAll('[data-md-id]').forEach((el) => {
                el.setAttribute('aria-pressed', selected.has(el.dataset.mdId) ? 'true' : 'false');
            });
        }
        const count = selected.size;
        const countEl = container.querySelector('#md-count');
        if (countEl) countEl.textContent = countText(shown.length);
        const set = (id, disabled) => {
            const el = container.querySelector(id);
            if (el) el.disabled = disabled;
        };
        set('#md-select-all', adding || selectAllFiltered(shown).size === 0);
        set('#md-clear', adding || count === 0);
        set('#md-reload', adding);
        set('#md-signout', adding);
        set('#md-open-import', adding);
        const addEl = container.querySelector('#md-add');
        if (addEl) {
            addEl.disabled = adding || count === 0;
            addEl.textContent = adding ? 'Adding...' : (count > 0 ? `Add ${count} to Library` : 'Add to Library');
        }
    }

    function changeFilter(change) {
        if (adding) return;
        change(filter);
        // A tick on a title that is no longer shown is dropped, so only visible titles are ever added.
        selected = pruneSelection(selected, visibleCards());
        updateListUi(true);
    }

    function bindGrid() {
        container.querySelectorAll('[data-md-id]').forEach((el) => {
            el.addEventListener('click', () => {
                if (adding) return;
                const id = el.dataset.mdId;
                const card = visibleCards().find((c) => c.id === id);
                if (!card || !isSelectable(card)) return;
                if (selected.has(id)) selected.delete(id);
                else selected.add(id);
                updateListUi(false);
            });
        });
    }

    function bindChips() {
        container.querySelectorAll('[data-md-view]').forEach((el) => {
            el.addEventListener('click', () => changeFilter((f) => {
                f.status = null;
                f.followedOnly = el.dataset.mdView === 'followed';
            }));
        });
        container.querySelectorAll('[data-md-status]').forEach((el) => {
            el.addEventListener('click', () => changeFilter((f) => {
                f.status = el.dataset.mdStatus;
                f.followedOnly = false;
            }));
        });
    }

    function bind() {
        bindGrid();
        bindChips();
        container.querySelector('#md-search')?.addEventListener('input', (event) => {
            const value = String(event.target?.value ?? '');
            changeFilter((f) => { f.query = value; });
        });
        container.querySelector('#md-hide-saved')?.addEventListener('change', (event) => {
            const checked = Boolean(event.target?.checked);
            changeFilter((f) => { f.hideInLibrary = checked; });
        });
        container.querySelector('#md-select-all')?.addEventListener('click', () => {
            if (adding) return;
            selected = selectAllFiltered(visibleCards());
            updateListUi(false);
        });
        container.querySelector('#md-clear')?.addEventListener('click', () => {
            if (adding) return;
            selected = new Set();
            updateListUi(false);
        });
        container.querySelector('#md-add')?.addEventListener('click', () => { void chooseShelf(); });
        container.querySelector('#md-reload')?.addEventListener('click', () => {
            if (importedSource?.type === 'public-list') {
                void loadPublicList(importedSource.listId);
            } else {
                void loadList();
            }
        });
        container.querySelector('#md-retry')?.addEventListener('click', () => { void start(); });
        container.querySelector('#md-signout')?.addEventListener('click', () => { void signOut(); });
        container.querySelector('#md-forget')?.addEventListener('click', () => { void signOut(); });
        container.querySelector('#md-open-import')?.addEventListener('click', () => {
            if (adding) return;
            showImportPanel = !showImportPanel;
            importError = '';
            render();
        });
        container.querySelector('#md-public-list-input')?.addEventListener('input', (event) => {
            publicListInput = String(event.target?.value ?? '');
        });
        container.querySelector('#md-public-list-form')?.addEventListener('submit', (event) => {
            event.preventDefault();
            const inputEl = container.querySelector('#md-public-list-input');
            const raw = String(inputEl?.value ?? publicListInput);
            publicListInput = raw;
            void loadPublicList(raw);
        });
        container.querySelector('#md-json-file-btn')?.addEventListener('click', () => {
            if (loadingImport || adding) return;
            container.querySelector('#md-json-file-input')?.click?.();
        });
        container.querySelector('#md-json-file-input')?.addEventListener('change', (event) => {
            const files = event?.target?.files;
            const file = files && files.length > 0 ? files[0] : null;
            if (event?.target && 'value' in event.target) {
                try { event.target.value = ''; } catch { /* ignore */ }
            }
            if (file) void loadJsonFile(file);
        });
        container.querySelector('#md-copy-script-btn')?.addEventListener('click', () => {
            void copyExportScript();
        });
        container.querySelector('#md-signin-form')?.addEventListener('submit', (event) => {
            event.preventDefault();
            const take = (id) => {
                const input = container.querySelector(id);
                const value = String(input?.value ?? '');
                return value;
            };
            const details = {
                username: take('#md-username'),
                password: take('#md-password'),
                clientId: take('#md-client-id'),
                clientSecret: take('#md-client-secret'),
            };
            void signIn(details);
        });
    }

    async function copyExportScript() {
        const textarea = container.querySelector('#md-export-script');
        try {
            if (typeof navigator !== 'undefined' && navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
                await navigator.clipboard.writeText(MANGADEX_BROWSER_EXPORT_SCRIPT);
                store.showToast('Export script copied.', 'success');
                return;
            }
        } catch {
            // Fall through to manual copy hint.
        }
        if (textarea && typeof textarea.focus === 'function') textarea.focus();
        if (textarea && typeof textarea.select === 'function') textarea.select();
        store.showToast('Copy the export script manually from the box below.', 'info');
    }

    async function loadPublicList(rawInput) {
        if (loadingImport || adding || destroyed) return;
        const listId = parseMangaDexListId(rawInput);
        if (!listId) {
            importError = mangaDexProblemText('INVALID_LIST_ID');
            render();
            return;
        }
        const request = ++requestId;
        loadingImport = true;
        importError = '';
        render();
        const result = await mangaDexBridge.fetchPublicList(listId).catch(() => null);
        if (destroyed || request !== requestId) return;
        loadingImport = false;
        if (result?.ok !== true) {
            importError = failureText(result);
            render();
            return;
        }
        const titles = Array.isArray(result.titles) ? result.titles : [];
        const listName = typeof result.listName === 'string' && result.listName.trim()
            ? result.listName.trim()
            : (result.listId || listId);
        accountCards = mergeMangaDexLibrary(titles, {});
        selected = new Set();
        filter.status = null;
        filter.followedOnly = false;
        filter.query = '';
        try {
            await applyLibrary();
        } catch {
            if (destroyed || request !== requestId) return;
            accountCards = [];
            cards = [];
            errorText = 'Could not read your library on this PC. Try again.';
            screen = 'error';
            render();
            return;
        }
        if (destroyed || request !== requestId) return;
        sourceBanner = `Public list: ${listName}`;
        importedSource = { type: 'public-list', listId: result.listId || listId };
        showImportPanel = false;
        importError = '';
        screen = 'list';
        render();
    }

    async function loadJsonFile(file) {
        if (loadingImport || adding || destroyed || !file) return;
        if (Number(file.size) > 25 * 1024 * 1024) {
            importError = 'That file is too large to import.';
            render();
            return;
        }
        const request = ++requestId;
        loadingImport = true;
        importError = '';
        render();
        let parsed;
        try {
            const text = typeof file.text === 'function' ? await file.text() : '';
            if (destroyed || request !== requestId) return;
            parsed = parseMangaDexImportJson(text);
        } catch (err) {
            if (destroyed || request !== requestId) return;
            loadingImport = false;
            importError = err?.message || 'Could not read JSON file.';
            render();
            return;
        }

        const merged = mergeMangaDexLibrary(parsed.follows, parsed.statuses);
        const seen = new Set(merged.map((c) => c.id));
        for (const id of parsed.ids) {
            if (seen.has(id)) continue;
            seen.add(id);
            merged.push({
                id,
                title: '',
                coverFileName: null,
                contentRating: null,
                languages: [],
                followed: true,
                status: null,
                needsDetails: true,
                inLibrary: false,
            });
        }

        const missingIds = idsNeedingDetails(merged);
        let nextCards = merged;
        let detailError = null;
        if (missingIds.length > 0) {
            const detailRes = await mangaDexBridge.fetchPublicDetails(missingIds).catch(() => null);
            if (destroyed || request !== requestId) return;
            if (detailRes?.ok === true && Array.isArray(detailRes.titles)) {
                nextCards = applyMangaDexDetails(merged, detailRes.titles);
            } else {
                detailError = failureText(detailRes);
            }
        }
        loadingImport = false;
        const hasAnyComplete = nextCards.some((c) => !c.needsDetails);
        if (!hasAnyComplete && detailError) {
            importError = detailError;
            render();
            return;
        }
        accountCards = nextCards;
        selected = new Set();
        filter.status = null;
        filter.followedOnly = false;
        filter.query = '';
        try {
            await applyLibrary();
        } catch {
            if (destroyed || request !== requestId) return;
            accountCards = [];
            cards = [];
            errorText = 'Could not read your library on this PC. Try again.';
            screen = 'error';
            render();
            return;
        }
        if (destroyed || request !== requestId) return;
        const fileName = typeof file.name === 'string' && file.name.trim() ? file.name.trim() : 'export.json';
        sourceBanner = parsed.label ? `Imported file: ${fileName} (${parsed.label})` : `Imported file: ${fileName}`;
        importedSource = { type: 'json-file', fileName };
        showImportPanel = false;
        importError = '';
        if (detailError) {
            store.showToast(detailError, 'error');
        }
        screen = 'list';
        render();
    }

    function failureText(result) {
        if (result?.offline) return 'The TachiMeowmi desktop app is not running.';
        if (result?.code === 'NOT_FOUND') return 'This desktop app is too old for MangaDex Follows. Update it, then try again.';
        return mangaDexProblemText(result?.code, Number(result?.upstreamStatus), result?.upstreamDetail);
    }

    async function signIn(details) {
        if (signingIn || destroyed) return;
        const request = ++requestId;
        signingIn = true;
        signInError = '';
        render();
        // The form was redrawn empty: from here the typed values exist only in this one request.
        const result = await mangaDexBridge.signIn(details).catch(() => null);
        details.password = '';
        details.clientSecret = '';
        if (destroyed || request !== requestId) return;
        signingIn = false;
        if (result?.ok === true) {
            isAccountSignedIn = true;
            await loadList();
            return;
        }
        signInError = failureText(result);
        render();
    }

    async function signOut() {
        if (adding || destroyed) return;
        const request = ++requestId;
        const hadImportedWithoutSession = Boolean(importedSource && !isAccountSignedIn);
        screen = 'loading';
        render();
        if (!hadImportedWithoutSession) {
            await mangaDexBridge.signOut().catch(() => null);
            if (destroyed || request !== requestId) return;
        }
        accountCards = [];
        cards = [];
        selected = new Set();
        clientSaved = false;
        isAccountSignedIn = false;
        signInError = '';
        importError = '';
        sourceBanner = '';
        importedSource = null;
        showImportPanel = false;
        loadingImport = false;
        screen = 'signin';
        render();
    }

    /** Leaves out locked Vault titles, marks saved ones and drops ticks on anything no longer shown. */
    async function applyLibrary() {
        const [library, vaultStatus] = await Promise.all([api.getLibrary(), vaultBridge.getStatus()]);
        if (vaultStatus?.ok !== true) throw new Error('vault-unknown');
        vaultState = vaultStatus.vault;
        const visible = filterMangasByVault(library, vaultState);
        const { libraryUrls, vaultUrls } = mangaDexLibraryUrls(library, visible, sourceIds);
        const complete = accountCards.filter((c) => !c.needsDetails);
        missingDetails = accountCards.length - complete.length;
        cards = markMangaDexInLibrary(withoutVaultTitles(complete, vaultUrls), libraryUrls);
        selected = pruneSelection(selected, visibleCards());
    }

    async function loadList() {
        if (adding || destroyed) return;
        const request = ++requestId;
        selected = new Set();
        screen = 'loading';
        render();
        const result = await mangaDexBridge.getLibrary().catch(() => null);
        if (destroyed || request !== requestId) return;
        if (result?.ok !== true) {
            if (result?.offline) {
                screen = 'offline';
            } else if (result?.code === 'SIGN_IN_REQUIRED') {
                const status = await mangaDexBridge.getStatus().catch(() => null);
                if (destroyed || request !== requestId) return;
                clientSaved = status?.clientSaved === true;
                signInError = '';
                screen = 'signin';
            } else {
                errorText = failureText(result);
                screen = 'error';
            }
            render();
            return;
        }
        accountCards = applyMangaDexDetails(mergeMangaDexLibrary(result.follows, result.statuses), result.details);
        try {
            await applyLibrary();
        } catch {
            if (destroyed || request !== requestId) return;
            accountCards = [];
            cards = [];
            errorText = 'Could not read your library on this PC. Try again.';
            screen = 'error';
            render();
            return;
        }
        if (destroyed || request !== requestId) return;
        sourceBanner = '';
        importedSource = null;
        showImportPanel = false;
        importError = '';
        isAccountSignedIn = true;
        screen = 'list';
        render();
    }

    async function chooseShelf() {
        const chosen = visibleCards().filter((c) => selected.has(c.id) && isSelectable(c));
        if (chosen.length === 0 || adding || !source) return;
        let categories;
        try {
            const [catRes, vaultStatus] = await Promise.all([api.getCategories(), vaultBridge.getStatus()]);
            if (vaultStatus?.ok !== true) throw new Error('vault-unknown');
            vaultState = vaultStatus.vault;
            categories = Array.isArray(catRes) ? catRes : [];
        } catch {
            store.showToast('Could not load your shelves.', 'error');
            return;
        }
        if (destroyed) return;
        let selectedShelfId = null;

        const renderShelfModal = () => {
            const shelves = pickDestinationShelves(
                filterCategoriesByVault(categories, vaultState),
                vaultState.hiddenCategoryNames,
            ).filter((s) => Number(s.id) > 0 && !s.isDefault);
            if (!shelves.some((s) => Number(s.id) === Number(selectedShelfId))) {
                selectedShelfId = shelves.length > 0 ? Number(shelves[0].id) : null;
            }
            const hasSelection = hasRequiredCategorySelection(selectedShelfId !== null ? [selectedShelfId] : []);
            store.openModal(`
              <h2 style="margin:0 0 12px;font-size:18px;font-weight:600;">Add ${chosen.length} to a category</h2>
              <form id="md-shelf-form" style="display:flex;flex-direction:column;gap:8px;max-height:60vh;overflow:auto;">
                ${shelves.length === 0
                    ? `<p style="margin:0;font-size:13px;color:var(--ink-muted);">No custom categories yet. Create one below.</p>`
                    : shelves.map((shelf) => `
                      <label style="display:flex;align-items:center;gap:10px;font-size:14px;cursor:pointer;">
                        <input type="radio" name="md-shelf" value="${esc(shelf.id)}"${Number(shelf.id) === Number(selectedShelfId) ? ' checked' : ''}/>
                        <span>${esc(shelf.name)}${shelf.isVault ? ' (Vault)' : ''}</span>
                      </label>`).join('')}
                <div class="cat-create-row">
                  <input id="md-shelf-new-name" class="input-field" type="text" maxlength="60" placeholder="+ Create new category" aria-label="New category name"/>
                  <button type="button" class="btn-secondary" id="md-shelf-new-add">Add</button>
                </div>
                <p class="cat-picker-helper" id="md-shelf-helper"${hasSelection ? ' hidden' : ''}>Select at least one category to add to library</p>
                <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:6px;">
                  <button type="button" class="btn-secondary" id="md-shelf-cancel">Cancel</button>
                  <button type="submit" class="btn-primary" id="md-shelf-submit"${hasSelection ? '' : ' disabled'}>Add</button>
                </div>
              </form>
            `, (modal) => {
                const syncValid = () => {
                    const picked = modal.querySelector('input[name="md-shelf"]:checked')?.value;
                    const valid = hasRequiredCategorySelection(picked ? [picked] : []);
                    const submitBtn = modal.querySelector('#md-shelf-submit');
                    const helper = modal.querySelector('#md-shelf-helper');
                    if (submitBtn) submitBtn.disabled = !valid;
                    if (helper) helper.hidden = valid;
                };
                (modal.querySelectorAll?.('input[name="md-shelf"]') || []).forEach((el) => {
                    el.addEventListener('change', () => {
                        selectedShelfId = Number(el.value);
                        syncValid();
                    });
                });
                const createNewShelf = async () => {
                    const input = modal.querySelector('#md-shelf-new-name');
                    const addBtn = modal.querySelector('#md-shelf-new-add');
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
                        selectedShelfId = Number(created.id);
                        store.showToast(`Created "${created.name || name}".`, 'success');
                        renderShelfModal();
                    } catch (err) {
                        store.showToast(err?.message || 'Could not create category.', 'error');
                        if (addBtn) addBtn.disabled = false;
                    }
                };
                modal.querySelector('#md-shelf-new-add')?.addEventListener('click', () => { void createNewShelf(); });
                modal.querySelector('#md-shelf-new-name')?.addEventListener('keydown', (ev) => {
                    if (ev.key === 'Enter') {
                        ev.preventDefault();
                        void createNewShelf();
                    }
                });
                modal.querySelector('#md-shelf-cancel')?.addEventListener('click', () => store.closeModal());
                modal.querySelector('#md-shelf-form')?.addEventListener('submit', (event) => {
                    event.preventDefault();
                    const picked = modal.querySelector('input[name="md-shelf"]:checked')?.value;
                    const shelf = shelves.find((s) => String(s.id) === String(picked) && Number(s.id) > 0);
                    if (!shelf || !hasRequiredCategorySelection([shelf.id])) {
                        syncValid();
                        return;
                    }
                    store.closeModal();
                    void runImport(chosen, shelf);
                });
            });
        };

        renderShelfModal();
    }

    async function runImport(chosen, shelf) {
        if (adding || destroyed || !source || !hasRequiredCategorySelection([shelf?.id])) return;
        // The Vault may have been locked while the shelf list was open: check the shelf again.
        const vaultStatus = await vaultBridge.getStatus().catch(() => null);
        const categories = await api.getCategories().catch(() => null);
        if (destroyed) return;
        const stillOffered = vaultStatus?.ok === true && Array.isArray(categories)
            && pickDestinationShelves(filterCategoriesByVault(categories, vaultStatus.vault), [])
                .some((s) => Number(s.id) > 0 && !s.isDefault && s.id === shelf.id);
        if (!stillOffered) {
            store.showToast('That shelf is not available right now.', 'error');
            return;
        }
        adding = true;
        updateListUi(false);
        let result = null;
        try {
            result = await importMangaDexTitles(chosen, shelf, { api, sourceId: source.id });
        } catch {
            store.showToast('Could not add the titles.', 'error');
        }
        adding = false;
        if (destroyed) return;
        if (result) {
            store.showToast(describeImportResult(result, shelf.name), result.failed > 0 ? 'error' : 'success');
            try {
                await applyLibrary();
            } catch {
                const added = new Set(result.added);
                cards = cards.map((c) => (added.has(c.id) ? { ...c, inLibrary: true } : c));
                selected = pruneSelection(selected, visibleCards());
            }
            if (destroyed) return;
        }
        if (screen === 'list') render();
    }

    async function start() {
        const request = ++requestId;
        screen = 'loading';
        render();
        try {
            const sources = await api.getSourcesWithPackage();
            if (destroyed || request !== requestId) return;
            source = pickMangaDexSource(sources);
            sourceIds = mangaDexSources(sources).map((s) => s.id);
        } catch {
            if (destroyed || request !== requestId) return;
            errorText = 'Could not reach the reading engine.';
            screen = 'error';
            render();
            return;
        }
        if (!source) {
            screen = 'missing';
            render();
            return;
        }
        const status = await mangaDexBridge.getStatus().catch(() => null);
        if (destroyed || request !== requestId) return;
        if (status?.ok !== true) {
            if (status?.offline || !status) {
                screen = 'offline';
            } else {
                errorText = failureText(status);
                screen = 'error';
            }
            render();
            return;
        }
        if (status.signedIn !== true) {
            isAccountSignedIn = false;
            clientSaved = status.clientSaved === true;
            signInError = '';
            screen = 'signin';
            render();
            return;
        }
        isAccountSignedIn = true;
        await loadList();
    }

    function onVaultChanged() {
        if (destroyed || screen !== 'list' || adding) return;
        const request = requestId;
        // Locking or unlocking the Vault changes which titles may be shown here.
        void applyLibrary().then(() => {
            if (!destroyed && request === requestId && screen === 'list') render();
        }).catch(() => {
            if (destroyed || request !== requestId) return;
            cards = [];
            selected = new Set();
            errorText = 'Could not read your library on this PC. Try again.';
            screen = 'error';
            render();
        });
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
