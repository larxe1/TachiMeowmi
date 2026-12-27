import { api, isMangaHiddenByVault, resolveAssetUrl, vaultBridge } from '../graphql.js';
import { store } from '../state.js';

const DOWNLOAD_ICON = `
<svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M10 3.5v9"/>
  <path d="M6.5 9.5L10 13l3.5-3.5"/>
  <path d="M4 16h12"/>
</svg>`;

const CHECK_ICON = `
<svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M4.5 10.5l3.5 3.5 7.5-8"/>
</svg>`;

const REFRESH_ICON = `
<svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M16 10a6 6 0 1 1-1.7-4.2"/>
  <path d="M16 4v3.5h-3.5"/>
</svg>`;

function toEpochMs(value) {
    if (!value) return 0;
    const n = Number(value);
    if (!Number.isFinite(n) || n <= 0) return 0;
    return n < 1e12 ? n * 1000 : n;
}

function getDayLabel(epochMs) {
    if (!epochMs) return 'Earlier';
    const d = new Date(epochMs);
    const now = new Date();
    const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
    const startOfDate = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
    const diffDays = Math.round((startOfToday - startOfDate) / 86400000);
    if (diffDays <= 0) return 'Today';
    if (diffDays === 1) return 'Yesterday';
    return d.toLocaleDateString(undefined, { weekday: 'short', month: 'short', day: 'numeric', year: d.getFullYear() !== now.getFullYear() ? 'numeric' : undefined });
}

function groupByDay(items, getTs) {
    const groups = new Map();
    for (const item of items) {
        const label = getDayLabel(getTs(item));
        if (!groups.has(label)) groups.set(label, []);
        groups.get(label).push(item);
    }
    return Array.from(groups.entries());
}

