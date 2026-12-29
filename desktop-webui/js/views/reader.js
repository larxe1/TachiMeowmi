import { api, bookmarksBridge, driveBridge, resolveAssetUrl } from '../graphql.js';
import { store } from '../state.js';
import {
    BEST_AVAILABLE,
    SHOW_EVERY_UPLOAD,
    arrangeChapters,
    choiceFromMeta,
    otherUploadsOfSameChapter,
} from '../chapter-groups.js';
import { isLinked, mergeLinkedChapters, sourceKey, workFromMeta } from '../linked-sources.js';

const BACK_ICON = `
<svg viewBox="0 0 20 20" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M12.5 4.5L7 10l5.5 5.5"/>
</svg>`;

const SLIDERS_ICON = `
<svg viewBox="0 0 20 20" width="17" height="17" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true">
  <path d="M3 6h9M15 6h2M3 14h3M9 14h8"/>
  <circle cx="13.5" cy="6" r="1.6"/>
  <circle cx="7.5" cy="14" r="1.6"/>
</svg>`;

const LIST_ICON = `
<svg viewBox="0 0 20 20" width="17" height="17" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true">
  <path d="M4 5.5h12M4 10h12M4 14.5h12"/>
</svg>`;

const CLOSE_ICON = `
<svg viewBox="0 0 20 20" width="17" height="17" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" aria-hidden="true">
  <path d="M5 5l10 10M15 5L5 15"/>
</svg>`;

const PLAY_ICON = `
<svg viewBox="0 0 16 16" width="14" height="14" fill="currentColor" aria-hidden="true">
  <path d="M4.5 2.8l8.5 5.2-8.5 5.2V2.8z"/>
</svg>`;

const PAUSE_ICON = `
<svg viewBox="0 0 16 16" width="14" height="14" fill="currentColor" aria-hidden="true">
  <rect x="4" y="3" width="3" height="10" rx="0.8"/>
  <rect x="9" y="3" width="3" height="10" rx="0.8"/>
</svg>`;

const PREV_ICON = `
<svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M12 5l-5 5 5 5"/>
</svg>`;

const NEXT_ICON = `
<svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M8 5l5 5-5 5"/>
</svg>`;

const DOWNLOADED_ICON = `
<svg viewBox="0 0 20 20" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M4.5 10.5l3.5 3.5 7.5-8"/>
</svg>`;

const BOOKMARK_ICON = `
<svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linejoin="round" aria-hidden="true">
  <path d="M5.5 3.5h9a1 1 0 0 1 1 1v12l-5.5-3.2L4.5 16.5v-12a1 1 0 0 1 1-1z"/>
</svg>`;

function computeWarmTintColor(warmTintPct) {
    // Interpolate smoothly from pure white (#FFFFFF) toward warm amber-paper (#E09138)
    // Used with mix-blend-mode: multiply so white pages warm cleanly without turning gray.
    const t = Math.max(0, Math.min(55, Number(warmTintPct) || 0)) / 100;
    const r = Math.round(255 + (224 - 255) * t);
    const g = Math.round(255 + (145 - 255) * t);
    const b = Math.round(255 + (56 - 255) * t);
    return `rgb(${r}, ${g}, ${b})`;
}

const VALID_PAGE_SOURCES = new Set(['auto', 'drive', 'local_online']);

function getSourcePillMeta(source) {
    if (source === 'local') return { label: 'Local', cls: 'is-local' };
    if (source === 'drive') return { label: 'Google Drive', cls: 'is-drive' };
    return { label: 'Online', cls: 'is-online' };
}

function getSourceToastMessage(source) {
    if (source === 'drive') return 'Reading from Google Drive';
    if (source === 'local') return 'Reading from Local';
    return 'Reading Online';
}

function stripCbzExtension(name) {
    return String(name || '').replace(/\.cbz$/i, '');
}

function buildDriveReadHash(folderId, fileId) {
    return folderId
        ? `#drive/read/${encodeURIComponent(folderId)}/${encodeURIComponent(fileId)}`
        : `#drive/read/${encodeURIComponent(fileId)}`;
}

function loadDriveProgress(fileId) {
    try {
        const raw = localStorage.getItem(`tachimeowmi:driveProgress:${fileId}`);
        const num = Number.parseInt(String(raw ?? ''), 10);
        return Number.isFinite(num) && num >= 0 ? num : 0;
    } catch {
        return 0;
    }
}

function saveDriveProgress(fileId, pageIdx) {
    try {
        localStorage.setItem(`tachimeowmi:driveProgress:${fileId}`, String(Math.max(0, Math.trunc(pageIdx))));
        return true;
    } catch {
        return false;
    }
}

function sortDriveSiblings(list) {
    return [...list].sort((a, b) => {
        const na = Number(a?.chapterNumber);
        const nb = Number(b?.chapterNumber);
        const hasA = Number.isFinite(na) && na >= 0;
        const hasB = Number.isFinite(nb) && nb >= 0;
        if (hasA && hasB && na !== nb) return na - nb;
        return String(a?.name || '').localeCompare(String(b?.name || ''), undefined, {
            numeric: true,
            sensitivity: 'base',
        });
    });
}

function isIncognitoEnabled() {
    if (typeof store.getAppSettings !== 'function') return false;
    return Boolean(store.getAppSettings()?.incognitoMode);
}

// A route can disappear while the preceding GraphQL mutation is still running.
// Serialize by chapter, not by page number: deliberate rereading is valid.
const writes = new Map();
let flushActiveReader = null;

function enqueueProgress(chapterId, patch) {
    const previous = writes.get(chapterId);
    const save = async () => {
        if (isIncognitoEnabled()) return true;
        try {
            await api.updateChapter(chapterId, patch);
            return true;
        } catch {
            return false;
        }
    };
    const task = previous ? previous.then(save) : save();
    writes.set(chapterId, task);
    task.then(() => {
        if (writes.get(chapterId) === task) writes.delete(chapterId);
    });
    return task;
}

export async function flushReaderProgress() {
    const active = flushActiveReader?.();
    const results = await Promise.all([active, ...writes.values()]);
    return !results.includes(false);
}

// Listen once, including between routes. No URLs, credentials or library data
// cross this boundary. The native owner enforces a separate closing deadline.
const desktopHost = globalThis.window?.chrome?.webview;
desktopHost?.addEventListener('message', async ({ data }) => {
    if (typeof data !== 'string' || !/^flush:[a-f0-9]{32}$/.test(data)) return;
    const ok = await flushReaderProgress();
    desktopHost.postMessage((ok ? 'saved:' : 'failed:') + data.slice(6));
});

