import {
    api,
    driveBridge,
    filterCategoriesByVault,
    isMangaHiddenByVault,
    resolveAssetUrl,
    synopsisBridge,
    syncBridge,
    vaultBridge,
} from '../graphql.js';
import { store } from '../state.js';
import {
    BEST_AVAILABLE,
    SHOW_EVERY_UPLOAD,
    arrangeChapters,
    choiceFromMeta,
    choiceLabel,
    otherUploadsOfSameChapter,
    unreadUploadsOfReadChapters,
} from '../chapter-groups.js';

const PLAY_ICON = `
<svg viewBox="0 0 16 16" width="14" height="14" fill="currentColor" aria-hidden="true">
  <path d="M4.5 2.8l8.5 5.2-8.5 5.2V2.8z"/>
</svg>`;

const BOOKMARK_ICON = `
<svg viewBox="0 0 20 20" width="15" height="15" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linejoin="round" aria-hidden="true">
  <path d="M5.5 3.5h9a1 1 0 0 1 1 1v12l-5.5-3.2L4.5 16.5v-12a1 1 0 0 1 1-1z"/>
</svg>`;

const BOOKMARK_FILLED_ICON = `
<svg viewBox="0 0 20 20" width="15" height="15" fill="currentColor" aria-hidden="true">
  <path d="M5.5 3.5h9a1 1 0 0 1 1 1v12l-5.5-3.2L4.5 16.5v-12a1 1 0 0 1 1-1z"/>
</svg>`;

const DOWNLOAD_ICON = `
<svg viewBox="0 0 20 20" width="15" height="15" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M10 3.5v9"/>
  <path d="M6.5 9.5L10 13l3.5-3.5"/>
  <path d="M4 16h12"/>
</svg>`;

const TRASH_ICON = `
<svg viewBox="0 0 20 20" width="15" height="15" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M4.5 6h11"/>
  <path d="M8 6V4.2h4V6"/>
  <path d="M6 6l.8 10h6.4L14 6"/>
</svg>`;

const CHECK_ICON = `
<svg viewBox="0 0 20 20" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M4.5 10.5l3.5 3.5 7.5-8"/>
</svg>`;

const TRACKER_NAMES = {
    1: 'MyAnimeList',
    2: 'AniList',
    3: 'Kitsu',
    4: 'Shikimori',
    5: 'Bangumi',
    6: 'Komga',
    7: 'MangaUpdates',
    8: 'Kavita',
    9: 'Suwayomi',
    10: 'Hikka',
    11: 'MangaBaka',
    12: 'ComicK',
};

const TRACK_STATUS_OPTIONS = {
    1: [ // MyAnimeList
        { value: 1, label: 'Reading' },
        { value: 2, label: 'Completed' },
        { value: 3, label: 'On Hold' },
        { value: 4, label: 'Dropped' },
        { value: 6, label: 'Plan to Read' },
        { value: 7, label: 'Rereading' },
    ],
    2: [ // AniList
        { value: 1, label: 'Reading' },
        { value: 2, label: 'Completed' },
        { value: 3, label: 'On Hold' },
        { value: 4, label: 'Dropped' },
        { value: 5, label: 'Plan to Read' },
        { value: 6, label: 'Rereading' },
    ],
    7: [ // MangaUpdates
        { value: 0, label: 'Reading List' },
        { value: 1, label: 'Wish List' },
        { value: 2, label: 'Complete List' },
        { value: 3, label: 'Unfinished List' },
        { value: 4, label: 'On Hold List' },
    ],
};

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

function getTrackerLabel(trackerId, trackersList = []) {
    const id = Number(trackerId);
    const match = trackersList.find((t) => Number(t.id) === id);
    if (match?.name) return match.name;
    return TRACKER_NAMES[id] || `Tracker #${id}`;
}

function getStatusOptionsForTracker(trackerId) {
    const id = Number(trackerId);
    return TRACK_STATUS_OPTIONS[id] || TRACK_STATUS_OPTIONS[1];
}

function getTrackStatusLabel(trackerId, statusVal) {
    const opts = getStatusOptionsForTracker(trackerId);
    const found = opts.find((o) => Number(o.value) === Number(statusVal));
    if (found) return found.label;
    return Number.isFinite(Number(statusVal)) ? `Status ${statusVal}` : 'Unknown';
}

function extractTrackerIds(manga, trackersList = []) {
    const records = manga?.trackRecords?.nodes || [];
    let malId = 0;
    let muId = 0;
    for (const rec of records) {
        const tid = Number(rec?.trackerId);
        const rid = Number(rec?.remoteId);
        if (!Number.isFinite(rid) || rid <= 0) continue;
        const name = getTrackerLabel(tid, trackersList);
        if (tid === 1 || /myanimelist|\bmal\b/i.test(name)) {
            if (!malId) malId = Math.trunc(rid);
        } else if (tid === 7 || /mangaupdates|\bmu\b/i.test(name)) {
            if (!muId) muId = Math.trunc(rid);
        }
    }
    return { malId, muId };
}

function toEpochMs(value) {
    if (!value) return 0;
    const n = Number(value);
    if (!Number.isFinite(n) || n <= 0) return 0;
    return n < 1e12 ? n * 1000 : n;
}

function getChapters(manga) {
    const raw = manga?.chapters?.nodes || manga?.chapters || [];
    return Array.isArray(raw) ? [...raw] : [];
}

function getTrackRecords(manga) {
    const raw = manga?.trackRecords?.nodes || manga?.trackRecords || [];
    return Array.isArray(raw) ? [...raw] : [];
}

function normalizeChapterLabel(name) {
    return String(name || '')
        .replace(/\.cbz$/i, '')
        .toLowerCase()
        .replace(/\s+/g, ' ')
        .trim();
}

async function computeChapterHash(sourceId, mangaUrl, chapterUrl) {
    if (!chapterUrl || !globalThis.crypto?.subtle?.digest) return '';
    try {
        const input = `${sourceId || ''}|${mangaUrl || ''}|${chapterUrl}`;
        const encoded = new TextEncoder().encode(input);
        const digest = await globalThis.crypto.subtle.digest('SHA-256', encoded);
        const bytes = new Uint8Array(digest);
        let hex = '';
        for (let i = 0; i < bytes.length; i += 1) {
            hex += bytes[i].toString(16).padStart(2, '0');
        }
        return hex.slice(0, 32);
    } catch {
        return '';
    }
}

async function buildDriveBackupMap(manga, driveChapters) {
    const map = new Map();
    if (!manga || !Array.isArray(driveChapters) || driveChapters.length === 0) {
        return map;
    }
    const chapters = getChapters(manga);
    if (chapters.length === 0) return map;

    const byHash = new Map();
    const byNum = new Map();
    const byName = new Map();
    for (const entry of driveChapters) {
        if (!entry || !entry.id) continue;
        if (entry.chapterHash) {
            byHash.set(String(entry.chapterHash).toLowerCase(), entry);
        }
        const num = Number(entry.chapterNumber);
        if (Number.isFinite(num) && num >= 0) {
            const key = num.toFixed(3);
            if (!byNum.has(key)) byNum.set(key, entry);
        }
        const normName = normalizeChapterLabel(entry.name);
        if (normName && !byName.has(normName)) {
            byName.set(normName, entry);
        }
    }

    const hashPromises = chapters.map(async (ch) => {
        if (!ch?.url) return '';
        return computeChapterHash(manga.sourceId, manga.url, ch.url);
    });
    const hashes = await Promise.all(hashPromises);

    chapters.forEach((ch, idx) => {
        const chId = Number(ch.id);
        let matched = null;
        const hash = hashes[idx];
        if (hash && byHash.has(hash)) {
            matched = byHash.get(hash);
        }
        if (!matched) {
            const chNum = Number(ch.chapterNumber);
            if (Number.isFinite(chNum) && chNum >= 0) {
                const key = chNum.toFixed(3);
                if (byNum.has(key)) matched = byNum.get(key);
            }
        }
        if (!matched) {
            const normChName = normalizeChapterLabel(ch.name);
            if (normChName && byName.has(normChName)) {
                matched = byName.get(normChName);
            }
        }
        if (matched) {
            map.set(chId, matched);
        }
    });

    return map;
}