export async function renderUpdatesView(container) {
    let destroyed = false;
    let pollTimer = null;
    let activeTab = 'updates';
    let rawUpdates = [];
    let rawLibrary = [];
    let updates = [];
    let historyItems = [];
    let vaultState = {
        enabled: false,
        hasPin: false,
        isUnlocked: false,
        acceptedLocalDbCaveat: false,
        hiddenCategoryNames: [],
        hiddenMangaKeys: [],
    };
    let updateStatus = { isRunning: false, totalJobs: 0, finishedJobs: 0 };

    function applyVaultFilters() {
        const libById = new Map();
        for (const m of rawLibrary) {
            if (m && m.id !== undefined && m.id !== null) {
                libById.set(String(m.id), m);
            }
        }

        updates = rawUpdates
            .filter((ch) => {
                if (!ch) return false;
                if (ch.manga && ch.manga.inLibrary === false) return false;
                if (ch.manga && isMangaHiddenByVault(ch.manga, vaultState)) return false;
                const full = ch.manga?.id !== undefined ? libById.get(String(ch.manga.id)) : null;
                if (full && isMangaHiddenByVault(full, vaultState)) return false;
                return true;
            })
            .sort((a, b) => toEpochMs(b.fetchedAt || b.uploadDate) - toEpochMs(a.fetchedAt || a.uploadDate));

        historyItems = rawLibrary
            .filter((m) => (
                m
                && !isMangaHiddenByVault(m, vaultState)
                && m.lastReadChapter
                && m.lastReadChapter.id
                && toEpochMs(m.lastReadChapter.lastReadAt) > 0
            ))
            .sort((a, b) => toEpochMs(b.lastReadChapter.lastReadAt) - toEpochMs(a.lastReadChapter.lastReadAt));
    }

    function onVaultChanged(event) {
        if (destroyed) return;
        if (event?.detail && typeof event.detail === 'object') {
            vaultState = event.detail;
            applyVaultFilters();
            renderBody();
        } else {
            void vaultBridge.getStatus().then((res) => {
                if (destroyed) return;
                vaultState = res.vault;
                applyVaultFilters();
                renderBody();
            });
        }
    }

    function clearPoll() {
        if (pollTimer) {
            clearInterval(pollTimer);
            pollTimer = null;
        }
    }

    function normalizeStatus(raw) {
        const info = raw?.jobsInfo || raw || {};
        return {
            isRunning: Boolean(info.isRunning),
            totalJobs: Number(info.totalJobs) || 0,
            finishedJobs: Number(info.finishedJobs) || 0,
        };
    }

    function renderProgressBanner() {
        const slot = container.querySelector('#updates-progress-slot');
        const btn = container.querySelector('#updates-trigger-btn');
        if (btn) {
            btn.disabled = updateStatus.isRunning;
            btn.innerHTML = `${REFRESH_ICON}<span>${updateStatus.isRunning ? 'Updating...' : 'Update Library'}</span>`;
        }
        if (!slot) return;
        if (!updateStatus.isRunning) {
            slot.innerHTML = '';
            return;
        }
        const total = Math.max(0, updateStatus.totalJobs);
        const done = Math.min(total || updateStatus.finishedJobs, Math.max(0, updateStatus.finishedJobs));
        const pct = total > 0 ? Math.round((done / total) * 100) : 12;
        slot.innerHTML = `
          <div class="section-card" style="padding:14px 16px;margin-bottom:16px;display:flex;flex-direction:column;gap:8px;">
            <div style="display:flex;justify-content:space-between;align-items:center;font-size:13px;">
              <span style="font-weight:600;">Checking library for new chapters</span>
              <span class="tnum" style="color:var(--ink-muted);">${total > 0 ? `${done} / ${total}` : 'Starting...'}</span>
            </div>
            <div class="progress-bar">
              <div class="progress-bar-fill" style="width:${pct}%;"></div>
            </div>
          </div>`;
    }

    function startPollingIfNeeded() {
        clearPoll();
        if (!updateStatus.isRunning || destroyed) return;
        pollTimer = setInterval(async () => {
            if (destroyed) {
                clearPoll();
                return;
            }
            try {
                const raw = await api.getLibraryUpdateStatus();
                const next = normalizeStatus(raw);
                const wasRunning = updateStatus.isRunning;
                updateStatus = next;
                renderProgressBanner();
                if (wasRunning && !next.isRunning) {
                    clearPoll();
                    store.showToast('Library update finished.', 'success');
                    await loadData();
                    renderBody();
                }
            } catch {
                // Keep quiet during transient polls.
            }
        }, 2000);
    }

    async function loadData() {
        const [updRes, libRes, statusRes, vaultRes] = await Promise.all([
            api.getRecentUpdates(),
            api.getLibrary(),
            api.getLibraryUpdateStatus().catch(() => ({ isRunning: false, totalJobs: 0, finishedJobs: 0 })),
            vaultBridge.getStatus().catch(() => ({ vault: vaultState })),
        ]);
        rawUpdates = Array.isArray(updRes) ? updRes : (updRes?.nodes || []);
        rawLibrary = Array.isArray(libRes) ? libRes : (libRes?.nodes || []);
        if (vaultRes?.vault) vaultState = vaultRes.vault;
        applyVaultFilters();
        updateStatus = normalizeStatus(statusRes);
    }

    function renderUpdatesList() {
        if (updates.length === 0) {
            return `
              <div class="empty-state">
                <h2 style="margin:0 0 6px;font-size:18px;font-weight:600;">No recent updates</h2>
                <p style="margin:0 0 16px;color:var(--ink-muted);font-size:14px;">Run a library update to check for new chapters.</p>
              </div>`;
        }
        const groups = groupByDay(updates, (ch) => toEpochMs(ch.fetchedAt || ch.uploadDate));
        return groups.map(([day, items]) => `
          <section class="section-card" style="padding:8px 0;margin-bottom:16px;">
            <div style="padding:8px 16px 10px;font-size:12px;font-weight:600;letter-spacing:0.04em;text-transform:uppercase;color:var(--ink-muted);">${store.escapeHtml(day)}</div>
            <div class="divider"></div>
            ${items.map((ch, idx) => {
                const manga = ch.manga || {};
                const cover = resolveAssetUrl(manga.thumbnailUrl);
                const mangaTitle = store.escapeHtml(manga.title || 'Unknown series');
                const chLabel = ch.name
                    ? store.escapeHtml(ch.name)
                    : (ch.chapterNumber > 0 ? `Chapter ${store.formatChapterNum(ch.chapterNumber)}` : 'Chapter');
                const ts = store.formatRelativeTime(toEpochMs(ch.fetchedAt || ch.uploadDate));
                const isDownloaded = Boolean(ch.isDownloaded);
                const isRead = Boolean(ch.isRead);
                return `
                  <div class="list-row" style="display:flex;align-items:center;gap:12px;padding:10px 16px;${isRead ? 'opacity:0.62;' : ''}">
                    <a href="#manga/${encodeURIComponent(manga.id)}" style="flex:0 0 auto;display:block;">
                      ${cover
                          ? `<img src="${store.escapeHtml(cover)}" alt="${mangaTitle}" loading="lazy" style="width:42px;aspect-ratio:2/3;object-fit:cover;border-radius:6px;display:block;"/>`
                          : `<div style="width:42px;aspect-ratio:2/3;border-radius:6px;background:var(--surface-highest);"></div>`}
                    </a>
                    <div style="flex:1;min-width:0;display:flex;flex-direction:column;gap:2px;">
                      <a href="#manga/${encodeURIComponent(manga.id)}" style="color:inherit;text-decoration:none;font-size:14px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${mangaTitle}</a>
                      <div class="tnum" style="font-size:13px;color:var(--ink-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">
                        ${chLabel}${ts ? ` · ${store.escapeHtml(ts)}` : ''}
                      </div>
                    </div>
                    <div style="flex:0 0 auto;display:flex;align-items:center;gap:8px;">
                      <button type="button" class="btn-ghost" data-dl-chapter="${ch.id}" data-downloaded="${isDownloaded ? '1' : '0'}" title="${isDownloaded ? 'Downloaded' : 'Download chapter'}" aria-label="${isDownloaded ? 'Downloaded' : 'Download chapter'}" style="width:36px;height:36px;padding:0;display:inline-flex;align-items:center;justify-content:center;color:${isDownloaded ? 'var(--tertiary)' : 'inherit'};">
                        ${isDownloaded ? CHECK_ICON : DOWNLOAD_ICON}
                      </button>
                      <button type="button" class="btn-secondary" data-read-manga="${manga.id}" data-read-chapter="${ch.id}" style="padding:7px 14px;">Read</button>
                    </div>
                  </div>
                  ${idx < items.length - 1 ? '<div class="divider"></div>' : ''}`;
            }).join('')}
          </section>`).join('');
    }

    function renderHistoryList() {
        if (historyItems.length === 0) {
            return `
              <div class="empty-state">
                <h2 style="margin:0 0 6px;font-size:18px;font-weight:600;">No reading history yet</h2>
                <p style="margin:0;color:var(--ink-muted);font-size:14px;">Chapters you open will appear here.</p>
              </div>`;
        }
        const groups = groupByDay(historyItems, (m) => toEpochMs(m.lastReadChapter.lastReadAt));
        return groups.map(([day, items]) => `
          <section class="section-card" style="padding:8px 0;margin-bottom:16px;">
            <div style="padding:8px 16px 10px;font-size:12px;font-weight:600;letter-spacing:0.04em;text-transform:uppercase;color:var(--ink-muted);">${store.escapeHtml(day)}</div>
            <div class="divider"></div>
            ${items.map((m, idx) => {
                const ch = m.lastReadChapter;
                const cover = resolveAssetUrl(m.thumbnailUrl);
                const title = store.escapeHtml(m.title || 'Untitled');
                const chNum = ch.chapterNumber > 0 ? `Ch. ${store.formatChapterNum(ch.chapterNumber)}` : (ch.name || 'Chapter');
                const pageStr = ch.pageCount > 0 ? ` · Page ${Math.min(ch.pageCount, (Number(ch.lastPageRead) || 0) + 1)} / ${ch.pageCount}` : '';
                const ts = store.formatRelativeTime(toEpochMs(ch.lastReadAt));
                return `
                  <div class="list-row" style="display:flex;align-items:center;gap:12px;padding:10px 16px;">
                    <a href="#manga/${encodeURIComponent(m.id)}" style="flex:0 0 auto;display:block;">
                      ${cover
                          ? `<img src="${store.escapeHtml(cover)}" alt="${title}" loading="lazy" style="width:42px;aspect-ratio:2/3;object-fit:cover;border-radius:6px;display:block;"/>`
                          : `<div style="width:42px;aspect-ratio:2/3;border-radius:6px;background:var(--surface-highest);"></div>`}
                    </a>
                    <div style="flex:1;min-width:0;display:flex;flex-direction:column;gap:2px;">
                      <a href="#manga/${encodeURIComponent(m.id)}" style="color:inherit;text-decoration:none;font-size:14px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${title}</a>
                      <div class="tnum" style="font-size:13px;color:var(--ink-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">
                        ${store.escapeHtml(chNum)}${store.escapeHtml(pageStr)}${ts ? ` · ${store.escapeHtml(ts)}` : ''}
                      </div>
                    </div>
                    <button type="button" class="btn-primary" data-read-manga="${m.id}" data-read-chapter="${ch.id}" style="padding:7px 14px;flex:0 0 auto;">Resume</button>
                  </div>
                  ${idx < items.length - 1 ? '<div class="divider"></div>' : ''}`;
            }).join('')}
          </section>`).join('');
    }

    function renderBody() {
        if (destroyed) return;
        const body = container.querySelector('#updates-body');
        if (!body) return;
        body.innerHTML = activeTab === 'history' ? renderHistoryList() : renderUpdatesList();

        body.querySelectorAll('[data-read-chapter]').forEach((btn) => {
            btn.addEventListener('click', () => {
                store.navigate(`#reader/${btn.dataset.readManga}/${btn.dataset.readChapter}`);
            });
        });

        body.querySelectorAll('[data-dl-chapter]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                if (btn.dataset.downloaded === '1') {
                    store.showToast('Chapter is already downloaded.', 'info');
                    return;
                }
                const chId = Number(btn.dataset.dlChapter);
                btn.disabled = true;
                try {
                    await api.enqueueDownloads([chId]);
                    store.showToast('Added chapter to download queue.', 'success');
                } catch (err) {
                    store.showToast(err?.message || 'Failed to queue download.', 'error');
                    btn.disabled = false;
                }
            });
        });
    }

    container.innerHTML = `
      <div class="page-header" style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;">
        <div style="display:flex;align-items:center;gap:16px;flex-wrap:wrap;">
          <h1 style="margin:0;">Updates</h1>
          <div class="pill-tabs" role="tablist" aria-label="Updates view">
            <button type="button" class="pill-tab active" data-tab="updates">Updates</button>
            <button type="button" class="pill-tab" data-tab="history">History</button>
          </div>
        </div>
        <button type="button" class="btn-primary" id="updates-trigger-btn" style="display:inline-flex;align-items:center;gap:8px;">
          ${REFRESH_ICON}
          <span>Update Library</span>
        </button>
      </div>
      <div id="updates-progress-slot"></div>
      <div id="updates-body">
        <div class="section-card" style="padding:28px;text-align:center;color:var(--ink-muted);">Loading updates...</div>
      </div>
    `;

    container.querySelectorAll('.pill-tab').forEach((tabBtn) => {
        tabBtn.addEventListener('click', () => {
            activeTab = tabBtn.dataset.tab || 'updates';
            container.querySelectorAll('.pill-tab').forEach((b) => b.classList.toggle('active', b === tabBtn));
            renderBody();
        });
    });

    container.querySelector('#updates-trigger-btn')?.addEventListener('click', async () => {
        try {
            await api.triggerLibraryUpdate();
            updateStatus = { ...updateStatus, isRunning: true };
            renderProgressBanner();
            startPollingIfNeeded();
            store.showToast('Library update started.', 'info');
        } catch (err) {
            store.showToast(err?.message || 'Could not start library update.', 'error');
        }
    });

    async function init() {
        const body = container.querySelector('#updates-body');
        if (body) {
            body.innerHTML = `<div class="section-card" style="padding:28px;text-align:center;color:var(--ink-muted);">Loading updates...</div>`;
        }
        try {
            await loadData();
            if (destroyed) return;
            renderProgressBanner();
            renderBody();
            startPollingIfNeeded();
        } catch (err) {
            if (destroyed) return;
            const errBody = container.querySelector('#updates-body');
            if (errBody) {
                errBody.innerHTML = `
                  <div class="empty-state">
                    <h2 style="margin:0 0 8px;">Could not load updates</h2>
                    <p style="margin:0 0 16px;color:var(--ink-muted);">${store.escapeHtml(err?.message || 'Unable to reach local server.')}</p>
                    <button type="button" class="btn-primary" id="updates-retry-btn">Retry</button>
                  </div>`;
                errBody.querySelector('#updates-retry-btn')?.addEventListener('click', () => {
                    void init();
                });
            }
        }
    }

    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        window.addEventListener('tachimeowmi:vault-changed', onVaultChanged);
    }

    await init();

    return () => {
        destroyed = true;
        clearPoll();
        if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
            window.removeEventListener('tachimeowmi:vault-changed', onVaultChanged);
        }
    };
}