export async function renderReaderView(container, params = {}) {
    const driveFileId = String(params?.driveFileId || '').trim();
    const initialDriveFolderId = String(params?.driveFolderId || '').trim();
    const isDriveOnlyMode = Boolean(driveFileId);
    const mangaId = isDriveOnlyMode ? 0 : Number(params?.mangaId);
    const chapterId = isDriveOnlyMode ? 0 : Number(params?.chapterId);
    const requestedSource = String(params?.source || '').toLowerCase();
    // The title this chapter is read as part of. It differs from the chapter's own entry when the
    // chapter is a copy from one of that title's linked sources.
    const requestedWorkId = Number(params?.work);
    const workId = !isDriveOnlyMode && Number.isFinite(requestedWorkId) && requestedWorkId > 0
        ? requestedWorkId
        : mangaId;

    if (!isDriveOnlyMode && (!Number.isFinite(mangaId) || !Number.isFinite(chapterId) || mangaId <= 0 || chapterId <= 0)) {
        container.innerHTML = `<div class="empty-state"><h2>Invalid chapter</h2><a class="btn-secondary" href="#home" style="text-decoration:none;margin-top:12px;">Back to Home</a></div>`;
        return () => {};
    }

    let destroyed = false;
    let manga = null;
    let chaptersAsc = [];
    // Every upload of the title, including the other translation groups' uploads folded out of chaptersAsc.
    let allUploads = [];
    // The translation group chosen for the title, read from the title once it has loaded.
    let titleGroupChoice = BEST_AVAILABLE;
    // Set when the title is read from several sources: chaptersAsc is then their merged list, and
    // linkedCopies the other copies of the chapter being read.
    let isLinkedTitle = false;
    let linkedCopies = [];
    let currentChapter = null;
    let activeDriveFolderId = initialDriveFolderId;
    let pageSource = isDriveOnlyMode ? 'drive' : 'online';
    let pages = [];
    let currentPage = 0;
    let lastKnownPage = 0;
    let driveBackupMissing = false;
    let sourceLoading = false;
    let loadSeq = 0;
    let hudVisible = true;
    let openDrawer = null; // 'controls' | 'chapters' | null
    let persistTimer = null;
    let pendingProgress = null;
    let scrollRafId = null;
    let lastRafTime = 0;
    let autoScrolling = false;
    let intersectionObserver = null;

    function getBackHash() {
        if (isDriveOnlyMode) {
            return activeDriveFolderId
                ? `#drive/${encodeURIComponent(activeDriveFolderId)}`
                : '#drive';
        }
        return `#manga/${workId}`;
    }

    function getChapterHash(targetId) {
        if (isDriveOnlyMode) {
            return buildDriveReadHash(activeDriveFolderId, targetId);
        }
        if (!isLinkedTitle) {
            return `#reader/${mangaId}/${targetId}`;
        }
        // The next chapter may be a copy held by another of the title's sources.
        const target = chaptersAsc.find((c) => String(c.id) === String(targetId));
        return `#reader/${Number(target?.linkedMangaId) || workId}/${targetId}?work=${workId}`;
    }

    // A title read from several sources has one chapter list, merged from all of them, so the next
    // chapter can come from another source. Without links, the list of the chapter's own entry stands.
    async function loadLinkedTitle(openedGroupChoice) {
        try {
            const primary = workId === mangaId ? manga : await api.getManga(workId);
            const work = workFromMeta(primary?.meta);
            const keyOf = (entry) => sourceKey(entry?.sourceId, entry?.url);
            if (!primary || !isLinked(work) || keyOf(work.sources[0]) !== keyOf(primary)) return;

            const backups = (await Promise.all(work.sources.slice(1).map((entry) => (
                workId !== mangaId && keyOf(entry) === keyOf(manga)
                    ? manga
                    : api.resolveLinkedManga(entry).catch(() => null)
            )))).filter(Boolean);
            if (backups.length === 0) return;

            const primaryChoice = choiceFromMeta(primary.meta);
            const parts = [primary, ...backups].map((title, rank) => {
                const uploads = [...(title?.chapters?.nodes || title?.chapters || [])]
                    .sort((a, b) => (Number(a.sourceOrder) || 0) - (Number(b.sourceOrder) || 0));
                if (rank > 0) {
                    for (const ch of uploads) ch.linkedMangaId = Number(title.id);
                }
                // The group being read is followed on its own source; the other sources show their best upload.
                let choice = BEST_AVAILABLE;
                if (Number(title.id) === mangaId) choice = openedGroupChoice;
                else if (rank === 0) choice = primaryChoice;
                const arranged = arrangeChapters(uploads, choice === SHOW_EVERY_UPLOAD ? BEST_AVAILABLE : choice, chapterId);
                return { chapters: arranged.shown, uploadsByShownId: arranged.uploadsByShownId };
            });
            const merged = mergeLinkedChapters(parts, chapterId);
            if (!merged.shown.some((c) => Number(c.id) === chapterId)) return;

            chaptersAsc = [...merged.shown].sort((a, b) => (
                merged.orderById.get(Number(a.id)) - merged.orderById.get(Number(b.id))
            ));
            linkedCopies = primaryChoice === SHOW_EVERY_UPLOAD
                ? []
                : (merged.copiesByShownId.get(chapterId) || []).filter((c) => Number(c.id) !== chapterId);
            isLinkedTitle = true;
        } catch {
            // The chapter still opens, with the chapters of its own source.
        }
    }

    let prefs = {
        mode: 'webtoon',
        fit: 'width',
        brightness: 100,
        warmTint: 0,
        autoScrollSpeed: 0,
        pageSource: 'auto',
        ...store.getReaderPrefs(),
    };

    if (!VALID_PAGE_SOURCES.has(prefs.pageSource)) {
        prefs.pageSource = 'auto';
    }

    let activeSourcePref = isDriveOnlyMode
        ? 'drive'
        : (requestedSource === 'drive' ? 'drive' : prefs.pageSource);

    function lookupDrivePages() {
        return driveBridge.getChapterPages({
            mangaKey: `${manga?.sourceId || ''}|${manga?.url || ''}`,
            chapterUrl: currentChapter?.url || '',
            title: manga?.title || '',
            chapterName: currentChapter?.name || '',
            chapterNum: currentChapter?.chapterNumber,
        }).catch(() => null);
    }

    async function loadChapterPagesForPref(sourcePref) {
        if (sourcePref === 'drive') {
            const dRes = await lookupDrivePages();
            if (dRes?.ok && dRes?.found && Array.isArray(dRes.pages) && dRes.pages.length > 0) {
                return { pages: dRes.pages, source: 'drive', driveMissing: false, chapter: null };
            }
            return { pages: [], source: 'drive', driveMissing: true, chapter: null };
        }
        if (sourcePref === 'local_online') {
            const pRes = await api.fetchChapterPages(chapterId);
            return {
                pages: Array.isArray(pRes?.pages) ? pRes.pages : [],
                source: currentChapter?.isDownloaded === true ? 'local' : 'online',
                driveMissing: false,
                chapter: pRes?.chapter || null,
            };
        }
        // 'auto': Local downloaded -> Google Drive .cbz -> Online extension
        if (currentChapter?.isDownloaded === true) {
            const pRes = await api.fetchChapterPages(chapterId);
            return {
                pages: Array.isArray(pRes?.pages) ? pRes.pages : [],
                source: 'local',
                driveMissing: false,
                chapter: pRes?.chapter || null,
            };
        }
        const dRes = await lookupDrivePages();
        if (dRes?.ok && dRes?.found && Array.isArray(dRes.pages) && dRes.pages.length > 0) {
            return { pages: dRes.pages, source: 'drive', driveMissing: false, chapter: null };
        }
        const pRes = await api.fetchChapterPages(chapterId);
        return {
            pages: Array.isArray(pRes?.pages) ? pRes.pages : [],
            source: 'online',
            driveMissing: false,
            chapter: pRes?.chapter || null,
        };
    }

    function updateSourcePill() {
        const pill = container.querySelector('[data-source-pill]');
        if (!pill) return;
        const meta = getSourcePillMeta(pageSource);
        pill.dataset.sourcePill = pageSource;
        pill.classList.remove('is-local', 'is-drive', 'is-online');
        pill.classList.add(meta.cls);
        pill.textContent = meta.label;
        pill.setAttribute('aria-label', `Page source: ${meta.label}. Click to change.`);
    }

    function updateIncognitoPill() {
        const pill = container.querySelector('#reader-incognito-pill');
        if (!pill) return;
        pill.hidden = !isIncognitoEnabled();
    }

    function onSettingsChanged() {
        if (destroyed) return;
        if (isIncognitoEnabled()) clearPersistTimer();
        updateIncognitoPill();
    }

    async function switchPageSource(nextSource, { persist = true } = {}) {
        if (isDriveOnlyMode || !VALID_PAGE_SOURCES.has(nextSource) || sourceLoading) return;
        const mySeq = ++loadSeq;
        const preservedPage = pages.length > 0 ? currentPage : lastKnownPage;
        const prevPref = activeSourcePref;

        sourceLoading = true;
        if (persist) {
            prefs.pageSource = nextSource;
            activeSourcePref = nextSource;
            store.setReaderPref('pageSource', nextSource);
        }
        renderDrawer();

        try {
            const res = await loadChapterPagesForPref(nextSource);
            if (destroyed || mySeq !== loadSeq) return;
            if (!currentChapter && res.chapter) {
                currentChapter = res.chapter;
            }
            if (res.driveMissing) {
                driveBackupMissing = true;
                pageSource = 'drive';
                pages = [];
                lastKnownPage = preservedPage;
                updateSourcePill();
                renderStagePages();
                store.showToast('Not backed up in Google Drive yet', 'warning');
                return;
            }
            if (res.pages.length === 0) {
                throw new Error('No pages returned from the selected source.');
            }
            driveBackupMissing = false;
            pages = res.pages;
            pageSource = res.source;
            currentPage = Math.max(0, Math.min(pages.length - 1, preservedPage));
            lastKnownPage = currentPage;
            updateSourcePill();
            renderStagePages();
            store.showToast(getSourceToastMessage(pageSource), 'info');
        } catch (err) {
            if (destroyed || mySeq !== loadSeq) return;
            if (persist && pages.length > 0) {
                prefs.pageSource = prevPref;
                activeSourcePref = prevPref;
                store.setReaderPref('pageSource', prevPref);
            }
            store.showToast(err?.message || 'Could not load pages from selected source.', 'error');
        } finally {
            if (!destroyed && mySeq === loadSeq) {
                sourceLoading = false;
                renderDrawer();
            }
        }
    }

    function stopAutoScroll(updateUi = true) {
        if (scrollRafId) {
            cancelAnimationFrame(scrollRafId);
            scrollRafId = null;
        }
        autoScrolling = false;
        lastRafTime = 0;
        if (updateUi) updateHudAndPill();
    }

    function startAutoScroll() {
        stopAutoScroll(false);
        if (prefs.mode !== 'webtoon' || (Number(prefs.autoScrollSpeed) || 0) <= 0 || destroyed) return;
        autoScrolling = true;
        hudVisible = false;
        updateHudAndPill();
        const step = (now) => {
            if (destroyed || !autoScrolling || prefs.mode !== 'webtoon') {
                stopAutoScroll();
                return;
            }
            const stage = container.querySelector('#reader-stage');
            if (!stage) {
                stopAutoScroll();
                return;
            }
            if (!lastRafTime) lastRafTime = now;
            const dt = Math.min(64, now - lastRafTime) / 1000;
            lastRafTime = now;
            const pxPerSec = 28 + (Number(prefs.autoScrollSpeed) || 1) * 26;
            stage.scrollTop += pxPerSec * dt;
            if (stage.scrollTop + stage.clientHeight >= stage.scrollHeight - 2) {
                stopAutoScroll();
                return;
            }
            scrollRafId = requestAnimationFrame(step);
        };
        scrollRafId = requestAnimationFrame(step);
    }

    function clearPersistTimer() {
        pendingProgress = null;
        if (persistTimer) {
            clearTimeout(persistTimer);
            persistTimer = null;
        }
    }

    function disconnectObserver() {
        if (intersectionObserver) {
            intersectionObserver.disconnect();
            intersectionObserver = null;
        }
    }

    function getEffectivePage(pageIdx) {
        if (pages.length === 0) return 0;
        const raw = prefs.mode === 'double'
            ? (pageIdx % 2 === 0 ? pageIdx : pageIdx - 1) + 1
            : pageIdx;
        return Math.max(0, Math.min(pages.length - 1, raw));
    }

    function schedulePersist(pageIdx) {
        clearPersistTimer();
        if (destroyed || !currentChapter || !pages.length || isIncognitoEnabled()) return;
        // Capture against the displayed source/mode, not a later chapter or spread.
        const effectivePage = getEffectivePage(pageIdx);
        pendingProgress = { lastPageRead: effectivePage };
        if (effectivePage === pages.length - 1) pendingProgress.isRead = true;
        persistTimer = setTimeout(flushPending, 450);
    }

    function flushPending() {
        const patch = pendingProgress;
        clearPersistTimer();
        if (!patch || isIncognitoEnabled()) return true;
        if (isDriveOnlyMode) return saveDriveProgress(driveFileId, patch.lastPageRead);
        if (patch.isRead) markOtherUploadsRead();
        return enqueueProgress(chapterId, patch);
    }

    // Finishing a chapter finishes the other translation groups' uploads of it as well, so they do not
    // stay behind as unread. A failed write is picked up the next time the series page opens.
    function markOtherUploadsRead() {
        // With linked sources, the copies on the title's other sources are finished too.
        let others = linkedCopies;
        if (!isLinkedTitle) {
            if (titleGroupChoice === SHOW_EVERY_UPLOAD) return;
            others = otherUploadsOfSameChapter(allUploads, chapterId);
        }
        others = others.filter((c) => !c.isRead);
        if (others.length === 0) return;
        for (const c of others) c.isRead = true;
        api.updateChapters(others.map((c) => Number(c.id)), { isRead: true }).catch(() => {
            for (const c of others) c.isRead = false;
        });
    }

    function onVisibilityChange() {
        if (document.hidden) flushPending();
    }

    function getAdjacentChapters() {
        const activeId = isDriveOnlyMode ? String(driveFileId) : String(chapterId);
        const idx = chaptersAsc.findIndex((c) => String(c.id) === activeId);
        return {
            prev: idx > 0 ? chaptersAsc[idx - 1] : null,
            next: idx >= 0 && idx < chaptersAsc.length - 1 ? chaptersAsc[idx + 1] : null,
        };
    }

    function applyVisualFilters() {
        const stage = container.querySelector('#reader-stage');
        const tint = container.querySelector('#reader-warm-tint');
        if (stage) {
            const b = Math.max(60, Math.min(120, Number(prefs.brightness) || 100));
            stage.style.filter = `brightness(${b}%)`;
        }
        if (tint) {
            const t = Number(prefs.warmTint) || 0;
            tint.style.backgroundColor = computeWarmTintColor(t);
            tint.style.opacity = t > 0 ? '1' : '0';
        }
    }

    function updateHudAndPill() {
        const shell = container.querySelector('.reader-shell');
        const pill = container.querySelector('#reader-page-pill');
        const scrubber = container.querySelector('#reader-scrubber');
        const counter = container.querySelector('#reader-page-counter');
        const autoBtn = container.querySelector('#reader-autoscroll-toggle');

        const showHud = hudVisible && !autoScrolling;
        if (shell) shell.classList.toggle('hud-hidden', !showHud);

        const displayNum = pages.length > 0 ? Math.min(pages.length, currentPage + 1) : 0;
        const label = `${displayNum} / ${pages.length}`;
        if (counter) counter.textContent = label;
        if (pill) {
            pill.textContent = label;
            pill.style.opacity = (!autoScrolling && !showHud && pages.length > 0) ? '0.9' : '0';
        }
        if (scrubber) {
            scrubber.max = String(Math.max(1, pages.length));
            scrubber.value = String(Math.max(1, displayNum));
            store.paintRange(scrubber);
        }
        if (autoBtn) {
            autoBtn.innerHTML = autoScrolling ? `${PAUSE_ICON}<span>Pause</span>` : `${PLAY_ICON}<span>Auto-Scroll</span>`;
        }
    }

    function getImageFitStyle() {
        if (prefs.fit === 'height') return 'max-height:100vh;width:auto;max-width:100%;object-fit:contain;';
        if (prefs.fit === 'original') return 'max-width:none;width:auto;height:auto;';
        return 'width:100%;max-width:960px;height:auto;';
    }

    function openBookmarkPanelModal() {
        if (!currentChapter || pages.length === 0) {
            store.showToast('Load chapter pages before bookmarking a panel.', 'warning');
            return;
        }
        const safeMangaTitle = store.escapeHtml(manga?.title || 'Untitled');
        const chDisplay = currentChapter?.name
            || (currentChapter?.chapterNumber > 0 ? `Chapter ${store.formatChapterNum(currentChapter.chapterNumber)}` : 'Chapter');
        const safeChapterTitle = store.escapeHtml(chDisplay);
        const pageNum = Math.min(pages.length, Math.max(1, currentPage + 1));

        store.openModal(`
          <h2 style="margin:0 0 6px;font-size:18px;font-weight:600;">Bookmark Panel</h2>
          <p class="tnum" style="margin:0 0 14px;font-size:13px;color:var(--ink-muted);">${safeMangaTitle} · ${safeChapterTitle} · Page ${pageNum}</p>
          <form id="panel-bookmark-form" style="display:flex;flex-direction:column;gap:12px;">
            <label style="display:flex;flex-direction:column;gap:6px;font-size:13px;">
              <span style="font-weight:600;color:var(--ink-muted);">Note (optional)</span>
              <input id="panel-bookmark-note" class="input-field" type="text" maxlength="280" placeholder="Favorite panel, quote, or moment"/>
            </label>
            <div style="display:flex;justify-content:flex-end;gap:8px;">
              <button type="button" class="btn-secondary" id="panel-bookmark-cancel">Cancel</button>
              <button type="submit" class="btn-primary" id="panel-bookmark-save">Save Bookmark</button>
            </div>
          </form>
        `, (modal) => {
            modal.querySelector('#panel-bookmark-note')?.focus();
            modal.querySelector('#panel-bookmark-cancel')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#panel-bookmark-form')?.addEventListener('submit', async (ev) => {
                ev.preventDefault();
                const note = modal.querySelector('#panel-bookmark-note')?.value.trim() || '';
                const saveBtn = modal.querySelector('#panel-bookmark-save');
                if (saveBtn) saveBtn.disabled = true;
                try {
                    const entry = {
                        mangaId: !isDriveOnlyMode && mangaId > 0 ? mangaId : null,
                        mangaKey: `${manga?.sourceId || ''}|${manga?.url || ''}`,
                        mangaTitle: String(manga?.title || 'Untitled'),
                        chapterId: !isDriveOnlyMode && chapterId > 0 ? chapterId : null,
                        chapterUrl: String(currentChapter?.url || ''),
                        chapterName: String(chDisplay),
                        pageIndex: Math.max(0, currentPage),
                        note,
                    };
                    const res = await bookmarksBridge.add(entry);
                    if (!res?.ok) throw new Error(res?.error || 'Could not save panel bookmark.');
                    store.closeModal();
                    store.showToast(`Bookmarked page ${pageNum}.`, 'success');
                } catch (err) {
                    store.showToast(err?.message || 'Could not save panel bookmark.', 'error');
                    if (saveBtn) saveBtn.disabled = false;
                }
            });
        });
    }

    function renderStagePages() {
        const stage = container.querySelector('#reader-stage');
        if (!stage) return;
        disconnectObserver();

        if (pages.length === 0) {
            if (driveBackupMissing && !isDriveOnlyMode) {
                const isLocalAvailable = currentChapter?.isDownloaded === true;
                const fallbackLabel = isLocalAvailable ? 'Read Local Copy Instead' : 'Read Online Instead';
                stage.style.display = 'flex';
                stage.style.flexDirection = 'column';
                stage.style.alignItems = 'center';
                stage.style.justifyContent = 'center';
                stage.style.padding = '24px';
                stage.innerHTML = `
                  <div class="reader-source-notice" role="status">
                    <h2>Not backed up in Google Drive</h2>
                    <p>This chapter does not have a .cbz backup in Google Drive yet.</p>
                    <div class="reader-source-notice-actions">
                      <button type="button" class="btn-primary" id="reader-drive-fallback-btn">${fallbackLabel}</button>
                      <button type="button" class="btn-secondary" id="reader-drive-auto-btn">Switch to Auto</button>
                    </div>
                  </div>`;
                stage.querySelector('#reader-drive-fallback-btn')?.addEventListener('click', (e) => {
                    e.stopPropagation();
                    void switchPageSource('local_online', { persist: false });
                });
                stage.querySelector('#reader-drive-auto-btn')?.addEventListener('click', (e) => {
                    e.stopPropagation();
                    void switchPageSource('auto', { persist: true });
                });
                updateHudAndPill();
                return;
            }
            stage.innerHTML = `<div class="empty-state" style="color:#F5F0E6;"><h2>No pages available</h2></div>`;
            updateHudAndPill();
            return;
        }

        const fitStyle = getImageFitStyle();

        if (prefs.mode === 'webtoon') {
            stage.style.display = 'flex';
            stage.style.flexDirection = 'column';
            stage.style.alignItems = 'center';
            stage.style.justifyContent = 'flex-start';
            stage.style.overflowY = 'auto';
            stage.innerHTML = pages.map((url, idx) => `
              <img src="${store.escapeHtml(resolveAssetUrl(url))}" alt="Page ${idx + 1}" data-page-idx="${idx}" loading="${idx < 3 ? 'eager' : 'lazy'}" style="display:block;${fitStyle}margin:0 auto;user-select:none;"/>
            `).join('');

            if (typeof IntersectionObserver !== 'undefined') {
                intersectionObserver = new IntersectionObserver((entries) => {
                    let bestIdx = -1;
                    let bestRatio = 0;
                    for (const entry of entries) {
                        if (entry.isIntersecting && entry.intersectionRatio > bestRatio) {
                            bestRatio = entry.intersectionRatio;
                            bestIdx = Number(entry.target.dataset.pageIdx);
                        }
                    }
                    if (bestIdx >= 0 && bestIdx !== currentPage) {
                        currentPage = bestIdx;
                        lastKnownPage = currentPage;
                        updateHudAndPill();
                        schedulePersist(currentPage);
                    }
                }, { root: stage, threshold: [0.2, 0.5, 0.8] });
                stage.querySelectorAll('img[data-page-idx]').forEach((img) => intersectionObserver.observe(img));
            }
            const targetImg = stage.querySelector(`img[data-page-idx="${currentPage}"]`);
            if (targetImg && currentPage > 0) targetImg.scrollIntoView({ behavior: 'auto', block: 'start' });
        } else if (prefs.mode === 'double') {
            const leftIdx = currentPage % 2 === 0 ? currentPage : currentPage - 1;
            const rightIdx = leftIdx + 1;
            const pair = [leftIdx, rightIdx].filter((i) => i >= 0 && i < pages.length);
            stage.style.display = 'flex';
            stage.style.flexDirection = 'row';
            stage.style.alignItems = 'center';
            stage.style.justifyContent = 'center';
            stage.style.overflowY = 'auto';
            stage.style.gap = '4px';
            stage.innerHTML = pair.map((i) => `
              <img src="${store.escapeHtml(resolveAssetUrl(pages[i]))}" alt="Page ${i + 1}" style="display:block;max-height:100vh;max-width:${pair.length === 2 ? '49.5%' : '100%'};width:auto;height:auto;object-fit:contain;user-select:none;"/>
            `).join('');
        } else {
            // paged-ltr or paged-rtl
            stage.style.display = 'flex';
            stage.style.flexDirection = 'column';
            stage.style.alignItems = 'center';
            stage.style.justifyContent = 'center';
            stage.style.overflowY = 'auto';
            const imgUrl = resolveAssetUrl(pages[currentPage]);
            stage.innerHTML = `<img src="${store.escapeHtml(imgUrl)}" alt="Page ${currentPage + 1}" style="display:block;${prefs.fit === 'height' ? 'max-height:100vh;width:auto;max-width:100%;' : fitStyle}margin:auto;user-select:none;"/>`;
        }

        applyVisualFilters();
        updateHudAndPill();
    }

    function goToPage(nextIdx) {
        if (pages.length === 0) return;
        const clamped = Math.max(0, Math.min(pages.length - 1, nextIdx));
        currentPage = clamped;
        lastKnownPage = clamped;
        if (prefs.mode === 'webtoon') {
            const img = container.querySelector(`#reader-stage img[data-page-idx="${clamped}"]`);
            if (img) img.scrollIntoView({ behavior: 'smooth', block: 'start' });
        } else {
            renderStagePages();
        }
        updateHudAndPill();
        schedulePersist(currentPage);
    }

    function stepPage(delta) {
        if (prefs.mode === 'webtoon') {
            const stage = container.querySelector('#reader-stage');
            if (stage) stage.scrollBy({ top: delta * stage.clientHeight * 0.85, behavior: 'smooth' });
            return;
        }
        const stride = prefs.mode === 'double' ? 2 : 1;
        const target = currentPage + delta * stride;
        const { prev, next } = getAdjacentChapters();
        if (target < 0 && prev) {
            flushPending();
            store.navigate(getChapterHash(prev.id));
            return;
        }
        if (target >= pages.length && next) {
            if (pages.length) schedulePersist(pages.length - 1);
            void Promise.resolve(flushPending()).finally(() => {
                if (!destroyed) store.navigate(getChapterHash(next.id));
            });
            return;
        }
        goToPage(target);
    }

    function renderDrawer() {
        const slot = container.querySelector('#reader-drawer-slot');
        if (!slot) return;
        if (!openDrawer) {
            slot.innerHTML = '';
            return;
        }

        if (openDrawer === 'controls') {
            const modes = [
                { id: 'webtoon', label: 'Webtoon' },
                { id: 'paged-rtl', label: 'RTL' },
                { id: 'paged-ltr', label: 'LTR' },
                { id: 'double', label: 'Double' },
            ];
            const fits = [
                { id: 'width', label: 'Width' },
                { id: 'height', label: 'Height' },
                { id: 'original', label: 'Original' },
            ];
            const sourceOptions = [
                { id: 'auto', label: 'Auto' },
                { id: 'drive', label: 'Google Drive' },
                { id: 'local_online', label: 'Local / Online' },
            ];
            slot.innerHTML = `
              <aside class="reader-drawer" aria-label="Quick reader controls">
                <div class="reader-drawer-head">
                  <h2>Quick Controls</h2>
                  <button type="button" class="btn-ghost reader-icon-btn" id="drawer-close-btn" aria-label="Close">${CLOSE_ICON}</button>
                </div>

                <section class="reader-control">
                  <h3 class="more-group-label">Page Source</h3>
                  ${isDriveOnlyMode
                      ? `<p class="reader-control-note">Opened from Google Drive backups.</p>`
                      : `<div class="reader-segmented" role="radiogroup" aria-label="Page source">
                           ${sourceOptions.map((opt) => `<button type="button" class="reader-segment${activeSourcePref === opt.id ? ' active' : ''}" data-page-source="${opt.id}" role="radio" aria-checked="${activeSourcePref === opt.id ? 'true' : 'false'}"${sourceLoading ? ' disabled' : ''}>${opt.label}</button>`).join('')}
                         </div>
                         ${sourceLoading ? `<p class="reader-control-note">Switching source...</p>` : ''}`}
                </section>

                <section class="reader-control">
                  <h3 class="more-group-label">Reading Mode</h3>
                  <div class="reader-segmented" role="radiogroup" aria-label="Reading mode">
                    ${modes.map((m) => `<button type="button" class="reader-segment${prefs.mode === m.id ? ' active' : ''}" data-mode="${m.id}" role="radio" aria-checked="${prefs.mode === m.id ? 'true' : 'false'}">${m.label}</button>`).join('')}
                  </div>
                </section>

                <section class="reader-control">
                  <h3 class="more-group-label">Fit Mode</h3>
                  <div class="reader-segmented" role="radiogroup" aria-label="Fit mode">
                    ${fits.map((f) => `<button type="button" class="reader-segment${prefs.fit === f.id ? ' active' : ''}" data-fit="${f.id}" role="radio" aria-checked="${prefs.fit === f.id ? 'true' : 'false'}">${f.label}</button>`).join('')}
                  </div>
                </section>

                <div class="settings-group">
                  <label class="reader-slider-row">
                    <span class="reader-slider-label">
                      <span>Brightness</span><span class="tnum" id="lbl-brightness">${prefs.brightness}%</span>
                    </span>
                    <input id="ctrl-brightness" type="range" min="60" max="120" step="1" value="${prefs.brightness}"/>
                  </label>
                  <label class="reader-slider-row">
                    <span class="reader-slider-label">
                      <span>Night Paper Tint</span><span class="tnum" id="lbl-tint">${prefs.warmTint}%</span>
                    </span>
                    <input id="ctrl-tint" type="range" min="0" max="55" step="1" value="${prefs.warmTint}"/>
                  </label>
                  <label class="reader-slider-row">
                    <span class="reader-slider-label">
                      <span>Auto-Scroll Speed</span><span class="tnum" id="lbl-autoscroll">${prefs.autoScrollSpeed === 0 ? 'Off' : `Speed ${prefs.autoScrollSpeed}`}</span>
                    </span>
                    <input id="ctrl-autoscroll" type="range" min="0" max="10" step="1" value="${prefs.autoScrollSpeed}"/>
                  </label>
                </div>

                ${prefs.mode === 'webtoon' ? `
                  <button type="button" class="btn-primary reader-autoscroll-btn" id="reader-autoscroll-toggle">
                    ${autoScrolling ? `${PAUSE_ICON}<span>Pause</span>` : `${PLAY_ICON}<span>Auto-Scroll</span>`}
                  </button>` : ''}
              </aside>`;

            slot.querySelectorAll('input[type="range"]').forEach((input) => {
                store.paintRange(input);
                input.addEventListener('input', () => store.paintRange(input));
            });
            slot.querySelector('#drawer-close-btn')?.addEventListener('click', () => { openDrawer = null; renderDrawer(); });
            slot.querySelectorAll('[data-page-source]').forEach((btn) => {
                btn.addEventListener('click', () => {
                    const nextSource = btn.dataset.pageSource;
                    if (!nextSource || (nextSource === activeSourcePref && !driveBackupMissing)) return;
                    void switchPageSource(nextSource, { persist: true });
                });
            });
            slot.querySelectorAll('[data-mode]').forEach((btn) => {
                btn.addEventListener('click', () => {
                    prefs.mode = btn.dataset.mode;
                    if (prefs.mode !== 'webtoon') stopAutoScroll(false);
                    store.setReaderPrefs({ mode: prefs.mode });
                    renderStagePages();
                    renderDrawer();
                });
            });
            slot.querySelectorAll('[data-fit]').forEach((btn) => {
                btn.addEventListener('click', () => {
                    prefs.fit = btn.dataset.fit;
                    store.setReaderPrefs({ fit: prefs.fit });
                    renderStagePages();
                    renderDrawer();
                });
            });
            slot.querySelector('#ctrl-brightness')?.addEventListener('input', (e) => {
                prefs.brightness = Number(e.target.value);
                store.setReaderPrefs({ brightness: prefs.brightness });
                const lbl = slot.querySelector('#lbl-brightness');
                if (lbl) lbl.textContent = `${prefs.brightness}%`;
                applyVisualFilters();
            });
            slot.querySelector('#ctrl-tint')?.addEventListener('input', (e) => {
                prefs.warmTint = Number(e.target.value);
                store.setReaderPrefs({ warmTint: prefs.warmTint });
                const lbl = slot.querySelector('#lbl-tint');
                if (lbl) lbl.textContent = `${prefs.warmTint}%`;
                applyVisualFilters();
            });
            slot.querySelector('#ctrl-autoscroll')?.addEventListener('input', (e) => {
                prefs.autoScrollSpeed = Number(e.target.value);
                store.setReaderPrefs({ autoScrollSpeed: prefs.autoScrollSpeed });
                const lbl = slot.querySelector('#lbl-autoscroll');
                if (lbl) lbl.textContent = prefs.autoScrollSpeed === 0 ? 'Off' : `Speed ${prefs.autoScrollSpeed}`;
                if (prefs.autoScrollSpeed === 0 && autoScrolling) stopAutoScroll();
            });
            slot.querySelector('#reader-autoscroll-toggle')?.addEventListener('click', () => {
                if (autoScrolling) {
                    stopAutoScroll();
                } else {
                    if (prefs.autoScrollSpeed <= 0) {
                        prefs.autoScrollSpeed = 3;
                        store.setReaderPrefs({ autoScrollSpeed: 3 });
                    }
                    openDrawer = null;
                    renderDrawer();
                    startAutoScroll();
                }
            });
        } else if (openDrawer === 'chapters') {
            const listDesc = [...chaptersAsc].reverse();
            slot.innerHTML = `
              <aside class="reader-drawer" aria-label="Chapters drawer">
                <div class="reader-drawer-head">
                  <h2>Chapters<span class="browse-count tnum">${listDesc.length}</span></h2>
                  <button type="button" class="btn-ghost reader-icon-btn" id="drawer-close-btn" aria-label="Close">${CLOSE_ICON}</button>
                </div>
                <div class="reader-chapter-list">
                  ${listDesc.map((ch) => {
                      const active = isDriveOnlyMode
                          ? String(ch.id) === String(driveFileId)
                          : Number(ch.id) === chapterId;
                      const label = ch.name || (ch.chapterNumber > 0 ? `Chapter ${store.formatChapterNum(ch.chapterNumber)}` : 'Chapter');
                      return `
                        <button type="button" class="reader-chapter-row${active ? ' active' : ''}${ch.isRead && !active ? ' is-read' : ''}" data-jump-chapter="${store.escapeHtml(ch.id)}"${active ? ' aria-current="true"' : ''}>
                          <span class="reader-chapter-name">${store.escapeHtml(label)}</span>
                          ${ch.isDownloaded ? `<span class="reader-chapter-glyph" title="Downloaded" aria-label="Downloaded">${DOWNLOADED_ICON}</span>` : ''}
                          ${isDriveOnlyMode ? `<span class="reader-chapter-tag">Drive</span>` : ''}
                        </button>`;
                  }).join('')}
                </div>
              </aside>`;
            slot.querySelector('.reader-chapter-row.active')?.scrollIntoView?.({ block: 'center' });
            slot.querySelector('#drawer-close-btn')?.addEventListener('click', () => { openDrawer = null; renderDrawer(); });
            slot.querySelectorAll('[data-jump-chapter]').forEach((btn) => {
                btn.addEventListener('click', () => {
                    const nextId = btn.dataset.jumpChapter;
                    openDrawer = null;
                    store.navigate(getChapterHash(nextId));
                });
            });
        }
    }

    function onKeyDown(e) {
        if (destroyed) return;
        const tag = e.target?.tagName;
        if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;

        if (e.key === 'Escape') {
            if (openDrawer) {
                openDrawer = null;
                renderDrawer();
            } else if (document.fullscreenElement) {
                document.exitFullscreen().catch(() => {});
            } else {
                store.navigate(getBackHash());
            }
            return;
        }
        if (e.key === 'f' || e.key === 'F') {
            e.preventDefault();
            if (document.fullscreenElement) {
                document.exitFullscreen().catch(() => {});
            } else {
                container.querySelector('.reader-shell')?.requestFullscreen?.().catch(() => {});
            }
            return;
        }
        if (e.key === ' ') {
            e.preventDefault();
            if (autoScrolling) {
                stopAutoScroll();
                return;
            }
            stepPage(e.shiftKey ? -1 : 1);
            return;
        }
        if (e.key === 'ArrowLeft') {
            e.preventDefault();
            stepPage(prefs.mode === 'paged-rtl' ? 1 : -1);
            return;
        }
        if (e.key === 'ArrowRight') {
            e.preventDefault();
            stepPage(prefs.mode === 'paged-rtl' ? -1 : 1);
        }
    }

    container.innerHTML = `
      <div class="reader-shell" style="display:flex;align-items:center;justify-content:center;">
        <div style="font-size:14px;color:var(--ink-muted);">Loading chapter...</div>
      </div>`;

    try {
        if (isDriveOnlyMode) {
            const dRes = await driveBridge.getChapterPages({ fileId: driveFileId });
            if (destroyed) return () => {};
            if (!dRes?.ok || !dRes?.found || !Array.isArray(dRes.pages) || dRes.pages.length === 0) {
                throw new Error(dRes?.error || 'This chapter could not be found in Google Drive.');
            }
            activeDriveFolderId = initialDriveFolderId || String(dRes.parentFolderId || '').trim();
            pageSource = 'drive';
            pages = dRes.pages;

            const libRes = activeDriveFolderId
                ? await driveBridge.listLibrary(activeDriveFolderId).catch(() => null)
                : null;
            if (destroyed) return () => {};

            const siblingsRaw = Array.isArray(libRes?.chapters) ? libRes.chapters : [];
            const siblingsSorted = sortDriveSiblings(siblingsRaw).map((ch) => ({
                id: String(ch.id),
                name: stripCbzExtension(ch.name || 'Chapter'),
                chapterNumber: ch.chapterNumber,
                isRead: false,
                isDownloaded: false,
            }));
            const currentName = stripCbzExtension(dRes.name || 'Chapter');
            currentChapter = siblingsSorted.find((c) => c.id === driveFileId) || {
                id: driveFileId,
                name: currentName,
                chapterNumber: -1,
                isRead: false,
                isDownloaded: false,
            };
            chaptersAsc = siblingsSorted.length > 0 ? siblingsSorted : [currentChapter];
            manga = {
                title: String(dRes.folderName || dRes.parentFolderName || libRes?.folderName || 'Google Drive Library'),
            };
            const savedPage = loadDriveProgress(driveFileId);
            currentPage = pages.length > 0 ? Math.max(0, Math.min(pages.length - 1, savedPage)) : 0;
            lastKnownPage = currentPage;
        } else {
            manga = await api.getManga(mangaId);
            if (destroyed) return () => {};
            const rawChapters = manga?.chapters?.nodes || manga?.chapters || [];
            allUploads = [...rawChapters].sort((a, b) => (Number(a.sourceOrder) || 0) - (Number(b.sourceOrder) || 0));
            // Several translation groups' uploads of one chapter count as one chapter, so the next chapter is
            // never another group's upload of the one just read. With no group chosen for the title, the
            // group of the chapter being read is followed where it has the chapter.
            const opened = allUploads.find((c) => Number(c.id) === chapterId) || null;
            titleGroupChoice = choiceFromMeta(manga?.meta);
            const groupChoice = titleGroupChoice === BEST_AVAILABLE
                ? String(opened?.scanlator || '').trim()
                : titleGroupChoice;
            chaptersAsc = arrangeChapters(allUploads, groupChoice, chapterId).shown;
            currentChapter = opened;
            await loadLinkedTitle(groupChoice);
            if (destroyed) return () => {};

            const initialRes = await loadChapterPagesForPref(activeSourcePref);
            if (destroyed) return () => {};
            if (!currentChapter && initialRes.chapter) {
                currentChapter = initialRes.chapter;
            }
            driveBackupMissing = initialRes.driveMissing;
            pageSource = initialRes.source;
            pages = initialRes.pages;

            const savedPage = Number(currentChapter?.lastPageRead) || 0;
            lastKnownPage = Math.max(0, savedPage);
            currentPage = pages.length > 0 ? Math.max(0, Math.min(pages.length - 1, savedPage)) : 0;
        }
    } catch (err) {
        if (destroyed) return () => {};
        container.innerHTML = `
          <div class="reader-shell" style="display:flex;flex-direction:column;align-items:center;justify-content:center;gap:12px;">
            <h2 style="margin:0;">Could not load chapter</h2>
            <p style="margin:0;color:var(--ink-muted);">${store.escapeHtml(err?.message || 'Unable to load pages.')}</p>
            <button type="button" class="btn-secondary" id="reader-error-back">${isDriveOnlyMode ? 'Back to Drive Library' : 'Back to Series'}</button>
          </div>`;
        container.querySelector('#reader-error-back')?.addEventListener('click', () => store.navigate(getBackHash()));
        return () => { destroyed = true; };
    }

    const { prev, next } = getAdjacentChapters();
    const mangaTitle = store.escapeHtml(manga?.title || 'Reader');
    const chapterTitle = store.escapeHtml(currentChapter?.name || (currentChapter?.chapterNumber > 0 ? `Chapter ${store.formatChapterNum(currentChapter.chapterNumber)}` : 'Chapter'));
    const pillMeta = getSourcePillMeta(pageSource);
    const incognitoActive = isIncognitoEnabled();

    container.innerHTML = `
      <div class="reader-shell">
        <div class="reader-stage" id="reader-stage"></div>
        <div class="reader-warm-tint" id="reader-warm-tint"></div>

        <header class="reader-hud-top" id="reader-hud-top">
          <div class="reader-hud-title">
            <button type="button" class="btn-ghost reader-icon-btn" id="reader-back-btn" aria-label="${isDriveOnlyMode ? 'Back to Drive Library' : 'Back to series'}">${BACK_ICON}</button>
            <div class="reader-hud-names">
              <div class="reader-hud-manga">${mangaTitle}</div>
              <div class="reader-hud-chapter">${chapterTitle}</div>
            </div>
          </div>
          <div class="reader-hud-actions">
            <span class="reader-incognito-pill" id="reader-incognito-pill"${incognitoActive ? '' : ' hidden'} title="Incognito mode: reading progress is not saved">Incognito</span>
            <button type="button" class="chip reader-source-pill ${pillMeta.cls}" data-source-pill="${pageSource}" title="Change page source" aria-label="Page source: ${pillMeta.label}. Click to change.">${pillMeta.label}</button>
            <button type="button" class="btn-ghost reader-icon-btn" id="reader-bookmark-panel-btn" aria-label="Bookmark Panel" title="Bookmark Panel">${BOOKMARK_ICON}</button>
            <button type="button" class="btn-ghost reader-icon-btn" id="reader-chapters-btn" aria-label="Chapters" title="Chapters">${LIST_ICON}</button>
            <button type="button" class="btn-ghost reader-icon-btn" id="reader-controls-btn" aria-label="Quick controls" title="Quick controls">${SLIDERS_ICON}</button>
          </div>
        </header>

        <footer class="reader-hud-bottom" id="reader-hud-bottom">
          <button type="button" class="btn-ghost reader-step-btn" id="reader-prev-ch"${prev ? '' : ' disabled'} aria-label="Previous chapter" title="Previous chapter">${PREV_ICON}<span>Prev</span></button>
          <input id="reader-scrubber" type="range" min="1" max="${Math.max(1, pages.length)}" value="${Math.max(1, currentPage + 1)}" aria-label="Page scrubber"/>
          <span class="tnum" id="reader-page-counter"></span>
          <button type="button" class="btn-ghost reader-step-btn" id="reader-next-ch"${next ? '' : ' disabled'} aria-label="Next chapter" title="Next chapter"><span>Next</span>${NEXT_ICON}</button>
        </footer>

        <div id="reader-page-pill" class="tnum"></div>
        <div id="reader-drawer-slot"></div>
      </div>
    `;

    const stage = container.querySelector('#reader-stage');
    stage?.addEventListener('wheel', () => {
        if (autoScrolling) stopAutoScroll();
    }, { passive: true });

    stage?.addEventListener('click', (e) => {
        if (autoScrolling) {
            stopAutoScroll();
            return;
        }
        if (openDrawer) {
            openDrawer = null;
            renderDrawer();
            return;
        }
        const rect = stage.getBoundingClientRect();
        const xRatio = (e.clientX - rect.left) / Math.max(1, rect.width);
        if (prefs.mode !== 'webtoon' && xRatio < 0.25) {
            stepPage(prefs.mode === 'paged-rtl' ? 1 : -1);
        } else if (prefs.mode !== 'webtoon' && xRatio > 0.75) {
            stepPage(prefs.mode === 'paged-rtl' ? -1 : 1);
        } else {
            hudVisible = !hudVisible;
            updateHudAndPill();
        }
    });

    container.querySelector('#reader-back-btn')?.addEventListener('click', () => store.navigate(getBackHash()));
    container.querySelector('#reader-prev-ch')?.addEventListener('click', () => {
        if (prev) store.navigate(getChapterHash(prev.id));
    });
    container.querySelector('#reader-next-ch')?.addEventListener('click', () => {
        if (next) store.navigate(getChapterHash(next.id));
    });
    container.querySelector('#reader-scrubber')?.addEventListener('input', (e) => {
        goToPage(Number(e.target.value) - 1);
    });
    container.querySelector('#reader-bookmark-panel-btn')?.addEventListener('click', openBookmarkPanelModal);
    container.querySelector('#reader-controls-btn')?.addEventListener('click', () => {
        openDrawer = openDrawer === 'controls' ? null : 'controls';
        renderDrawer();
    });
    container.querySelector('[data-source-pill]')?.addEventListener('click', () => {
        openDrawer = openDrawer === 'controls' ? null : 'controls';
        renderDrawer();
    });
    container.querySelector('#reader-chapters-btn')?.addEventListener('click', () => {
        openDrawer = openDrawer === 'chapters' ? null : 'chapters';
        renderDrawer();
    });

    flushActiveReader = flushPending;
    window.addEventListener('pagehide', flushPending);
    document.addEventListener('visibilitychange', onVisibilityChange);
    window.addEventListener('keydown', onKeyDown);
    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        window.addEventListener('tachimeowmi:settings-changed', onSettingsChanged);
    }
    renderStagePages();

    return () => {
        if (destroyed) return;
        flushPending();
        destroyed = true;
        if (flushActiveReader === flushPending) flushActiveReader = null;
        window.removeEventListener('pagehide', flushPending);
        document.removeEventListener('visibilitychange', onVisibilityChange);
        window.removeEventListener('keydown', onKeyDown);
        if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
            window.removeEventListener('tachimeowmi:settings-changed', onSettingsChanged);
        }
        stopAutoScroll(false);
        disconnectObserver();
    };
}
