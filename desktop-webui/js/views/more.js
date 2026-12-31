import {
    api,
    bookmarksBridge,
    driveBridge,
    filterCategoriesByVault,
    filterMangasByVault,
    isMangaHiddenByVault,
    resolveAssetUrl,
    supabaseBridge,
    syncBridge,
    updaterBridge,
    vaultBridge,
} from '../graphql.js';
import { MANGADEX_ROUTE } from '../mangadex-follows.js';
import { NHENTAI_ROUTE } from '../nhentai-favorites.js';
import { SORT_OPTIONS, VALID_SORT_KEYS, defaultSortDirection, store } from '../state.js';
import {
    TRACKER_OAUTH_MAX_AGE_MS,
    cancelTrackerOAuth,
    readTrackerOAuthStatus,
    startTrackerOAuth,
} from '../tracker-oauth.js';
import {
    bookmarkCollections,
    collectionOptions,
    editCollection,
    forgetMembership,
    needsBookmarkLibrary,
    visibleBookmarks,
} from '../notebook.js';
import { dailyGoal, localDay, pendingActivity, readingVault, summarizeActivity } from '../reading-activity.js';

const TRACKER_OAUTH_POLL_MS = 2000;

const APP_SEAL_HTML = '<img class="more-app-seal" src="/icons/icon-192.png?v=2" width="44" height="44" alt="" aria-hidden="true"/>';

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

const SETTINGS_TABS = [
    { id: 'appearance', label: 'Appearance & Display' },
    { id: 'reader', label: 'Reader Defaults' },
    { id: 'library', label: 'Library & Metadata' },
    { id: 'browse', label: 'Browse & Extensions' },
    { id: 'sync', label: 'Cloud Sync & Drive' },
    { id: 'tracking', label: 'Tracking Accounts' },
];

const SYNC_INTERVALS = [5, 10, 15, 30, 60, 180, 360];

const LANGUAGES = [
    { value: 'all', label: 'All Languages' },
    { value: 'en', label: 'English (EN)' },
    { value: 'ja', label: 'Japanese (JA)' },
    { value: 'ko', label: 'Korean (KO)' },
    { value: 'zh', label: 'Chinese (ZH)' },
    { value: 'es', label: 'Spanish (ES)' },
    { value: 'fr', label: 'French (FR)' },
    { value: 'de', label: 'German (DE)' },
    { value: 'pt', label: 'Portuguese (PT)' },
    { value: 'it', label: 'Italian (IT)' },
    { value: 'ru', label: 'Russian (RU)' },
    { value: 'id', label: 'Indonesian (ID)' },
    { value: 'vi', label: 'Vietnamese (VI)' },
];

const KEEP_DRIVE_COPY_NOTE = 'Keep-Drive-Copy policy: local cleanup never deletes Google Drive copies. Drive removals are explicit Move-to-Trash actions only.';
const VAULT_DISCLOSURE_TEXT = "I understand this Windows UI PIN lock does not encrypt Suwayomi's local database or localhost API (127.0.0.1:4567).";

const DEFAULT_BACKUP_STATUS = {
    isRunning: false,
    backedUpCount: 0,
    totalQueued: 0,
    completedCount: 0,
    currentTitle: '',
    currentChapter: '',
    statusText: '',
    lastError: '',
    lastCompletedAt: '',
    hasDriveFileScope: false,
    backupDownloadedChapters: false,
};

const BACK_ICON = `
<svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M12.5 4.5L7 10l5.5 5.5"/>
</svg>`;

function safeExternalUrl(raw) {
    if (typeof raw !== 'string') return '';
    const trimmed = raw.trim();
    if (!trimmed) return '';
    try {
        const parsed = new URL(trimmed);
        if (parsed.protocol === 'https:' || parsed.protocol === 'http:') {
            return parsed.href;
        }
        return '';
    } catch {
        return '';
    }
}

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
        const safeUrl = safeExternalUrl(url);
        if (safeUrl) {
            const escUrl = store.escapeHtml(safeUrl);
            html += `<a href="${escUrl}" target="_blank" rel="noopener noreferrer" style="color:inherit;text-decoration:underline;word-break:break-all;user-select:text;">${escUrl}</a>`;
        } else {
            html += store.escapeHtml(url);
        }
        html += store.escapeHtml(trailing);
        lastIndex = start + match[0].length;
    }
    html += store.escapeHtml(raw.slice(lastIndex));
    return html;
}

function readAppSettings() {
    const raw = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
    return {
        incognitoMode: Boolean(raw?.incognitoMode),
        downloadedOnly: Boolean(raw?.downloadedOnly),
        autoFetchSynopsis: raw?.autoFetchSynopsis !== false,
        libraryGridColumns: ['compact', 'comfortable', 'spacious'].includes(raw?.libraryGridColumns)
            ? raw.libraryGridColumns
            : 'comfortable',
        libraryDefaultSort: VALID_SORT_KEYS.has(raw?.libraryDefaultSort)
            ? raw.libraryDefaultSort
            : 'lastUpdated',
        showUnreadBadge: raw?.showUnreadBadge !== false,
        showDownloadBadge: raw?.showDownloadBadge !== false,
        showContinueReading: raw?.showContinueReading !== false,
        homeHoverPreview: raw?.homeHoverPreview !== false,
        contentFilterMode: ['safe', 'mixed', 'all'].includes(raw?.contentFilterMode)
            ? raw.contentFilterMode
            : 'safe',
        preferredLanguage: String(raw?.preferredLanguage || 'en').trim() || 'en',
        confirmMarkRead: Boolean(raw?.confirmMarkRead),
    };
}

