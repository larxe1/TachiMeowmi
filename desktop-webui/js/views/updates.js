import { api, isMangaHiddenByVault, resolveAssetUrl, vaultBridge } from '../graphql.js';
import { isDecimalChapter } from '../chapter-groups.js';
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

export const MAX_VISIBLE_CHAPTERS_PER_CARD = 3;

export function toEpochMs(value) {
    if (!value) return 0;
    const n = Number(value);
    if (!Number.isFinite(n) || n <= 0) return 0;
    return n < 1e12 ? n * 1000 : n;
}

export function getChapterUpdateMs(ch) {
    return toEpochMs(ch?.uploadDate) || toEpochMs(ch?.fetchedAt);
}

export function getCalendarDayInfo(epochMs, nowMs = Date.now()) {
    const ms = toEpochMs(epochMs);
    if (!ms) {
        return { key: 'earlier', label: 'Earlier', shortLabel: 'Earlier' };
    }
    const d = new Date(ms);
    const now = new Date(nowMs);
    const yyyy = String(d.getFullYear());
    const mm = String(d.getMonth() + 1).padStart(2, '0');
    const dd = String(d.getDate()).padStart(2, '0');
    const key = `${yyyy}-${mm}-${dd}`;
    const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
    const startOfDate = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
    const diffDays = Math.round((startOfToday - startOfDate) / 86400000);
    const diffYear = d.getFullYear() !== now.getFullYear();
    const monthDay = d.toLocaleDateString('en-US', {
        month: 'short',
        day: 'numeric',
        year: diffYear ? 'numeric' : undefined,
    });
    if (diffDays <= 0) {
        return { key, label: `Today · ${monthDay}`, shortLabel: `Today · ${monthDay}` };
    }
    if (diffDays === 1) {
        return { key, label: `Yesterday · ${monthDay}`, shortLabel: monthDay };
    }
    const fullDay = d.toLocaleDateString('en-US', {
        weekday: 'short',
        month: 'short',
        day: 'numeric',
        year: diffYear ? 'numeric' : undefined,
    });
    return { key, label: fullDay, shortLabel: monthDay };
}

export function compareUpdateChapters(a, b) {
    const msDiff = getChapterUpdateMs(b) - getChapterUpdateMs(a);
    if (msDiff !== 0) return msDiff;
    const numA = Number(a?.chapterNumber);
    const numB = Number(b?.chapterNumber);
    const hasA = Number.isFinite(numA);
    const hasB = Number.isFinite(numB);
    if (hasA && hasB && numB !== numA) return numB - numA;
    if (hasB !== hasA) return hasB ? 1 : -1;
    const orderA = Number(a?.sourceOrder);
    const orderB = Number(b?.sourceOrder);
    return (Number.isFinite(orderB) ? orderB : 0) - (Number.isFinite(orderA) ? orderA : 0);
}

export function groupUpdatesByDayAndManga(chapters, nowMs = Date.now()) {
    const sorted = (Array.isArray(chapters) ? chapters.filter(Boolean) : []).slice().sort(compareUpdateChapters);
    const dayMap = new Map();
    for (const ch of sorted) {
        const dayInfo = getCalendarDayInfo(getChapterUpdateMs(ch), nowMs);
        let dayGroup = dayMap.get(dayInfo.key);
        if (!dayGroup) {
            dayGroup = {
                ...dayInfo,
                chapterCount: 0,
                mangaMap: new Map(),
            };
            dayMap.set(dayInfo.key, dayGroup);
        }
        dayGroup.chapterCount += 1;
        const manga = ch.manga || {};
        const mangaId = String(manga.id ?? 'unknown');
        let mangaGroup = dayGroup.mangaMap.get(mangaId);
        if (!mangaGroup) {
            mangaGroup = { mangaId, manga, chapters: [] };
            dayGroup.mangaMap.set(mangaId, mangaGroup);
        }
        mangaGroup.chapters.push(ch);
    }
    return Array.from(dayMap.values()).map(({ key, label, shortLabel, chapterCount, mangaMap }) => ({
        key,
        label,
        shortLabel,
        chapterCount,
        mangaGroups: Array.from(mangaMap.values()),
    }));
}

function groupByDay(items, getTs) {
    const groups = new Map();
    for (const item of items) {
        const dayInfo = getCalendarDayInfo(getTs(item));
        if (!groups.has(dayInfo.key)) {
            groups.set(dayInfo.key, { ...dayInfo, items: [] });
        }
        groups.get(dayInfo.key).items.push(item);
    }
    return Array.from(groups.values());
}

