// TachiMeowmi Desktop — Extension-Free Google Drive .cbz Library Browser

import { driveBridge, syncBridge } from '../graphql.js';
import { store } from '../state.js';

const FOLDER_ICON = `
<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M3.5 7.5a2 2 0 0 1 2-2h4.2l2 2h6.8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2z"/>
</svg>`;

const CLOUD_ICON = `
<svg viewBox="0 0 24 24" width="32" height="32" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M7 18h10.5a4 4 0 0 0 .8-7.92A5.5 5.5 0 0 0 7.7 8.4 4.2 4.2 0 0 0 7 18z"/>
</svg>`;

const REFRESH_ICON = `
<svg viewBox="0 0 20 20" width="15" height="15" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M16.5 10a6.5 6.5 0 1 1-1.9-4.6"/>
  <path d="M16.5 3.5v3.5H13"/>
</svg>`;

const PLAY_ICON = `
<svg viewBox="0 0 16 16" width="13" height="13" fill="currentColor" aria-hidden="true">
  <path d="M4.5 2.8l8.5 5.2-8.5 5.2V2.8z"/>
</svg>`;

const TRASH_ICON = `
<svg viewBox="0 0 20 20" width="15" height="15" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M4.5 6h11"/>
  <path d="M8 6V4.2h4V6"/>
  <path d="M6 6l.8 10h6.4L14 6"/>
</svg>`;

const BACK_ICON = `
<svg viewBox="0 0 20 20" width="15" height="15" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M12.5 4.5L7 10l5.5 5.5"/>
</svg>`;

const folderNameCache = new Map();

