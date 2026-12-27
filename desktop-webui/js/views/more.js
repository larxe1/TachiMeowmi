import { api, syncBridge, updaterBridge, resolveAssetUrl } from '../graphql.js';
import { store } from '../state.js';

const THEMES = [
    { id: 'charcoal', label: 'Charcoal Dark' },
    { id: 'oled', label: 'OLED Black' },
    { id: 'paper', label: 'Warm Paper Light' },
];

const ACTIVE_UPDATE_STATES = new Set([
    'checking',
    'downloading',
    'verifying',
    'installing',
    'restarting',
]);

function formatBytes(bytes) {
    const value = Number(bytes);
    if (!Number.isFinite(value) || value <= 0) return '0 B';
    if (value < 1024) return `${Math.round(value)} B`;
    if (value < 1024 * 1024) return `${(value / 1024).toFixed(1)} KB`;
    if (value < 1024 * 1024 * 1024) return `${(value / (1024 * 1024)).toFixed(1)} MB`;
    return `${(value / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

function normalizeVersionTag(version) {
    const clean = String(version || '').trim().replace(/^v/i, '');
    return clean ? `v${clean}` : '';
}

function formatSyncErrorHtml(text) {
    const raw = String(text || '');
    if (!raw) return '';
    const urlRe = /https:\/\/console\.[a-z0-9.-]*google\.com(?:\/[^\s<>"')\]]*)?/gi;
    let html = '';
    let lastIndex = 0;
    for (const match of raw.matchAll(urlRe)) {
        const start = match.index ?? 0;
        let url = match[0];
        let trailing = '';
        while (url.length > 0 && /[.,;:!?]/.test(url[url.length - 1])) {
            trailing = url[url.length - 1] + trailing;
            url = url.slice(0, -1);
        }
        html += store.escapeHtml(raw.slice(lastIndex, start));
        const safeUrl = store.escapeHtml(url);
        html += `<a href="${safeUrl}" target="_blank" rel="noopener noreferrer" style="color:inherit;text-decoration:underline;word-break:break-all;user-select:text;">${safeUrl}</a>`;
        html += store.escapeHtml(trailing);
        lastIndex = start + match[0].length;
    }
    html += store.escapeHtml(raw.slice(lastIndex));
    return html;
}

function buildUpdatePresentation(update) {
    const state = String(update?.state || 'idle');
    const latestTag = normalizeVersionTag(update?.latestVersion);
    const totalBytes = Number(update?.totalBytes) || 0;
    const downloadedBytes = Number(update?.downloadedBytes) || 0;
    const rawProgress = Number(update?.downloadProgress);
    const hasDeterminateProgress = totalBytes > 0 || (Number.isFinite(rawProgress) && rawProgress >= 0 && rawProgress <= 1 && state === 'downloading');
    const percent = totalBytes > 0
        ? Math.max(0, Math.min(100, Math.round((downloadedBytes * 100) / totalBytes)))
        : (Number.isFinite(rawProgress) && rawProgress >= 0 ? Math.max(0, Math.min(100, Math.round(rawProgress * 100))) : null);

    let dotClass = 'is-idle';
    let textClass = 'muted';
    let label = update?.statusText || '';

    switch (state) {
        case 'checking':
            dotClass = 'is-busy';
            textClass = 'is-muted';
            label = update?.statusText || 'Checking for updates...';
            break;
        case 'up_to_date':
            dotClass = 'is-ok';
            textClass = 'is-ok';
            label = update?.statusText || 'You are on the latest version.';
            break;
        case 'available':
            dotClass = 'is-available';
            textClass = 'is-accent';
            label = update?.statusText || (latestTag ? `Update ${latestTag} available` : 'Update available');
            break;
        case 'downloading':
            dotClass = 'is-busy';
            textClass = 'is-accent';
            label = percent !== null ? `Downloading ${percent}%` : (update?.statusText || 'Downloading update...');
            break;
        case 'verifying':
            dotClass = 'is-busy';
            textClass = 'is-accent';
            label = update?.statusText || 'Verifying update...';
            break;
        case 'installing':
            dotClass = 'is-busy';
            textClass = 'is-accent';
            label = update?.statusText || 'Installing update...';
            break;
        case 'restarting':
            dotClass = 'is-busy';
            textClass = 'is-accent';
            label = update?.statusText || 'Restarting TachiMeowmi...';
            break;
        case 'error':
            dotClass = 'is-error';
            textClass = 'is-error';
            label = update?.error || update?.statusText || 'Update check failed.';
            break;
        default:
            dotClass = 'is-idle';
            textClass = 'is-muted';
            label = update?.statusText || 'Ready to check for updates.';
            break;
    }

    return {
        state,
        latestTag,
        totalBytes,
        downloadedBytes,
        hasDeterminateProgress,
        percent,
        dotClass,
        textClass,
        label,
    };
}

export async function renderMoreView(container) {
    let destroyed = false;
    let pollTimer = null;
    let updatePollTimer = null;
    let updatePollInFlight = false;
    let categories = [];
    let downloadStatus = { state: 'STOPPED', queue: [] };
    let syncStatus = null;
    let updateStatus = null;
    let setupOpen = false;
    let updateNotesOpen = false;

    function clearPoll() {
        if (pollTimer) {
            clearInterval(pollTimer);
            pollTimer = null;
        }
    }

    function clearUpdatePoll() {
        if (updatePollTimer) {
            clearInterval(updatePollTimer);
            updatePollTimer = null;
        }
    }

    function syncUpdatePolling() {
        const shouldPoll = Boolean(
            updateStatus &&
            updateStatus.available === true &&
            ACTIVE_UPDATE_STATES.has(String(updateStatus.state || '')),
        );
        if (shouldPoll && !updatePollTimer && !destroyed) {
            updatePollTimer = setInterval(() => {
                if (destroyed) {
                    clearUpdatePoll();
                    return;
                }
                refreshUpdateStatus();
            }, 700);
        } else if (!shouldPoll && updatePollTimer) {
            clearUpdatePoll();
        }
    }

    async function reconnectBridge(triggerBtn) {
        if (triggerBtn) triggerBtn.disabled = true;
        try {
            const cfg = await syncBridge.loadConfig(true);
            const [nextSync, nextUpdate] = await Promise.all([
                syncBridge.getStatus().catch(() => ({ available: false })),
                updaterBridge.getStatus().catch(() => ({ available: false })),
            ]);
            if (destroyed) return;
            syncStatus = nextSync || { available: false };
            updateStatus = nextUpdate || { available: false };
            rerenderSyncCard();
            rerenderUpdateCard();
            syncUpdatePolling();
            if (!cfg || syncStatus.available === false) {
                store.showToast('Desktop launcher bridge is offline. Start TachiMeowmi.exe and retry.', 'warning');
            } else if (syncStatus.authError) {
                store.showToast(syncStatus.lastError || 'Bridge authorization failed.', 'error');
            } else {
                store.showToast('Reconnected to desktop bridge.', 'success');
            }
        } finally {
            if (triggerBtn && !destroyed) triggerBtn.disabled = false;
        }
    }

    function renderUpdateSection() {
        if (!updateStatus || updateStatus.available === false) {
            return `
              <section class="section-card update-card" id="more-update-card">
                <div class="update-card-header">
                  <div class="update-card-info">
                    <div class="update-title-row">
                      <span class="update-card-title">App Update</span>
                      <span class="chip" style="min-height:24px;padding:0 9px;font-size:11px;pointer-events:none;">Standalone</span>
                    </div>
                    <div class="update-card-note">Run TachiMeowmi.exe to enable one-click desktop updates.</div>
                  </div>
                </div>
              </section>`;
        }

        const pres = buildUpdatePresentation(updateStatus);
        const versionTag = normalizeVersionTag(updateStatus.currentVersion) || 'Unknown';
        const buildNum = Number(updateStatus.currentBuild) || 0;
        const versionChip = buildNum > 0 ? `${versionTag} · build ${buildNum}` : versionTag;
        const releaseNotes = typeof updateStatus.releaseNotes === 'string' ? updateStatus.releaseNotes.trim() : '';
        const showProgress =
            pres.state === 'checking' ||
            pres.state === 'downloading' ||
            pres.state === 'verifying' ||
            pres.state === 'installing' ||
            pres.state === 'restarting';

        let actionHtml = '';
        if (pres.state === 'idle' || pres.state === 'up_to_date') {
            actionHtml = `<button type="button" class="btn-tonal" id="update-check-btn">Check for Updates</button>`;
        } else if (pres.state === 'available') {
            const btnLabel = pres.latestTag ? `Update to ${pres.latestTag}` : 'Update Now';
            actionHtml = `<button type="button" class="btn-primary" id="update-install-btn">${store.escapeHtml(btnLabel)}</button>`;
        } else if (pres.state === 'downloading') {
            actionHtml = `<button type="button" class="btn-secondary" id="update-cancel-btn">Cancel</button>`;
        } else if (pres.state === 'error') {
            actionHtml = `<button type="button" class="btn-tonal" id="update-retry-btn">${updateStatus.authError ? 'Reconnect Bridge' : 'Retry'}</button>`;
        } else {
            const busyLabels = {
                checking: 'Checking',
                verifying: 'Verifying',
                installing: 'Installing',
                restarting: 'Restarting',
            };
            const busyLabel = busyLabels[pres.state] || 'Working';
            actionHtml = `
              <button type="button" class="btn-secondary" disabled>
                <span class="update-spinner" aria-hidden="true"></span>
                <span>${busyLabel}</span>
              </button>`;
        }

        let progressMetaHtml = '';
        if (pres.state === 'downloading' || pres.state === 'verifying' || pres.state === 'installing') {
            const pctText = pres.percent !== null ? `${pres.percent}%` : '';
            const bytesText = pres.totalBytes > 0
                ? `${formatBytes(pres.downloadedBytes)} / ${formatBytes(pres.totalBytes)}`
                : (pres.downloadedBytes > 0 ? formatBytes(pres.downloadedBytes) : '');
            if (pctText || bytesText) {
                progressMetaHtml = `
                  <div class="update-progress-meta tnum">
                    <span>${store.escapeHtml(pctText)}</span>
                    <span>${store.escapeHtml(bytesText)}</span>
                  </div>`;
            }
        }

        const fillWidth = pres.hasDeterminateProgress && pres.percent !== null
            ? Math.max(2, Math.min(100, pres.percent))
            : 36;
        const isIndeterminate = !pres.hasDeterminateProgress || pres.percent === null || pres.state !== 'downloading';

        return `
          <section class="section-card update-card" id="more-update-card">
            <div class="update-card-header">
              <div class="update-card-info">
                <div class="update-title-row">
                  <span class="update-card-title">App Update</span>
                  <span class="update-version-chip tnum">${store.escapeHtml(versionChip)}</span>
                </div>
                <div class="update-status-row ${pres.textClass}">
                  <span class="update-status-dot ${pres.dotClass}" aria-hidden="true"></span>
                  <span class="update-status-text">${store.escapeHtml(pres.label)}</span>
                </div>
              </div>
              <div class="update-card-actions">${actionHtml}</div>
            </div>
            ${showProgress ? `
              <div class="update-progress-wrap">
                <div class="update-progress-bar${isIndeterminate ? ' is-indeterminate' : ''}" role="progressbar" aria-valuemin="0" aria-valuemax="100"${isIndeterminate ? '' : ` aria-valuenow="${pres.percent}"`}>
                  <div class="update-progress-fill" style="width:${fillWidth}%;"></div>
                </div>
                ${progressMetaHtml}
              </div>` : ''}
            ${releaseNotes ? `
              <details class="update-notes-details" id="update-notes-details"${updateNotesOpen ? ' open' : ''}>
                <summary class="update-notes-summary">What's new${pres.latestTag ? ` in ${store.escapeHtml(pres.latestTag)}` : ''}</summary>
                <div class="update-notes-body">${store.escapeHtml(releaseNotes)}</div>
              </details>` : ''}
          </section>`;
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

    function renderSyncSummary(summary) {
        if (!summary || typeof summary !== 'object') return '';
        const items = [
            {
                label: 'Extension Repos',
                value: Number(summary.extensionRepos) || 0,
                delta: Number(summary.extensionReposAdded) || 0,
                deltaPrefix: '+',
            },
            {
                label: 'Installed Extensions',
                value: Number(summary.extensions) || 0,
                delta: Number(summary.extensionsInstalled) || 0,
                deltaPrefix: '+',
            },
            {
                label: 'Library Mangas',
                value: Number(summary.manga) || 0,
                delta: Number(summary.mangaImported) || 0,
                deltaPrefix: '+',
            },
            {
                label: 'Categories',
                value: Number(summary.categories) || 0,
                delta: 0,
                deltaPrefix: '',
            },
            {
                label: 'Chapters Updated',
                value: Number(summary.chaptersUpdated) || 0,
                delta: 0,
                deltaPrefix: '',
            },
        ];
        const warnings = Array.isArray(summary.warnings)
            ? summary.warnings.filter((w) => typeof w === 'string' && w.trim().length > 0)
            : [];

        return `
          <div class="sync-summary-grid" aria-label="Last sync summary">
            ${items.map((item) => `
              <div class="sync-stat-tile">
                <div class="sync-stat-value tnum">${item.value}${item.delta > 0 ? `<span class="sync-stat-delta">${item.deltaPrefix}${item.delta}</span>` : ''}</div>
                <div class="sync-stat-label">${store.escapeHtml(item.label)}</div>
              </div>`).join('')}
          </div>
          ${warnings.length > 0 ? `
            <div class="sync-warning-box" role="status">
              <div class="sync-warning-title">Sync warnings (${warnings.length})</div>
              <ul class="sync-warning-list">
                ${warnings.map((w) => `<li>${store.escapeHtml(w)}</li>`).join('')}
              </ul>
            </div>` : ''}`;
    }

    function renderSyncSection() {
        if (!syncStatus || syncStatus.available === false) {
            return `
              <section class="section-card" id="more-sync-card" style="padding:18px 20px;margin-bottom:16px;">
                <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;margin-bottom:8px;flex-wrap:wrap;">
                  <div style="font-size:16px;font-weight:600;">Google Drive Cloud Sync</div>
                  <div style="display:flex;align-items:center;gap:8px;">
                    <span class="chip" style="pointer-events:none;">Offline</span>
                    <button type="button" class="btn-ghost" id="sync-reconnect-btn">Reconnect Bridge</button>
                  </div>
                </div>
                <p style="margin:0;font-size:13px;color:var(--ink-muted);">
                  Launch TachiMeowmi from the desktop app to enable direct Google Drive sync with Android.
                </p>
              </section>`;
        }

        const isConnected = Boolean(syncStatus.isSignedIn);
        const hasCreds = Boolean(syncStatus.hasCredentials);
        const usingBuiltIn = Boolean(syncStatus.usingBuiltInCredentials);
        const isBusy = Boolean(syncStatus.isBusy);
        const autoSync = Boolean(syncStatus.autoSync);
        const hasDriveFileScope = Boolean(syncStatus.hasDriveFileScope);
        const backupChapters = Boolean(syncStatus.backupDownloadedChapters);
        const deleteDriveOnLocalDelete = syncStatus.deleteDriveBackupOnLocalDelete !== undefined
            ? Boolean(syncStatus.deleteDriveBackupOnLocalDelete)
            : true;
        const authError = Boolean(syncStatus.authError);
        const lastError = typeof syncStatus.lastError === 'string' ? syncStatus.lastError.trim() : '';
        const hasError = authError || lastError.length > 0;

        const badgeColor = authError
            ? 'var(--error)'
            : isConnected
                ? 'var(--tertiary)'
                : 'var(--ink-muted)';
        const badgeLabel = authError
            ? 'Bridge error'
            : isConnected
                ? 'Connected'
                : 'Not connected';

        const statusLine = authError
            ? (lastError || syncStatus.statusText || 'Bridge authorization failed. Click Reconnect Bridge.')
            : isConnected
                ? (syncStatus.statusText || 'Connected to your private Google Drive.')
                : hasCreds
                    ? 'Sign in with your Google account to sync your library across devices.'
                    : (syncStatus.statusText || 'Not connected');

        const canSignIn = Boolean(syncStatus.available && hasCreds && !isBusy && !authError);

        return `
          <section class="section-card" id="more-sync-card" style="padding:18px 20px;margin-bottom:16px;">
            <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;margin-bottom:10px;">
              <div style="min-width:0;flex:1;">
                <div style="font-size:16px;font-weight:600;">Google Drive Cloud Sync</div>
                <div style="font-size:13px;color:var(--ink-muted);margin-top:2px;">${store.escapeHtml(statusLine)}${syncStatus.lastSyncedAt && !authError ? ` · Last synced ${store.escapeHtml(syncStatus.lastSyncedAt)}` : ''}</div>
              </div>
              <span style="display:inline-flex;align-items:center;gap:6px;font-size:12px;font-weight:600;color:${badgeColor};flex-shrink:0;">
                <span style="width:8px;height:8px;border-radius:50%;background:${badgeColor};display:inline-block;"></span>
                ${badgeLabel}
              </span>
            </div>

            ${hasError ? `
              <div class="sync-error-banner" role="alert">
                <div class="sync-error-text" style="word-break:break-word;user-select:text;">${formatSyncErrorHtml(lastError || statusLine)}</div>
                <button type="button" class="btn-secondary" id="sync-reconnect-btn">Reconnect Bridge</button>
              </div>` : ''}

            ${isConnected && !hasDriveFileScope && !authError ? `
              <div class="sync-scope-banner" role="status">
                <div class="sync-scope-text">Reconnect Google to grant Drive Library access (drive.file) for .cbz chapter backup and extension-free reading.</div>
                <button type="button" class="btn-secondary" id="sync-grant-drive-btn"${isBusy ? ' disabled' : ''}>Reconnect Google</button>
              </div>` : ''}

            ${isConnected ? renderSyncSummary(syncStatus.summary) : ''}

            <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap;margin-top:12px;">
              ${isConnected
                  ? `<button type="button" class="btn-primary" id="sync-run-btn"${isBusy || authError ? ' disabled' : ''}>${isBusy ? 'Syncing...' : 'Sync Now'}</button>`
                  : `<button type="button" class="btn-primary" id="sync-login-btn"${canSignIn ? '' : ' disabled'}>Sign in with Google</button>`}
              ${isConnected
                  ? `<button type="button" class="btn-secondary" id="sync-login-btn"${isBusy || authError ? ' disabled' : ''}>Reconnect Google</button>
                     ${hasDriveFileScope ? `<a class="btn-secondary" href="#drive" style="text-decoration:none;">Browse Drive Backups</a>` : ''}
                     <button type="button" class="btn-ghost" id="sync-logout-btn"${isBusy || authError ? ' disabled' : ''}>Sign Out</button>`
                  : ''}
              <label style="display:inline-flex;align-items:center;gap:8px;font-size:13px;color:var(--ink);cursor:pointer;margin-left:auto;">
                <input type="checkbox" id="sync-autosync-toggle"${autoSync ? ' checked' : ''}${!isConnected || authError ? ' disabled' : ''}/>
                <span>Auto-sync every 15 min</span>
              </label>
            </div>

            <div class="sync-backup-settings">
              <label class="sync-toggle-row${!isConnected || authError ? ' is-disabled' : ''}">
                <input type="checkbox" id="sync-backup-chapters-toggle"${backupChapters ? ' checked' : ''}${!isConnected || authError ? ' disabled' : ''}/>
                <span>Back up downloaded chapters to Google Drive (.cbz)</span>
              </label>
              <label class="sync-toggle-row is-sub${!isConnected || authError || !backupChapters ? ' is-disabled' : ''}">
                <input type="checkbox" id="sync-delete-drive-toggle"${deleteDriveOnLocalDelete ? ' checked' : ''}${!isConnected || authError || !backupChapters ? ' disabled' : ''}/>
                <span>Delete chapter from Google Drive when deleted locally</span>
              </label>
            </div>

            <details id="sync-setup-details"${setupOpen || (!hasCreds && !authError) ? ' open' : ''} style="margin-top:14px;padding-top:12px;border-top:1px solid var(--outline-variant);">
              <summary style="cursor:pointer;font-size:12px;font-weight:600;color:var(--ink-muted);user-select:none;">${hasCreds ? 'Advanced: Custom Google credentials' : 'Google Cloud Setup'}</summary>
              <form id="sync-creds-form" style="margin-top:12px;display:flex;flex-direction:column;gap:10px;max-width:460px;">
                ${usingBuiltIn ? `
                  <div class="sync-info-note">
                    Built-in Google Cloud credentials are active. You do not need to change these settings unless you want to use your own OAuth credentials.
                  </div>` : ''}
                <div style="font-size:12px;color:var(--ink-muted);">
                  ${hasCreds && syncStatus.clientIdMasked
                      ? `Saved Client ID: <span class="tnum mono">${store.escapeHtml(syncStatus.clientIdMasked)}</span>. Enter a new Client ID to override it, and leave the secret blank to keep the saved secret.`
                      : hasCreds
                          ? 'Credentials are saved privately on this PC. Enter a new Client ID to override them, and leave the secret blank to keep the saved secret.'
                          : 'Enter your Google OAuth Desktop Client ID and Secret once. Stored privately on this PC.'}
                </div>
                <input class="search-input" type="text" id="sync-client-id" placeholder="${hasCreds ? 'New Desktop Client ID (optional)' : 'Desktop Client ID'}" autocomplete="off"${hasCreds ? '' : ' required'}/>
                <input class="search-input" type="password" id="sync-client-secret" placeholder="${hasCreds ? 'Leave blank to keep saved secret' : 'Desktop Client Secret'}" autocomplete="off"${hasCreds ? '' : ' required'}/>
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
            <p style="margin:0 0 14px;font-size:13px;color:var(--ink-muted);">Export or restore compatible .tachibk backups. Restored backups automatically sync to Google Drive and Android when connected.</p>
            <div style="display:flex;gap:10px;flex-wrap:wrap;align-items:center;">
              <button type="button" class="btn-primary" id="backup-export-btn">Export .tachibk Backup</button>
              <label class="btn-secondary" style="cursor:pointer;display:inline-flex;align-items:center;">
                <span>Restore .tachibk Backup</span>
                <input type="file" id="backup-restore-input" accept=".tachibk,.proto.gz,.gz" style="display:none;"/>
              </label>
            </div>
          </section>`;
    }

    function bindUpdateEvents() {
        container.querySelector('#update-notes-details')?.addEventListener('toggle', (e) => {
            updateNotesOpen = e.currentTarget.open;
        });

        container.querySelector('#update-check-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                const res = await updaterBridge.checkForUpdates();
                if (res?.update) {
                    updateStatus = res.update;
                } else if (!res?.ok) {
                    updateStatus = {
                        ...(updateStatus || { available: true }),
                        available: true,
                        authError: Boolean(res?.authError),
                        state: 'error',
                        error: res?.error || 'Could not check for updates.',
                    };
                    store.showToast(res?.error || 'Could not check for updates.', 'error');
                }
                rerenderUpdateCard();
                syncUpdatePolling();
            } catch (err) {
                store.showToast(err?.message || 'Could not check for updates.', 'error');
                btn.disabled = false;
            }
        });

        container.querySelector('#update-install-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                const res = await updaterBridge.installUpdate();
                if (res?.update) {
                    updateStatus = res.update;
                } else if (!res?.ok) {
                    store.showToast(res?.error || 'Could not start update.', 'error');
                }
                rerenderUpdateCard();
                syncUpdatePolling();
            } catch (err) {
                store.showToast(err?.message || 'Could not start update.', 'error');
                btn.disabled = false;
            }
        });

        container.querySelector('#update-cancel-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                const res = await updaterBridge.cancelUpdate();
                if (res?.update) {
                    updateStatus = res.update;
                } else if (!res?.ok) {
                    store.showToast(res?.error || 'Could not cancel update.', 'error');
                }
                rerenderUpdateCard();
                syncUpdatePolling();
            } catch (err) {
                store.showToast(err?.message || 'Could not cancel update.', 'error');
                btn.disabled = false;
            }
        });

        container.querySelector('#update-retry-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            if (updateStatus?.authError) {
                await reconnectBridge(btn);
                return;
            }
            btn.disabled = true;
            try {
                const res = await updaterBridge.checkForUpdates();
                if (res?.update) {
                    updateStatus = res.update;
                } else if (!res?.ok) {
                    store.showToast(res?.error || 'Update check failed.', 'error');
                }
                rerenderUpdateCard();
                syncUpdatePolling();
            } catch (err) {
                store.showToast(err?.message || 'Update check failed.', 'error');
                btn.disabled = false;
            }
        });
    }

    function bindSyncEvents() {
        container.querySelector('#sync-reconnect-btn')?.addEventListener('click', (e) => {
            reconnectBridge(e.currentTarget);
        });

        container.querySelector('#sync-setup-details')?.addEventListener('toggle', (e) => {
            setupOpen = e.currentTarget.open;
        });

        container.querySelector('#sync-creds-form')?.addEventListener('submit', async (e) => {
            e.preventDefault();
            const hasCreds = Boolean(syncStatus?.hasCredentials);
            const idInput = container.querySelector('#sync-client-id');
            const secretInput = container.querySelector('#sync-client-secret');
            const clientId = idInput?.value.trim() || '';
            const clientSecret = secretInput?.value.trim() || '';

            if (!hasCreds && (!clientId || !clientSecret)) {
                store.showToast('Enter both Desktop Client ID and Secret.', 'warning');
                return;
            }
            if (hasCreds && !clientId && !clientSecret) {
                setupOpen = false;
                store.showToast('Keeping existing Google credentials.', 'info');
                rerenderSyncCard();
                return;
            }
            if (hasCreds && !clientId && clientSecret) {
                store.showToast('Enter the Client ID to go with the new secret.', 'warning');
                return;
            }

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
                rerenderSyncCard();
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
                rerenderSyncCard();
            } catch (err) {
                store.showToast(err?.message || 'Sign-in cancelled or failed.', 'error');
                syncStatus = await syncBridge.getStatus().catch(() => syncStatus);
                rerenderSyncCard();
            }
        });

        container.querySelector('#sync-logout-btn')?.addEventListener('click', () => {
            store.openModal(`
              <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Sign Out of Google Drive</h2>
              <p style="margin:0 0 18px;font-size:14px;color:var(--ink-muted);">Disconnect this PC from Google Drive sync? Your local library and Android backup stay intact.</p>
              <div style="display:flex;justify-content:flex-end;gap:8px;">
                <button type="button" class="btn-secondary" id="sync-logout-cancel">Cancel</button>
                <button type="button" class="btn-danger" id="sync-logout-confirm">Sign Out</button>
              </div>
            `, (modal) => {
                modal.querySelector('#sync-logout-cancel')?.addEventListener('click', () => store.closeModal());
                modal.querySelector('#sync-logout-confirm')?.addEventListener('click', async (ev) => {
                    const confirmBtn = ev.currentTarget;
                    confirmBtn.disabled = true;
                    try {
                        const res = await syncBridge.logout();
                        if (!res?.ok) throw new Error(res?.error || 'Could not sign out.');
                        syncStatus = res.status || await syncBridge.getStatus();
                        store.closeModal();
                        store.showToast('Signed out of Google Drive.', 'info');
                        rerenderSyncCard();
                    } catch (err) {
                        store.showToast(err?.message || 'Could not sign out.', 'error');
                        confirmBtn.disabled = false;
                    }
                });
            });
        });

        container.querySelector('#sync-run-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            btn.textContent = 'Syncing...';
            try {
                const res = await syncBridge.runSync();
                if (!res?.ok) throw new Error(res?.error || 'Sync failed.');
                syncStatus = res.status || await syncBridge.getStatus();
                const toastMsg = typeof res.summary === 'string' && res.summary.trim()
                    ? res.summary
                    : 'Sync complete.';
                store.showToast(toastMsg, 'success');
                rerenderSyncCard();
            } catch (err) {
                store.showToast(err?.message || 'Sync failed.', 'error');
                btn.disabled = false;
                btn.textContent = 'Sync Now';
            }
        });

        container.querySelector('#sync-grant-drive-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                const res = await syncBridge.login();
                if (!res?.ok) throw new Error(res?.error || 'Google sign-in failed.');
                syncStatus = res.status || await syncBridge.getStatus();
                store.showToast('Google Drive Library access updated.', 'success');
                rerenderSyncCard();
            } catch (err) {
                store.showToast(err?.message || 'Sign-in cancelled or failed.', 'error');
                syncStatus = await syncBridge.getStatus().catch(() => syncStatus);
                rerenderSyncCard();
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

        container.querySelector('#sync-backup-chapters-toggle')?.addEventListener('change', async (e) => {
            const enabled = Boolean(e.target.checked);
            try {
                const res = await syncBridge.updateSettings({ backupDownloadedChapters: enabled });
                if (!res?.ok) throw new Error(res?.error || 'Failed to update chapter backup setting.');
                if (res?.status) {
                    syncStatus = res.status;
                } else {
                    syncStatus = { ...syncStatus, backupDownloadedChapters: enabled };
                }
                rerenderSyncCard();
                store.showToast(
                    enabled
                        ? 'Google Drive chapter backup enabled.'
                        : 'Google Drive chapter backup disabled.',
                    'info',
                );
            } catch (err) {
                e.target.checked = !enabled;
                store.showToast(err?.message || 'Failed to update chapter backup setting.', 'error');
            }
        });

        container.querySelector('#sync-delete-drive-toggle')?.addEventListener('change', async (e) => {
            const enabled = Boolean(e.target.checked);
            try {
                const res = await syncBridge.updateSettings({ deleteDriveBackupOnLocalDelete: enabled });
                if (!res?.ok) throw new Error(res?.error || 'Failed to update Drive delete setting.');
                if (res?.status) {
                    syncStatus = res.status;
                } else {
                    syncStatus = { ...syncStatus, deleteDriveBackupOnLocalDelete: enabled };
                }
                store.showToast(
                    enabled
                        ? 'Local deletes will also remove Drive backups.'
                        : 'Drive backups will be kept when local downloads are deleted.',
                    'info',
                );
            } catch (err) {
                e.target.checked = !enabled;
                store.showToast(err?.message || 'Failed to update Drive delete setting.', 'error');
            }
        });
    }

    function bindDownloadEvents() {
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
    }

    function bindEvents() {
        bindUpdateEvents();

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

        bindSyncEvents();
        bindDownloadEvents();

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
                if (syncStatus?.available && syncStatus?.isSignedIn) {
                    store.showToast('Backup restored. Syncing to Google Drive...', 'info');
                    try {
                        const res = await syncBridge.runSync();
                        if (!res?.ok) throw new Error(res?.error || 'Sync failed.');
                        syncStatus = res.status || await syncBridge.getStatus().catch(() => syncStatus);
                        rerenderSyncCard();
                        store.showToast('Backup synced to Google Drive.', 'success');
                    } catch (syncErr) {
                        syncStatus = await syncBridge.getStatus().catch(() => syncStatus);
                        rerenderSyncCard();
                        store.showToast(syncErr?.message || 'Backup restored, but Google Drive sync failed.', 'error');
                    }
                } else {
                    store.showToast('Backup restored.', 'success');
                }
            } catch (err) {
                store.showToast(err?.message || 'Backup restore failed.', 'error');
            } finally {
                e.target.value = '';
            }
        });
    }

    function rerenderUpdateCard() {
        if (destroyed) return;
        const el = container.querySelector('#more-update-card');
        if (el) {
            el.outerHTML = renderUpdateSection();
            bindUpdateEvents();
        }
    }

    function rerenderSyncCard() {
        if (destroyed) return;
        const el = container.querySelector('#more-sync-card');
        if (el) {
            el.outerHTML = renderSyncSection();
            bindSyncEvents();
        }
    }

    function render() {
        if (destroyed) return;
        container.innerHTML = `
          <div class="page-header">
            <h1 style="margin:0;">More</h1>
          </div>
          ${renderUpdateSection()}
          ${renderThemeCard()}
          ${renderSyncSection()}
          ${renderDownloadsSection()}
          ${renderCategoriesSection()}
          ${renderBackupSection()}
        `;
        bindEvents();
    }

    async function refreshUpdateStatus() {
        if (updatePollInFlight || destroyed) return;
        updatePollInFlight = true;
        try {
            const nextUpdate = await updaterBridge.getStatus();
            if (destroyed) return;
            updateStatus = nextUpdate || { available: false };
            rerenderUpdateCard();
            syncUpdatePolling();
        } catch {
            // Silent on background poll failure.
        } finally {
            updatePollInFlight = false;
        }
    }

    async function refreshDownloads() {
        try {
            const res = await api.getDownloadStatus();
            if (destroyed) return;
            downloadStatus = res || { state: 'STOPPED', queue: [] };
            const el = container.querySelector('#more-downloads-card');
            if (el) {
                el.outerHTML = renderDownloadsSection();
                bindDownloadEvents();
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
        const [catRes, dlRes, sStatus, uStatus] = await Promise.all([
            api.getCategories().catch(() => []),
            api.getDownloadStatus().catch(() => ({ state: 'STOPPED', queue: [] })),
            syncBridge.getStatus().catch(() => ({ available: false })),
            updaterBridge.getStatus().catch(() => ({ available: false })),
        ]);
        if (destroyed) return () => {
            destroyed = true;
            clearPoll();
            clearUpdatePoll();
        };
        categories = Array.isArray(catRes) ? catRes : (catRes?.nodes || []);
        downloadStatus = dlRes || { state: 'STOPPED', queue: [] };
        syncStatus = sStatus || { available: false };
        updateStatus = uStatus || { available: false };
    } catch {
        if (destroyed) return () => {
            destroyed = true;
            clearPoll();
            clearUpdatePoll();
        };
    }

    render();
    syncUpdatePolling();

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
        clearUpdatePoll();
    };
}