export async function renderMangaView(container, params = {}) {
    const mangaId = Number(params?.id);
    if (!Number.isFinite(mangaId) || mangaId <= 0) {
        container.innerHTML = `<div class="empty-state"><h2>Invalid series ID</h2><a class="btn-secondary" href="#home" style="text-decoration:none;margin-top:12px;">Back to Home</a></div>`;
        return () => {};
    }

    let destroyed = false;
    let manga = null;
    let categories = [];
    let trackers = [];
    let descExpanded = false;
    let chapterFilter = 'all';
    let sortNewestFirst = true;
    // Which translation group's uploads this title shows when several groups upload the same chapter.
    // Saved with the title on the engine, so it is read once the title has loaded.
    let groupChoice = BEST_AVAILABLE;
    let syncStatus = null;
    let driveBackupMap = new Map();
    let hydratedUnlockedExtras = false;
    let vaultState = {
        enabled: false,
        hasPin: false,
        isUnlocked: false,
        acceptedLocalDbCaveat: false,
        hiddenCategoryNames: [],
        hiddenMangaKeys: [],
    };

    // Auto-synopsis state
    let resolvedSynopsis = '';
    let synopsisSource = '';
    let synopsisSourceUrl = '';
    let isFetchingSynopsis = false;

    function getMangaKey() {
        return `${manga?.sourceId || ''}|${manga?.url || ''}`;
    }

    async function refreshDriveBackups() {
        if (!manga || destroyed) return;
        const mangaKey = getMangaKey();
        const [sRes, dRes] = await Promise.all([
            syncBridge.getStatus().catch(() => null),
            driveBridge.getMangaBackups(mangaKey, manga.title || '').catch(() => null),
        ]);
        if (destroyed) return;
        if (sRes) syncStatus = sRes;
        if (dRes?.ok && Array.isArray(dRes.chapters)) {
            const nextMap = await buildDriveBackupMap(manga, dRes.chapters);
            if (destroyed) return;
            driveBackupMap = nextMap;
        } else {
            driveBackupMap = new Map();
        }
        renderChapterList();
    }

    async function runManualSynopsisFetch() {
        if (!manga || isFetchingSynopsis || destroyed) return;
        isFetchingSynopsis = true;
        renderSynopsisArea();
        try {
            const { malId, muId } = extractTrackerIds(manga, trackers);
            const res = await synopsisBridge.lookup(manga.title || '', { malId, muId });
            if (destroyed) return;
            if (!res?.ok) {
                throw new Error(res?.error || 'Could not reach synopsis lookup bridge.');
            }
            if (!res.found || !String(res.synopsis || '').trim()) {
                store.showToast('No matching synopsis found on MangaUpdates or MyAnimeList.', 'info');
                return;
            }
            const cleanText = String(res.synopsis).trim();
            const source = String(res.source || 'Tracker').trim();
            resolvedSynopsis = cleanText;
            synopsisSource = source;
            synopsisSourceUrl = safeExternalUrl(res.sourceUrl || '');
            const mangaKey = getMangaKey();
            if (typeof store.setCachedSynopsis === 'function') {
                store.setCachedSynopsis(mangaKey, { synopsis: cleanText, source });
            }
            await synopsisBridge.save(mangaKey, cleanText, source).catch(() => null);
            store.showToast(`Synopsis updated from ${source}.`, 'success');
        } catch (err) {
            if (!destroyed) {
                store.showToast(err?.message || 'Synopsis lookup failed.', 'error');
            }
        } finally {
            isFetchingSynopsis = false;
            if (!destroyed) renderSynopsisArea();
        }
    }

    async function hydrateAutoSynopsis() {
        if (!manga || destroyed) return;
        const originalDesc = String(manga.description || '').trim();
        const mangaKey = getMangaKey();

        // Check saved/cached synopsis first if description is blank
        if (!originalDesc) {
            const saved = await synopsisBridge.getSaved(mangaKey).catch(() => null);
            if (destroyed) return;
            if (saved?.ok && saved?.found && String(saved.synopsis || '').trim()) {
                resolvedSynopsis = String(saved.synopsis).trim();
                synopsisSource = String(saved.source || '').trim();
                if (typeof store.setCachedSynopsis === 'function') {
                    store.setCachedSynopsis(mangaKey, { synopsis: resolvedSynopsis, source: synopsisSource });
                }
                renderSynopsisArea();
                return;
            }

            if (typeof store.getCachedSynopsis === 'function') {
                const cached = store.getCachedSynopsis(mangaKey);
                if (cached?.synopsis && String(cached.synopsis).trim()) {
                    resolvedSynopsis = String(cached.synopsis).trim();
                    synopsisSource = String(cached.source || '').trim();
                    renderSynopsisArea();
                    return;
                }
            }

            const appSettings = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
            if (appSettings?.autoFetchSynopsis === false) {
                return;
            }

            isFetchingSynopsis = true;
            renderSynopsisArea();
            try {
                const { malId, muId } = extractTrackerIds(manga, trackers);
                const res = await synopsisBridge.lookup(manga.title || '', { malId, muId });
                if (destroyed) return;
                if (res?.ok && res?.found && String(res.synopsis || '').trim()) {
                    const cleanText = String(res.synopsis).trim();
                    const source = String(res.source || '').trim();
                    resolvedSynopsis = cleanText;
                    synopsisSource = source;
                    synopsisSourceUrl = safeExternalUrl(res.sourceUrl || '');
                    if (typeof store.setCachedSynopsis === 'function') {
                        store.setCachedSynopsis(mangaKey, { synopsis: cleanText, source });
                    }
                    await synopsisBridge.save(mangaKey, cleanText, source).catch(() => null);
                }
            } catch {
                // Silent on background auto-fill failure.
            } finally {
                isFetchingSynopsis = false;
                if (!destroyed) renderSynopsisArea();
            }
        }
    }

    function renderSynopsisArea() {
        const slot = container.querySelector('#manga-synopsis-slot');
        if (!slot || !manga) return;
        const description = (resolvedSynopsis || String(manga.description || '').trim());
        const isLongDesc = description.length > 260;
        const visibleDesc = (!isLongDesc || descExpanded) ? description : `${description.slice(0, 260)}...`;
        const safeSrcUrl = safeExternalUrl(synopsisSourceUrl);
        const sourceChip = synopsisSource
            ? (safeSrcUrl
                ? `<a class="synopsis-source-chip" href="${store.escapeHtml(safeSrcUrl)}" target="_blank" rel="noopener noreferrer">via ${store.escapeHtml(synopsisSource)}</a>`
                : `<span class="synopsis-source-chip">via ${store.escapeHtml(synopsisSource)}</span>`)
            : '';

        slot.innerHTML = `
          ${description
              ? `<div class="detail-synopsis-text">${store.escapeHtml(visibleDesc)}</div>`
              : `<div class="detail-synopsis-text is-empty">${isFetchingSynopsis ? 'Looking up synopsis on MangaUpdates and MyAnimeList...' : 'No synopsis yet.'}</div>`}
          <div class="synopsis-header-row">
            ${description && isLongDesc ? `<button type="button" class="btn-ghost browse-head-action" id="desc-toggle-btn">${descExpanded ? 'Show less' : 'Read more'}</button>` : ''}
            <button type="button" class="btn-ghost browse-head-action synopsis-fetch-btn" id="synopsis-fetch-btn"${isFetchingSynopsis ? ' disabled' : ''}>
              ${isFetchingSynopsis ? 'Fetching...' : 'Fetch Synopsis (MAL / MU)'}
            </button>
            ${sourceChip}
          </div>
        `;

        slot.querySelector('#synopsis-fetch-btn')?.addEventListener('click', () => {
            void runManualSynopsisFetch();
        });
        slot.querySelector('#desc-toggle-btn')?.addEventListener('click', () => {
            descExpanded = !descExpanded;
            renderSynopsisArea();
        });
    }

    function openEditTrackModal(record) {
        const trackerName = getTrackerLabel(record.trackerId, trackers);
        const opts = getStatusOptionsForTracker(record.trackerId);
        const total = Number(record.totalChapters) || 0;
        const curCh = Number(record.lastChapterRead) || 0;
        const curScore = Number(record.score) || 0;

        store.openModal(`
          <h2 style="margin:0 0 6px;font-size:18px;font-weight:600;">Edit Tracking · ${store.escapeHtml(trackerName)}</h2>
          <p style="margin:0 0 14px;font-size:13px;color:var(--ink-muted);">${store.escapeHtml(record.title || manga?.title || '')}</p>
          <form id="track-edit-form" style="display:flex;flex-direction:column;gap:12px;">
            <label style="display:flex;flex-direction:column;gap:6px;font-size:13px;">
              <span style="font-weight:600;color:var(--ink-muted);">Status</span>
              <select id="track-edit-status" class="select-field">
                ${opts.map((o) => `<option value="${o.value}"${Number(record.status) === o.value ? ' selected' : ''}>${store.escapeHtml(o.label)}</option>`).join('')}
              </select>
            </label>
            <label style="display:flex;flex-direction:column;gap:6px;font-size:13px;">
              <span style="font-weight:600;color:var(--ink-muted);">Last Chapter Read${total > 0 ? ` (of ${total})` : ''}</span>
              <input id="track-edit-chapter" class="input-field tnum" type="number" min="0" step="0.5"${total > 0 ? ` max="${total}"` : ''} value="${curCh}"/>
            </label>
            <label style="display:flex;flex-direction:column;gap:6px;font-size:13px;">
              <span style="font-weight:600;color:var(--ink-muted);">Score</span>
              <input id="track-edit-score" class="input-field tnum" type="number" min="0" max="100" step="0.5" value="${curScore}"/>
            </label>
            <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:6px;">
              <button type="button" class="btn-secondary" id="track-edit-cancel">Cancel</button>
              <button type="submit" class="btn-primary" id="track-edit-save">Save</button>
            </div>
          </form>
        `, (modal) => {
            modal.querySelector('#track-edit-cancel')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#track-edit-form')?.addEventListener('submit', async (ev) => {
                ev.preventDefault();
                const saveBtn = modal.querySelector('#track-edit-save');
                if (saveBtn) saveBtn.disabled = true;
                try {
                    const patch = {
                        status: Number(modal.querySelector('#track-edit-status')?.value),
                        lastChapterRead: Number(modal.querySelector('#track-edit-chapter')?.value) || 0,
                        score: Number(modal.querySelector('#track-edit-score')?.value) || 0,
                    };
                    const updated = await api.updateTrack(Number(record.id), patch);
                    if (updated) {
                        Object.assign(record, updated);
                    } else {
                        Object.assign(record, patch);
                    }
                    store.closeModal();
                    store.showToast('Tracking updated.', 'success');
                    renderTrackingSection();
                } catch (err) {
                    store.showToast(err?.message || 'Could not update tracking.', 'error');
                    if (saveBtn) saveBtn.disabled = false;
                }
            });
        });
    }

    function openAddTrackModal() {
        store.openModal(`
          <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Add Tracking</h2>
          <div id="track-add-body" style="font-size:13px;color:var(--ink-muted);">Loading trackers...</div>
          <div style="display:flex;justify-content:flex-end;margin-top:14px;">
            <button type="button" class="btn-secondary" id="track-add-close">Close</button>
          </div>
        `, async (modal) => {
            modal.querySelector('#track-add-close')?.addEventListener('click', () => store.closeModal());
            const body = modal.querySelector('#track-add-body');
            if (!body) return;

            let list = [];
            try {
                list = await api.getTrackers();
                if (Array.isArray(list)) trackers = list;
            } catch (err) {
                body.innerHTML = `<div style="color:var(--error);margin-bottom:8px;">${store.escapeHtml(err?.message || 'Could not load trackers.')}</div><a href="#more/settings" class="btn-secondary" id="track-goto-settings" style="text-decoration:none;">Open Settings</a>`;
                body.querySelector('#track-goto-settings')?.addEventListener('click', () => store.closeModal());
                return;
            }

            const loggedIn = (Array.isArray(list) ? list : []).filter((t) => t?.isLoggedIn);
            if (loggedIn.length === 0) {
                body.innerHTML = `
                  <p style="margin:0 0 12px;color:var(--ink-muted);">No tracking accounts are signed in yet. Sign in to AniList, MyAnimeList, or MangaUpdates in Settings.</p>
                  <a href="#more/settings" class="btn-primary" id="track-goto-settings" style="text-decoration:none;">Open Tracking Settings</a>`;
                body.querySelector('#track-goto-settings')?.addEventListener('click', () => store.closeModal());
                return;
            }

            let selectedTrackerId = Number(loggedIn[0].id);
            body.innerHTML = `
              <form id="track-search-form" style="display:flex;flex-direction:column;gap:10px;">
                <div style="display:flex;gap:8px;flex-wrap:wrap;">
                  <select id="track-search-tracker" class="select-field" style="min-width:150px;">
                    ${loggedIn.map((t) => `<option value="${Number(t.id)}">${store.escapeHtml(t.name || getTrackerLabel(t.id, list))}</option>`).join('')}
                  </select>
                  <input id="track-search-query" class="input-field" type="search" value="${store.escapeHtml(manga?.title || '')}" placeholder="Search title" style="flex:1;min-width:160px;" required/>
                  <button type="submit" class="btn-primary" id="track-search-btn">Search</button>
                </div>
              </form>
              <div id="track-search-results" class="tracker-search-list" style="margin-top:12px;">
                <div style="font-size:12px;color:var(--ink-muted);">Search to bind this series to a tracker entry.</div>
              </div>
            `;

            const runSearch = async () => {
                const q = body.querySelector('#track-search-query')?.value.trim() || '';
                selectedTrackerId = Number(body.querySelector('#track-search-tracker')?.value);
                const resBox = body.querySelector('#track-search-results');
                const sBtn = body.querySelector('#track-search-btn');
                if (!q || !resBox) return;
                if (sBtn) sBtn.disabled = true;
                resBox.innerHTML = `<div style="font-size:12px;color:var(--ink-muted);">Searching...</div>`;
                try {
                    const hits = await api.searchTracker(selectedTrackerId, q);
                    if (!Array.isArray(hits) || hits.length === 0) {
                        resBox.innerHTML = `<div style="font-size:12px;color:var(--ink-muted);">No matching entries found.</div>`;
                        return;
                    }
                    resBox.innerHTML = hits.slice(0, 10).map((hit) => {
                        const cover = safeExternalUrl(hit.coverUrl || '') || resolveAssetUrl(hit.coverUrl || '');
                        const summary = String(hit.summary || '').trim().slice(0, 120);
                        return `
                          <div class="tracker-search-row">
                            ${cover
                                ? `<img src="${store.escapeHtml(cover)}" alt="" loading="lazy" style="width:38px;aspect-ratio:2/3;object-fit:cover;border-radius:6px;flex:0 0 auto;background:var(--surface-highest);"/>`
                                : `<div style="width:38px;aspect-ratio:2/3;border-radius:6px;background:var(--surface-highest);flex:0 0 auto;"></div>`}
                            <div style="flex:1;min-width:0;">
                              <div style="font-size:13px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${store.escapeHtml(hit.title || 'Untitled')}</div>
                              <div class="tnum" style="font-size:11px;color:var(--ink-muted);">${store.escapeHtml(hit.publishingStatus || '')}${Number(hit.totalChapters) > 0 ? ` · ${Number(hit.totalChapters)} ch` : ''}</div>
                              ${summary ? `<div style="font-size:11px;color:var(--ink-muted);margin-top:2px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${store.escapeHtml(summary)}</div>` : ''}
                            </div>
                            <button type="button" class="btn-primary" data-bind-remote="${store.escapeHtml(String(hit.remoteId))}" style="flex:0 0 auto;">Bind</button>
                          </div>`;
                    }).join('');

                    resBox.querySelectorAll('[data-bind-remote]').forEach((btn) => {
                        btn.addEventListener('click', async () => {
                            const remoteId = btn.dataset.bindRemote;
                            btn.disabled = true;
                            btn.textContent = 'Binding...';
                            try {
                                const bound = await api.bindTrack(mangaId, selectedTrackerId, remoteId);
                                if (!manga.trackRecords) manga.trackRecords = { nodes: [] };
                                if (!Array.isArray(manga.trackRecords.nodes)) manga.trackRecords.nodes = [];
                                if (bound) {
                                    manga.trackRecords.nodes.push(bound);
                                }
                                store.closeModal();
                                store.showToast('Tracker bound.', 'success');
                                renderTrackingSection();
                            } catch (err) {
                                store.showToast(err?.message || 'Could not bind tracker.', 'error');
                                btn.disabled = false;
                                btn.textContent = 'Bind';
                            }
                        });
                    });
                } catch (err) {
                    resBox.innerHTML = `<div style="font-size:12px;color:var(--error);">${store.escapeHtml(err?.message || 'Tracker search failed.')}</div>`;
                } finally {
                    if (sBtn) sBtn.disabled = false;
                }
            };

            body.querySelector('#track-search-form')?.addEventListener('submit', (ev) => {
                ev.preventDefault();
                void runSearch();
            });
        });
    }

    function renderTrackingSection() {
        const slot = container.querySelector('#manga-tracking-section');
        if (!slot || !manga) return;
        const records = getTrackRecords(manga);

        slot.innerHTML = `
          <div class="browse-group-head">
            <h2 class="more-group-label">Tracking</h2>
            <div class="detail-head-actions">
              <a href="#more/settings" class="btn-ghost browse-head-action">Manage Accounts</a>
              ${records.length > 0 ? `<button type="button" class="btn-ghost browse-head-action" id="track-add-btn">Add Tracking</button>` : ''}
            </div>
          </div>
          ${records.length === 0
              ? `<div class="settings-group">
                  <div class="browse-row">
                    <div class="browse-row-text"><div class="browse-row-meta">Not tracked yet</div></div>
                    <div class="browse-row-actions"><button type="button" class="btn-secondary" id="track-add-btn">Add Tracking</button></div>
                  </div>
                </div>`
              : `<div class="tracker-grid">
                  ${records.map((rec) => {
                      const tName = getTrackerLabel(rec.trackerId, trackers);
                      const statusLabel = getTrackStatusLabel(rec.trackerId, rec.status);
                      const chRead = Number(rec.lastChapterRead) || 0;
                      const total = Number(rec.totalChapters) || 0;
                      const progressText = total > 0 ? `Ch. ${chRead} / ${total}` : `Ch. ${chRead}`;
                      const scoreText = Number(rec.score) > 0 ? `Score ${Number(rec.score)}` : 'Unrated';
                      const extUrl = safeExternalUrl(rec.remoteUrl || '');
                      return `
                        <article class="tracker-card">
                          <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:6px;">
                            <span style="font-size:13px;font-weight:600;">${store.escapeHtml(tName)}</span>
                            <span class="chip" style="min-height:24px;padding:0 9px;font-size:11px;pointer-events:none;">${store.escapeHtml(statusLabel)}</span>
                          </div>
                          ${rec.title ? `<div style="font-size:12px;color:var(--ink-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;margin-bottom:4px;">${store.escapeHtml(rec.title)}</div>` : ''}
                          <div class="tnum" style="font-size:12px;color:var(--ink-muted);margin-bottom:10px;">${store.escapeHtml(progressText)} · ${store.escapeHtml(scoreText)}</div>
                          <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;">
                            <button type="button" class="btn-secondary" data-edit-track="${Number(rec.id)}">Edit</button>
                            ${extUrl ? `<a class="btn-ghost" href="${store.escapeHtml(extUrl)}" target="_blank" rel="noopener noreferrer" style="text-decoration:none;">Open</a>` : ''}
                            <button type="button" class="btn-ghost" data-unbind-track="${Number(rec.id)}" style="color:var(--error);margin-left:auto;">Remove</button>
                          </div>
                        </article>`;
                  }).join('')}
                </div>`}
        `;

        slot.querySelector('#track-add-btn')?.addEventListener('click', openAddTrackModal);
        slot.querySelectorAll('[data-edit-track]').forEach((btn) => {
            btn.addEventListener('click', () => {
                const recId = Number(btn.dataset.editTrack);
                const rec = getTrackRecords(manga).find((r) => Number(r.id) === recId);
                if (rec) openEditTrackModal(rec);
            });
        });
        slot.querySelectorAll('[data-unbind-track]').forEach((btn) => {
            btn.addEventListener('click', () => {
                const recId = Number(btn.dataset.unbindTrack);
                const rec = getTrackRecords(manga).find((r) => Number(r.id) === recId);
                if (!rec) return;
                const tName = getTrackerLabel(rec.trackerId, trackers);
                store.openModal(`
                  <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Remove Tracking</h2>
                  <p style="margin:0 0 18px;font-size:14px;color:var(--ink-muted);">Unbind this series from ${store.escapeHtml(tName)}?</p>
                  <div style="display:flex;justify-content:flex-end;gap:8px;">
                    <button type="button" class="btn-secondary" id="unbind-cancel">Cancel</button>
                    <button type="button" class="btn-danger" id="unbind-confirm">Remove</button>
                  </div>
                `, (modal) => {
                    modal.querySelector('#unbind-cancel')?.addEventListener('click', () => store.closeModal());
                    modal.querySelector('#unbind-confirm')?.addEventListener('click', async (ev) => {
                        ev.currentTarget.disabled = true;
                        try {
                            await api.unbindTrack(recId);
                            if (Array.isArray(manga?.trackRecords?.nodes)) {
                                manga.trackRecords.nodes = manga.trackRecords.nodes.filter((r) => Number(r.id) !== recId);
                            }
                            store.closeModal();
                            store.showToast(`Removed ${tName} tracking.`, 'info');
                            renderTrackingSection();
                        } catch (err) {
                            store.showToast(err?.message || 'Could not remove tracking.', 'error');
                            ev.currentTarget.disabled = false;
                        }
                    });
                });
            });
        });
    }

    container.innerHTML = `<div class="browse-loading">Loading series...</div>`;

    try {
        const [mRes, cRes, tRes, vRes] = await Promise.all([
            api.getManga(mangaId),
            api.getCategories().catch(() => []),
            api.getTrackers().catch(() => []),
            vaultBridge.getStatus().catch(() => ({ vault: vaultState })),
        ]);
        if (destroyed) return () => {};
        manga = mRes;
        groupChoice = choiceFromMeta(manga?.meta);
        categories = Array.isArray(cRes) ? cRes : (cRes?.nodes || []);
        trackers = Array.isArray(tRes) ? tRes : [];
        if (vRes?.vault) vaultState = vRes.vault;

        if (manga && !isMangaHiddenByVault(manga, vaultState) && (manga.initialized === false || getChapters(manga).length === 0)) {
            try {
                const refreshed = await api.refreshManga(mangaId);
                if (!destroyed && refreshed) {
                    manga = refreshed;
                    groupChoice = choiceFromMeta(manga.meta);
                }
            } catch {
                // Keep initial data if auto-refresh fails.
            }
        }
    } catch (err) {
        if (destroyed) return () => {};
        container.innerHTML = `
          <div class="empty-state">
            <h2 style="margin:0 0 8px;">Could not load series</h2>
            <p style="margin:0 0 16px;color:var(--ink-muted);">${store.escapeHtml(err?.message || 'Unable to reach local server.')}</p>
            <button type="button" class="btn-primary" id="manga-retry-btn">Retry</button>
          </div>`;
        container.querySelector('#manga-retry-btn')?.addEventListener('click', () => renderMangaView(container, params));
        return () => { destroyed = true; };
    }

    // One row per chapter: several groups' uploads of the same chapter are folded into one.
    function getArrangement() {
        return arrangeChapters(getChapters(manga), groupChoice);
    }

    // A chapter read in one group's upload is finished, so the other groups' uploads of it are marked
    // read too. Otherwise the uploads folded away keep counting as unread.
    async function markOtherUploadsOfReadChapters() {
        if (!manga || groupChoice === SHOW_EVERY_UPLOAD) return;
        const unread = unreadUploadsOfReadChapters(getChapters(manga));
        if (unread.length === 0) return;
        try {
            await api.updateChapters(unread.map((c) => Number(c.id)), { isRead: true });
            for (const c of unread) c.isRead = true;
        } catch {
            // The list still shows each chapter once; the hidden uploads are marked on a later visit.
        }
    }

    await markOtherUploadsOfReadChapters();
    if (destroyed) return () => {};

    function getFilteredChapters() {
        const list = getArrangement().shown.filter((ch) => {
            if (chapterFilter === 'unread') return !ch.isRead;
            if (chapterFilter === 'downloaded') return Boolean(ch.isDownloaded);
            if (chapterFilter === 'bookmarked') return Boolean(ch.isBookmarked);
            if (chapterFilter === 'drive') return driveBackupMap.has(Number(ch.id));
            return true;
        });
        list.sort((a, b) => {
            const diff = (Number(b.sourceOrder) || 0) - (Number(a.sourceOrder) || 0);
            return sortNewestFirst ? diff : -diff;
        });
        return list;
    }

    function getPrimaryStartChapter() {
        const all = getArrangement().shown.sort((a, b) => (Number(a.sourceOrder) || 0) - (Number(b.sourceOrder) || 0));
        const firstUnread = all.find((c) => !c.isRead);
        return firstUnread || all[0] || null;
    }

    function renderChapterList() {
        const listEl = container.querySelector('#manga-chapter-list');
        if (!listEl) return;
        const list = getFilteredChapters();
        const uploadsByShownId = getArrangement().uploadsByShownId;
        if (list.length === 0) {
            listEl.innerHTML = `<div style="padding:28px;text-align:center;color:var(--ink-muted);font-size:14px;">No chapters match this filter.</div>`;
            return;
        }

        listEl.innerHTML = list.map((ch) => {
            const chTitle = ch.name
                ? store.escapeHtml(ch.name)
                : (ch.chapterNumber > 0 ? `Chapter ${store.formatChapterNum(ch.chapterNumber)}` : 'Chapter');
            const dateStr = toEpochMs(ch.uploadDate) ? store.formatRelativeTime(toEpochMs(ch.uploadDate)) : '';
            const metaParts = [];
            if (ch.scanlator) metaParts.push(ch.scanlator);
            if (dateStr) metaParts.push(dateStr);
            const pageProgress = (!ch.isRead && Number(ch.lastPageRead) > 0)
                ? `Page ${Number(ch.lastPageRead) + 1}${ch.pageCount > 0 ? ` / ${ch.pageCount}` : ''}`
                : '';
            const driveEntry = driveBackupMap.get(Number(ch.id)) || null;
            const otherUploads = (uploadsByShownId.get(Number(ch.id))?.length || 1) - 1;
            const canBackupToDrive = Boolean(
                ch.isDownloaded
                && !driveEntry
                && syncStatus?.available
                && syncStatus?.isSignedIn
                && syncStatus?.hasDriveFileScope !== false,
            );

            return `
              <div class="chapter-row" data-chapter-row="${ch.id}" style="display:flex;align-items:center;gap:12px;padding:12px 16px;cursor:pointer;${ch.isRead ? 'opacity:0.58;' : ''}">
                <div style="flex:1;min-width:0;display:flex;flex-direction:column;gap:3px;">
                  <div style="display:flex;align-items:center;gap:8px;min-width:0;">
                    <span style="font-size:14px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${chTitle}</span>
                    ${ch.isBookmarked ? `<span style="color:var(--primary);display:inline-flex;flex:0 0 auto;" aria-label="Bookmarked">${BOOKMARK_FILLED_ICON}</span>` : ''}
                    ${ch.isDownloaded ? `<span style="color:var(--tertiary);display:inline-flex;flex:0 0 auto;" title="Downloaded" aria-label="Downloaded">${CHECK_ICON}</span>` : ''}
                    ${driveEntry ? `<span class="badge-drive-inline" data-drive-badge="${ch.id}">In Drive</span>` : ''}
                    ${otherUploads > 0 ? `<button type="button" class="chapter-uploads-btn tnum" data-stop-row="1" data-chapter-uploads="${ch.id}" title="Other groups' uploads of this chapter" aria-label="${otherUploads} more upload${otherUploads === 1 ? '' : 's'} of this chapter">+${otherUploads}</button>` : ''}
                  </div>
                  <div class="tnum" style="font-size:12px;color:var(--ink-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">
                    ${store.escapeHtml(metaParts.join(' · '))}${pageProgress ? `${metaParts.length ? ' · ' : ''}${store.escapeHtml(pageProgress)}` : ''}
                  </div>
                </div>
                <div style="flex:0 0 auto;display:flex;align-items:center;gap:4px;" data-stop-row="1">
                  ${driveEntry ? `<button type="button" class="btn-secondary chapter-drive-btn" data-read-drive="${ch.id}" title="Read from Google Drive">Read from Drive</button>` : ''}
                  ${canBackupToDrive ? `<button type="button" class="btn-ghost chapter-drive-btn" data-backup-drive="${ch.id}" title="Back up chapter to Google Drive">Back up to Drive</button>` : ''}
                  <button type="button" class="btn-ghost" data-toggle-read="${ch.id}" title="${ch.isRead ? 'Mark unread' : 'Mark read'}" aria-label="${ch.isRead ? 'Mark unread' : 'Mark read'}" style="width:34px;height:34px;padding:0;display:inline-flex;align-items:center;justify-content:center;color:${ch.isRead ? 'var(--primary)' : 'inherit'};">${CHECK_ICON}</button>
                  <button type="button" class="btn-ghost" data-toggle-bookmark="${ch.id}" title="${ch.isBookmarked ? 'Remove bookmark' : 'Bookmark'}" aria-label="${ch.isBookmarked ? 'Remove bookmark' : 'Bookmark'}" style="width:34px;height:34px;padding:0;display:inline-flex;align-items:center;justify-content:center;color:${ch.isBookmarked ? 'var(--primary)' : 'inherit'};">${ch.isBookmarked ? BOOKMARK_FILLED_ICON : BOOKMARK_ICON}</button>
                  <button type="button" class="btn-ghost" data-toggle-dl="${ch.id}" title="${ch.isDownloaded ? 'Delete download' : 'Download'}" aria-label="${ch.isDownloaded ? 'Delete download' : 'Download'}" style="width:34px;height:34px;padding:0;display:inline-flex;align-items:center;justify-content:center;color:${ch.isDownloaded ? 'var(--tertiary)' : 'inherit'};">${ch.isDownloaded ? TRASH_ICON : DOWNLOAD_ICON}</button>
                </div>
              </div>`;
        }).join('');

        const driveChip = container.querySelector('#manga-ch-filters [data-cf="drive"]');
        if (driveChip) {
            driveChip.textContent = driveBackupMap.size > 0
                ? `In Drive (${driveBackupMap.size})`
                : 'In Drive';
        }

        listEl.querySelectorAll('[data-chapter-row]').forEach((row) => {
            row.addEventListener('click', (e) => {
                if (e.target.closest('[data-stop-row]')) return;
                store.navigate(`#reader/${mangaId}/${row.dataset.chapterRow}`);
            });
        });

        listEl.querySelectorAll('[data-chapter-uploads]').forEach((btn) => {
            btn.addEventListener('click', () => openChapterUploadsModal(Number(btn.dataset.chapterUploads)));
        });

        listEl.querySelectorAll('[data-read-drive]').forEach((btn) => {
            btn.addEventListener('click', () => {
                store.navigate(`#reader/${mangaId}/${btn.dataset.readDrive}?source=drive`);
            });
        });

        listEl.querySelectorAll('[data-backup-drive]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                const chId = Number(btn.dataset.backupDrive);
                btn.disabled = true;
                btn.textContent = 'Backing up...';
                try {
                    const res = await driveBridge.backupChapter(chId);
                    if (!res?.ok) throw new Error(res?.error || 'Could not back up chapter to Google Drive.');
                    store.showToast(res.summary || 'Chapter backed up to Google Drive.', 'success');
                    await refreshDriveBackups();
                } catch (err) {
                    store.showToast(err?.message || 'Drive backup failed.', 'error');
                    btn.disabled = false;
                    btn.textContent = 'Back up to Drive';
                }
            });
        });

        listEl.querySelectorAll('[data-toggle-read]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                const chId = Number(btn.dataset.toggleRead);
                const ch = getChapters(manga).find((c) => Number(c.id) === chId);
                if (!ch) return;
                try {
                    // A row standing for several groups' uploads of one chapter marks all of them.
                    const next = !ch.isRead;
                    const others = groupChoice === SHOW_EVERY_UPLOAD
                        ? []
                        : otherUploadsOfSameChapter(getChapters(manga), chId).filter((c) => Boolean(c.isRead) !== next);
                    if (others.length > 0) {
                        await api.updateChapters([chId, ...others.map((c) => Number(c.id))], { isRead: next });
                    } else {
                        await api.updateChapter(chId, { isRead: next });
                    }
                    ch.isRead = next;
                    for (const c of others) c.isRead = next;
                    renderChapterList();
                } catch (err) {
                    store.showToast(err?.message || 'Could not update chapter.', 'error');
                }
            });
        });

        listEl.querySelectorAll('[data-toggle-bookmark]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                const chId = Number(btn.dataset.toggleBookmark);
                const ch = getChapters(manga).find((c) => Number(c.id) === chId);
                if (!ch) return;
                try {
                    await api.updateChapter(chId, { isBookmarked: !ch.isBookmarked });
                    ch.isBookmarked = !ch.isBookmarked;
                    renderChapterList();
                } catch (err) {
                    store.showToast(err?.message || 'Could not update bookmark.', 'error');
                }
            });
        });

        listEl.querySelectorAll('[data-toggle-dl]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                const chId = Number(btn.dataset.toggleDl);
                const ch = getChapters(manga).find((c) => Number(c.id) === chId);
                if (!ch) return;
                btn.disabled = true;
                try {
                    if (ch.isDownloaded) {
                        await api.deleteDownloads([chId]);
                        ch.isDownloaded = false;
                        if (driveBackupMap.has(chId)) {
                            store.showToast('Download deleted. Google Drive copy kept.', 'info');
                        } else {
                            store.showToast('Download deleted.', 'info');
                        }
                    } else {
                        await api.enqueueDownloads([chId]);
                        store.showToast('Added to download queue.', 'success');
                    }
                    renderChapterList();
                } catch (err) {
                    store.showToast(err?.message || 'Download action failed.', 'error');
                    btn.disabled = false;
                }
            });
        });
    }

    function openChapterGroupModal() {
        const { groups } = getArrangement();
        const option = (value, label, summary) => `
          <label class="chapter-group-option">
            <input type="radio" name="chapterGroup" value="${store.escapeHtml(value)}"${groupChoice === value ? ' checked' : ''}/>
            <span class="chapter-group-option-text">
              <span class="chapter-group-option-name">${store.escapeHtml(label)}</span>
              <span class="chapter-group-option-summary tnum">${store.escapeHtml(summary)}</span>
            </span>
          </label>`;
        store.openModal(`
          <h2 style="margin:0 0 12px;font-size:18px;font-weight:600;">Translation Group</h2>
          <form id="chapter-group-form">
            <div class="chapter-group-options">
              ${option(BEST_AVAILABLE, 'Best available', 'One row per chapter, from the group with the most chapters. Other groups fill the gaps.')}
              ${groups.map((g) => option(g.name, g.name, `${g.chapters} chapter${g.chapters === 1 ? '' : 's'}. Other groups fill the gaps.`)).join('')}
              ${option(SHOW_EVERY_UPLOAD, 'Every upload', "List each group's upload as its own row.")}
            </div>
            <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:14px;">
              <button type="button" class="btn-secondary" id="chapter-group-cancel">Cancel</button>
              <button type="submit" class="btn-primary">Save</button>
            </div>
          </form>
        `, (modal) => {
            modal.querySelector('#chapter-group-cancel')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#chapter-group-form')?.addEventListener('submit', async (ev) => {
                ev.preventDefault();
                const picked = modal.querySelector('input[name="chapterGroup"]:checked');
                const previousChoice = groupChoice;
                groupChoice = picked ? picked.value : BEST_AVAILABLE;
                store.closeModal();
                if (groupChoice !== previousChoice) {
                    try {
                        await api.setChapterGroupChoice(mangaId, groupChoice);
                    } catch (err) {
                        // The choice still applies while this page stays open.
                        store.showToast(err?.message || 'Could not save the translation group choice.', 'error');
                    }
                }
                await markOtherUploadsOfReadChapters();
                if (!destroyed) render();
            });
        });
    }

    function openChapterUploadsModal(shownId) {
        const uploads = getArrangement().uploadsByShownId.get(shownId) || [];
        if (uploads.length === 0) return;
        const first = uploads[0];
        const heading = first.name
            || (first.chapterNumber > 0 ? `Chapter ${store.formatChapterNum(first.chapterNumber)}` : 'Chapter');
        store.openModal(`
          <h2 style="margin:0 0 4px;font-size:18px;font-weight:600;">Uploads of This Chapter</h2>
          <p style="margin:0 0 12px;font-size:13px;color:var(--ink-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${store.escapeHtml(heading)}</p>
          <div class="chapter-group-options">
            ${uploads.map((ch) => {
                const details = [
                    toEpochMs(ch.uploadDate) ? store.formatRelativeTime(toEpochMs(ch.uploadDate)) : '',
                    ch.isRead ? 'Read' : '',
                    ch.isDownloaded ? 'Downloaded' : '',
                ].filter(Boolean).join(' · ');
                return `
                  <button type="button" class="chapter-upload-option" data-open-upload="${ch.id}">
                    <span class="chapter-group-option-name">${store.escapeHtml(String(ch.scanlator || '').trim() || 'Unknown group')}</span>
                    ${details ? `<span class="chapter-group-option-summary tnum">${store.escapeHtml(details)}</span>` : ''}
                  </button>`;
            }).join('')}
          </div>
          <div style="display:flex;justify-content:flex-end;margin-top:14px;">
            <button type="button" class="btn-secondary" id="chapter-uploads-close">Close</button>
          </div>
        `, (modal) => {
            modal.querySelector('#chapter-uploads-close')?.addEventListener('click', () => store.closeModal());
            modal.querySelectorAll('[data-open-upload]').forEach((btn) => {
                btn.addEventListener('click', () => {
                    store.closeModal();
                    store.navigate(`#reader/${mangaId}/${btn.dataset.openUpload}`);
                });
            });
        });
    }

    function openCategoriesModal() {
        const assigned = new Set((manga.categories?.nodes || manga.categories || []).map((c) => Number(c.id)));
        const customCats = filterCategoriesByVault(categories, vaultState).filter((c) => Number(c.id) !== 0);
        store.openModal(`
          <h2 style="margin:0 0 12px;font-size:18px;font-weight:600;">Set Categories</h2>
          ${customCats.length === 0
              ? `<p style="margin:0 0 16px;font-size:14px;color:var(--ink-muted);">No custom shelves yet. Create them under More.</p>
                 <div style="display:flex;justify-content:flex-end;"><button type="button" class="btn-secondary" id="cat-modal-close">Close</button></div>`
              : `<form id="cat-assign-form" style="display:flex;flex-direction:column;gap:10px;">
                  ${customCats.map((c) => `
                    <label style="display:flex;align-items:center;gap:10px;padding:6px 4px;cursor:pointer;font-size:14px;">
                      <input type="checkbox" name="catIds" value="${c.id}"${assigned.has(Number(c.id)) ? ' checked' : ''}/>
                      <span>${store.escapeHtml(c.name || 'Shelf')}</span>
                    </label>`).join('')}
                  <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:8px;">
                    <button type="button" class="btn-secondary" id="cat-modal-close">Cancel</button>
                    <button type="submit" class="btn-primary">Save</button>
                  </div>
                </form>`}
        `, (modal) => {
            modal.querySelector('#cat-modal-close')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#cat-assign-form')?.addEventListener('submit', async (ev) => {
                ev.preventDefault();
                const ids = Array.from(modal.querySelectorAll('input[name="catIds"]:checked')).map((el) => Number(el.value));
                try {
                    const updated = await api.setMangaCategories(mangaId, ids);
                    if (updated?.categories) manga.categories = updated.categories;
                    store.closeModal();
                    store.showToast('Shelves updated.', 'success');
                } catch (err) {
                    store.showToast(err?.message || 'Could not update shelves.', 'error');
                }
            });
        });
    }

    async function markAllChaptersRead() {
        const ids = getChapters(manga).filter((c) => !c.isRead).map((c) => Number(c.id));
        if (ids.length === 0) return;
        try {
            await api.updateChapters(ids, { isRead: true });
            for (const c of getChapters(manga)) {
                c.isRead = true;
            }
            store.showToast('Marked all chapters read.', 'success');
            render();
        } catch (err) {
            store.showToast(err?.message || 'Could not update chapters.', 'error');
        }
    }

    function renderVaultGate() {
        const canUnlock = Boolean(vaultState?.enabled && !vaultState?.isUnlocked);
        container.innerHTML = `
          <section class="vault-gate" role="region" aria-label="Vault locked">
            <h1 class="vault-gate-title">Vault Protected Series</h1>
            <p class="vault-gate-body">
              ${canUnlock
                  ? 'This series is hidden by your Windows Vault. Enter your PIN to unlock and view it.'
                  : 'This series is hidden because your Windows Vault is locked or unavailable. Open More to configure or unlock the Vault.'}
            </p>
            ${canUnlock
                ? `<form class="vault-gate-form" id="vault-gate-form" autocomplete="off">
                    <input class="input-field" id="vault-gate-pin" type="password" minlength="4" maxlength="16" placeholder="Enter Vault PIN" autocomplete="current-password" required/>
                    <div class="vault-gate-error" id="vault-gate-error" role="alert"></div>
                    <div class="vault-gate-actions">
                      <a class="btn-secondary" href="#home" style="text-decoration:none;">Back to Home</a>
                      <button type="submit" class="btn-primary" id="vault-gate-submit">Unlock Vault</button>
                    </div>
                  </form>`
                : `<div class="vault-gate-actions">
                    <a class="btn-secondary" href="#home" style="text-decoration:none;">Back to Home</a>
                    <a class="btn-primary" href="#more" style="text-decoration:none;">Open Vault Settings</a>
                  </div>`}
          </section>
        `;

        const form = container.querySelector('#vault-gate-form');
        if (form) {
            const pinInput = container.querySelector('#vault-gate-pin');
            const errEl = container.querySelector('#vault-gate-error');
            const submitBtn = container.querySelector('#vault-gate-submit');
            pinInput?.focus();
            form.addEventListener('submit', async (ev) => {
                ev.preventDefault();
                const pin = pinInput?.value || '';
                if (pin.length < 4 || pin.length > 16) {
                    if (errEl) errEl.textContent = 'PIN must be between 4 and 16 characters.';
                    return;
                }
                if (submitBtn) submitBtn.disabled = true;
                if (errEl) errEl.textContent = '';
                try {
                    const res = await vaultBridge.unlock(pin);
                    if (pinInput) pinInput.value = '';
                    if (!res?.ok || !res?.vault) {
                        if (errEl) errEl.textContent = res?.error || 'Incorrect PIN or Vault unavailable.';
                        if (submitBtn) submitBtn.disabled = false;
                        return;
                    }
                    vaultState = res.vault;
                    window.dispatchEvent(new CustomEvent('tachimeowmi:vault-changed', { detail: vaultState }));
                    store.showToast('Vault unlocked.', 'success');
                    render();
                } catch (err) {
                    if (pinInput) pinInput.value = '';
                    if (errEl) errEl.textContent = err?.message || 'Could not unlock Vault.';
                    if (submitBtn) submitBtn.disabled = false;
                }
            });
        }
    }

    function ensureUnlockedExtras() {
        if (destroyed || !manga || isMangaHiddenByVault(manga, vaultState) || hydratedUnlockedExtras) {
            return;
        }
        hydratedUnlockedExtras = true;
        void refreshDriveBackups();
        void hydrateAutoSynopsis();
    }

    function render() {
        if (destroyed || !manga) return;
        if (isMangaHiddenByVault(manga, vaultState)) {
            renderVaultGate();
            return;
        }
        const cover = resolveAssetUrl(manga.thumbnailUrl);
        const title = store.escapeHtml(manga.title || 'Untitled');
        const authors = [manga.author, manga.artist && manga.artist !== manga.author ? manga.artist : null].filter(Boolean).join(' · ');
        const sourceName = manga.source?.name || String(manga.source?.displayName || '').replace(/\s*\([A-Za-z-]{2,12}\)$/, '');
        const statusRaw = manga.status ? String(manga.status).replace(/_/g, ' ').toLowerCase() : '';
        const status = statusRaw && statusRaw !== 'unknown' ? statusRaw.charAt(0).toUpperCase() + statusRaw.slice(1) : '';
        const genres = Array.isArray(manga.genre) ? manga.genre : [];
        // Counts are per chapter, not per upload: a chapter ten groups uploaded is one chapter.
        const arrangement = getArrangement();
        const allChapters = arrangement.shown;
        const unreadCount = allChapters.filter((c) => !c.isRead).length;
        const startChapter = getPrimaryStartChapter();
        const hasReadAny = allChapters.some((c) => c.isRead || Number(c.lastPageRead) > 0);

        const facts = [sourceName, status, `${allChapters.length} chapter${allChapters.length === 1 ? '' : 's'}`].filter(Boolean);

        container.innerHTML = `
          <div class="detail-hero">
            ${cover
                ? `<img class="detail-cover" src="${store.escapeHtml(cover)}" alt="${title}"/>`
                : `<div class="detail-cover"></div>`}
            <div class="detail-meta">
              <div class="detail-heading">
                <h1 class="detail-title">${title}</h1>
                ${authors ? `<p class="detail-author">${store.escapeHtml(authors)}</p>` : ''}
                <p class="detail-facts tnum">${store.escapeHtml(facts.join(' · '))}</p>
              </div>

              <div class="detail-actions">
                ${startChapter ? `
                  <button type="button" class="btn-primary detail-read-btn" id="manga-start-btn">
                    ${PLAY_ICON}<span>${hasReadAny ? 'Resume Reading' : 'Start Reading'}</span>
                  </button>` : ''}
                <button type="button" class="${manga.inLibrary || startChapter ? 'btn-secondary' : 'btn-primary'} detail-library-btn" id="manga-library-btn">
                  ${manga.inLibrary ? 'In Library' : 'Add to Library'}
                </button>
                <div class="detail-actions-quiet">
                  <button type="button" class="btn-ghost" id="manga-categories-btn">Categories</button>
                  <button type="button" class="btn-ghost" id="manga-refresh-btn">Refresh</button>
                  <button type="button" class="btn-ghost tnum" id="manga-dl-unread-btn"${unreadCount === 0 ? ' disabled' : ''}>Download Unread (${unreadCount})</button>
                </div>
              </div>

              <div id="manga-synopsis-slot" class="detail-synopsis"></div>

              ${genres.length > 0 ? `
                <div class="chip-row detail-genres">
                  ${genres.slice(0, 12).map((g) => `<span class="chip detail-genre">${store.escapeHtml(g)}</span>`).join('')}
                </div>` : ''}
            </div>
          </div>

          <section class="detail-section" id="manga-tracking-section"></section>

          <section class="detail-section">
            <div class="detail-chapters-head">
              <h2 class="more-group-label">Chapters <span class="tnum browse-count">${allChapters.length}</span></h2>
              ${arrangement.hasGroupDuplicates ? `
                <div class="chapter-group-bar">
                  <span class="chapter-group-summary tnum">${arrangement.uploadCount} uploads from ${arrangement.groups.length} group${arrangement.groups.length === 1 ? '' : 's'}</span>
                  <button type="button" class="btn-ghost browse-head-action" id="manga-group-btn" title="Choose which translation group's uploads to show">Group: ${store.escapeHtml(choiceLabel(groupChoice))}</button>
                </div>` : ''}
              <div class="chip-row" id="manga-ch-filters">
                <button type="button" class="chip${chapterFilter === 'all' ? ' active' : ''}" data-cf="all">All</button>
                <button type="button" class="chip${chapterFilter === 'unread' ? ' active' : ''}" data-cf="unread">Unread</button>
                <button type="button" class="chip${chapterFilter === 'downloaded' ? ' active' : ''}" data-cf="downloaded">Downloaded</button>
                <button type="button" class="chip${chapterFilter === 'bookmarked' ? ' active' : ''}" data-cf="bookmarked">Bookmarked</button>
                <button type="button" class="chip${chapterFilter === 'drive' ? ' active' : ''}" data-cf="drive">${driveBackupMap.size > 0 ? `In Drive (${driveBackupMap.size})` : 'In Drive'}</button>
              </div>
              <div class="detail-head-actions">
                <button type="button" class="btn-ghost browse-head-action" id="manga-sort-btn">${sortNewestFirst ? 'Newest First' : 'Oldest First'}</button>
                <button type="button" class="btn-ghost browse-head-action" id="manga-mark-all-btn"${unreadCount === 0 ? ' disabled' : ''}>Mark All Read</button>
              </div>
            </div>
            <div class="chapter-list" id="manga-chapter-list"></div>
          </section>
        `;

        container.querySelector('#manga-start-btn')?.addEventListener('click', () => {
            if (startChapter) store.navigate(`#reader/${mangaId}/${startChapter.id}`);
        });

        container.querySelector('#manga-library-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                const next = !manga.inLibrary;
                await api.updateManga(mangaId, { inLibrary: next });
                manga.inLibrary = next;
                store.showToast(next ? 'Added to library.' : 'Removed from library.', 'success');
                render();
            } catch (err) {
                store.showToast(err?.message || 'Could not update library status.', 'error');
                btn.disabled = false;
            }
        });

        container.querySelector('#manga-categories-btn')?.addEventListener('click', openCategoriesModal);

        container.querySelector('#manga-refresh-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            btn.textContent = 'Refreshing...';
            try {
                const updated = await api.refreshManga(mangaId);
                if (updated) {
                    manga = updated;
                    groupChoice = choiceFromMeta(manga.meta);
                }
                await markOtherUploadsOfReadChapters();
                store.showToast('Series refreshed.', 'success');
                render();
                if (!String(manga?.description || '').trim()) {
                    void hydrateAutoSynopsis();
                }
            } catch (err) {
                store.showToast(err?.message || 'Refresh failed.', 'error');
                btn.disabled = false;
                btn.textContent = 'Refresh';
            }
        });

        container.querySelector('#manga-group-btn')?.addEventListener('click', () => openChapterGroupModal());

        container.querySelector('#manga-dl-unread-btn')?.addEventListener('click', async () => {
            const ids = getArrangement().shown.filter((c) => !c.isRead && !c.isDownloaded).map((c) => Number(c.id));
            if (ids.length === 0) {
                store.showToast('All unread chapters are already downloaded.', 'info');
                return;
            }
            try {
                await api.enqueueDownloads(ids);
                store.showToast(`Queued ${ids.length} chapter${ids.length === 1 ? '' : 's'} for download.`, 'success');
            } catch (err) {
                store.showToast(err?.message || 'Could not queue downloads.', 'error');
            }
        });

        container.querySelector('#manga-ch-filters')?.addEventListener('click', (e) => {
            const chip = e.target.closest('[data-cf]');
            if (!chip) return;
            chapterFilter = chip.dataset.cf;
            container.querySelectorAll('#manga-ch-filters .chip').forEach((c) => {
                c.classList.toggle('active', c === chip);
            });
            renderChapterList();
        });

        container.querySelector('#manga-sort-btn')?.addEventListener('click', (e) => {
            sortNewestFirst = !sortNewestFirst;
            e.currentTarget.textContent = sortNewestFirst ? 'Newest First' : 'Oldest First';
            renderChapterList();
        });

        container.querySelector('#manga-mark-all-btn')?.addEventListener('click', () => {
            const confirmRequired = Boolean(typeof store.getAppSettings === 'function' && store.getAppSettings()?.confirmMarkRead);
            if (!confirmRequired) {
                void markAllChaptersRead();
                return;
            }
            const unread = getArrangement().shown.filter((c) => !c.isRead).length;
            store.openModal(`
              <h2 style="margin:0 0 8px;font-size:18px;font-weight:600;">Mark All Read</h2>
              <p class="tnum" style="margin:0 0 18px;font-size:14px;color:var(--ink-muted);">Mark ${unread} unread chapter${unread === 1 ? '' : 's'} as read?</p>
              <div style="display:flex;justify-content:flex-end;gap:8px;">
                <button type="button" class="btn-secondary" id="mark-all-cancel">Cancel</button>
                <button type="button" class="btn-primary" id="mark-all-confirm">Mark All Read</button>
              </div>
            `, (modal) => {
                modal.querySelector('#mark-all-cancel')?.addEventListener('click', () => store.closeModal());
                modal.querySelector('#mark-all-confirm')?.addEventListener('click', async () => {
                    store.closeModal();
                    await markAllChaptersRead();
                });
            });
        });

        renderSynopsisArea();
        renderTrackingSection();
        renderChapterList();
        ensureUnlockedExtras();
    }

    function onVaultChanged(event) {
        if (destroyed) return;
        if (event?.detail && typeof event.detail === 'object') {
            vaultState = event.detail;
            render();
        } else {
            void vaultBridge.getStatus().then((res) => {
                if (destroyed) return;
                vaultState = res.vault;
                render();
            });
        }
    }

    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        window.addEventListener('tachimeowmi:vault-changed', onVaultChanged);
    }

    render();

    return () => {
        destroyed = true;
        if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
            window.removeEventListener('tachimeowmi:vault-changed', onVaultChanged);
        }
    };
}