function formatBytes(bytes) {
    const value = Number(bytes);
    if (!Number.isFinite(value) || value <= 0) return '';
    if (value < 1024) return `${Math.round(value)} B`;
    if (value < 1024 * 1024) return `${(value / 1024).toFixed(1)} KB`;
    if (value < 1024 * 1024 * 1024) return `${(value / (1024 * 1024)).toFixed(1)} MB`;
    return `${(value / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

function formatModifiedDate(iso) {
    if (!iso) return '';
    const ms = Date.parse(iso);
    if (!Number.isFinite(ms)) return '';
    const rel = store.formatRelativeTime(ms);
    if (rel) return rel;
    try {
        return new Date(ms).toLocaleDateString();
    } catch {
        return '';
    }
}

function stripCbzExtension(name) {
    return String(name || '').replace(/\.cbz$/i, '');
}

function sortChapters(list, newestFirst) {
    const sorted = [...list].sort((a, b) => {
        const na = Number(a?.chapterNumber);
        const nb = Number(b?.chapterNumber);
        const hasA = Number.isFinite(na) && na >= 0;
        const hasB = Number.isFinite(nb) && nb >= 0;
        if (hasA && hasB && na !== nb) {
            return na - nb;
        }
        return String(a?.name || '').localeCompare(String(b?.name || ''), undefined, {
            numeric: true,
            sensitivity: 'base',
        });
    });
    return newestFirst ? sorted.reverse() : sorted;
}

export async function renderDriveView(container, params = {}) {
    const folderId = String(params?.folderId || '').trim();
    let destroyed = false;
    let loading = true;
    let searchQuery = '';
    let sortNewestFirst = true;
    let syncStatus = null;
    let libraryRes = null;
    let folders = [];
    let chapters = [];
    let currentFolderName = folderId ? (folderNameCache.get(folderId) || '') : '';
    let errorMessage = '';

    async function loadData() {
        loading = true;
        errorMessage = '';
        render();

        try {
            const requests = [
                syncBridge.getStatus().catch(() => null),
                driveBridge.listLibrary(folderId).catch(() => null),
            ];
            if (folderId && !currentFolderName) {
                requests.push(driveBridge.listLibrary('').catch(() => null));
            }
            const [sRes, lRes, rootRes] = await Promise.all(requests);
            if (destroyed) return;

            syncStatus = sRes;
            libraryRes = lRes;

            if (rootRes && Array.isArray(rootRes.folders)) {
                for (const f of rootRes.folders) {
                    if (f?.id && f?.name) folderNameCache.set(String(f.id), String(f.name));
                }
                if (folderId && !currentFolderName && folderNameCache.has(folderId)) {
                    currentFolderName = folderNameCache.get(folderId) || '';
                }
            }

            if (!lRes || lRes.ok === false) {
                folders = [];
                chapters = [];
                errorMessage = lRes?.offline
                    ? 'Desktop launcher bridge is offline. Start TachiMeowmi.exe to browse your Google Drive library.'
                    : (lRes?.error || 'Could not load Google Drive library.');
            } else {
                folders = Array.isArray(lRes.folders) ? lRes.folders : [];
                chapters = Array.isArray(lRes.chapters) ? lRes.chapters : [];
                for (const f of folders) {
                    if (f?.id && f?.name) folderNameCache.set(String(f.id), String(f.name));
                }
                if (folderId) {
                    currentFolderName =
                        String(lRes.folderName || '').trim() ||
                        folderNameCache.get(folderId) ||
                        currentFolderName ||
                        'Series Folder';
                }
            }
        } catch (err) {
            if (destroyed) return;
            errorMessage = err?.message || 'Could not load Google Drive library.';
        } finally {
            if (!destroyed) {
                loading = false;
                render();
            }
        }
    }

    function renderConnectState(needsScopeOnly) {
        const heading = needsScopeOnly
            ? 'Grant Google Drive Library Access'
            : 'Connect Google Drive Library';
        const body = needsScopeOnly
            ? 'Reconnect your Google account to grant drive.file access so TachiMeowmi can browse and read your backed-up .cbz chapters without extensions.'
            : 'Sign in with Google to browse and read .cbz chapters stored in My Drive / TachiMeowmi Library, even when extensions are not installed.';

        return `
          <div class="empty-state">
            <div style="color:var(--primary);display:inline-flex;">${CLOUD_ICON}</div>
            <h2 class="empty-state-title">${heading}</h2>
            <p class="empty-state-body">${body}</p>
            <div style="display:flex;gap:10px;flex-wrap:wrap;justify-content:center;margin-top:4px;">
              <button type="button" class="btn-primary" id="drive-connect-btn">Connect Google Drive Library</button>
              <a class="btn-secondary" href="#more" style="text-decoration:none;">Open Settings</a>
            </div>
          </div>`;
    }

    function renderRootContent() {
        const q = searchQuery.trim().toLowerCase();
        const filtered = folders.filter((f) => {
            if (!q) return true;
            return String(f?.name || '').toLowerCase().includes(q)
                || String(f?.mangaKey || '').toLowerCase().includes(q);
        });

        if (folders.length === 0) {
            return `
              <div class="empty-state">
                <div style="color:var(--ink-muted);display:inline-flex;">${CLOUD_ICON}</div>
                <h2 class="empty-state-title">No backed-up series yet</h2>
                <p class="empty-state-body">Enable chapter backup in More (or on Android) to store downloaded chapters as .cbz files in My Drive / TachiMeowmi Library.</p>
                <a class="btn-secondary" href="#more" style="text-decoration:none;">Open Google Drive Settings</a>
              </div>`;
        }

        if (filtered.length === 0) {
            return `<div class="section-card" style="padding:28px;text-align:center;color:var(--ink-muted);font-size:14px;">No folders match "${store.escapeHtml(searchQuery)}".</div>`;
        }

        return `
          <div class="drive-folder-grid">
            ${filtered.map((f) => {
                const name = store.escapeHtml(f?.name || 'Untitled');
                const modified = formatModifiedDate(f?.modifiedTime);
                return `
                  <button type="button" class="drive-folder-card" data-open-folder="${store.escapeHtml(f.id)}">
                    <span class="drive-folder-icon">${FOLDER_ICON}</span>
                    <span class="drive-folder-meta">
                      <span class="drive-folder-name">${name}</span>
                      <span class="drive-folder-sub tnum">${store.escapeHtml(modified || 'Drive Folder')}</span>
                    </span>
                  </button>`;
            }).join('')}
          </div>`;
    }

    function renderFolderContent() {
        const q = searchQuery.trim().toLowerCase();
        const filtered = sortChapters(
            chapters.filter((ch) => {
                if (!q) return true;
                return String(ch?.name || '').toLowerCase().includes(q);
            }),
            sortNewestFirst,
        );

        if (chapters.length === 0) {
            return `
              <div class="empty-state">
                <h2 class="empty-state-title">No chapters in this folder</h2>
                <p class="empty-state-body">This folder does not contain any .cbz chapter archives.</p>
                <a class="btn-secondary" href="#drive" style="text-decoration:none;">Back to Drive Library</a>
              </div>`;
        }

        if (filtered.length === 0) {
            return `<div class="section-card" style="padding:28px;text-align:center;color:var(--ink-muted);font-size:14px;">No chapters match "${store.escapeHtml(searchQuery)}".</div>`;
        }

        return `
          <div class="chapter-list">
            ${filtered.map((ch) => {
                const displayName = stripCbzExtension(ch?.name || 'Chapter');
                const numVal = Number(ch?.chapterNumber);
                const metaParts = [];
                if (Number.isFinite(numVal) && numVal >= 0) {
                    metaParts.push(`Ch. ${store.formatChapterNum(numVal)}`);
                }
                const sizeText = formatBytes(ch?.size);
                if (sizeText) metaParts.push(sizeText);
                const modText = formatModifiedDate(ch?.modifiedTime);
                if (modText) metaParts.push(modText);
                const readHref = `#drive/read/${encodeURIComponent(folderId)}/${encodeURIComponent(ch.id)}`;

                return `
                  <div class="chapter-row" data-drive-chapter-row="${store.escapeHtml(ch.id)}" data-read-href="${store.escapeHtml(readHref)}">
                    <div class="chapter-info">
                      <div class="chapter-title">${store.escapeHtml(displayName)}</div>
                      <div class="chapter-meta">${store.escapeHtml(metaParts.join(' · ') || 'CBZ archive')}</div>
                    </div>
                    <div class="chapter-actions" data-stop-row="1">
                      <button type="button" class="btn-primary chapter-drive-btn" data-read-drive-file="${store.escapeHtml(readHref)}">
                        ${PLAY_ICON}<span>Read</span>
                      </button>
                      <button type="button" class="btn-ghost" data-delete-drive-file="${store.escapeHtml(ch.id)}" data-delete-drive-name="${store.escapeHtml(displayName)}" title="Delete from Drive" aria-label="Delete from Drive" style="width:34px;height:34px;padding:0;color:var(--error);">
                        ${TRASH_ICON}
                      </button>
                    </div>
                  </div>`;
            }).join('')}
          </div>`;
    }

    function updateListOnly() {
        const listSlot = container.querySelector('#drive-content-slot');
        if (!listSlot) return;
        listSlot.innerHTML = folderId ? renderFolderContent() : renderRootContent();
        bindContentEvents();
    }

    function bindContentEvents() {
        container.querySelectorAll('[data-open-folder]').forEach((btn) => {
            btn.addEventListener('click', () => {
                const targetId = btn.dataset.openFolder;
                if (!targetId) return;
                store.navigate(`#drive/${encodeURIComponent(targetId)}`);
            });
        });

        container.querySelectorAll('[data-drive-chapter-row]').forEach((row) => {
            row.addEventListener('click', (e) => {
                if (e.target.closest('[data-stop-row]')) return;
                const href = row.dataset.readHref;
                if (href) store.navigate(href);
            });
        });

        container.querySelectorAll('[data-read-drive-file]').forEach((btn) => {
            btn.addEventListener('click', () => {
                const href = btn.dataset.readDriveFile;
                if (href) store.navigate(href);
            });
        });

        container.querySelectorAll('[data-delete-drive-file]').forEach((btn) => {
            btn.addEventListener('click', () => {
                const fileId = btn.dataset.deleteDriveFile;
                const label = btn.dataset.deleteDriveName || 'this chapter';
                if (!fileId) return;
                store.openModal(`
                  <h2 class="modal-title">Delete from Google Drive</h2>
                  <p style="margin:0 0 18px;font-size:14px;color:var(--ink-muted);">Permanently delete "${store.escapeHtml(label)}" (.cbz) from Google Drive and clear its local cache?</p>
                  <div class="modal-footer">
                    <button type="button" class="btn-secondary" id="drive-del-cancel">Cancel</button>
                    <button type="button" class="btn-danger" id="drive-del-confirm">Delete</button>
                  </div>
                `, (modal) => {
                    modal.querySelector('#drive-del-cancel')?.addEventListener('click', () => store.closeModal());
                    modal.querySelector('#drive-del-confirm')?.addEventListener('click', async (ev) => {
                        const confirmBtn = ev.currentTarget;
                        confirmBtn.disabled = true;
                        try {
                            const res = await driveBridge.deleteChapterBackup({ fileId });
                            if (!res?.ok) throw new Error(res?.error || 'Could not delete file from Google Drive.');
                            chapters = chapters.filter((c) => String(c.id) !== String(fileId));
                            store.closeModal();
                            store.showToast('Deleted from Google Drive.', 'info');
                            updateListOnly();
                        } catch (err) {
                            store.showToast(err?.message || 'Delete failed.', 'error');
                            confirmBtn.disabled = false;
                        }
                    });
                });
            });
        });
    }

    function render() {
        if (destroyed) return;

        const isSignedIn = Boolean(syncStatus?.isSignedIn);
        const hasScope = Boolean(libraryRes?.hasDriveFileScope ?? syncStatus?.hasDriveFileScope);
        const bridgeOffline = Boolean(libraryRes?.offline || (syncStatus && syncStatus.available === false));

        const titleText = folderId ? (currentFolderName || 'Series Folder') : 'Drive Library';
        const subtitleText = folderId
            ? `${chapters.length} chapter${chapters.length === 1 ? '' : 's'} in Google Drive`
            : 'My Drive / TachiMeowmi Library';

        let bodyHtml = '';
        if (loading) {
            bodyHtml = `<div class="section-card" style="padding:36px;text-align:center;color:var(--ink-muted);">Loading Google Drive library...</div>`;
        } else if (bridgeOffline) {
            bodyHtml = `
              <div class="empty-state">
                <div style="color:var(--ink-muted);display:inline-flex;">${CLOUD_ICON}</div>
                <h2 class="empty-state-title">Desktop bridge offline</h2>
                <p class="empty-state-body">${store.escapeHtml(errorMessage || 'Start TachiMeowmi.exe to browse and read your Google Drive library.')}</p>
                <button type="button" class="btn-primary" id="drive-retry-btn">Retry</button>
              </div>`;
        } else if (!isSignedIn || !hasScope) {
            bodyHtml = renderConnectState(isSignedIn && !hasScope);
        } else if (errorMessage) {
            bodyHtml = `
              <div class="empty-state">
                <h2 class="empty-state-title">Could not load Drive library</h2>
                <p class="empty-state-body">${store.escapeHtml(errorMessage)}</p>
                <button type="button" class="btn-primary" id="drive-retry-btn">Retry</button>
              </div>`;
        } else {
            bodyHtml = `
              <div class="drive-toolbar">
                <input class="search-input" type="search" id="drive-search-input" data-search-input placeholder="${folderId ? 'Search chapters...' : 'Search series folders...'}" value="${store.escapeHtml(searchQuery)}" autocomplete="off"/>
                ${folderId ? `<button type="button" class="btn-ghost" id="drive-sort-btn">${sortNewestFirst ? 'Newest First' : 'Oldest First'}</button>` : ''}
              </div>
              <div id="drive-content-slot">
                ${folderId ? renderFolderContent() : renderRootContent()}
              </div>`;
        }

        container.innerHTML = `
          ${folderId ? `
            <nav class="drive-breadcrumb" aria-label="Drive breadcrumb">
              <a href="#drive" class="drive-breadcrumb-link" style="display:inline-flex;align-items:center;gap:4px;">${BACK_ICON}<span>Drive Library</span></a>
              <span aria-hidden="true">/</span>
              <span class="truncate" style="color:var(--ink);font-weight:500;">${store.escapeHtml(titleText)}</span>
            </nav>` : ''}
          <div class="page-header">
            <div style="min-width:0;">
              <h1 class="page-title truncate">${store.escapeHtml(titleText)}</h1>
              <div class="muted tnum" style="font-size:13px;margin-top:2px;">${store.escapeHtml(subtitleText)}</div>
            </div>
            <div class="page-actions">
              <button type="button" class="btn-secondary" id="drive-refresh-btn"${loading ? ' disabled' : ''}>
                ${REFRESH_ICON}<span>Refresh</span>
              </button>
            </div>
          </div>
          ${bodyHtml}
        `;

        container.querySelector('#drive-refresh-btn')?.addEventListener('click', () => {
            void loadData();
        });
        container.querySelector('#drive-retry-btn')?.addEventListener('click', () => {
            void loadData();
        });
        container.querySelector('#drive-connect-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                const res = await syncBridge.login();
                if (!res?.ok) throw new Error(res?.error || 'Google sign-in failed.');
                store.showToast('Connected to Google Drive Library.', 'success');
                await loadData();
            } catch (err) {
                store.showToast(err?.message || 'Could not connect Google Drive.', 'error');
                btn.disabled = false;
            }
        });
        container.querySelector('#drive-search-input')?.addEventListener('input', (e) => {
            searchQuery = e.target.value;
            updateListOnly();
        });
        container.querySelector('#drive-sort-btn')?.addEventListener('click', (e) => {
            sortNewestFirst = !sortNewestFirst;
            e.currentTarget.textContent = sortNewestFirst ? 'Newest First' : 'Oldest First';
            updateListOnly();
        });

        bindContentEvents();
    }

    await loadData();

    return () => {
        destroyed = true;
    };
}