export async function renderUpdatesView(container) {
    let destroyed = false;
    let pollTimer = null;
    let activeTab = 'updates';
    let rawUpdates = [];
    let rawLibrary = [];
    let updates = [];
    let historyItems = [];
    const expandedMangaGroups = new Set();
    const boundBodies = new WeakSet();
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

        const hideAllDecimals = Boolean(
            typeof store.getAppSettings === 'function' && store.getAppSettings()?.updatesHideDecimalChapters,
        );
        updates = rawUpdates
            .filter((ch) => {
                if (!ch) return false;
                if (ch.manga && ch.manga.inLibrary === false) return false;
                if (ch.manga && isMangaHiddenByVault(ch.manga, vaultState)) return false;
                const full = ch.manga?.id !== undefined ? libById.get(String(ch.manga.id)) : null;
                if (full && isMangaHiddenByVault(full, vaultState)) return false;
                if (isDecimalChapter(ch)) {
                    if (hideAllDecimals || store.isDecimalChaptersHidden(ch.manga?.id)) return false;
                }
                return true;
            })
            .sort(compareUpdateChapters);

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
            btn.innerHTML = `${REFRESH_ICON}<span>${updateStatus.isRunning ? 'Checking...' : 'Check Updates'}</span>`;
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
          <div class="updates-progress" role="status">
            <div class="updates-progress-line">
              <span>Checking library</span>
              <span class="tnum">${total > 0 ? `${done} / ${total}` : 'Starting...'}</span>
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

    function renderEmpty(title) {
        return `
          <div class="updates-empty">
            <img src="/icons/icon-192.png" width="56" height="56" alt="" aria-hidden="true">
            <h2>${title}</h2>
          </div>`;
    }

    function renderCover(mangaId, coverUrl) {
        return `
          <a class="update-row-cover" href="#manga/${encodeURIComponent(mangaId)}" tabindex="-1" aria-hidden="true">
            ${coverUrl ? `<img src="${store.escapeHtml(coverUrl)}" alt="" loading="lazy"/>` : ''}
          </a>`;
    }

    function renderDayGroups(groups, renderRow) {
        return `
          <div class="browse-groups">
            ${groups.map((group) => `
              <section class="browse-group updates-day-section" id="updates-day-${store.escapeHtml(group.key)}">
                <div class="browse-group-head">
                  <h2 class="more-group-label">${store.escapeHtml(group.label)}<span class="browse-count tnum">${group.items.length}</span></h2>
                </div>
                <div class="settings-group">
                  ${group.items.map(renderRow).join('')}
                </div>
              </section>`).join('')}
          </div>`;
    }

    function renderChapterRow(ch, manga) {
        const chLabel = ch.name
            ? store.escapeHtml(ch.name)
            : (ch.chapterNumber > 0 ? `Chapter ${store.formatChapterNum(ch.chapterNumber)}` : 'Chapter');
        const ts = store.formatRelativeTime(getChapterUpdateMs(ch));
        const isDownloaded = Boolean(ch.isDownloaded);
        const isRead = Boolean(ch.isRead);
        const dlLabel = isDownloaded ? 'Downloaded' : 'Download chapter';
        const chId = store.escapeHtml(String(ch.id ?? ''));
        const mangaId = store.escapeHtml(String(manga.id ?? ''));
        return `
          <div class="update-chapter-row${isRead ? ' is-read' : ''}">
            <div class="update-chapter-main">
              ${isRead ? '' : '<span class="update-dot" aria-hidden="true"></span>'}
              <span class="update-chapter-label">${chLabel}</span>
              ${ts ? `<span class="update-chapter-time">${store.escapeHtml(ts)}</span>` : ''}
            </div>
            <div class="browse-row-actions">
              <button type="button" class="btn-ghost update-row-icon${isDownloaded ? ' is-done' : ''}" data-dl-chapter="${chId}" data-downloaded="${isDownloaded ? '1' : '0'}" title="${dlLabel}" aria-label="${dlLabel}">
                ${isDownloaded ? CHECK_ICON : DOWNLOAD_ICON}
              </button>
              <button type="button" class="btn-secondary update-row-action" data-read-manga="${mangaId}" data-read-chapter="${chId}">Read</button>
            </div>
          </div>`;
    }

    function renderUpdatesList() {
        if (updates.length === 0) return renderEmpty('No recent updates');
        const dayGroups = groupUpdatesByDayAndManga(updates);
        const dateStripHtml = `
          <nav class="updates-date-strip" aria-label="Jump to date">
            ${dayGroups.map((group) => `
              <button type="button" class="updates-date-pill" data-jump-day="${store.escapeHtml(group.key)}">${store.escapeHtml(group.shortLabel)}</button>`).join('')}
          </nav>`;

        const sectionsHtml = dayGroups.map((group) => `
          <section class="browse-group updates-day-section" id="updates-day-${store.escapeHtml(group.key)}">
            <div class="browse-group-head">
              <h2 class="more-group-label">${store.escapeHtml(group.label)}<span class="browse-count tnum">${group.chapterCount}</span></h2>
            </div>
            <div class="update-day-cards">
              ${group.mangaGroups.map((mg) => {
                  const manga = mg.manga || {};
                  const mangaTitle = store.escapeHtml(manga.title || 'Unknown series');
                  const groupKey = `${group.key}|${mg.mangaId}`;
                  const isExpanded = expandedMangaGroups.has(groupKey);
                  const hiddenCount = Math.max(0, mg.chapters.length - MAX_VISIBLE_CHAPTERS_PER_CARD);
                  const visibleChapters = isExpanded
                      ? mg.chapters
                      : mg.chapters.slice(0, MAX_VISIBLE_CHAPTERS_PER_CARD);
                  const allRead = mg.chapters.length > 0 && mg.chapters.every((ch) => Boolean(ch.isRead));
                  return `
                    <article class="update-manga-group${allRead ? ' is-read' : ''}">
                      <div class="update-manga-head">
                        ${renderCover(manga.id, resolveAssetUrl(manga.thumbnailUrl))}
                        <a class="browse-row-title update-manga-title" href="#manga/${encodeURIComponent(manga.id)}">${mangaTitle}</a>
                      </div>
                      <div class="update-manga-chapters">
                        ${visibleChapters.map((ch) => renderChapterRow(ch, manga)).join('')}
                        ${hiddenCount > 0 ? `
                          <button type="button" class="update-manga-expand" data-toggle-manga-group="${store.escapeHtml(groupKey)}" aria-expanded="${isExpanded ? 'true' : 'false'}">
                            ${isExpanded ? 'Show less' : `Show ${hiddenCount} more ${hiddenCount === 1 ? 'chapter' : 'chapters'}`}
                          </button>` : ''}
                      </div>
                    </article>`;
              }).join('')}
            </div>
          </section>`).join('');

        return `${dateStripHtml}<div class="browse-groups">${sectionsHtml}</div>`;
    }

    function renderHistoryList() {
        if (historyItems.length === 0) return renderEmpty('No reading history yet');
        const groups = groupByDay(historyItems, (m) => toEpochMs(m.lastReadChapter.lastReadAt));
        return renderDayGroups(groups, (m) => {
            const ch = m.lastReadChapter;
            const title = store.escapeHtml(m.title || 'Untitled');
            const chNum = ch.chapterNumber > 0 ? `Ch. ${store.formatChapterNum(ch.chapterNumber)}` : (ch.name || 'Chapter');
            const pageStr = ch.pageCount > 0 ? ` · Page ${Math.min(ch.pageCount, (Number(ch.lastPageRead) || 0) + 1)} / ${ch.pageCount}` : '';
            const ts = store.formatRelativeTime(toEpochMs(ch.lastReadAt));
            return `
              <div class="browse-row update-row">
                ${renderCover(m.id, resolveAssetUrl(m.thumbnailUrl))}
                <div class="browse-row-text">
                  <a class="browse-row-title" href="#manga/${encodeURIComponent(m.id)}">${title}</a>
                  <div class="browse-row-meta">${store.escapeHtml(chNum)}${store.escapeHtml(pageStr)}${ts ? ` · ${store.escapeHtml(ts)}` : ''}</div>
                </div>
                <div class="browse-row-actions">
                  <button type="button" class="btn-secondary update-row-action" data-read-manga="${m.id}" data-read-chapter="${ch.id}">Resume</button>
                </div>
              </div>`;
        });
    }

    function bindBodyEvents(body) {
        if (!body || boundBodies.has(body)) return;
        boundBodies.add(body);
        body.addEventListener('click', async (e) => {
            const target = e.target;
            if (!target || typeof target.closest !== 'function') return;

            const jumpBtn = target.closest('[data-jump-day]');
            if (jumpBtn) {
                const dayKey = jumpBtn.dataset?.jumpDay ?? jumpBtn.getAttribute?.('data-jump-day');
                if (dayKey) {
                    const targetId = `updates-day-${dayKey}`;
                    const section = Array.from(body.querySelectorAll('.updates-day-section'))
                        .find((el) => el.id === targetId);
                    section?.scrollIntoView?.({ behavior: 'smooth', block: 'start' });
                }
                return;
            }

            const expandBtn = target.closest('[data-toggle-manga-group]');
            if (expandBtn) {
                const key = expandBtn.dataset?.toggleMangaGroup ?? expandBtn.getAttribute?.('data-toggle-manga-group');
                if (!key) return;
                if (expandedMangaGroups.has(key)) expandedMangaGroups.delete(key);
                else expandedMangaGroups.add(key);
                renderBody();
                return;
            }

            const readBtn = target.closest('[data-read-chapter]');
            if (readBtn) {
                const mangaId = readBtn.dataset?.readManga ?? readBtn.getAttribute?.('data-read-manga');
                const chapterId = readBtn.dataset?.readChapter ?? readBtn.getAttribute?.('data-read-chapter');
                store.navigate(`#reader/${mangaId}/${chapterId}`);
                return;
            }

            const dlBtn = target.closest('[data-dl-chapter]');
            if (dlBtn) {
                const downloaded = dlBtn.dataset?.downloaded ?? dlBtn.getAttribute?.('data-downloaded');
                if (downloaded === '1') {
                    store.showToast('Chapter is already downloaded.', 'info');
                    return;
                }
                const chId = Number(dlBtn.dataset?.dlChapter ?? dlBtn.getAttribute?.('data-dl-chapter'));
                dlBtn.disabled = true;
                try {
                    await api.enqueueDownloads([chId]);
                    store.showToast('Added chapter to download queue.', 'success');
                } catch (err) {
                    store.showToast(err?.message || 'Failed to queue download.', 'error');
                    dlBtn.disabled = false;
                }
            }
        });
    }

    function renderBody() {
        if (destroyed) return;
        const body = container.querySelector('#updates-body');
        if (!body) return;
        bindBodyEvents(body);
        body.innerHTML = activeTab === 'history' ? renderHistoryList() : renderUpdatesList();
    }

    const initialHideDecimals = Boolean(
        typeof store.getAppSettings === 'function' && store.getAppSettings()?.updatesHideDecimalChapters,
    );
    container.innerHTML = `
      <div class="page-header updates-header">
        <div class="updates-header-title">
          <div class="pill-tabs" role="tablist" aria-label="Updates and History">
            <button type="button" class="pill-tab active" data-tab="updates" role="tab" aria-selected="true">Updates</button>
            <button type="button" class="pill-tab" data-tab="history" role="tab" aria-selected="false">History</button>
          </div>
        </div>
        <div class="updates-header-actions">
          <button type="button" class="chip updates-hide-decimals-btn${initialHideDecimals ? ' active' : ''}" id="updates-hide-decimals-btn" aria-pressed="${initialHideDecimals ? 'true' : 'false'}">Hide decimals</button>
          <button type="button" class="btn-primary" id="updates-trigger-btn">
            ${REFRESH_ICON}
            <span>Check Updates</span>
          </button>
        </div>
      </div>
      <div id="updates-progress-slot"></div>
      <div id="updates-body">
        <div class="browse-loading">Loading updates...</div>
      </div>
    `;

    container.querySelectorAll('.pill-tab').forEach((tabBtn) => {
        tabBtn.addEventListener('click', () => {
            activeTab = tabBtn.dataset.tab || 'updates';
            container.querySelectorAll('.pill-tab').forEach((b) => {
                b.classList.toggle('active', b === tabBtn);
                b.setAttribute('aria-selected', String(b === tabBtn));
            });
            const hideBtn = container.querySelector('#updates-hide-decimals-btn');
            if (hideBtn) hideBtn.hidden = activeTab === 'history';
            renderBody();
        });
    });

    container.querySelector('#updates-hide-decimals-btn')?.addEventListener('click', (e) => {
        const current = Boolean(
            typeof store.getAppSettings === 'function' && store.getAppSettings()?.updatesHideDecimalChapters,
        );
        const next = !current;
        if (typeof store.setAppSettings === 'function') {
            store.setAppSettings({ updatesHideDecimalChapters: next });
        }
        const btn = e.currentTarget || container.querySelector('#updates-hide-decimals-btn');
        if (btn) {
            btn.classList?.toggle('active', next);
            btn.setAttribute?.('aria-pressed', String(next));
        }
        applyVaultFilters();
        renderBody();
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
            body.innerHTML = '<div class="browse-loading">Loading updates...</div>';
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