function normalizeBackupStatus(raw) {
    if (!raw || typeof raw !== 'object') return { ...DEFAULT_BACKUP_STATUS };
    return {
        isRunning: Boolean(raw.isRunning),
        backedUpCount: Math.max(0, Math.trunc(Number(raw.backedUpCount) || 0)),
        totalQueued: Math.max(0, Math.trunc(Number(raw.totalQueued) || 0)),
        completedCount: Math.max(0, Math.trunc(Number(raw.completedCount) || 0)),
        currentTitle: String(raw.currentTitle || ''),
        currentChapter: String(raw.currentChapter || ''),
        statusText: String(raw.statusText || ''),
        lastError: String(raw.lastError || ''),
        lastCompletedAt: String(raw.lastCompletedAt || ''),
        hasDriveFileScope: Boolean(raw.hasDriveFileScope),
        backupDownloadedChapters: Boolean(raw.backupDownloadedChapters),
    };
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

function isPrimaryTracker(tracker) {
    const id = Number(tracker?.id);
    const name = String(tracker?.name || '');
    return id === 1 || id === 2 || id === 7 || /myanimelist|anilist|mangaupdates/i.test(name);
}

function computeLibraryStats(library = []) {
    const list = Array.isArray(library) ? library : [];
    let totalSeries = list.length;
    let chaptersRead = 0;
    let chaptersUnread = 0;
    let chaptersDownloaded = 0;
    let chaptersBookmarked = 0;
    const sourceCounts = new Map();
    const genreCounts = new Map();

    for (const m of list) {
        const unread = Math.max(0, Number(m?.unreadCount) || 0);
        const downloaded = Math.max(0, Number(m?.downloadCount) || 0);
        const bookmarked = Math.max(0, Number(m?.bookmarkCount) || 0);
        let read = 0;
        if (Number.isFinite(Number(m?.readCount)) && Number(m?.readCount) >= 0) {
            read = Math.trunc(Number(m.readCount));
        } else {
            const total = Number(m?.libraryChapters?.totalCount ?? m?.chapters?.totalCount);
            // A chapter number isn't a count. Folded titles have per-upload totals.
            const unreadUploads = m?.uploadUnreadCount ?? unread;
            if (Number.isInteger(total) && total >= unreadUploads) read = total - unreadUploads;
        }
        chaptersRead += read;
        chaptersUnread += unread;
        chaptersDownloaded += downloaded;
        chaptersBookmarked += bookmarked;

        const srcName = String(m?.source?.displayName || m?.sourceId || 'Unknown').trim() || 'Unknown';
        sourceCounts.set(srcName, (sourceCounts.get(srcName) || 0) + 1);

        const genres = Array.isArray(m?.genre) ? m.genre : [];
        for (const rawGenre of genres) {
            const g = String(rawGenre || '').trim();
            if (!g) continue;
            genreCounts.set(g, (genreCounts.get(g) || 0) + 1);
        }
    }

    const totalChapters = chaptersRead + chaptersUnread;
    const completionPct = totalChapters > 0 ? Math.round((chaptersRead / totalChapters) * 100) : 0;

    const topSources = Array.from(sourceCounts.entries())
        .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
        .slice(0, 8)
        .map(([label, count]) => ({ label, count }));

    const topGenres = Array.from(genreCounts.entries())
        .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
        .slice(0, 10)
        .map(([label, count]) => ({ label, count }));

    return {
        totalSeries,
        chaptersRead,
        chaptersUnread,
        chaptersDownloaded,
        chaptersBookmarked,
        completionPct,
        topSources,
        topGenres,
    };
}

export async function renderMoreView(container, params = {}) {
    const rawSection = String(params?.section || '').toLowerCase();
    const activeSection = ['settings', 'stats', 'bookmarks', 'vault'].includes(rawSection) ? rawSection : '';

    let destroyed = false;
    let pollTimer = null;
    let updatePollTimer = null;
    let backupPollTimer = null;
    let updatePollInFlight = false;
    let backupPollInFlight = false;

    let categories = [];
    let downloadStatus = { state: 'STOPPED', queue: [] };
    let syncStatus = null;
    let supabaseStatus = null;
    let updateStatus = null;
    let backupStatus = { ...DEFAULT_BACKUP_STATUS };
    let vaultAvailable = false;
    let vaultRequest = 0;
    let vaultState = {
        enabled: false,
        hasPin: false,
        isUnlocked: false,
        acceptedLocalDbCaveat: false,
        hiddenCategoryNames: [],
        hiddenMangaKeys: [],
    };
    let setupOpen = false;
    let updateNotesOpen = false;

    let activeSettingsTab = 'appearance';
    let trackers = [];
    let trackersError = '';
    let statsLibrary = [];
    let statsError = '';
    let statsRequest = 0;
    let bookmarksList = [];
    let bookmarksOffline = false;
    let bookmarksError = '';
    let bookmarkRequest = 0;
    let collectionFilter = '';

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

    function clearBackupPoll() {
        if (backupPollTimer) {
            clearInterval(backupPollTimer);
            backupPollTimer = null;
        }
    }

    function syncUpdatePolling() {
        const shouldPoll = Boolean(
            activeSection === '' &&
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
                void refreshUpdateStatus();
            }, 700);
        } else if (!shouldPoll && updatePollTimer) {
            clearUpdatePoll();
        }
    }

    function syncBackupPolling() {
        const shouldPoll = Boolean(
            activeSection === '' &&
            backupStatus?.isRunning,
        );
        if (shouldPoll && !backupPollTimer && !destroyed) {
            backupPollTimer = setInterval(() => {
                if (destroyed) {
                    clearBackupPoll();
                    return;
                }
                void refreshBackupStatus();
            }, 1200);
        } else if (!shouldPoll && backupPollTimer) {
            clearBackupPoll();
        }
    }

    async function refreshBackupStatus() {
        if (backupPollInFlight || destroyed) return;
        backupPollInFlight = true;
        try {
            const res = await driveBridge.getBackupStatus();
            if (destroyed) return;
            if (res?.ok && res?.backup) {
                backupStatus = normalizeBackupStatus(res.backup);
                rerenderDriveBackupCard();
                syncBackupPolling();
            }
        } catch {
            // Silent on background poll failure.
        } finally {
            backupPollInFlight = false;
        }
    }

    function dispatchVaultChanged(nextVault) {
        if (nextVault && typeof nextVault === 'object') {
            vaultState = nextVault;
        }
        if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function') {
            window.dispatchEvent(new CustomEvent('tachimeowmi:vault-changed', { detail: vaultState }));
        }
    }

    function applyVaultUpdate(nextVault, available) {
        if (typeof available === 'boolean') {
            vaultAvailable = available;
        }
        if (nextVault && typeof nextVault === 'object') {
            vaultState = nextVault;
        }
        if (destroyed) return;
        if (activeSection === '') {
            rerenderVaultCard();
            rerenderCategoriesCard();
        } else if (activeSection === 'vault') {
            vaultRequest++;
            renderVaultPage();
        } else if (activeSection === 'settings') {
            if (activeSettingsTab === 'sync') {
                renderSettingsView();
            }
        }
    }

    function onVaultChanged(event) {
        if (destroyed) return;
        if (activeSection === 'stats') {
            // A lock event can contain an offline fallback, never an authorization.
            void loadStats();
            return;
        }
        if (activeSection === 'bookmarks') {
            store.closeModal();
            void loadBookmarks();
            return;
        }
        if (event?.detail && typeof event.detail === 'object') {
            applyVaultUpdate(event.detail);
        } else {
            void vaultBridge.getStatus().then((res) => {
                if (destroyed) return;
                applyVaultUpdate(res.vault, res.ok === true);
            });
        }
    }

    function onSettingsChanged() {
        if (destroyed) return;
        if (activeSection === '') {
            const incEl = container.querySelector('#mode-incognito-toggle');
            const dlEl = container.querySelector('#mode-downloaded-only-toggle');
            const cur = readAppSettings();
            if (incEl) incEl.checked = cur.incognitoMode;
            if (dlEl) dlEl.checked = cur.downloadedOnly;
        }
    }

    function renderSubNav() {
        if (!activeSection) return '';
        const tabs = [
            { id: '', label: 'Overview', href: '#more' },
            { id: 'settings', label: 'Settings', href: '#more/settings' },
            { id: 'stats', label: 'Stats', href: '#more/stats' },
            { id: 'bookmarks', label: 'Bookmarks', href: '#more/bookmarks' },
            { id: 'vault', label: 'Vault', href: '#more/vault' },
        ];
        return `
          <div class="more-subnav">
            <a class="btn-secondary" href="#more" style="text-decoration:none;display:inline-flex;align-items:center;gap:4px;">${BACK_ICON}<span>Back to More</span></a>
            <div class="pill-tabs" role="tablist" aria-label="More sections">
              ${tabs.map((t) => `<a class="pill-tab${activeSection === t.id ? ' active' : ''}" href="${t.href}" style="text-decoration:none;">${store.escapeHtml(t.label)}</a>`).join('')}
            </div>
          </div>`;
    }

    async function reconnectBridge(triggerBtn) {
        if (triggerBtn) triggerBtn.disabled = true;
        try {
            const cfg = await syncBridge.loadConfig(true);
            const [nextSync, nextUpdate, nextBackup, nextVault] = await Promise.all([
                syncBridge.getStatus().catch(() => ({ available: false })),
                updaterBridge.getStatus().catch(() => ({ available: false })),
                driveBridge.getBackupStatus().catch(() => null),
                vaultBridge.getStatus().catch(() => ({ ok: false, vault: vaultState })),
            ]);
            if (destroyed) return;
            syncStatus = nextSync || { available: false };
            updateStatus = nextUpdate || { available: false };
            vaultAvailable = nextVault?.ok === true;
            if (nextVault?.vault) vaultState = nextVault.vault;
            if (nextBackup?.ok && nextBackup?.backup) {
                backupStatus = normalizeBackupStatus(nextBackup.backup);
            } else if (syncStatus?.backupStatus) {
                backupStatus = normalizeBackupStatus(syncStatus.backupStatus);
            }
            rerenderDriveBackupCard();
            rerenderSyncCard();
            rerenderVaultCard();
            rerenderCategoriesCard();
            rerenderUpdateCard();
            syncUpdatePolling();
            syncBackupPolling();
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

    function renderReadingModesCard() {
        const s = readAppSettings();
        return `
          <section class="more-modes" id="more-modes-card" aria-label="Reading modes">
            <label class="mode-tile">
              <svg class="line-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 4v11"/><path d="m7.5 10.5 4.5 4.5 4.5-4.5"/><path d="M5 19h14"/></svg>
              <span class="mode-tile-title">Downloaded only</span>
              <input type="checkbox" class="switch" role="switch" id="mode-downloaded-only-toggle"${s.downloadedOnly ? ' checked' : ''}/>
            </label>
            <label class="mode-tile">
              <svg class="line-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M3 12h18"/><path d="M6 12 7.5 5.5h9L18 12"/><circle cx="7.5" cy="16.5" r="2.5"/><circle cx="16.5" cy="16.5" r="2.5"/><path d="M10 16.5h4"/></svg>
              <span class="mode-tile-title">Incognito</span>
              <input type="checkbox" class="switch" role="switch" id="mode-incognito-toggle"${s.incognitoMode ? ' checked' : ''}/>
            </label>
          </section>`;
    }

    function renderDriveBackupCard() {
        const bridgeOnline = Boolean(syncStatus?.available);
        const isSignedIn = Boolean(syncStatus?.isSignedIn);
        const hasScope = Boolean(syncStatus?.hasDriveFileScope || backupStatus?.hasDriveFileScope);
        const isRunning = Boolean(backupStatus?.isRunning);
        const backedUpCount = Number(backupStatus?.backedUpCount) || 0;
        const totalQueued = Number(backupStatus?.totalQueued) || 0;
        const completedCount = Number(backupStatus?.completedCount) || 0;
        const pct = totalQueued > 0
            ? Math.max(2, Math.min(100, Math.round((completedCount * 100) / totalQueued)))
            : (isRunning ? 25 : 0);

        let badgeLabel = 'Offline';
        let badgeColor = 'var(--ink-muted)';
        let noteText = 'Start TachiMeowmi.exe to view Google Drive backup progress and browse .cbz backups.';

        if (bridgeOnline && syncStatus?.authError) {
            badgeLabel = 'Bridge error';
            badgeColor = 'var(--error)';
            noteText = syncStatus.lastError || 'Bridge authorization failed. Click Reconnect Bridge below.';
        } else if (bridgeOnline && !isSignedIn) {
            badgeLabel = 'Not signed in';
            badgeColor = 'var(--ink-muted)';
            noteText = 'Sign in to Google Drive below to back up downloads and read from your Drive library.';
        } else if (bridgeOnline && isSignedIn && !hasScope) {
            badgeLabel = 'Scope needed';
            badgeColor = 'var(--warning)';
            noteText = 'Reconnect Google to grant Drive Library access (drive.file) for .cbz chapter backups.';
        } else if (bridgeOnline && isSignedIn && hasScope) {
            badgeLabel = isRunning ? 'Backing up' : 'Connected';
            badgeColor = isRunning ? 'var(--primary)' : 'var(--tertiary)';
            noteText = backupStatus.statusText || `${backedUpCount} chapter${backedUpCount === 1 ? '' : 's'} backed up to Google Drive.`;
        }

        const currentTarget = [backupStatus.currentTitle, backupStatus.currentChapter].filter(Boolean).join(' ');
        const progressLabel = isRunning
            ? (totalQueued > 0
                ? `Backing up ${completedCount} / ${totalQueued}${currentTarget ? ` — ${currentTarget}` : ''}`
                : (backupStatus.statusText || 'Preparing Google Drive backup...'))
            : '';

        const canBackupAll = bridgeOnline && isSignedIn && hasScope && !isRunning && !syncStatus?.authError;

        return `
          <section class="section-card drive-backup-card" id="more-drive-backup-card">
            <div style="display:flex;align-items:flex-start;justify-content:space-between;gap:12px;flex-wrap:wrap;">
              <div style="min-width:min(100%, 300px);flex:1;">
                <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap;">
                  <span style="font-size:16px;font-weight:600;">Google Drive Backup &amp; Library</span>
                  <span class="chip tnum" style="min-height:24px;padding:0 9px;font-size:11px;pointer-events:none;color:${badgeColor};border-color:${badgeColor};">${store.escapeHtml(badgeLabel)}</span>
                </div>
                <div class="drive-backup-meta tnum" style="margin-top:4px;">
                  <span>${store.escapeHtml(noteText)}</span>
                  ${bridgeOnline && isSignedIn && hasScope ? `<span>${backedUpCount} backed up</span>` : ''}
                </div>
              </div>
              <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
                <button type="button" class="btn-secondary" id="drive-backup-all-btn"${canBackupAll ? '' : ' disabled'}>${isRunning ? 'Backing up...' : 'Back Up All Downloads'}</button>
                <a class="btn-primary" href="#drive" style="text-decoration:none;">Browse Drive Library</a>
              </div>
            </div>

            ${isRunning ? `
              <div style="margin-top:12px;">
                <div class="drive-backup-progress" role="progressbar" aria-valuemin="0" aria-valuemax="100"${totalQueued > 0 ? ` aria-valuenow="${pct}"` : ''}>
                  <div class="progress-bar-fill" style="width:${pct}%;"></div>
                </div>
                <div class="drive-backup-meta tnum" style="margin-top:6px;">
                  <span>${store.escapeHtml(progressLabel)}</span>
                  ${totalQueued > 0 ? `<span>${pct}%</span>` : ''}
                </div>
              </div>` : ''}

            ${backupStatus.lastError ? `
              <div class="sync-error-banner" role="alert" style="margin-top:10px;">
                <div class="sync-error-text">${store.escapeHtml(backupStatus.lastError)}</div>
              </div>` : ''}

            ${!isRunning && backupStatus.lastCompletedAt ? `
              <div style="font-size:11px;color:var(--ink-muted);margin-top:8px;">Last backup completed ${store.escapeHtml(backupStatus.lastCompletedAt)}</div>` : ''}
          </section>`;
    }

    // Shown only when the side rail is hidden (narrow windows); the rail already links to these.
    function renderQuickLinksGrid() {
        const chevron = '<svg class="line-icon more-quick-chevron" viewBox="0 0 24 24" aria-hidden="true"><path d="m9 6 6 6-6 6"/></svg>';
        return `
          <nav class="more-quick-grid" aria-label="Tools and preferences">
            <a class="more-quick-card" href="#more/settings">
              <svg class="line-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M4 7h10"/><path d="M18 7h2"/><circle cx="16" cy="7" r="2"/><path d="M4 17h2"/><path d="M10 17h10"/><circle cx="8" cy="17" r="2"/></svg>
              <span>Settings</span>
              ${chevron}
            </a>
            <a class="more-quick-card" href="#more/stats">
              <svg class="line-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M5 20V11"/><path d="M12 20V4"/><path d="M19 20v-6"/></svg>
              <span>Statistics</span>
              ${chevron}
            </a>
            <a class="more-quick-card" href="#more/bookmarks">
              <svg class="line-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M7 4h10v16l-5-3.5L7 20z"/></svg>
              <span>Panel bookmarks</span>
              ${chevron}
            </a>
          </nav>`;
    }

    function renderMangaDexLink() {
        return `
          <a class="section-card" id="more-mangadex-link" href="${MANGADEX_ROUTE}" style="display:flex;align-items:center;justify-content:space-between;gap:16px;padding:16px 20px;text-decoration:none;color:inherit;">
            <span style="min-width:0;">
              <span style="display:block;font-weight:600;">MangaDex Follows</span>
              <span style="display:block;font-size:13px;color:var(--ink-muted);margin-top:2px;">Pick titles from your MangaDex account to add.</span>
            </span>
            <span aria-hidden="true" style="font-size:20px;color:var(--ink-muted);">&rsaquo;</span>
          </a>`;
    }

    function renderUpdateSection() {
        if (!updateStatus || updateStatus.available === false) {
            return `
              <section class="section-card update-card" id="more-update-card">
                <div class="update-card-header">
                  ${APP_SEAL_HTML}
                  <div class="update-card-info">
                    <div class="update-title-row">
                      <span class="update-card-title">TachiMeowmi</span>
                      <span class="update-version-chip">Browser only</span>
                    </div>
                    <div class="update-card-note">Open TachiMeowmi.exe to get app updates.</div>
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
              ${APP_SEAL_HTML}
              <div class="update-card-info">
                <div class="update-title-row">
                  <span class="update-card-title">TachiMeowmi</span>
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

    function renderOldWriterAndReviewHtml() {
        const warningText = typeof syncStatus?.oldWriterWarning === 'string'
            ? syncStatus.oldWriterWarning.trim()
            : '';
        const review = syncStatus?.pendingRemovalReview && typeof syncStatus.pendingRemovalReview === 'object'
            ? syncStatus.pendingRemovalReview
            : null;
        const warningHtml = warningText
            ? `<div class="sync-old-writer-banner" role="alert">${store.escapeHtml(warningText)}</div>`
            : '';
        if (!review || !review.token) {
            return warningHtml;
        }
        const prevCount = Math.max(0, Math.trunc(Number(review.previousCount) || 0));
        const currCount = Math.max(0, Math.trunc(Number(review.currentCount) || 0));
        const candCount = Math.max(0, Math.trunc(Number(review.candidateCount) || 0));
        const reason = String(review.reason || 'A large drop in synced titles was detected. Review before applying removals.');
        const samples = Array.isArray(review.sampleNonVaultTitles)
            ? review.sampleNonVaultTitles.map((t) => String(t ?? '').trim()).filter(Boolean)
            : [];
        const escToken = store.escapeHtml(String(review.token));

        return `${warningHtml}
          <div class="sync-review-card" role="alert" data-sync-review-card>
            <h3 class="sync-review-title">Sync Removal Review Needed</h3>
            <div class="sync-review-counts">
              <span>Previous: <strong>${prevCount}</strong></span>
              <span>Current: <strong>${currCount}</strong></span>
              <span>Pending removals: <strong>${candCount}</strong></span>
            </div>
            <div class="sync-review-reason">${store.escapeHtml(reason)}</div>
            ${samples.length > 0 ? `
              <div>
                <div style="font-size:12px;font-weight:600;">Sample affected titles:</div>
                <ul class="sync-review-samples">
                  ${samples.map((t) => `<li>${store.escapeHtml(t)}</li>`).join('')}
                </ul>
              </div>` : ''}
            <div class="sync-review-actions">
              <button type="button" class="btn-danger" data-review-action="confirm" data-review-token="${escToken}">Confirm Removal</button>
              <button type="button" class="btn-secondary" data-review-action="cancel" data-review-token="${escToken}">Cancel &amp; Keep Baseline</button>
            </div>
          </div>`;
    }

    function renderVaultPage() {
        if (destroyed) return;
        const vaultOpen = vaultAvailable && Boolean(vaultState?.enabled) && Boolean(vaultState?.isUnlocked);
        container.innerHTML = `
          ${renderSubNav()}
          <div class="vault-workspace">
            ${renderVaultSection('desktop-vault-card')}
            ${vaultOpen ? `
              <a class="section-card" id="vault-nhentai-link" href="${NHENTAI_ROUTE}" style="display:flex;align-items:center;justify-content:space-between;gap:16px;margin-top:16px;padding:16px 20px;text-decoration:none;color:inherit;">
                <span style="min-width:0;">
                  <span style="display:block;font-weight:600;">NHentai Favorites</span>
                  <span style="display:block;font-size:13px;color:var(--ink-muted);margin-top:2px;">See your nhentai favorites and add them to a Vault shelf.</span>
                </span>
                <span aria-hidden="true" style="font-size:20px;color:var(--ink-muted);">&rsaquo;</span>
              </a>` : ''}
          </div>`;
        bindVaultEvents(container.querySelector('#desktop-vault-card'));
        container.querySelector('#vault-retry')?.addEventListener('click', loadVaultPage);
    }

    async function loadVaultPage() {
        const request = ++vaultRequest;
        container.innerHTML = '<div class="page-header"><h1>Vault</h1></div><div role="status">Checking Vault...</div>';
        const response = await vaultBridge.getStatus().catch(() => null);
        if (destroyed || request !== vaultRequest) return;
        vaultAvailable = response?.ok === true;
        // The shell may still have an offline or older status after a retry.
        if (vaultAvailable && response.vault) dispatchVaultChanged(response.vault);
        // A synchronous vault-changed listener already rendered in the browser.
        if (request === vaultRequest) renderVaultPage();
    }

    function renderVaultSection(cardId = 'more-vault-card') {
        const standalone = cardId === 'desktop-vault-card';
        const enabled = Boolean(vaultState?.enabled);
        const unlocked = Boolean(vaultState?.isUnlocked);

        let badgeLabel = 'Offline';
        let badgeColor = 'var(--ink-muted)';
        let statusLine = 'Start TachiMeowmi.exe to configure Windows Vault.';
        let actionsHtml = standalone ? '<button type="button" class="btn-secondary" id="vault-retry">Retry</button>' : '';

        if (vaultAvailable) {
            if (!enabled) {
                badgeLabel = 'Off';
                badgeColor = 'var(--ink-muted)';
                statusLine = 'Hide private shelves and series behind a Windows UI PIN lock. Nothing is deleted when Vault is enabled or locked.';
                actionsHtml = `<button type="button" class="btn-primary" id="vault-setup-btn" data-vault-action="setup">Set Up Windows Vault (PIN)</button>`;
            } else if (!unlocked) {
                badgeLabel = 'Locked';
                badgeColor = 'var(--warning)';
                statusLine = 'Vault-protected shelves and series are hidden from Home, Updates, Search, Stats, and Browse until unlocked.';
                actionsHtml = `
                  <button type="button" class="btn-primary" id="vault-unlock-btn" data-vault-action="unlock">Unlock Vault</button>
                  <button type="button" class="btn-secondary" id="vault-disable-btn" data-vault-action="disable">Disable Vault</button>`;
            } else {
                badgeLabel = 'Unlocked';
                badgeColor = 'var(--tertiary)';
                statusLine = 'Vault items are currently visible in this Windows UI session. Lock when finished.';
                actionsHtml = `
                  <button type="button" class="btn-secondary" id="vault-lock-btn" data-vault-action="lock">Lock Vault</button>
                  <button type="button" class="btn-ghost" id="vault-disable-btn" data-vault-action="disable" style="color:var(--error);">Disable Vault</button>`;
            }
        }

        return `
          <section class="vault-card" id="${store.escapeHtml(cardId)}">
            <div class="vault-card-header">
              <div class="vault-intro">
                <div class="vault-title">
                  <svg class="line-icon vault-icon" viewBox="0 0 24 24" aria-hidden="true"><use href="${vaultAvailable && enabled && unlocked ? '#vault-open' : '#vault-closed'}"/></svg>
                  ${standalone ? '<h1>Windows Vault</h1>' : '<span style="font-size:16px;font-weight:600;">Windows Vault</span>'}
                  <span class="vault-status" role="status" style="--status-color:${badgeColor};">${store.escapeHtml(badgeLabel)}</span>
                </div>
                <div class="vault-summary">${store.escapeHtml(statusLine)}</div>
              </div>
              <div class="vault-card-actions">${actionsHtml}</div>
            </div>
            <div class="sync-keep-drive-note">
              ${store.escapeHtml(VAULT_DISCLOSURE_TEXT)}
            </div>
          </section>`;
    }

    function openVaultSetupModal() {
        store.openModal(`
          <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Set Up Windows Vault (PIN)</h2>
          <p style="margin:0 0 12px;font-size:13px;color:var(--ink-muted);">Choose a 4 to 16 character PIN to hide Vault shelves and titles in this desktop UI.</p>
          <form id="vault-setup-form" style="display:flex;flex-direction:column;gap:10px;" autocomplete="off">
            <input class="input-field" id="vault-setup-pin" type="password" minlength="4" maxlength="16" placeholder="New PIN (4-16 characters)" autocomplete="new-password" required/>
            <input class="input-field" id="vault-setup-confirm" type="password" minlength="4" maxlength="16" placeholder="Confirm PIN" autocomplete="new-password" required/>
            <label class="vault-disclosure-box">
              <input type="checkbox" id="vault-setup-disclosure" required/>
              <span>${store.escapeHtml(VAULT_DISCLOSURE_TEXT)}</span>
            </label>
            <div id="vault-setup-error" style="font-size:12.5px;color:var(--error);min-height:18px;" role="alert"></div>
            <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:4px;">
              <button type="button" class="btn-secondary" id="vault-setup-cancel">Cancel</button>
              <button type="submit" class="btn-primary" id="vault-setup-submit">Enable Vault</button>
            </div>
          </form>
        `, (modal) => {
            const pinEl = modal.querySelector('#vault-setup-pin');
            const confirmEl = modal.querySelector('#vault-setup-confirm');
            const disclosureEl = modal.querySelector('#vault-setup-disclosure');
            const errEl = modal.querySelector('#vault-setup-error');
            const submitBtn = modal.querySelector('#vault-setup-submit');
            pinEl?.focus();
            modal.querySelector('#vault-setup-cancel')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#vault-setup-form')?.addEventListener('submit', async (ev) => {
                ev.preventDefault();
                const pin = pinEl?.value || '';
                const confirmPin = confirmEl?.value || '';
                const accepted = Boolean(disclosureEl?.checked);
                if (pin.length < 4 || pin.length > 16) {
                    if (errEl) errEl.textContent = 'PIN must be between 4 and 16 characters.';
                    return;
                }
                if (pin !== confirmPin) {
                    if (errEl) errEl.textContent = 'PINs do not match.';
                    return;
                }
                if (!accepted) {
                    if (errEl) errEl.textContent = 'Please acknowledge the local database disclosure to continue.';
                    return;
                }
                if (submitBtn) submitBtn.disabled = true;
                if (errEl) errEl.textContent = '';
                try {
                    const res = await vaultBridge.setup(pin, accepted);
                    if (pinEl) pinEl.value = '';
                    if (confirmEl) confirmEl.value = '';
                    if (!res?.ok) {
                        if (errEl) errEl.textContent = res?.error || 'Could not set up Vault.';
                        if (submitBtn) submitBtn.disabled = false;
                        return;
                    }
                    const nextVault = res.vault || (await vaultBridge.getStatus()).vault;
                    store.closeModal();
                    store.showToast('Windows Vault enabled.', 'success');
                    dispatchVaultChanged(nextVault);
                } catch (err) {
                    if (pinEl) pinEl.value = '';
                    if (confirmEl) confirmEl.value = '';
                    if (errEl) errEl.textContent = err?.message || 'Could not set up Vault.';
                    if (submitBtn) submitBtn.disabled = false;
                }
            });
        });
    }

    function openVaultUnlockModal() {
        store.openModal(`
          <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Unlock Vault</h2>
          <p style="margin:0 0 12px;font-size:13px;color:var(--ink-muted);">Enter your Windows Vault PIN to show hidden shelves and series in this UI session.</p>
          <form id="vault-unlock-form" style="display:flex;flex-direction:column;gap:10px;" autocomplete="off">
            <input class="input-field" id="vault-unlock-pin" type="password" minlength="4" maxlength="16" placeholder="Enter Vault PIN" autocomplete="current-password" required/>
            <div id="vault-unlock-error" style="font-size:12.5px;color:var(--error);min-height:18px;" role="alert"></div>
            <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:4px;">
              <button type="button" class="btn-secondary" id="vault-unlock-cancel">Cancel</button>
              <button type="submit" class="btn-primary" id="vault-unlock-submit">Unlock</button>
            </div>
          </form>
        `, (modal) => {
            const pinEl = modal.querySelector('#vault-unlock-pin');
            const errEl = modal.querySelector('#vault-unlock-error');
            const submitBtn = modal.querySelector('#vault-unlock-submit');
            pinEl?.focus();
            modal.querySelector('#vault-unlock-cancel')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#vault-unlock-form')?.addEventListener('submit', async (ev) => {
                ev.preventDefault();
                const pin = pinEl?.value || '';
                if (pin.length < 4 || pin.length > 16) {
                    if (errEl) errEl.textContent = 'PIN must be between 4 and 16 characters.';
                    return;
                }
                if (submitBtn) submitBtn.disabled = true;
                if (errEl) errEl.textContent = '';
                try {
                    const res = await vaultBridge.unlock(pin);
                    if (pinEl) pinEl.value = '';
                    if (!res?.ok) {
                        if (errEl) errEl.textContent = res?.error || 'Incorrect PIN.';
                        if (submitBtn) submitBtn.disabled = false;
                        return;
                    }
                    const nextVault = res.vault || (await vaultBridge.getStatus()).vault;
                    store.closeModal();
                    store.showToast('Vault unlocked.', 'success');
                    dispatchVaultChanged(nextVault);
                } catch (err) {
                    if (pinEl) pinEl.value = '';
                    if (errEl) errEl.textContent = err?.message || 'Could not unlock Vault.';
                    if (submitBtn) submitBtn.disabled = false;
                }
            });
        });
    }

    function openVaultDisableModal() {
        store.openModal(`
          <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Disable Windows Vault</h2>
          <p style="margin:0 0 12px;font-size:13px;color:var(--ink-muted);">Enter your current PIN to disable the Windows Vault lock. Nothing in your library or Google Drive will be deleted.</p>
          <form id="vault-disable-form" style="display:flex;flex-direction:column;gap:10px;" autocomplete="off">
            <input class="input-field" id="vault-disable-pin" type="password" minlength="4" maxlength="16" placeholder="Current Vault PIN" autocomplete="current-password" required/>
            <div id="vault-disable-error" style="font-size:12.5px;color:var(--error);min-height:18px;" role="alert"></div>
            <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:4px;">
              <button type="button" class="btn-secondary" id="vault-disable-cancel">Cancel</button>
              <button type="submit" class="btn-danger" id="vault-disable-submit">Disable Vault</button>
            </div>
          </form>
        `, (modal) => {
            const pinEl = modal.querySelector('#vault-disable-pin');
            const errEl = modal.querySelector('#vault-disable-error');
            const submitBtn = modal.querySelector('#vault-disable-submit');
            pinEl?.focus();
            modal.querySelector('#vault-disable-cancel')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#vault-disable-form')?.addEventListener('submit', async (ev) => {
                ev.preventDefault();
                const pin = pinEl?.value || '';
                if (pin.length < 4 || pin.length > 16) {
                    if (errEl) errEl.textContent = 'PIN must be between 4 and 16 characters.';
                    return;
                }
                if (submitBtn) submitBtn.disabled = true;
                if (errEl) errEl.textContent = '';
                try {
                    const res = await vaultBridge.disable(pin);
                    if (pinEl) pinEl.value = '';
                    if (!res?.ok) {
                        if (errEl) errEl.textContent = res?.error || 'Could not disable Vault.';
                        if (submitBtn) submitBtn.disabled = false;
                        return;
                    }
                    const nextVault = res.vault || (await vaultBridge.getStatus()).vault;
                    store.closeModal();
                    store.showToast('Windows Vault disabled. No data was deleted.', 'info');
                    dispatchVaultChanged(nextVault);
                } catch (err) {
                    if (pinEl) pinEl.value = '';
                    if (errEl) errEl.textContent = err?.message || 'Could not disable Vault.';
                    if (submitBtn) submitBtn.disabled = false;
                }
            });
        });
    }

    function bindSyncReviewEvents() {
        container.querySelectorAll('[data-review-action]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                const action = btn.dataset.reviewAction === 'confirm' ? 'confirm' : 'cancel';
                const token = btn.dataset.reviewToken || '';
                if (!token) return;
                const card = btn.closest('[data-sync-review-card]');
                card?.querySelectorAll('button').forEach((b) => { b.disabled = true; });
                try {
                    const res = await syncBridge.confirmRemoval(token, action);
                    if (!res?.ok) throw new Error(res?.error || 'Could not process removal review.');
                    syncStatus = res.status || await syncBridge.getStatus().catch(() => syncStatus);
                    store.showToast(
                        action === 'confirm'
                            ? 'Removal confirmed and sync updated.'
                            : 'Removal cancelled. Baseline preserved.',
                        'info',
                    );
                    if (activeSection === 'settings') {
                        renderSettingsView();
                    } else {
                        rerenderSyncCard();
                    }
                } catch (err) {
                    store.showToast(err?.message || 'Could not process removal review.', 'error');
                    card?.querySelectorAll('button').forEach((b) => { b.disabled = false; });
                }
            });
        });
    }

    function bindVaultEvents(rootEl) {
        if (!rootEl) return;
        rootEl.querySelector('[data-vault-action="setup"]')?.addEventListener('click', openVaultSetupModal);
        rootEl.querySelector('[data-vault-action="unlock"]')?.addEventListener('click', openVaultUnlockModal);
        rootEl.querySelector('[data-vault-action="disable"]')?.addEventListener('click', openVaultDisableModal);
        rootEl.querySelector('[data-vault-action="lock"]')?.addEventListener('click', async (ev) => {
            const btn = ev.currentTarget;
            btn.disabled = true;
            try {
                const res = await vaultBridge.lock();
                if (!res?.ok) throw new Error(res?.error || 'Could not lock Vault.');
                const nextVault = res.vault || (await vaultBridge.getStatus()).vault;
                store.showToast('Vault locked.', 'info');
                dispatchVaultChanged(nextVault);
            } catch (err) {
                store.showToast(err?.message || 'Could not lock Vault.', 'error');
                btn.disabled = false;
            }
        });
    }

    function renderLiveSyncStatusLine() {
        const liveActive = Boolean(supabaseStatus?.liveConnected);
        const text = liveActive
            ? 'Connected — instant sync active'
            : 'Using Google Drive fallback';
        const dotColor = liveActive ? 'var(--tertiary)' : 'var(--ink-muted)';
        return `
          <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;font-size:12px;color:var(--ink-muted);margin-top:10px;padding-top:10px;border-top:1px solid var(--outline-variant);" id="sync-live-status-line">
            <span style="font-weight:600;color:var(--ink);">Live Sync &amp; Shared Score Cache</span>
            <span style="display:inline-flex;align-items:center;gap:6px;">
              <span style="width:7px;height:7px;border-radius:50%;background:${dotColor};display:inline-block;"></span>
              ${store.escapeHtml(text)}
            </span>
          </div>`;
    }

    function renderSyncSection() {
        if (!syncStatus || syncStatus.available === false) {
            return `
              <section class="section-card" id="more-sync-card">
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
        const intervalMin = Number(syncStatus.autoSyncIntervalMinutes) || 5;
        const hasDriveFileScope = Boolean(syncStatus.hasDriveFileScope);
        const backupChapters = Boolean(syncStatus.backupDownloadedChapters);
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
          <section class="section-card" id="more-sync-card">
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

            ${renderOldWriterAndReviewHtml()}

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
                <input type="checkbox" class="switch" role="switch" id="sync-autosync-toggle"${autoSync ? ' checked' : ''}${!isConnected || authError ? ' disabled' : ''}/>
                <span>Auto-sync every ${intervalMin} min</span>
              </label>
            </div>

            <div class="sync-backup-settings">
              <label class="sync-toggle-row${!isConnected || authError ? ' is-disabled' : ''}">
                <input type="checkbox" class="switch" role="switch" id="sync-backup-chapters-toggle"${backupChapters ? ' checked' : ''}${!isConnected || authError ? ' disabled' : ''}/>
                <span>Back up downloaded chapters to Google Drive (.cbz)</span>
              </label>
              <div class="sync-keep-drive-note" id="sync-keep-drive-note">${store.escapeHtml(KEEP_DRIVE_COPY_NOTE)}</div>
            </div>

            ${renderLiveSyncStatusLine()}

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
          <section class="section-card" id="more-downloads-card">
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
        const editable = filterCategoriesByVault(categories, vaultState).filter((c) => Number(c.id) !== 0);
        return `
          <section class="section-card" id="more-categories-card">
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

    // --- SETTINGS SECTION ---
    function renderSettingsPanelContent() {
        const s = readAppSettings();
        const r = store.getReaderPrefs();
        const theme = store.getTheme();

        if (activeSettingsTab === 'appearance') {
            return `
              <div class="settings-group">
                <div class="settings-row">
                  <div>
                    <div style="font-weight:600;">Theme</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Switch between dark charcoal, OLED true black, and warm paper light.</div>
                  </div>
                  <div class="pill-tabs" id="settings-theme-tabs" role="radiogroup" aria-label="Theme">
                    ${THEMES.map((t) => `<button type="button" class="pill-tab${theme === t.id ? ' active' : ''}" data-theme-id="${t.id}" role="radio" aria-checked="${theme === t.id ? 'true' : 'false'}">${store.escapeHtml(t.label)}</button>`).join('')}
                  </div>
                </div>
                <div class="settings-row">
                  <div>
                    <div style="font-weight:600;">Library Grid Density</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Adjust how many cover columns appear on the Home shelf.</div>
                  </div>
                  <select class="settings-select" id="set-grid-density" aria-label="Grid density">
                    <option value="compact"${s.libraryGridColumns === 'compact' ? ' selected' : ''}>Compact</option>
                    <option value="comfortable"${s.libraryGridColumns === 'comfortable' ? ' selected' : ''}>Comfortable</option>
                    <option value="spacious"${s.libraryGridColumns === 'spacious' ? ' selected' : ''}>Spacious</option>
                  </select>
                </div>
                <div class="settings-row">
                  <div>
                    <div style="font-weight:600;">Default Library Sort</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Initial ordering when opening Home.</div>
                  </div>
                  <select class="settings-select" id="set-default-sort" aria-label="Default library sort">
                    ${SORT_OPTIONS.map((opt) => `<option value="${opt.value}"${s.libraryDefaultSort === opt.value ? ' selected' : ''}>${store.escapeHtml(opt.label)}</option>`).join('')}
                  </select>
                </div>
                <label class="settings-row" style="cursor:pointer;">
                  <div>
                    <div style="font-weight:600;">Show Unread Badge</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Display unread chapter counts on library covers.</div>
                  </div>
                  <input type="checkbox" class="switch" role="switch" id="set-show-unread"${s.showUnreadBadge ? ' checked' : ''}/>
                </label>
                <label class="settings-row" style="cursor:pointer;">
                  <div>
                    <div style="font-weight:600;">Show Downloaded Badge</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Display a download checkmark on series with local chapters.</div>
                  </div>
                  <input type="checkbox" class="switch" role="switch" id="set-show-download"${s.showDownloadBadge ? ' checked' : ''}/>
                </label>
              </div>`;
        }

        if (activeSettingsTab === 'reader') {
            return `
              <div class="settings-group">
                <div class="settings-row">
                  <div>
                    <div style="font-weight:600;">Reading Mode</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Default page layout when opening a chapter.</div>
                  </div>
                  <select class="settings-select" id="set-reader-mode" aria-label="Reading mode">
                    <option value="webtoon"${r.mode === 'webtoon' ? ' selected' : ''}>Webtoon (Vertical)</option>
                    <option value="paged-rtl"${r.mode === 'paged-rtl' ? ' selected' : ''}>Paged RTL (Manga)</option>
                    <option value="paged-ltr"${r.mode === 'paged-ltr' ? ' selected' : ''}>Paged LTR (Comic)</option>
                    <option value="double"${r.mode === 'double' ? ' selected' : ''}>Double Page</option>
                  </select>
                </div>
                <div class="settings-row">
                  <div>
                    <div style="font-weight:600;">Image Fit</div>
                    <div style="font-size:12px;color:var(--ink-muted);">How pages scale inside the reader viewport.</div>
                  </div>
                  <select class="settings-select" id="set-reader-fit" aria-label="Image fit">
                    <option value="width"${r.fit === 'width' ? ' selected' : ''}>Fit Width</option>
                    <option value="height"${r.fit === 'height' ? ' selected' : ''}>Fit Height</option>
                    <option value="original"${r.fit === 'original' ? ' selected' : ''}>Original Size</option>
                  </select>
                </div>
                <label class="settings-row">
                  <div>
                    <div style="font-weight:600;">Brightness</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Dim or brighten manga pages directly.</div>
                  </div>
                  <div style="display:flex;align-items:center;gap:10px;min-width:190px;">
                    <input type="range" id="set-reader-brightness" min="60" max="120" step="1" value="${r.brightness}" style="flex:1;"/>
                    <span class="tnum" id="lbl-set-brightness" style="font-size:12px;min-width:38px;text-align:right;">${r.brightness}%</span>
                  </div>
                </label>
                <label class="settings-row">
                  <div>
                    <div style="font-weight:600;">Warm Night-Paper Tint</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Softens harsh white pages for late-night reading.</div>
                  </div>
                  <div style="display:flex;align-items:center;gap:10px;min-width:190px;">
                    <input type="range" id="set-reader-tint" min="0" max="55" step="1" value="${r.warmTint}" style="flex:1;"/>
                    <span class="tnum" id="lbl-set-tint" style="font-size:12px;min-width:38px;text-align:right;">${r.warmTint}%</span>
                  </div>
                </label>
                <label class="settings-row">
                  <div>
                    <div style="font-weight:600;">Auto-Scroll Speed</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Default speed for continuous webtoon auto-scroll.</div>
                  </div>
                  <div style="display:flex;align-items:center;gap:10px;min-width:190px;">
                    <input type="range" id="set-reader-autoscroll" min="0" max="10" step="1" value="${r.autoScrollSpeed}" style="flex:1;"/>
                    <span class="tnum" id="lbl-set-autoscroll" style="font-size:12px;min-width:48px;text-align:right;">${r.autoScrollSpeed === 0 ? 'Off' : `Lvl ${r.autoScrollSpeed}`}</span>
                  </div>
                </label>
                <div class="settings-row">
                  <div>
                    <div style="font-weight:600;">Default Page Source</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Choose whether chapters prefer Local, Google Drive, or Online sources.</div>
                  </div>
                  <select class="settings-select" id="set-reader-source" aria-label="Default page source">
                    <option value="auto"${r.pageSource === 'auto' ? ' selected' : ''}>Auto (Local -> Drive -> Online)</option>
                    <option value="drive"${r.pageSource === 'drive' ? ' selected' : ''}>Google Drive Only</option>
                    <option value="local_online"${r.pageSource === 'local_online' ? ' selected' : ''}>Local / Online</option>
                  </select>
                </div>
              </div>`;
        }

        if (activeSettingsTab === 'library') {
            return `
              <div class="settings-group">
                <label class="settings-row" style="cursor:pointer;">
                  <div>
                    <div style="font-weight:600;">Show "Continue where I left off" banner</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Display the resume hero card for your most recently read series on Home.</div>
                  </div>
                  <input type="checkbox" class="switch" role="switch" id="set-show-continue-reading"${s.showContinueReading ? ' checked' : ''}/>
                </label>
                <label class="settings-row" style="cursor:pointer;">
                  <div>
                    <div style="font-weight:600;">Hover Preview Cards on Home</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Show a floating card with synopsis, latest chapter, review scores, and quick actions when hovering covers.</div>
                  </div>
                  <input type="checkbox" class="switch" role="switch" id="set-home-hover-preview"${s.homeHoverPreview ? ' checked' : ''}/>
                </label>
                <label class="settings-row" style="cursor:pointer;">
                  <div>
                    <div style="font-weight:600;">Auto-fill missing synopses (MAL / MangaUpdates)</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Automatically look up blank series descriptions via the desktop bridge.</div>
                  </div>
                  <input type="checkbox" class="switch" role="switch" id="set-auto-synopsis"${s.autoFetchSynopsis ? ' checked' : ''}/>
                </label>
                <label class="settings-row" style="cursor:pointer;">
                  <div>
                    <div style="font-weight:600;">Confirm before marking all read</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Ask for confirmation before marking every unread chapter as read.</div>
                  </div>
                  <input type="checkbox" class="switch" role="switch" id="set-confirm-mark-read"${s.confirmMarkRead ? ' checked' : ''}/>
                </label>
              </div>`;
        }

        if (activeSettingsTab === 'browse') {
            return `
              <div class="settings-group">
                <div class="settings-row">
                  <div>
                    <div style="font-weight:600;">Content Warning Filter</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Filter extensions in Browse by content rating.</div>
                  </div>
                  <select class="settings-select" id="set-content-filter" aria-label="Content warning filter">
                    <option value="safe"${s.contentFilterMode === 'safe' ? ' selected' : ''}>Safe only</option>
                    <option value="mixed"${s.contentFilterMode === 'mixed' ? ' selected' : ''}>Safe + Mixed</option>
                    <option value="all"${s.contentFilterMode === 'all' ? ' selected' : ''}>All incl. 18+</option>
                  </select>
                </div>
                <div class="settings-row">
                  <div>
                    <div style="font-weight:600;">Source Language</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Browse lists sources and extensions in this language. Multi-language sources always show.</div>
                  </div>
                  <select class="settings-select" id="set-pref-lang" aria-label="Source language">
                    ${LANGUAGES.map((l) => `<option value="${l.value}"${s.preferredLanguage.toLowerCase() === l.value ? ' selected' : ''}>${store.escapeHtml(l.label)}</option>`).join('')}
                  </select>
                </div>
                <div class="settings-row">
                  <div>
                    <div style="font-weight:600;">Extension Stores</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Manage installed repositories and extension updates.</div>
                  </div>
                  <a class="btn-secondary" href="#browse/extensions" style="text-decoration:none;">Open Extension Stores</a>
                </div>
              </div>`;
        }

        if (activeSettingsTab === 'sync') {
            const online = Boolean(syncStatus?.available);
            const signedIn = Boolean(syncStatus?.isSignedIn);
            const autoSync = Boolean(syncStatus?.autoSync);
            const interval = Number(syncStatus?.autoSyncIntervalMinutes) || 5;
            const backupDl = Boolean(syncStatus?.backupDownloadedChapters);
            const disabledAttr = !online || !signedIn || syncStatus?.authError ? ' disabled' : '';

            return `
              <div class="settings-group">
                ${!online ? `<div style="font-size:13px;color:var(--ink-muted);padding:12px 18px 0;">Desktop launcher bridge is offline. Start TachiMeowmi.exe to edit Google Drive sync settings.</div>` : ''}
                ${renderOldWriterAndReviewHtml()}
                <label class="settings-row" style="cursor:${disabledAttr ? 'not-allowed' : 'pointer'};">
                  <div>
                    <div style="font-weight:600;">Auto-Sync</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Periodically sync library progress and categories with Google Drive.</div>
                  </div>
                  <input type="checkbox" class="switch" role="switch" id="set-sync-auto"${autoSync ? ' checked' : ''}${disabledAttr}/>
                </label>
                <div class="settings-row">
                  <div>
                    <div style="font-weight:600;">Auto-Sync Interval</div>
                    <div style="font-size:12px;color:var(--ink-muted);">How often background sync runs while the desktop app is open.</div>
                  </div>
                  <select class="settings-select" id="set-sync-interval" aria-label="Auto-sync interval"${online && !syncStatus?.authError ? '' : ' disabled'}>
                    ${SYNC_INTERVALS.map((m) => `<option value="${m}"${interval === m ? ' selected' : ''}>Every ${m >= 60 ? `${m / 60} hr${m > 60 ? 's' : ''}` : `${m} min`}</option>`).join('')}
                  </select>
                </div>
                <label class="settings-row" style="cursor:${disabledAttr ? 'not-allowed' : 'pointer'};">
                  <div>
                    <div style="font-weight:600;">Back up downloaded chapters (.cbz)</div>
                    <div style="font-size:12px;color:var(--ink-muted);">Mirror newly downloaded chapters to your Google Drive Library.</div>
                  </div>
                  <input type="checkbox" class="switch" role="switch" id="set-sync-backup-dl"${backupDl ? ' checked' : ''}${disabledAttr}/>
                </label>
                <div class="settings-row">
                  <div class="sync-keep-drive-note" style="margin-top:0;width:100%;">${store.escapeHtml(KEEP_DRIVE_COPY_NOTE)}</div>
                </div>
                <div class="settings-row">
                  <div style="width:100%;">${renderLiveSyncStatusLine()}</div>
                </div>
              </div>
              <div style="margin-top:16px;">
                ${renderVaultSection('settings-vault-card')}
              </div>`;
        }

        // tracking tab
        if (trackersError) {
            return `<div class="settings-group"><div style="color:var(--error);font-size:13px;">${store.escapeHtml(trackersError)}</div></div>`;
        }
        const sortedTrackers = [...trackers].sort((a, b) => {
            const pa = isPrimaryTracker(a) ? 0 : 1;
            const pb = isPrimaryTracker(b) ? 0 : 1;
            if (pa !== pb) return pa - pb;
            return String(a.name || '').localeCompare(String(b.name || ''));
        });
        if (sortedTrackers.length === 0) {
            return `<div class="settings-group"><div style="font-size:13px;color:var(--ink-muted);">No trackers reported by Suwayomi server.</div></div>`;
        }
        return `
          <div class="settings-group">
            ${sortedTrackers.map((t) => {
                const isLoggedIn = Boolean(t.isLoggedIn);
                const expired = Boolean(t.isTokenExpired);
                const authUrl = safeExternalUrl(t.authUrl || '');
                const badgeText = isLoggedIn ? (expired ? 'Token expired' : 'Signed in') : 'Not signed in';
                const badgeColor = isLoggedIn ? (expired ? 'var(--warning)' : 'var(--tertiary)') : 'var(--ink-muted)';
                return `
                  <div class="settings-row" style="flex-wrap:wrap;gap:10px;">
                    <div style="min-width:0;flex:1;">
                      <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
                        <span style="font-weight:600;">${store.escapeHtml(t.name || `Tracker #${t.id}`)}</span>
                        <span class="chip" style="min-height:22px;padding:0 8px;font-size:11px;pointer-events:none;color:${badgeColor};border-color:${badgeColor};">${badgeText}</span>
                      </div>
                      ${authUrl && !isLoggedIn ? `<div style="font-size:12px;color:var(--ink-muted);margin-top:4px;">Signs in through your web browser.</div>` : ''}
                    </div>
                    <div style="display:flex;gap:8px;flex-wrap:wrap;">
                      ${isLoggedIn
                          ? `<button type="button" class="btn-ghost" data-tracker-logout="${Number(t.id)}" style="color:var(--error);">Sign Out</button>`
                          : `<button type="button" class="btn-secondary" data-tracker-login="${Number(t.id)}"${authUrl ? ' data-tracker-oauth="1"' : ''} data-tracker-name="${store.escapeHtml(t.name || `Tracker #${t.id}`)}">Sign In</button>`}
                    </div>
                  </div>`;
            }).join('')}
          </div>`;
    }

    // Browser sign-in (MyAnimeList, AniList and similar). See tracker-oauth.js for the full flow.
    async function openTrackerOAuthModal(trackerId, btn) {
        if (btn) btn.disabled = true;
        let started;
        try {
            started = await startTrackerOAuth(trackerId, { api, origin: window.location.origin });
        } catch (err) {
            store.showToast(err?.message || 'Could not start the sign-in.', 'error');
            return;
        } finally {
            if (btn) btn.disabled = false;
        }
        if (destroyed) return;

        const name = store.escapeHtml(started.trackerName);
        store.openModal(`
          <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Sign In to ${name}</h2>
          <ol style="margin:0 0 14px;padding-left:20px;font-size:13px;line-height:1.6;color:var(--ink-muted);">
            <li>Choose the button below. The ${name} page opens in your web browser.</li>
            <li>Sign in there and allow access. The page names Suwayomi, the engine inside TachiMeowmi.</li>
            <li>Come back here. This window updates by itself.</li>
          </ol>
          <div id="tracker-oauth-status" role="status" style="font-size:13px;color:var(--ink-muted);min-height:20px;margin-bottom:14px;">Waiting for you to finish in the browser...</div>
          <div style="display:flex;justify-content:flex-end;gap:8px;flex-wrap:wrap;">
            <button type="button" class="btn-secondary" id="tracker-oauth-cancel">Cancel</button>
            <button type="button" class="btn-primary" id="tracker-oauth-retry" hidden>Try Again</button>
            <a class="btn-primary" id="tracker-oauth-open" href="${store.escapeHtml(started.url)}" target="_blank" rel="noopener noreferrer" style="text-decoration:none;">Open ${name} Sign-In Page</a>
          </div>
        `, (modal) => {
            const statusEl = modal.querySelector('#tracker-oauth-status');
            const openEl = modal.querySelector('#tracker-oauth-open');
            const retryEl = modal.querySelector('#tracker-oauth-retry');
            const startedAt = Date.now();
            let stopped = false;
            let timer = null;

            const stop = () => {
                stopped = true;
                if (timer) clearTimeout(timer);
                timer = null;
            };
            const showProblem = (message) => {
                stop();
                if (statusEl) {
                    statusEl.textContent = message;
                    statusEl.style.color = 'var(--error)';
                }
                if (openEl) openEl.hidden = true;
                if (retryEl) retryEl.hidden = false;
            };
            // Watches the saved note only. Asking for the tracker list here would make the engine
            // issue a new MyAnimeList code and break the sign-in in progress.
            const tick = async () => {
                timer = null;
                if (stopped) return;
                if (destroyed || !modal.isConnected) {
                    stop();
                    return;
                }
                const res = await readTrackerOAuthStatus(started.nonce, { api });
                if (stopped || destroyed || !modal.isConnected) {
                    stop();
                    return;
                }
                if (res.status === 'done') {
                    stop();
                    await cancelTrackerOAuth({ api });
                    trackers = await api.getTrackers().catch(() => trackers);
                    if (destroyed) return;
                    store.closeModal();
                    store.showToast(`Signed in to ${started.trackerName}.`, 'success');
                    renderSettingsView();
                    return;
                }
                if (res.status === 'failed') {
                    showProblem(res.error || 'The sign-in did not finish. Please try again.');
                    return;
                }
                if (Date.now() - startedAt > TRACKER_OAUTH_MAX_AGE_MS) {
                    showProblem('This sign-in took too long and has expired. Please try again.');
                    return;
                }
                timer = setTimeout(tick, TRACKER_OAUTH_POLL_MS);
            };
            timer = setTimeout(tick, TRACKER_OAUTH_POLL_MS);

            modal.querySelector('#tracker-oauth-cancel')?.addEventListener('click', () => {
                stop();
                void cancelTrackerOAuth({ api });
                store.closeModal();
            });
            retryEl?.addEventListener('click', () => {
                stop();
                store.closeModal();
                void openTrackerOAuthModal(trackerId, null);
            });
        });
    }

    function bindSettingsPanelEvents() {
        container.querySelector('#settings-theme-tabs')?.addEventListener('click', (e) => {
            const btn = e.target.closest('[data-theme-id]');
            if (!btn) return;
            const themeId = btn.dataset.themeId;
            store.setTheme(themeId);
            container.querySelectorAll('#settings-theme-tabs .pill-tab').forEach((b) => {
                const active = b.dataset.themeId === themeId;
                b.classList.toggle('active', active);
                b.setAttribute('aria-checked', active ? 'true' : 'false');
            });
        });

        container.querySelector('#set-grid-density')?.addEventListener('change', (e) => {
            store.setAppSettings({ libraryGridColumns: e.target.value });
            store.showToast('Library grid density updated.', 'success');
        });
        container.querySelector('#set-default-sort')?.addEventListener('change', (e) => {
            const nextSort = e.target.value;
            store.setAppSettings({ libraryDefaultSort: nextSort, libraryDefaultSortChosen: true });
            if (typeof store.setSessionLibrarySort === 'function') {
                store.setSessionLibrarySort(nextSort, defaultSortDirection(nextSort));
            }
            store.showToast('Default library sort updated.', 'success');
        });
        container.querySelector('#set-show-unread')?.addEventListener('change', (e) => {
            store.setAppSettings({ showUnreadBadge: Boolean(e.target.checked) });
        });
        container.querySelector('#set-show-download')?.addEventListener('change', (e) => {
            store.setAppSettings({ showDownloadBadge: Boolean(e.target.checked) });
        });

        container.querySelector('#set-reader-mode')?.addEventListener('change', (e) => {
            store.setReaderPrefs({ mode: e.target.value });
        });
        container.querySelector('#set-reader-fit')?.addEventListener('change', (e) => {
            store.setReaderPrefs({ fit: e.target.value });
        });
        store.paintRange(container.querySelector('#set-reader-brightness'));
        container.querySelector('#set-reader-brightness')?.addEventListener('input', (e) => {
            store.paintRange(e.target);
            const v = Number(e.target.value);
            store.setReaderPrefs({ brightness: v });
            const lbl = container.querySelector('#lbl-set-brightness');
            if (lbl) lbl.textContent = `${v}%`;
        });
        store.paintRange(container.querySelector('#set-reader-tint'));
        container.querySelector('#set-reader-tint')?.addEventListener('input', (e) => {
            store.paintRange(e.target);
            const v = Number(e.target.value);
            store.setReaderPrefs({ warmTint: v });
            const lbl = container.querySelector('#lbl-set-tint');
            if (lbl) lbl.textContent = `${v}%`;
        });
        store.paintRange(container.querySelector('#set-reader-autoscroll'));
        container.querySelector('#set-reader-autoscroll')?.addEventListener('input', (e) => {
            store.paintRange(e.target);
            const v = Number(e.target.value);
            store.setReaderPrefs({ autoScrollSpeed: v });
            const lbl = container.querySelector('#lbl-set-autoscroll');
            if (lbl) lbl.textContent = v === 0 ? 'Off' : `Lvl ${v}`;
        });
        container.querySelector('#set-reader-source')?.addEventListener('change', (e) => {
            store.setReaderPref('pageSource', e.target.value);
        });

        container.querySelector('#set-show-continue-reading')?.addEventListener('change', (e) => {
            store.setAppSettings({ showContinueReading: Boolean(e.target.checked) });
        });
        container.querySelector('#set-home-hover-preview')?.addEventListener('change', (e) => {
            store.setAppSettings({ homeHoverPreview: Boolean(e.target.checked) });
        });
        container.querySelector('#set-auto-synopsis')?.addEventListener('change', async (e) => {
            const enabled = Boolean(e.target.checked);
            store.setAppSettings({ autoFetchSynopsis: enabled });
            try {
                const res = await syncBridge.updateSettings({ autoSynopsisEnabled: enabled });
                if (res?.status) syncStatus = res.status;
                store.showToast(enabled ? 'Auto-synopsis enabled.' : 'Auto-synopsis disabled.', 'info');
            } catch {
                // Keep local setting active even if desktop bridge is offline.
            }
        });
        container.querySelector('#set-confirm-mark-read')?.addEventListener('change', (e) => {
            store.setAppSettings({ confirmMarkRead: Boolean(e.target.checked) });
        });

        container.querySelector('#set-content-filter')?.addEventListener('change', (e) => {
            store.setAppSettings({ contentFilterMode: e.target.value });
            store.showToast('Content warning filter updated.', 'success');
        });
        container.querySelector('#set-pref-lang')?.addEventListener('change', (e) => {
            store.setAppSettings({ preferredLanguage: e.target.value, sourceLanguageChosen: true });
            store.showToast('Source language updated.', 'success');
        });

        container.querySelector('#set-sync-auto')?.addEventListener('change', async (e) => {
            const enabled = Boolean(e.target.checked);
            try {
                const res = await syncBridge.setAutoSync(enabled);
                if (!res?.ok) throw new Error(res?.error || 'Could not update auto-sync.');
                if (res?.status) syncStatus = res.status;
                store.showToast(enabled ? 'Auto-sync enabled.' : 'Auto-sync disabled.', 'info');
            } catch (err) {
                e.target.checked = !enabled;
                store.showToast(err?.message || 'Could not update auto-sync.', 'error');
            }
        });
        container.querySelector('#set-sync-interval')?.addEventListener('change', async (e) => {
            const minutes = Number(e.target.value);
            try {
                const res = await syncBridge.updateSettings({ autoSyncIntervalMinutes: minutes });
                if (!res?.ok) throw new Error(res?.error || 'Could not update sync interval.');
                syncStatus = res?.status || { ...syncStatus, autoSyncIntervalMinutes: minutes };
                store.showToast(`Auto-sync interval set to ${minutes} minutes.`, 'success');
            } catch (err) {
                store.showToast(err?.message || 'Could not update sync interval.', 'error');
            }
        });
        bindSyncReviewEvents();
        bindVaultEvents(container.querySelector('#settings-vault-card'));

        container.querySelector('#set-sync-backup-dl')?.addEventListener('change', async (e) => {
            const enabled = Boolean(e.target.checked);
            try {
                const res = await syncBridge.updateSettings({ backupDownloadedChapters: enabled });
                if (!res?.ok) throw new Error(res?.error || 'Could not update chapter backup setting.');
                syncStatus = res?.status || { ...syncStatus, backupDownloadedChapters: enabled };
                renderSettingsView();
                store.showToast(enabled ? 'Drive chapter backup enabled.' : 'Drive chapter backup disabled.', 'info');
            } catch (err) {
                e.target.checked = !enabled;
                store.showToast(err?.message || 'Could not update chapter backup setting.', 'error');
            }
        });

        container.querySelectorAll('[data-tracker-login]').forEach((btn) => {
            btn.addEventListener('click', () => {
                const trackerId = Number(btn.dataset.trackerLogin);
                const trackerName = btn.dataset.trackerName || `Tracker #${trackerId}`;
                if (btn.dataset.trackerOauth === '1') {
                    void openTrackerOAuthModal(trackerId, btn);
                    return;
                }
                store.openModal(`
                  <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Sign In to ${store.escapeHtml(trackerName)}</h2>
                  <p style="margin:0 0 14px;font-size:13px;color:var(--ink-muted);">Enter your account credentials to authenticate with Suwayomi.</p>
                  <form id="tracker-login-form" style="display:flex;flex-direction:column;gap:10px;">
                    <input id="tracker-login-user" class="input-field" type="text" placeholder="Username or email" autocomplete="username" required/>
                    <input id="tracker-login-pass" class="input-field" type="password" placeholder="Password" autocomplete="current-password" required/>
                    <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:6px;">
                      <button type="button" class="btn-secondary" id="tracker-login-cancel">Cancel</button>
                      <button type="submit" class="btn-primary" id="tracker-login-submit">Sign In</button>
                    </div>
                  </form>
                `, (modal) => {
                    modal.querySelector('#tracker-login-user')?.focus();
                    modal.querySelector('#tracker-login-cancel')?.addEventListener('click', () => store.closeModal());
                    modal.querySelector('#tracker-login-form')?.addEventListener('submit', async (ev) => {
                        ev.preventDefault();
                        const user = modal.querySelector('#tracker-login-user')?.value.trim() || '';
                        const pass = modal.querySelector('#tracker-login-pass')?.value || '';
                        const submitBtn = modal.querySelector('#tracker-login-submit');
                        if (submitBtn) submitBtn.disabled = true;
                        try {
                            const res = await api.loginTrackerCredentials(trackerId, user, pass);
                            if (!res?.isLoggedIn) throw new Error('Sign-in was not accepted.');
                            trackers = await api.getTrackers().catch(() => trackers);
                            store.closeModal();
                            store.showToast(`Signed in to ${trackerName}.`, 'success');
                            renderSettingsView();
                        } catch (err) {
                            store.showToast(err?.message || 'Tracker sign-in failed.', 'error');
                            if (submitBtn) submitBtn.disabled = false;
                        }
                    });
                });
            });
        });

        container.querySelectorAll('[data-tracker-logout]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                const trackerId = Number(btn.dataset.trackerLogout);
                btn.disabled = true;
                try {
                    await api.logoutTracker(trackerId);
                    trackers = await api.getTrackers().catch(() => trackers);
                    store.showToast('Signed out of tracker.', 'info');
                    renderSettingsView();
                } catch (err) {
                    store.showToast(err?.message || 'Could not sign out.', 'error');
                    btn.disabled = false;
                }
            });
        });
    }

    function renderSettingsView() {
        if (destroyed) return;
        container.innerHTML = `
          <div class="page-header">
            <h1 style="margin:0;">Settings</h1>
          </div>
          ${renderSubNav()}
          <div class="settings-tabs" id="settings-section-tabs" role="tablist" aria-label="Settings categories">
            ${SETTINGS_TABS.map((t) => `<button type="button" class="chip${activeSettingsTab === t.id ? ' active' : ''}" data-stab="${t.id}" role="tab" aria-selected="${activeSettingsTab === t.id ? 'true' : 'false'}">${store.escapeHtml(t.label)}</button>`).join('')}
          </div>
          <section class="section-card settings-panel">
            ${renderSettingsPanelContent()}
          </section>
        `;

        container.querySelector('#settings-section-tabs')?.addEventListener('click', (e) => {
            const btn = e.target.closest('[data-stab]');
            if (!btn) return;
            activeSettingsTab = btn.dataset.stab;
            renderSettingsView();
        });
        bindSettingsPanelEvents();
    }

    // --- STATS SECTION ---
    let calendarMonth = null;
    function duration(ms) {
        if (ms > 0 && ms < 60000) return 'Under 1 min';
        const minutes = Math.floor(ms / 60000);
        return minutes < 60 ? `${minutes} min` : `${Math.floor(minutes / 60)} h ${minutes % 60} min`;
    }

    function activityButton(action, label, path, disabled) {
        return `<button class="icon-btn" data-activity="${action}" aria-label="${label}" title="${label}"
                  ${disabled ? 'disabled' : ''}>
                  <svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true" fill="none"
                    stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                    <path d="${path}"/>
                  </svg>
                </button>`;
    }

    function activityLeaders(label, items) {
        if (!items.length) return '';
        return `<div><h3>${label}</h3>${items.map(item => `
            <div class="activity-row"><span title="${store.escapeHtml(item.label)}">${store.escapeHtml(item.label)}</span>
              <strong>${duration(item.ms)}</strong></div>`).join('')}</div>`;
    }

    function renderActivity(library) {
        const request = statsRequest;
        const panel = container.querySelector('#reading-activity');
        if (!panel) return;
        const now = new Date();
        const current = new Date(now.getFullYear(), now.getMonth(), 1);
        calendarMonth ??= current;
        const year = calendarMonth.getFullYear();
        const month = calendarMonth.getMonth();
        const { days, totals, streak, review, speed, series, genres } = summarizeActivity(library, now, year);
        const goal = dailyGoal();
        const monthLabel = calendarMonth.toLocaleDateString('en', { month: 'long', year: 'numeric' });
        const cells = [];
        let monthTime = 0;
        for (let d = 1; d <= new Date(year, month + 1, 0).getDate(); d++) {
            const date = localDay(new Date(year, month, d));
            const day = days.get(date);
            const label = day ? `${date}: ${duration(day.ms)}, ${day.count} completed` : date;
            monthTime += day?.ms ?? 0;
            const column = d === 1 ? `style="grid-column:${(calendarMonth.getDay() + 6) % 7 + 1}"` : '';
            cells.push(`<time datetime="${date}" ${column} class="${day ? 'active' : ''}"
                ${date === localDay(now) ? 'aria-current="date"' : ''} title="${label}" aria-label="${label}">${d}</time>`);
        }
        const progress = Math.min(100, Math.floor(totals.today / (goal * 60000 || 1) * 100));
        panel.innerHTML = `
          <div class="activity-pair">
            <section>
              <h2 class="more-group-label">Reading calendar</h2>
              <div class="settings-group">
                <div class="activity-row">
                  ${activityButton('prev', 'Previous month', 'M15 6l-6 6 6 6', year <= 100 && !month)}
                  <h3 aria-live="polite">${monthLabel}</h3>
                  ${activityButton('next', 'Next month', 'M9 6l6 6-6 6', calendarMonth >= current)}
                </div>
                <div class="activity-calendar">
                  ${['M', 'T', 'W', 'T', 'F', 'S', 'S'].map(day => `<span>${day}</span>`).join('')}
                  ${cells.join('')}
                </div>
                <div class="activity-row">Active time<strong>${duration(monthTime)}</strong></div>
              </div>
            </section>
            <section>
              <h2 class="more-group-label">Reading time</h2>
              <div class="settings-group">
                <div class="activity-row">Daily goal
                  <div class="activity-controls">
                    ${activityButton('decrease', 'Decrease daily goal', 'M5 12h14', !goal)}
                    <strong id="activity-goal" aria-live="polite">${goal ? goal + ' min' : 'Off'}</strong>
                    ${activityButton('increase', 'Increase daily goal', 'M5 12h14M12 5v14', goal >= 180)}
                  </div>
                </div>
                ${goal ? `<div class="progress-bar" role="progressbar" aria-label="Daily goal" aria-valuenow="${progress}">
                  <div class="progress-bar-fill" style="width:${progress}%"></div></div>` : ''}
                <div class="activity-row">Today<strong>${duration(totals.today)}</strong></div>
                <div class="activity-row">This week<strong>${duration(totals.week)}</strong></div>
                <div class="activity-row">This month<strong>${duration(totals.month)}</strong></div>
                <div class="activity-row">This year<strong>${duration(totals.year)}</strong></div>
                <div class="activity-row">Current streak<strong>${streak} ${streak === 1 ? 'day' : 'days'}</strong></div>
              </div>
            </section>
          </div>
          <section>
            <h2 class="more-group-label">${year} in review</h2>
            <div class="settings-group">
              ${review.days ? `<div class="activity-review">
                <strong>${duration(review.ms)}</strong>
                <span>${review.days} reading ${review.days === 1 ? 'day' : 'days'}</span>
                <span>${review.titles} series</span>
                <span>${review.count} ${review.count === 1 ? 'chapter' : 'chapters'}</span>
                <span>${speed === null ? 'No speed yet' : speed.toLocaleString('en', { maximumFractionDigits: 1 }) + ' chapters/h'}</span>
              </div>
              <div class="activity-pair">
                ${activityLeaders('Top series', series)}
                ${activityLeaders('Top genres', genres)}
              </div>` : '<div class="activity-row">No activity recorded</div>'}
            </div>
          </section>`;
        for (const button of panel.querySelectorAll('[data-activity]')) {
            button.addEventListener('click', () => {
                if (destroyed || request !== statsRequest || !vaultAvailable) return;
                const action = button.dataset.activity;
                if (action === 'prev' || action === 'next') {
                    calendarMonth = new Date(year, month + (action === 'prev' ? -1 : 1), 1);
                } else if (dailyGoal(goal + (action === 'decrease' ? -5 : 5)) === null) {
                    store.showToast('Could not save daily goal.', 'error');
                    return;
                }
                renderActivity(library);
                const target = panel.querySelector(`[data-activity="${action}"]`);
                const opposite = { next: 'prev', prev: 'next', decrease: 'increase', increase: 'decrease' };
                (target.disabled ? panel.querySelector(`[data-activity="${opposite[action]}"]`) : target).focus();
            });
        }
    }

    function renderBarList(items, emptyText) {
        if (!items.length) {
            return `<div style="font-size:13px;color:var(--ink-muted);">${store.escapeHtml(emptyText)}</div>`;
        }
        const maxVal = Math.max(1, items[0].count);
        return `
          <div class="stats-bar-list">
            ${items.map((item) => {
                const pct = Math.max(4, Math.round((item.count / maxVal) * 100));
                return `
                  <div class="stats-bar-row">
                    <div style="display:flex;justify-content:space-between;gap:8px;font-size:13px;margin-bottom:4px;">
                      <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${store.escapeHtml(item.label)}</span>
                      <span class="tnum" style="color:var(--ink-muted);flex:0 0 auto;">${item.count}</span>
                    </div>
                    <div class="progress-bar"><div class="progress-bar-fill" style="width:${pct}%;"></div></div>
                  </div>`;
            }).join('')}
          </div>`;
    }

    async function loadStats() {
        const request = ++statsRequest;
        statsLibrary = [];
        vaultAvailable = false;
        statsError = '';
        container.innerHTML = `
          <div class="page-header"><h1 style="margin:0;">Reading Statistics</h1></div>
          ${renderSubNav()}
          <div class="section-card" role="status">Calculating reading statistics...</div>`;
        try {
            const status = await vaultBridge.getStatus().catch(() => null);
            if (destroyed || request !== statsRequest) return;
            const vault = status?.vault;
            if (status?.ok !== true || status.offline || status.visibilityVerified === false ||
                !vault || vault.visibilityVerified === false || !Array.isArray(vault.hiddenMangaKeys) ||
                !Array.isArray(vault.hiddenCategoryNames)) {
                statsError = 'Could not check Vault privacy. Reopen Statistics to retry.';
            } else {
                await pendingActivity();
                if (destroyed || request !== statsRequest) return;
                const library = await api.getLibrary();
                if (destroyed || request !== statsRequest) return;
                statsLibrary = Array.isArray(library) ? library : (library?.nodes || []);
                vaultState = vault;
                vaultAvailable = true;
            }
        } catch {
            if (destroyed || request !== statsRequest) return;
            statsError = 'Could not load library statistics.';
        }
        renderStatsView();
    }

    function renderStatsView() {
        if (destroyed) return;
        if (statsError || !vaultAvailable) {
            container.innerHTML = `
              <div class="page-header"><h1 style="margin:0;">Reading Statistics</h1></div>
              ${renderSubNav()}
              <div class="empty-state">
                <p style="color:var(--error);">${store.escapeHtml(statsError)}</p>
              </div>`;
            return;
        }
        const visibleStatsLibrary = filterMangasByVault(statsLibrary, vaultState);
        const publicLibrary = filterMangasByVault(
            visibleStatsLibrary, readingVault(statsLibrary, vaultState, isMangaHiddenByVault),
        );
        const st = computeLibraryStats(publicLibrary);
        container.innerHTML = `
          <div class="page-header"><h1 style="margin:0;">Reading Statistics</h1></div>
          ${renderSubNav()}
          <div id="reading-activity"></div>
          <h2 class="more-group-label activity-library-label">Library</h2>
          <div class="stats-grid" style="margin-bottom:16px;">
            <div class="stats-tile">
              <div class="tnum" style="font-size:26px;font-weight:700;">${st.totalSeries}</div>
              <div style="font-size:12px;color:var(--ink-muted);">Total Series</div>
            </div>
            <div class="stats-tile">
              <div class="tnum" style="font-size:26px;font-weight:700;">${st.chaptersRead}</div>
              <div style="font-size:12px;color:var(--ink-muted);">Chapters Read</div>
            </div>
            <div class="stats-tile">
              <div class="tnum" style="font-size:26px;font-weight:700;">${st.chaptersUnread}</div>
              <div style="font-size:12px;color:var(--ink-muted);">Chapters Unread</div>
            </div>
            <div class="stats-tile">
              <div class="tnum" style="font-size:26px;font-weight:700;">${st.chaptersDownloaded}</div>
              <div style="font-size:12px;color:var(--ink-muted);">Downloaded Chapters</div>
            </div>
            <div class="stats-tile">
              <div class="tnum" style="font-size:26px;font-weight:700;color:var(--primary);">${st.completionPct}%</div>
              <div style="font-size:12px;color:var(--ink-muted);">Overall Completion</div>
            </div>
          </div>

          <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(280px,1fr));gap:16px;">
            <section class="section-card">
              <h2 style="margin:0 0 12px;font-size:16px;font-weight:600;">Top Sources</h2>
              ${renderBarList(st.topSources, 'No source statistics yet.')}
            </section>
            <section class="section-card">
              <h2 style="margin:0 0 12px;font-size:16px;font-weight:600;">Genres in library</h2>
              ${renderBarList(st.topGenres, 'No genre tags found in your library.')}
            </section>
          </div>
        `;
        renderActivity(publicLibrary);
    }

    // --- BOOKMARKS SECTION ---
    async function loadBookmarks() {
        const request = ++bookmarkRequest;
        bookmarksList = [];
        collectionFilter = '';
        bookmarksOffline = false;
        bookmarksError = '';
        container.innerHTML = `
          <div class="page-header"><h1 style="margin:0;">Panel Bookmarks</h1></div>
          ${renderSubNav()}
          <div class="section-card" role="status">Loading panel bookmarks...</div>`;
        try {
            const result = await bookmarksBridge.list();
            if (destroyed || request !== bookmarkRequest) return;
            if (result?.offline) {
                bookmarksOffline = true;
            } else {
                if (result?.ok !== true || !Array.isArray(result.bookmarks)) throw new Error();
                const status = await vaultBridge.getStatus();
                if (destroyed || request !== bookmarkRequest) return;
                if (status?.ok !== true) throw new Error();
                const library = needsBookmarkLibrary(status.vault) ? await api.getLibrary() : [];
                if (destroyed || request !== bookmarkRequest) return;
                bookmarksList = visibleBookmarks(result.bookmarks, status.vault, library);
            }
        } catch {
            if (destroyed || request !== bookmarkRequest) return;
            bookmarksError = 'Could not verify bookmark visibility.';
        }
        renderBookmarksView();
    }

    function renderBookmarksView() {
        if (destroyed) return;
        const request = bookmarkRequest;
        let collections;
        try {
            if (bookmarksList.length) collections = bookmarkCollections(bookmarksList);
        } catch {
            // Storage failures must not prevent access to verified, existing bookmarks.
            store.showToast('Collections are unavailable. Check local storage.', 'error');
        }
        if (!collections?.names.includes(collectionFilter)) collectionFilter = '';
        const filtered = collectionFilter
            ? bookmarksList.filter((b) => collections.group(b) === collectionFilter) : bookmarksList;
        container.innerHTML = `
          <div class="page-header"><h1 style="margin:0;">Panel Bookmarks</h1></div>
          ${renderSubNav()}
          ${collections?.names.length ? `
            <div class="notebook-actions notebook-filter">
              <select class="settings-select" id="collection-filter" aria-label="Filter by collection">
                <option value="">All bookmarks</option>
                ${collectionOptions(collections.names, collectionFilter)}
              </select>
              ${collectionFilter ? `
                <button type="button" class="btn-secondary" id="collection-rename">Rename</button>
                <button type="button" class="btn-ghost" id="collection-delete">Delete collection</button>` : ''}
            </div>` : ''}
          ${bookmarksOffline
              ? `<section class="section-card">
                  <div style="font-size:15px;font-weight:600;margin-bottom:6px;">Desktop Bridge Offline</div>
                  <p style="margin:0;font-size:13px;color:var(--ink-muted);">Start TachiMeowmi.exe to view and manage saved panel bookmarks.</p>
                </section>`
              : bookmarksError
                  ? `<div class="empty-state"><p style="color:var(--error);">${store.escapeHtml(bookmarksError)}</p>
                      <button type="button" class="btn-secondary" id="bookmarks-retry">Retry</button></div>`
                  : bookmarksList.length === 0
                      ? `<div class="empty-state">
                          <h2 style="margin:0 0 6px;font-size:18px;">No panel bookmarks yet</h2>
                          <p style="margin:0;color:var(--ink-muted);font-size:14px;">Use the Bookmark Panel button in the reader toolbar to save favorite pages and notes.</p>
                        </div>`
                      : `<div class="bookmark-grid">
                          ${filtered.map((b, index) => {
                              const mId = Number(b.mangaId);
                              const cId = Number(b.chapterId);
                              const canOpen = Number.isInteger(mId) && mId > 0 && Number.isInteger(cId) && cId > 0;
                              const pageNum = Math.max(1, (Number(b.pageIndex) || 0) + 1);
                              const when = store.formatRelativeTime(b.createdAt);
                              return `
                                <article class="bookmark-card">
                                  <div class="bookmark-card-body">
                                    <div style="font-size:15px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${store.escapeHtml(b.mangaTitle || 'Untitled')}</div>
                                    <div class="tnum" style="font-size:12px;color:var(--ink-muted);margin-top:2px;">
                                      ${store.escapeHtml(b.chapterName || 'Chapter')} · Page ${pageNum}${when ? ` · ${store.escapeHtml(when)}` : ''}
                                    </div>
                                    ${b.note ? `<p style="margin:8px 0 0;font-size:13px;line-height:1.45;color:var(--ink);white-space:pre-line;">${store.escapeHtml(b.note)}</p>` : ''}
                                    ${collections ? `
                                      <button type="button" class="btn-secondary notebook-assign" data-organize="${index}">
                                        <span>${store.escapeHtml(collections.group(b) || 'Add to collection')}</span>
                                      </button>` : ''}
                                    <div style="display:flex;align-items:center;gap:8px;margin-top:12px;flex-wrap:wrap;">
                                      ${canOpen ? `<a class="btn-primary" href="#reader/${mId}/${cId}" style="text-decoration:none;">Open Reader</a>` : ''}
                                      <button type="button" class="btn-ghost" data-delete-bookmark="${store.escapeHtml(String(b.id || ''))}" style="color:var(--error);margin-left:auto;">Delete</button>
                                    </div>
                                  </div>
                                </article>`;
                          }).join('')}
                        </div>`}
        `;

        function organize(action, bookmark) {
            if (destroyed || request !== bookmarkRequest) return;
            editCollection({
                action,
                targets: bookmark ? [bookmark] : filtered,
                current: bookmark ? collections.group(bookmark) : collectionFilter,
                names: collections.names,
                onSaved(next) {
                    if (destroyed || request !== bookmarkRequest) return;
                    if (!bookmark) collectionFilter = next;
                    renderBookmarksView();
                },
            });
        }
        container.querySelector('#bookmarks-retry')?.addEventListener('click', loadBookmarks);
        container.querySelector('#collection-filter')?.addEventListener('change', (event) => {
            collectionFilter = event.target.value;
            renderBookmarksView();
            container.querySelector('#collection-filter')?.focus();
        });
        container.querySelector('#collection-rename')?.addEventListener('click', () => organize('rename'));
        container.querySelector('#collection-delete')?.addEventListener('click', () => organize('delete'));
        container.querySelectorAll('[data-organize]').forEach((btn) => {
            btn.addEventListener('click', () => organize('assign', filtered[Number(btn.dataset.organize)]));
        });
        container.querySelectorAll('[data-delete-bookmark]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                const id = btn.dataset.deleteBookmark;
                const bookmark = filtered.find((item) => item.id === id);
                if (!bookmark || destroyed || request !== bookmarkRequest) return;
                btn.disabled = true;
                try {
                    const res = await bookmarksBridge.remove(id);
                    if (!res?.ok) throw new Error();
                    if (destroyed || request !== bookmarkRequest) return;
                    if (collections?.group(bookmark)) forgetMembership(bookmark);
                    bookmarksList = bookmarksList.filter((item) => String(item.id) !== String(id));
                    store.showToast('Panel bookmark deleted.', 'info');
                    renderBookmarksView();
                } catch {
                    if (destroyed || request !== bookmarkRequest) return;
                    store.showToast('Could not remove bookmark.', 'error');
                    btn.disabled = false;
                }
            });
        });
    }

    // --- HUB EVENT BINDING ---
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

    function bindDriveBackupEvents() {
        container.querySelector('#drive-backup-all-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                const res = await driveBridge.backupAllDownloads();
                if (res?.backup) {
                    backupStatus = normalizeBackupStatus(res.backup);
                }
                if (!res?.ok) {
                    store.showToast(res?.error || 'Could not start Google Drive backup.', 'error');
                } else {
                    store.showToast('Started backing up downloaded chapters to Google Drive.', 'success');
                }
                rerenderDriveBackupCard();
                syncBackupPolling();
            } catch (err) {
                store.showToast(err?.message || 'Could not start Google Drive backup.', 'error');
                btn.disabled = false;
            }
        });
    }

    function bindSyncEvents() {
        container.querySelector('#sync-reconnect-btn')?.addEventListener('click', (e) => {
            void reconnectBridge(e.currentTarget);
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
                if (syncStatus?.backupStatus) {
                    backupStatus = normalizeBackupStatus(syncStatus.backupStatus);
                }
                store.showToast('Connected to Google Drive.', 'success');
                rerenderDriveBackupCard();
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
                        backupStatus = { ...DEFAULT_BACKUP_STATUS };
                        store.closeModal();
                        store.showToast('Signed out of Google Drive.', 'info');
                        rerenderDriveBackupCard();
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
                if (syncStatus?.backupStatus) {
                    backupStatus = normalizeBackupStatus(syncStatus.backupStatus);
                }
                const toastMsg = typeof res.summary === 'string' && res.summary.trim()
                    ? res.summary
                    : 'Sync complete.';
                store.showToast(toastMsg, 'success');
                rerenderDriveBackupCard();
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
                rerenderDriveBackupCard();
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
                store.showToast(enabled ? 'Auto-sync enabled.' : 'Auto-sync disabled.', 'info');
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

        bindSyncReviewEvents();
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
        container.querySelector('#mode-downloaded-only-toggle')?.addEventListener('change', (e) => {
            store.setAppSettings({ downloadedOnly: Boolean(e.target.checked) });
            store.showToast(e.target.checked ? 'Downloaded Only mode enabled.' : 'Downloaded Only mode disabled.', 'info');
        });

        container.querySelector('#mode-incognito-toggle')?.addEventListener('change', (e) => {
            store.setAppSettings({ incognitoMode: Boolean(e.target.checked) });
            store.showToast(e.target.checked ? 'Incognito mode enabled.' : 'Incognito mode disabled.', 'info');
        });

        bindDriveBackupEvents();
        bindUpdateEvents();

        bindSyncEvents();
        bindVaultEvents(container.querySelector('#more-vault-card'));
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

    function rerenderDriveBackupCard() {
        if (destroyed || activeSection !== '') return;
        const el = container.querySelector('#more-drive-backup-card');
        if (el) {
            el.outerHTML = renderDriveBackupCard();
            bindDriveBackupEvents();
        }
    }

    function rerenderUpdateCard() {
        if (destroyed || activeSection !== '') return;
        const el = container.querySelector('#more-update-card');
        if (el) {
            el.outerHTML = renderUpdateSection();
            bindUpdateEvents();
        }
    }

    function rerenderSyncCard() {
        if (destroyed || activeSection !== '') return;
        const el = container.querySelector('#more-sync-card');
        if (el) {
            el.outerHTML = renderSyncSection();
            bindSyncEvents();
        }
    }

    function rerenderVaultCard() {
        if (destroyed || activeSection !== '') return;
        const el = container.querySelector('#more-vault-card');
        if (el) {
            el.outerHTML = renderVaultSection('more-vault-card');
            bindVaultEvents(container.querySelector('#more-vault-card'));
        }
    }

    function rerenderCategoriesCard() {
        if (destroyed || activeSection !== '') return;
        const el = container.querySelector('#more-categories-card');
        if (el) {
            render();
        }
    }

    function render() {
        if (destroyed) return;
        container.innerHTML = `
          <div class="page-header">
            <h1 style="margin:0;">More</h1>
          </div>
          <div class="more-layout">
            ${renderUpdateSection()}
            ${renderReadingModesCard()}
            ${renderQuickLinksGrid()}
            <div class="more-columns">
              <div class="more-column">
                <h2 class="more-group-label">Library</h2>
                ${renderDownloadsSection()}
                ${renderCategoriesSection()}
                ${renderMangaDexLink()}
              </div>
              <div class="more-column">
                <h2 class="more-group-label">Sync and backup</h2>
                ${renderSyncSection()}
                ${renderDriveBackupCard()}
                ${renderBackupSection()}
                ${renderVaultSection('more-vault-card')}
              </div>
            </div>
          </div>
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

    function cleanup() {
        destroyed = true;
        clearPoll();
        clearUpdatePoll();
        clearBackupPoll();
        if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
            window.removeEventListener('tachimeowmi:settings-changed', onSettingsChanged);
            window.removeEventListener('tachimeowmi:vault-changed', onVaultChanged);
        }
    }

    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        window.addEventListener('tachimeowmi:settings-changed', onSettingsChanged);
        window.addEventListener('tachimeowmi:vault-changed', onVaultChanged);
    }

    // --- ROUTE BY SECTION ---
    if (activeSection === 'vault') {
        // Return cleanup immediately so a slow status reply cannot replace a later route.
        void loadVaultPage();
        return cleanup;
    }

    if (activeSection === 'settings') {
        container.innerHTML = `
          <div class="page-header"><h1 style="margin:0;">Settings</h1></div>
          ${renderSubNav()}
          <div class="section-card" style="padding:28px;text-align:center;color:var(--ink-muted);">Loading settings...</div>`;
        const [sRes, tRes, vRes, sbRes] = await Promise.all([
            syncBridge.getStatus().catch(() => ({ available: false })),
            api.getTrackers().then((list) => ({ ok: true, list })).catch((err) => ({ ok: false, error: err?.message || 'Could not load trackers.' })),
            vaultBridge.getStatus().catch(() => ({ ok: false, vault: vaultState })),
            supabaseBridge.getStatus().catch(() => null),
        ]);
        if (destroyed) return cleanup;
        syncStatus = sRes || { available: false };
        supabaseStatus = sbRes || null;
        vaultAvailable = vRes?.ok === true;
        if (vRes?.vault) vaultState = vRes.vault;
        if (tRes.ok) {
            trackers = Array.isArray(tRes.list) ? tRes.list : [];
            trackersError = '';
        } else {
            trackers = [];
            trackersError = tRes.error;
        }
        renderSettingsView();
        return cleanup;
    }

    if (activeSection === 'stats') {
        void loadStats();
        return cleanup;
    }

    if (activeSection === 'bookmarks') {
        void loadBookmarks();
        return cleanup;
    }

    // Main More Hub ('')
    container.innerHTML = `
      <div class="page-header"><h1 style="margin:0;">More</h1></div>
      <div class="section-card" style="padding:28px;text-align:center;color:var(--ink-muted);">Loading settings...</div>
    `;

    try {
        const [catRes, dlRes, sStatus, uStatus, bStatus, vStatus, sbStatus] = await Promise.all([
            api.getCategories().catch(() => []),
            api.getDownloadStatus().catch(() => ({ state: 'STOPPED', queue: [] })),
            syncBridge.getStatus().catch(() => ({ available: false })),
            updaterBridge.getStatus().catch(() => ({ available: false })),
            driveBridge.getBackupStatus().catch(() => null),
            vaultBridge.getStatus().catch(() => ({ ok: false, vault: vaultState })),
            supabaseBridge.getStatus().catch(() => null),
        ]);
        if (destroyed) return cleanup;
        categories = Array.isArray(catRes) ? catRes : (catRes?.nodes || []);
        downloadStatus = dlRes || { state: 'STOPPED', queue: [] };
        syncStatus = sStatus || { available: false };
        supabaseStatus = sbStatus || null;
        updateStatus = uStatus || { available: false };
        vaultAvailable = vStatus?.ok === true;
        if (vStatus?.vault) vaultState = vStatus.vault;
        if (bStatus?.ok && bStatus?.backup) {
            backupStatus = normalizeBackupStatus(bStatus.backup);
        } else if (syncStatus?.backupStatus) {
            backupStatus = normalizeBackupStatus(syncStatus.backupStatus);
        }
    } catch {
        if (destroyed) return cleanup;
    }

    render();
    syncUpdatePolling();
    syncBackupPolling();

    pollTimer = setInterval(() => {
        if (destroyed) {
            clearPoll();
            return;
        }
        if ((downloadStatus?.queue?.length || 0) > 0 || downloadStatus?.state === 'STARTED') {
            void refreshDownloads();
        }
    }, 3000);

    return cleanup;
}
