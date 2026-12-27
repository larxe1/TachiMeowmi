import { api, syncBridge, resolveAssetUrl } from '../graphql.js';
import { store } from '../state.js';

const THEMES = [
    { id: 'charcoal', label: 'Charcoal Dark' },
    { id: 'oled', label: 'OLED Black' },
    { id: 'paper', label: 'Warm Paper Light' },
];

export async function renderMoreView(container) {
    let destroyed = false;
    let pollTimer = null;
    let categories = [];
    let downloadStatus = { state: 'STOPPED', queue: [] };
    let syncStatus = null;
    let setupOpen = false;

    function clearPoll() {
        if (pollTimer) {
            clearInterval(pollTimer);
            pollTimer = null;
        }
    }

    function renderThemeCard() {
        const current = store.getTheme();
        return `
          <section class="section-card" style="padding:18px 20px;margin-bottom:16px;">
            <div style="font-size:16px;font-weight:600;margin-bottom:12px;">Appearance</div>
            <div class="pill-tabs" id="more-theme-tabs" role="radiogroup" aria-label="Theme">
              ${THEMES.map((t) => `
                <button type="button" class="pill-tab${current === t.id ? ' active' : ''}" data-theme-id="${t.id}" role="radio" aria-checked="${current === t.id ? 'true' : 'false'}">
                  ${store.escapeHtml(t.label)}
                </button>`).join('')}
            </div>
          </section>`;
    }

    function renderSyncSection() {
        if (!syncStatus || syncStatus.available === false) {
            return `
              <section class="section-card" id="more-sync-card" style="padding:18px 20px;margin-bottom:16px;">
                <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;margin-bottom:8px;">
                  <div style="font-size:16px;font-weight:600;">Google Drive Cloud Sync</div>
                  <span class="chip" style="pointer-events:none;">Offline</span>
                </div>
                <p style="margin:0;font-size:13px;color:var(--ink-muted);">
                  Launch TachiMeowmi from the desktop app to enable direct Google Drive sync with Android.
                </p>
              </section>`;
        }

        const isConnected = Boolean(syncStatus.isSignedIn);
        const hasCreds = Boolean(syncStatus.hasCredentials);
        const isBusy = Boolean(syncStatus.isBusy);
        const autoSync = Boolean(syncStatus.autoSync);
        const badgeColor = isConnected ? 'var(--tertiary)' : 'var(--ink-muted)';
        const statusLine = isConnected
            ? (syncStatus.statusText || 'Connected to your private Google Drive.')
            : hasCreds
                ? 'Sign in with your Google account to sync your library across devices.'
                : (syncStatus.statusText || 'Not connected');

        return `
          <section class="section-card" id="more-sync-card" style="padding:18px 20px;margin-bottom:16px;">
            <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;margin-bottom:10px;">
              <div style="min-width:0;">
                <div style="font-size:16px;font-weight:600;">Google Drive Cloud Sync</div>
                <div style="font-size:13px;color:var(--ink-muted);margin-top:2px;">${store.escapeHtml(statusLine)}${syncStatus.lastSyncedAt ? ` · Last synced ${store.escapeHtml(syncStatus.lastSyncedAt)}` : ''}</div>
              </div>
              <span style="display:inline-flex;align-items:center;gap:6px;font-size:12px;font-weight:600;color:${badgeColor};">
                <span style="width:8px;height:8px;border-radius:50%;background:${badgeColor};display:inline-block;"></span>
                ${isConnected ? 'Connected' : 'Not connected'}
              </span>
            </div>

            <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap;margin-top:12px;">
              ${isConnected
                  ? `<button type="button" class="btn-primary" id="sync-run-btn"${isBusy ? ' disabled' : ''}>${isBusy ? 'Syncing...' : 'Sync Now'}</button>`
                  : `<button type="button" class="btn-primary" id="sync-login-btn"${isBusy || !hasCreds ? ' disabled' : ''}>Sign in with Google</button>`}
              ${isConnected
                  ? `<button type="button" class="btn-secondary" id="sync-login-btn"${isBusy ? ' disabled' : ''}>Reconnect Google</button>`
                  : ''}
              <label style="display:inline-flex;align-items:center;gap:8px;font-size:13px;color:var(--ink);cursor:pointer;margin-left:auto;">
                <input type="checkbox" id="sync-autosync-toggle"${autoSync ? ' checked' : ''}${!isConnected ? ' disabled' : ''}/>
                <span>Auto-sync every 15 min</span>
              </label>
            </div>

            <details id="sync-setup-details"${setupOpen || !hasCreds ? ' open' : ''} style="margin-top:14px;padding-top:12px;border-top:1px solid var(--outline-variant);">
              <summary style="cursor:pointer;font-size:12px;font-weight:600;color:var(--ink-muted);user-select:none;">${hasCreds ? 'Advanced: Custom Google credentials' : 'Google Cloud Setup'}</summary>
              <form id="sync-creds-form" style="margin-top:12px;display:flex;flex-direction:column;gap:10px;max-width:460px;">
                <div style="font-size:12px;color:var(--ink-muted);">
                  ${hasCreds && syncStatus.clientIdMasked
                      ? `Using saved Client ID <span class="tnum">${store.escapeHtml(syncStatus.clientIdMasked)}</span>. Enter new values only if you want to override it.`
                      : 'Enter your Google OAuth Desktop Client ID and Secret once. Stored privately on this PC.'}
                </div>
                <input class="search-input" type="text" id="sync-client-id" placeholder="Desktop Client ID" autocomplete="off" required/>
                <input class="search-input" type="password" id="sync-client-secret" placeholder="Desktop Client Secret" autocomplete="off" required/>
                <div style="display:flex;gap:8px;">
                  <button type="submit" class="btn-secondary" id="sync-save-creds-btn">Save Credentials</button>
                </div>
              </form>
            </details>
          </section>`;
    }

    function renderDownloadsSection() {
        const queue = Array.isArray(downloadStatus?.queue) ? downloadStatus.queue : [];
        const isRunning = downloadStatus?.state === 'STARTED';
        return `
          <section class="section-card" id="more-downloads-card" style="padding:18px 20px;margin-bottom:16px;">
            <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;margin-bottom:12px;">
              <div>
                <div style="font-size:16px;font-weight:600;">Downloads</div>
                <div class="tnum" style="font-size:12px;color:var(--ink-muted);margin-top:2px;">
                  ${queue.length === 0 ? 'Queue is empty' : `${queue.length} item${queue.length === 1 ? '' : 's'} · ${isRunning ? 'Downloading' : 'Paused'}`}
                </div>
              </div>
              <div style="display:flex;gap:8px;flex-wrap:wrap;">
                <button type="button" class="btn-secondary" id="dl-start-stop-btn">${isRunning ? 'Pause' : 'Start'}</button>
                <button type="button" class="btn-ghost" id="dl-clear-btn"${queue.length === 0 ? ' disabled' : ''}>Clear</button>
              </div>
            </div>
            ${queue.length === 0 ? '' : `
              <div style="display:flex;flex-direction:column;">
                ${queue.slice(0, 30).map((item, idx) => {
                    const mangaTitle = store.escapeHtml(item.manga?.title || 'Series');
                    const chLabel = store.escapeHtml(item.chapter?.name || (item.chapter?.chapterNumber > 0 ? `Ch. ${store.formatChapterNum(item.chapter.chapterNumber)}` : 'Chapter'));
                    const cover = resolveAssetUrl(item.manga?.thumbnailUrl);
                    const rawProg = Number(item.progress) || 0;
                    const pct = rawProg <= 1 ? Math.round(rawProg * 100) : Math.round(rawProg);
                    return `
                      <div class="list-row" style="display:flex;align-items:center;gap:12px;padding:10px 0;">
                        ${cover
                            ? `<img src="${store.escapeHtml(cover)}" alt="" loading="lazy" style="width:34px;aspect-ratio:2/3;object-fit:cover;border-radius:6px;flex:0 0 auto;"/>`
                            : `<div style="width:34px;aspect-ratio:2/3;border-radius:6px;background:var(--surface-highest);flex:0 0 auto;"></div>`}
                        <div style="flex:1;min-width:0;display:flex;flex-direction:column;gap:4px;">
                          <div style="display:flex;justify-content:space-between;gap:8px;">
                            <span style="font-size:13px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${mangaTitle}</span>
                            <span class="tnum" style="font-size:12px;color:var(--ink-muted);flex:0 0 auto;">${pct}%</span>
                          </div>
                          <div style="font-size:12px;color:var(--ink-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${chLabel} · ${store.escapeHtml(item.state || 'QUEUED')}</div>
                          <div class="progress-bar"><div class="progress-bar-fill" style="width:${Math.max(2, Math.min(100, pct))}%;"></div></div>
                        </div>
                      </div>
                      ${idx < Math.min(queue.length, 30) - 1 ? '<div class="divider"></div>' : ''}`;
                }).join('')}
              </div>`}
          </section>`;
    }

    function renderCategoriesSection() {
        const editable = categories.filter((c) => Number(c.id) !== 0);
        return `
          <section class="section-card" id="more-categories-card" style="padding:18px 20px;margin-bottom:16px;">
            <div style="font-size:16px;font-weight:600;margin-bottom:12px;">Categories &amp; Shelves</div>
            <form id="cat-create-form" style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:12px;">
              <input id="cat-new-name" class="search-input" type="text" placeholder="New shelf name" style="flex:1;min-width:180px;" required/>
              <button type="submit" class="btn-primary">Create</button>
            </form>
            ${editable.length === 0
                ? `<div style="font-size:13px;color:var(--ink-muted);">No custom shelves yet.</div>`
                : `<div>
                    ${editable.map((c, idx) => {
                        const total = Number(c.mangas?.totalCount ?? c.mangaCount ?? 0);
                        return `
                          <div class="list-row" style="display:flex;align-items:center;gap:12px;padding:10px 0;">
                            <div style="flex:1;min-width:0;">
                              <div style="font-size:14px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${store.escapeHtml(c.name || 'Shelf')}</div>
                              <div class="tnum" style="font-size:12px;color:var(--ink-muted);">${total} title${total === 1 ? '' : 's'}</div>
                            </div>
                            <button type="button" class="btn-secondary" data-rename-cat="${c.id}" data-cat-name="${store.escapeHtml(c.name || '')}">Rename</button>
                            <button type="button" class="btn-danger" data-delete-cat="${c.id}" data-cat-name="${store.escapeHtml(c.name || '')}">Delete</button>
                          </div>
                          ${idx < editable.length - 1 ? '<div class="divider"></div>' : ''}`;
                    }).join('')}
                  </div>`}
          </section>`;
    }

    function renderBackupSection() {
        return `
          <section class="section-card" style="padding:18px 20px;">
            <div style="font-size:16px;font-weight:600;margin-bottom:6px;">Backup &amp; Restore</div>
            <p style="margin:0 0 14px;font-size:13px;color:var(--ink-muted);">Export or restore compatible .tachibk library backups shared with Android.</p>
            <div style="display:flex;gap:10px;flex-wrap:wrap;align-items:center;">
              <button type="button" class="btn-primary" id="backup-export-btn">Export .tachibk Backup</button>
              <label class="btn-secondary" style="cursor:pointer;display:inline-flex;align-items:center;">
                <span>Restore .tachibk Backup</span>
                <input type="file" id="backup-restore-input" accept=".tachibk,.proto.gz,.gz" style="display:none;"/>
              </label>
            </div>
          </section>`;
    }

    function bindEvents() {
        container.querySelector('#more-theme-tabs')?.addEventListener('click', (e) => {
            const btn = e.target.closest('[data-theme-id]');
            if (!btn) return;
            const themeId = btn.dataset.themeId;
            store.setTheme(themeId);
            container.querySelectorAll('#more-theme-tabs .pill-tab').forEach((b) => {
                const active = b.dataset.themeId === themeId;
                b.classList.toggle('active', active);
                b.setAttribute('aria-checked', active ? 'true' : 'false');
            });
        });

        container.querySelector('#sync-setup-details')?.addEventListener('toggle', (e) => {
            setupOpen = e.currentTarget.open;
        });

        container.querySelector('#sync-creds-form')?.addEventListener('submit', async (e) => {
            e.preventDefault();
            const idInput = container.querySelector('#sync-client-id');
            const secretInput = container.querySelector('#sync-client-secret');
            const clientId = idInput?.value.trim() || '';
            const clientSecret = secretInput?.value.trim() || '';
            if (!clientId || !clientSecret) return;
            const btn = container.querySelector('#sync-save-creds-btn');
            if (btn) btn.disabled = true;
            try {
                const res = await syncBridge.saveCredentials(clientId, clientSecret);
                if (!res?.ok) throw new Error(res?.error || 'Could not save credentials.');
                syncStatus = res.status || await syncBridge.getStatus();
                setupOpen = false;
                if (idInput) idInput.value = '';
                if (secretInput) secretInput.value = '';
                store.showToast('Google credentials saved privately.', 'success');
                render();
            } catch (err) {
                store.showToast(err?.message || 'Failed to save credentials.', 'error');
                if (btn) btn.disabled = false;
            }
        });

        container.querySelector('#sync-login-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                const res = await syncBridge.login();
                if (!res?.ok) throw new Error(res?.error || 'Google sign-in failed.');
                syncStatus = res.status || await syncBridge.getStatus();
                store.showToast('Connected to Google Drive.', 'success');
                render();
            } catch (err) {
                store.showToast(err?.message || 'Sign-in cancelled or failed.', 'error');
                btn.disabled = false;
            }
        });

        container.querySelector('#sync-run-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            btn.textContent = 'Syncing...';
            try {
                const res = await syncBridge.runSync();
                if (!res?.ok) throw new Error(res?.error || 'Sync failed.');
                syncStatus = res.status || await syncBridge.getStatus();
                store.showToast(res.summary || 'Sync complete.', 'success');
                render();
            } catch (err) {
                store.showToast(err?.message || 'Sync failed.', 'error');
                btn.disabled = false;
                btn.textContent = 'Sync Now';
            }
        });

        container.querySelector('#sync-autosync-toggle')?.addEventListener('change', async (e) => {
            const enabled = Boolean(e.target.checked);
            try {
                const res = await syncBridge.setAutoSync(enabled);
                if (!res?.ok) throw new Error(res?.error || 'Failed to update auto-sync setting.');
                if (res?.status) syncStatus = res.status;
                store.showToast(enabled ? 'Auto-sync enabled (every 15 min).' : 'Auto-sync disabled.', 'info');
            } catch (err) {
                e.target.checked = !enabled;
                store.showToast(err?.message || 'Failed to update auto-sync setting.', 'error');
            }
        });

        container.querySelector('#dl-start-stop-btn')?.addEventListener('click', async () => {
            try {
                if (downloadStatus?.state === 'STARTED') {
                    await api.stopDownloader();
                    store.showToast('Downloads paused.', 'info');
                } else {
                    await api.startDownloader();
                    store.showToast('Downloads started.', 'info');
                }
                await refreshDownloads();
            } catch (err) {
                store.showToast(err?.message || 'Could not update downloader.', 'error');
            }
        });

        container.querySelector('#dl-clear-btn')?.addEventListener('click', async () => {
            try {
                await api.clearDownloader();
                store.showToast('Download queue cleared.', 'info');
                await refreshDownloads();
            } catch (err) {
                store.showToast(err?.message || 'Could not clear queue.', 'error');
            }
        });

        container.querySelector('#cat-create-form')?.addEventListener('submit', async (e) => {
            e.preventDefault();
            const input = container.querySelector('#cat-new-name');
            const name = input?.value.trim() || '';
            if (!name) return;
            try {
                await api.createCategory(name);
                if (input) input.value = '';
                const res = await api.getCategories();
                categories = Array.isArray(res) ? res : (res?.nodes || []);
                store.showToast(`Created shelf "${name}".`, 'success');
                render();
            } catch (err) {
                store.showToast(err?.message || 'Could not create shelf.', 'error');
            }
        });

        container.querySelectorAll('[data-rename-cat]').forEach((btn) => {
            btn.addEventListener('click', () => {
                const catId = Number(btn.dataset.renameCat);
                const oldName = btn.dataset.catName || '';
                store.openModal(`
                  <h2 style="margin:0 0 14px;font-size:18px;font-weight:600;">Rename Shelf</h2>
                  <form id="rename-cat-form" style="display:flex;flex-direction:column;gap:12px;">
                    <input id="rename-cat-input" class="search-input" type="text" value="${store.escapeHtml(oldName)}" required/>
                    <div style="display:flex;justify-content:flex-end;gap:8px;">
                      <button type="button" class="btn-secondary" id="rename-cat-cancel">Cancel</button>
                      <button type="submit" class="btn-primary">Save</button>
                    </div>
                  </form>
                `, (modal) => {
                    modal.querySelector('#rename-cat-cancel')?.addEventListener('click', () => store.closeModal());
                    modal.querySelector('#rename-cat-form')?.addEventListener('submit', async (ev) => {
                        ev.preventDefault();
                        const newName = modal.querySelector('#rename-cat-input')?.value.trim() || '';
                        if (!newName) return;
                        try {
                            await api.renameCategory(catId, newName);
                            const res = await api.getCategories();
                            categories = Array.isArray(res) ? res : (res?.nodes || []);
                            store.closeModal();
                            store.showToast('Shelf renamed.', 'success');
                            render();
                        } catch (err) {
                            store.showToast(err?.message || 'Could not rename shelf.', 'error');
                        }
                    });
                });
            });
        });

        container.querySelectorAll('[data-delete-cat]').forEach((btn) => {
            btn.addEventListener('click', () => {
                const catId = Number(btn.dataset.deleteCat);
                const name = btn.dataset.catName || 'this shelf';
                store.openModal(`
                  <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Delete Shelf</h2>
                  <p style="margin:0 0 18px;font-size:14px;color:var(--ink-muted);">Delete "${store.escapeHtml(name)}"? Manga inside it will stay in your library.</p>
                  <div style="display:flex;justify-content:flex-end;gap:8px;">
                    <button type="button" class="btn-secondary" id="del-cat-cancel">Cancel</button>
                    <button type="button" class="btn-danger" id="del-cat-confirm">Delete</button>
                  </div>
                `, (modal) => {
                    modal.querySelector('#del-cat-cancel')?.addEventListener('click', () => store.closeModal());
                    modal.querySelector('#del-cat-confirm')?.addEventListener('click', async () => {
                        try {
                            await api.deleteCategory(catId);
                            const res = await api.getCategories();
                            categories = Array.isArray(res) ? res : (res?.nodes || []);
                            store.closeModal();
                            store.showToast('Shelf deleted.', 'info');
                            render();
                        } catch (err) {
                            store.showToast(err?.message || 'Could not delete shelf.', 'error');
                        }
                    });
                });
            });
        });

        container.querySelector('#backup-export-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                const url = await api.createBackupUrl();
                const safeUrl = resolveAssetUrl(url);
                if (!safeUrl) throw new Error('Backup URL unavailable.');
                const a = document.createElement('a');
                a.href = safeUrl;
                a.download = `tachimeowmi-backup.tachibk`;
                document.body.appendChild(a);
                a.click();
                a.remove();
                store.showToast('Backup download started.', 'success');
            } catch (err) {
                store.showToast(err?.message || 'Backup export failed.', 'error');
            } finally {
                btn.disabled = false;
            }
        });

        container.querySelector('#backup-restore-input')?.addEventListener('change', async (e) => {
            const file = e.target.files?.[0];
            if (!file) return;
            try {
                await api.restoreBackupFile(file);
                store.showToast('Backup restored.', 'success');
            } catch (err) {
                store.showToast(err?.message || 'Backup restore failed.', 'error');
            } finally {
                e.target.value = '';
            }
        });
    }

    function render() {
        if (destroyed) return;
        container.innerHTML = `
          <div class="page-header">
            <h1 style="margin:0;">More</h1>
          </div>
          ${renderThemeCard()}
          ${renderSyncSection()}
          ${renderDownloadsSection()}
          ${renderCategoriesSection()}
          ${renderBackupSection()}
        `;
        bindEvents();
    }

    async function refreshDownloads() {
        try {
            const res = await api.getDownloadStatus();
            if (destroyed) return;
            downloadStatus = res || { state: 'STOPPED', queue: [] };
            const el = container.querySelector('#more-downloads-card');
            if (el) {
                el.outerHTML = renderDownloadsSection();
                container.querySelector('#dl-start-stop-btn')?.addEventListener('click', async () => {
                    try {
                        if (downloadStatus?.state === 'STARTED') {
                            await api.stopDownloader();
                        } else {
                            await api.startDownloader();
                        }
                        await refreshDownloads();
                    } catch (err) {
                        store.showToast(err?.message || 'Could not update downloader.', 'error');
                    }
                });
                container.querySelector('#dl-clear-btn')?.addEventListener('click', async () => {
                    try {
                        await api.clearDownloader();
                        await refreshDownloads();
                    } catch (err) {
                        store.showToast(err?.message || 'Could not clear queue.', 'error');
                    }
                });
            }
        } catch {
            // Silent on background poll failure.
        }
    }

    container.innerHTML = `
      <div class="page-header"><h1 style="margin:0;">More</h1></div>
      <div class="section-card" style="padding:28px;text-align:center;color:var(--ink-muted);">Loading settings...</div>
    `;

    try {
        const [catRes, dlRes, sStatus] = await Promise.all([
            api.getCategories().catch(() => []),
            api.getDownloadStatus().catch(() => ({ state: 'STOPPED', queue: [] })),
            syncBridge.getStatus().catch(() => ({ available: false })),
        ]);
        if (destroyed) return clearPoll;
        categories = Array.isArray(catRes) ? catRes : (catRes?.nodes || []);
        downloadStatus = dlRes || { state: 'STOPPED', queue: [] };
        syncStatus = sStatus || { available: false };
    } catch {
        if (destroyed) return clearPoll;
    }

    render();

    pollTimer = setInterval(() => {
        if (destroyed) {
            clearPoll();
            return;
        }
        if ((downloadStatus?.queue?.length || 0) > 0 || downloadStatus?.state === 'STARTED') {
            refreshDownloads();
        }
    }, 3000);

    return () => {
        destroyed = true;
        clearPoll();
    };
}
