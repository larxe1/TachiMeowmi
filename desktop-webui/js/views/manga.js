import {
    TRACKER_TAGS_META_KEY,
    api,
    driveBridge,
    filterCategoriesByVault,
    filterMangasByVault,
    hasRequiredCategorySelection,
    isMangaHiddenByVault,
    resolveAssetUrl,
    similarBridge,
    synopsisBridge,
    syncBridge,
    tagsBridge,
    trackerTagsFromMeta,
    vaultBridge,
} from '../graphql.js';
import { store } from '../state.js';
import {
    BEST_AVAILABLE,
    SHOW_EVERY_UPLOAD,
    arrangeChapters,
    choiceFromMeta,
    choiceLabel,
    isDecimalChapter,
    otherUploadsOfSameChapter,
    unreadUploadsOfReadChapters,
} from '../chapter-groups.js';
import {
    DOWNLOAD_MODE_PRIORITY,
    DOWNLOAD_MODE_SPREAD,
    LINKED_SOURCES_META_KEY,
    MAX_LINKED_SOURCES,
    clearedWork,
    isLinked,
    linkSource,
    mergeLinkedChapters,
    migrateWork,
    migrationProgressPlan,
    moveSource,
    pickDownloadCopies,
    progressMirrorPlan,
    serializeWork,
    setCheckAllSources,
    setDownloadMode,
    sourceKey,
    unlinkSource,
    workFromMeta,
} from '../linked-sources.js';
import { filterSourcesByLanguage, normalizeLanguageChoice } from '../source-languages.js';
import { fetchAndCacheMangaScores, getMangaReviewScores } from '../review-scores.js';

const PLAY_ICON = `
<svg viewBox="0 0 16 16" width="14" height="14" fill="currentColor" aria-hidden="true">
  <path d="M4.5 2.8l8.5 5.2-8.5 5.2V2.8z"/>
</svg>`;

const BACK_ARROW_ICON = `
<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M19 12H5"/>
  <path d="M11 18l-6-6 6-6"/>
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

// The Google Drive mark, in its own colours so it reads at a glance beside the green check.
const DRIVE_ICON = `
<svg viewBox="0 0 87.3 78" width="15" height="14" aria-hidden="true">
  <path fill="#0066da" d="m6.6 66.85 3.85 6.65c.8 1.4 1.95 2.5 3.3 3.3l13.75-23.8h-27.5c0 1.55.4 3.1 1.2 4.5z"/>
  <path fill="#00ac47" d="m43.65 25-13.75-23.8c-1.35.8-2.5 1.9-3.3 3.3l-25.4 44a9.06 9.06 0 0 0 -1.2 4.5h27.5z"/>
  <path fill="#ea4335" d="m73.55 76.8c1.35-.8 2.5-1.9 3.3-3.3l1.6-2.75 7.65-13.25c.8-1.4 1.2-2.95 1.2-4.5h-27.502l5.852 11.5z"/>
  <path fill="#00832d" d="m43.65 25 13.75-23.8c-1.35-.8-2.9-1.2-4.5-1.2h-18.5c-1.6 0-3.15.45-4.5 1.2z"/>
  <path fill="#2684fc" d="m59.8 53h-32.3l-13.75 23.8c1.35.8 2.9 1.2 4.5 1.2h50.8c1.6 0 3.15-.45 4.5-1.2z"/>
  <path fill="#ffba00" d="m73.4 26.5-12.7-22c-.8-1.4-1.95-2.5-3.3-3.3l-13.75 23.8 16.15 28h27.45c0-1.55-.4-3.1-1.2-4.5z"/>
</svg>`;

const MOVE_UP_ICON = `
<svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M3.5 10l4.5-4.5 4.5 4.5"/>
</svg>`;

const MOVE_DOWN_ICON = `
<svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M3.5 6l4.5 4.5L12.5 6"/>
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
    let anilistId = 0;
    let muId = 0;
    for (const rec of records) {
        const tid = Number(rec?.trackerId);
        const rid = Number(rec?.remoteId);
        if (!Number.isFinite(rid) || rid <= 0) continue;
        const name = getTrackerLabel(tid, trackersList);
        if (tid === 1 || /myanimelist|\bmal\b/i.test(name)) {
            if (!malId) malId = Math.trunc(rid);
        } else if (tid === 2 || /anilist/i.test(name)) {
            if (!anilistId) anilistId = Math.trunc(rid);
        } else if (tid === 7 || /mangaupdates|\bmu\b/i.test(name)) {
            if (!muId) muId = Math.trunc(rid);
        }
    }
    return { malId, anilistId, muId };
}

function toEpochMs(value) {
    if (!value) return 0;
    const n = Number(value);
    if (!Number.isFinite(n) || n <= 0) return 0;
    return n < 1e12 ? n * 1000 : n;
}

/**
 * Computes both the most recently read in-progress chapter (even if already counted read
 * under partial-read rules) and the first unread chapter.
 */
export function selectResumeAndNextChapters(chaptersAsc) {
    const list = Array.isArray(chaptersAsc) ? chaptersAsc : [];
    const nextUnreadChapter = list.find((c) => c && !c.isRead) || null;
    let resumeChapter = null;
    let resumeTs = -1;
    let resumeIdx = -1;
    for (let i = 0; i < list.length; i += 1) {
        const ch = list[i];
        if (!ch) continue;
        const lastPage = Number(ch.lastPageRead) || 0;
        const pageCount = Number(ch.pageCount) || 0;
        if (lastPage > 0 && pageCount > 0 && lastPage < pageCount - 1) {
            const ts = toEpochMs(ch.lastReadAt);
            if (ts > resumeTs || (ts === resumeTs && i > resumeIdx)) {
                resumeTs = ts;
                resumeIdx = i;
                resumeChapter = ch;
            }
        }
    }
    return {
        resumeChapter,
        nextUnreadChapter,
        startChapter: nextUnreadChapter || resumeChapter || list[0] || null,
    };
}

export function formatSimilarRating(averageScore) {
    const num = Number(averageScore);
    if (!Number.isFinite(num) || num <= 0) return '';
    return `★ ${(num / 10).toFixed(1)}`;
}

const SIMILAR_STATUS_LABELS = {
    RELEASING: 'Ongoing',
    FINISHED: 'Finished',
    HIATUS: 'Hiatus',
    CANCELLED: 'Cancelled',
    NOT_YET_RELEASED: 'Upcoming',
};

export function formatSimilarStatusLabel(status) {
    const key = String(status || '').trim().toUpperCase();
    return SIMILAR_STATUS_LABELS[key] || '';
}

export function formatSimilarChapterBadge(item) {
    const ch = Number(item?.chapters);
    if (Number.isFinite(ch) && ch > 0) {
        return `${Math.trunc(ch)} ch`;
    }
    return formatSimilarStatusLabel(item?.status);
}

const SIMILAR_RELATION_LABELS = {
    SIMILAR: 'Similar',
    RECOMMENDATION: 'Similar',
    SEQUEL: 'Sequel',
    PREQUEL: 'Prequel',
    SPIN_OFF: 'Spin-off',
    SIDE_STORY: 'Side story',
    ALTERNATIVE: 'Alternative',
    ADAPTATION: 'Adaptation',
    PARENT: 'Parent',
    CHARACTER: 'Character',
    SUMMARY: 'Summary',
    OTHER: 'Related',
};

export function formatSimilarRelationLabel(raw) {
    const key = String(raw || '').trim().toUpperCase().replace(/[\s-]+/g, '_');
    if (SIMILAR_RELATION_LABELS[key]) return SIMILAR_RELATION_LABELS[key];
    if (!key) return 'Similar';
    const pretty = key.toLowerCase().replace(/_/g, ' ');
    return pretty.charAt(0).toUpperCase() + pretty.slice(1);
}

export function safeSimilarCoverUrl(raw) {
    if (typeof raw !== 'string') return '';
    const trimmed = raw.trim();
    return /^https:\/\//i.test(trimmed) ? trimmed : '';
}

function normalizeMatchTitle(raw) {
    return String(raw || '')
        .toLowerCase()
        .replace(/[^\p{L}\p{N}]+/gu, ' ')
        .trim();
}

export function matchSimilarWithLibrary(items, visibleLibrary) {
    const byTitle = new Map();
    for (const m of Array.isArray(visibleLibrary) ? visibleLibrary : []) {
        const key = normalizeMatchTitle(m?.title);
        const id = Number(m?.id);
        if (key && Number.isFinite(id) && id > 0 && !byTitle.has(key)) {
            byTitle.set(key, id);
        }
    }
    return (Array.isArray(items) ? items : []).map((item) => {
        const norm = normalizeMatchTitle(item?.title);
        const libraryMangaId = norm && byTitle.has(norm) ? byTitle.get(norm) : null;
        return { ...item, libraryMangaId };
    });
}

function formatShortChapterLabel(ch) {
    if (!ch) return 'Chapter';
    const num = Number(ch.chapterNumber);
    if (Number.isFinite(num) && num > 0) {
        return `Ch. ${store.formatChapterNum(num)}`;
    }
    const name = String(ch.name || '').trim();
    return name || 'Chapter';
}

function getChapters(manga) {
    const raw = manga?.chapters?.nodes || manga?.chapters || [];
    return Array.isArray(raw) ? [...raw] : [];
}

function getTrackRecords(manga) {
    const raw = manga?.trackRecords?.nodes || manga?.trackRecords || [];
    return Array.isArray(raw) ? [...raw] : [];
}

/** A source's name without the language tag the engine appends ("Name (EN)"). */
function sourceNameOf(manga) {
    return manga?.source?.name
        || String(manga?.source?.displayName || '').replace(/\s*\([A-Za-z-]{2,12}\)$/, '');
}

// With "Check all linked sources" on, a title's backups are checked for new chapters when its page
// opens, at most this often while the app stays open. Keyed by the backup's id on the engine.
const LINKED_RECHECK_MS = 6 * 60 * 60 * 1000;
const linkedCheckedAt = new Map();

/** Runs `task` over `items`, a few at a time, so a search does not hit every source at once. */
async function runInPool(items, size, task) {
    let next = 0;
    const worker = async () => {
        while (next < items.length) {
            const index = next;
            next += 1;
            await task(items[index], index);
        }
    };
    await Promise.all(Array.from({ length: Math.min(size, items.length) }, worker));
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
    // The sources this title is read from, as saved with the title on the engine, and the engine's
    // entry for each backup: { entry, manga, status }, where manga is null until it is found.
    let work = null;
    let linked = [];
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
    let isFetchingTags = false;

    // Similar & Related Works state
    let similarItems = [];
    let similarLoading = false;
    let similarFetched = false;
    let similarPopoverEl = null;
    let similarOpenTimer = null;
    let similarCloseTimer = null;
    let similarActiveTrigger = null;

    function clearSimilarTimers() {
        if (similarOpenTimer) {
            clearTimeout(similarOpenTimer);
            similarOpenTimer = null;
        }
        if (similarCloseTimer) {
            clearTimeout(similarCloseTimer);
            similarCloseTimer = null;
        }
    }

    function closeSimilarPopover(returnFocus = false) {
        clearSimilarTimers();
        const trigger = similarActiveTrigger;
        similarActiveTrigger = null;
        if (similarPopoverEl) {
            if (typeof similarPopoverEl.remove === 'function') {
                similarPopoverEl.remove();
            }
            similarPopoverEl = null;
        }
        if (returnFocus && trigger && typeof trigger.focus === 'function') {
            trigger.focus({ preventScroll: true });
        }
    }

    function scheduleCloseSimilarPopover() {
        if (similarCloseTimer) clearTimeout(similarCloseTimer);
        similarCloseTimer = setTimeout(() => closeSimilarPopover(false), 140);
    }

    function canLoadSimilar() {
        if (!manga || !manga.title) return false;
        const settings = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
        if (settings?.incognitoMode || settings?.downloadedOnly) return false;
        return !isMangaHiddenByVault(manga, { ...vaultState, isUnlocked: false });
    }

    function openSimilarPopover(item, anchorEl) {
        if (destroyed || !item || !anchorEl || typeof document === 'undefined' || !document.createElement) return;
        closeSimilarPopover(false);
        similarActiveTrigger = anchorEl;

        const cover = safeSimilarCoverUrl(item.coverUrl);
        const title = store.escapeHtml(item.title || 'Untitled');
        const relation = store.escapeHtml(formatSimilarRelationLabel(item.relation));
        const rating = formatSimilarRating(item.averageScore);
        const chBadge = formatSimilarChapterBadge(item);
        const statusLabel = formatSimilarStatusLabel(item.status);
        const synopsis = String(item.synopsis || '').trim();
        const tags = Array.isArray(item.tags)
            ? item.tags.map((t) => String(t || '').trim()).filter(Boolean).slice(0, 6)
            : [];
        const inLib = Number(item.libraryMangaId) > 0;
        const ctaHref = inLib
            ? `#manga/${encodeURIComponent(item.libraryMangaId)}`
            : `#browse?q=${encodeURIComponent(String(item.title || '').trim())}`;
        const ctaLabel = inLib ? 'Open in Library' : 'Search Sources';

        const metaChips = [
            `<span class="similar-chip is-relation">${relation}</span>`,
            rating ? `<span class="similar-chip is-rating tnum">${store.escapeHtml(rating)}</span>` : '',
            chBadge ? `<span class="similar-chip tnum">${store.escapeHtml(chBadge)}</span>` : '',
            statusLabel && statusLabel !== chBadge ? `<span class="similar-chip">${store.escapeHtml(statusLabel)}</span>` : '',
        ].filter(Boolean).join('');

        const pop = document.createElement('div');
        pop.className = 'similar-popover';
        pop.setAttribute('role', 'dialog');
        pop.setAttribute('aria-label', `Preview of ${String(item.title || 'series')}`);
        pop.innerHTML = `
          <div class="similar-popover-head">
            ${cover
                ? `<img class="similar-popover-cover" src="${store.escapeHtml(cover)}" alt="" referrerpolicy="no-referrer"/>`
                : `<div class="similar-popover-cover"></div>`}
            <div class="similar-popover-meta">
              <div class="similar-popover-title">${title}</div>
              <div class="similar-popover-chips">${metaChips}</div>
            </div>
          </div>
          ${synopsis ? `<p class="similar-popover-synopsis">${store.escapeHtml(synopsis)}</p>` : ''}
          ${tags.length > 0 ? `<div class="similar-popover-tags">${tags.map((t) => `<span class="similar-tag">${store.escapeHtml(t)}</span>`).join('')}</div>` : ''}
          <a class="btn-primary similar-popover-cta" href="${ctaHref}">${ctaLabel}</a>
        `;

        pop.addEventListener('mouseenter', () => {
            if (similarCloseTimer) {
                clearTimeout(similarCloseTimer);
                similarCloseTimer = null;
            }
        });
        pop.addEventListener('mouseleave', scheduleCloseSimilarPopover);
        pop.addEventListener('keydown', (ev) => {
            if (ev.key === 'Escape') {
                ev.preventDefault();
                closeSimilarPopover(true);
            }
        });

        const host = document.body || container;
        host.appendChild(pop);
        similarPopoverEl = pop;

        const rect = typeof anchorEl.getBoundingClientRect === 'function'
            ? anchorEl.getBoundingClientRect()
            : { left: 16, top: 16, right: 160, bottom: 240, width: 144, height: 224 };
        const vw = Number(globalThis.innerWidth) || 1280;
        const vh = Number(globalThis.innerHeight) || 720;
        const popW = Number(pop.offsetWidth) || 320;
        const popH = Number(pop.offsetHeight) || 260;
        const pad = 12;

        let left = rect.left + (rect.width - popW) / 2;
        left = Math.max(pad, Math.min(left, vw - popW - pad));
        let top = rect.bottom + 8;
        if (top + popH > vh - pad) {
            const above = rect.top - popH - 8;
            top = above >= pad ? above : Math.max(pad, vh - popH - pad);
        }
        pop.style.left = `${Math.round(left)}px`;
        pop.style.top = `${Math.round(top)}px`;
    }

    function renderSimilarSection() {
        const slot = container.querySelector('#manga-similar-section');
        if (!slot) return;
        if (!canLoadSimilar()) {
            closeSimilarPopover(false);
            slot.hidden = true;
            slot.innerHTML = '';
            return;
        }
        if (similarLoading) {
            slot.hidden = false;
            slot.innerHTML = `
              <div class="browse-group-head">
                <h2 class="more-group-label">Similar &amp; Related Works</h2>
              </div>
              <div class="similar-strip" aria-busy="true" aria-label="Loading similar works">
                ${Array.from({ length: 5 }, () => `<div class="similar-card similar-shimmer"><div class="similar-cover-wrap"></div><div class="similar-shimmer-line"></div></div>`).join('')}
              </div>`;
            return;
        }
        if (!similarItems.length) {
            closeSimilarPopover(false);
            slot.hidden = true;
            slot.innerHTML = '';
            return;
        }
        slot.hidden = false;
        slot.innerHTML = `
          <div class="browse-group-head">
            <h2 class="more-group-label">Similar &amp; Related Works</h2>
          </div>
          <div class="similar-strip" id="manga-similar-strip">
            ${similarItems.map((item, idx) => {
                const cover = safeSimilarCoverUrl(item.coverUrl);
                const title = store.escapeHtml(item.title || 'Untitled');
                const rating = formatSimilarRating(item.averageScore);
                const chBadge = formatSimilarChapterBadge(item);
                const inLib = Number(item.libraryMangaId) > 0;
                const href = inLib
                    ? `#manga/${encodeURIComponent(item.libraryMangaId)}`
                    : `#browse?q=${encodeURIComponent(String(item.title || '').trim())}`;
                return `
                  <a class="similar-card" href="${href}" data-similar-idx="${idx}" aria-label="${title}${rating ? `, ${store.escapeHtml(rating)}` : ''}${chBadge ? `, ${store.escapeHtml(chBadge)}` : ''}">
                    <div class="similar-cover-wrap">
                      ${cover
                          ? `<img class="similar-cover" src="${store.escapeHtml(cover)}" alt="" loading="lazy" referrerpolicy="no-referrer"/>`
                          : `<div class="similar-cover similar-cover-placeholder">No Cover</div>`}
                      ${rating ? `<span class="similar-badge-rating tnum">${store.escapeHtml(rating)}</span>` : ''}
                      ${inLib ? `<span class="similar-badge-lib">In Library</span>` : ''}
                      ${chBadge ? `<span class="similar-badge-ch tnum">${store.escapeHtml(chBadge)}</span>` : ''}
                    </div>
                    <div class="similar-title">${title}</div>
                  </a>`;
            }).join('')}
          </div>`;

        slot.querySelectorAll('[data-similar-idx]').forEach((card) => {
            const idx = Number(card.dataset.similarIdx);
            const item = similarItems[idx];
            if (!item) return;
            card.addEventListener('mouseenter', () => {
                clearSimilarTimers();
                similarOpenTimer = setTimeout(() => openSimilarPopover(item, card), 220);
            });
            card.addEventListener('mouseleave', () => {
                if (similarOpenTimer) {
                    clearTimeout(similarOpenTimer);
                    similarOpenTimer = null;
                }
                scheduleCloseSimilarPopover();
            });
            card.addEventListener('focusin', () => {
                clearSimilarTimers();
                openSimilarPopover(item, card);
            });
            card.addEventListener('focusout', (ev) => {
                if (similarPopoverEl && typeof similarPopoverEl.contains === 'function' && similarPopoverEl.contains(ev.relatedTarget)) {
                    return;
                }
                scheduleCloseSimilarPopover();
            });
            card.addEventListener('keydown', (ev) => {
                if (ev.key === 'Escape' && similarPopoverEl) {
                    ev.preventDefault();
                    closeSimilarPopover(true);
                }
            });
        });
    }

    async function hydrateSimilarWorks() {
        if (destroyed || similarFetched || !canLoadSimilar()) return;
        similarFetched = true;
        similarLoading = true;
        renderSimilarSection();
        try {
            const { anilistId } = extractTrackerIds(manga, trackers);
            const [res, libRes] = await Promise.all([
                similarBridge.lookup({ title: manga.title || '', anilistId }).catch(() => null),
                api.getLibrary().catch(() => []),
            ]);
            if (destroyed || !canLoadSimilar()) return;
            const rawItems = res?.ok && Array.isArray(res.items) ? res.items : [];
            if (rawItems.length === 0) {
                similarItems = [];
                return;
            }
            const rawLib = Array.isArray(libRes) ? libRes : (libRes?.nodes || []);
            const vaultSafeLib = filterMangasByVault(rawLib, { ...vaultState, isUnlocked: false });
            similarItems = matchSimilarWithLibrary(rawItems, vaultSafeLib);
        } catch {
            similarItems = [];
        } finally {
            similarLoading = false;
            if (!destroyed) renderSimilarSection();
        }
    }

    function getMangaKey() {
        return `${manga?.sourceId || ''}|${manga?.url || ''}`;
    }

    async function refreshDriveBackups() {
        if (!manga || destroyed) return;
        // A linked source keeps its own Drive copies, under its own address.
        const titles = [manga, ...linked.map((item) => item.manga).filter(Boolean)];
        const [sRes, ...backups] = await Promise.all([
            syncBridge.getStatus().catch(() => null),
            ...titles.map((m) => driveBridge
                .getMangaBackups(`${m.sourceId || ''}|${m.url || ''}`, m.title || '')
                .catch(() => null)),
        ]);
        if (destroyed) return;
        if (sRes) syncStatus = sRes;
        const nextMap = new Map();
        for (let i = 0; i < titles.length; i += 1) {
            const dRes = backups[i];
            if (!dRes?.ok || !Array.isArray(dRes.chapters)) continue;
            for (const [chId, entry] of await buildDriveBackupMap(titles[i], dRes.chapters)) {
                nextMap.set(chId, entry);
            }
            if (destroyed) return;
        }
        driveBackupMap = nextMap;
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

    async function runManualTagsFetch() {
        if (!manga || isFetchingTags || destroyed) return;
        isFetchingTags = true;
        renderTagsSection();
        try {
            const { anilistId, malId, muId } = extractTrackerIds(manga, trackers);
            const res = await tagsBridge.lookup({
                title: manga.title || '',
                anilistId,
                malId,
                muId,
            });
            if (destroyed) return;
            if (!res?.ok) {
                throw new Error(res?.error || 'Could not reach tag lookup bridge.');
            }
            const tags = Array.isArray(res.tags) ? res.tags : [];
            const sources = Array.isArray(res.sources) ? res.sources : [];
            if (tags.length === 0) {
                store.showToast('No matching tags found on AniList, MangaUpdates, or MyAnimeList.', 'info');
                return;
            }
            const saved = await api.setMangaTrackerTags(mangaId, {
                tags,
                sources,
                updatedAt: Date.now(),
            });
            const existingMeta = Array.isArray(manga.meta)
                ? manga.meta.filter((m) => m?.key !== TRACKER_TAGS_META_KEY)
                : [];
            manga.meta = [
                ...existingMeta,
                { key: TRACKER_TAGS_META_KEY, value: JSON.stringify(saved) },
            ];
            const srcText = saved.sources.length > 0 ? ` from ${saved.sources.join(', ')}` : '';
            store.showToast(`Updated ${saved.tags.length} tag${saved.tags.length === 1 ? '' : 's'}${srcText}.`, 'success');
        } catch (err) {
            if (!destroyed) {
                store.showToast(err?.message || 'Tag lookup failed.', 'error');
            }
        } finally {
            isFetchingTags = false;
            if (!destroyed) renderTagsSection();
        }
    }

    function renderTagsSection() {
        const slot = container.querySelector('#manga-tags-slot');
        if (!slot || !manga) return;
        const genres = Array.isArray(manga.genre) ? manga.genre : [];
        const trackerMeta = trackerTagsFromMeta(manga.meta);
        const genreKeys = new Set(genres.map((g) => String(g || '').trim().toLowerCase()));
        const extraTags = trackerMeta.tags.filter((t) => !genreKeys.has(t.toLowerCase()));
        const sourceNote = trackerMeta.sources.length > 0
            ? `<span class="tracker-tags-source">${store.escapeHtml(trackerMeta.sources.join(' · '))}</span>`
            : '';

        const genrePills = genres.slice(0, 12).map((g) => {
            const label = store.escapeHtml(g);
            return `<a class="chip detail-genre is-clickable" href="#home?tag=${encodeURIComponent(g)}" title="Filter library by ${label}">${label}</a>`;
        }).join('');

        const trackerPills = extraTags.slice(0, 24).map((t) => {
            const label = store.escapeHtml(t);
            return `<a class="chip detail-genre is-tracker-tag is-clickable" href="#home?tag=${encodeURIComponent(t)}" title="Filter library by ${label}">${label}</a>`;
        }).join('');

        slot.innerHTML = `
          ${(genrePills || trackerPills) ? `<div class="chip-row detail-genres">${genrePills}${trackerPills}</div>` : ''}
          <div class="tracker-tags-meta">
            <button type="button" class="btn-ghost browse-head-action tags-fetch-btn" id="tags-fetch-btn"${isFetchingTags ? ' disabled' : ''}>
              ${isFetchingTags ? 'Fetching tags...' : 'Fetch Tags'}
            </button>
            ${sourceNote}
          </div>
        `;

        slot.querySelector('#tags-fetch-btn')?.addEventListener('click', () => {
            void runManualTagsFetch();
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
        work = workFromMeta(manga?.meta);
        categories = Array.isArray(cRes) ? cRes : (cRes?.nodes || []);
        trackers = Array.isArray(tRes) ? tRes : [];
        if (vRes?.vault) vaultState = vRes.vault;

        if (manga && !isMangaHiddenByVault(manga, vaultState) && (manga.initialized === false || getChapters(manga).length === 0)) {
            try {
                const refreshed = await api.refreshManga(mangaId);
                if (!destroyed && refreshed) {
                    manga = refreshed;
                    groupChoice = choiceFromMeta(manga.meta);
                    work = workFromMeta(manga.meta);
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

    function entryKey(entry) {
        return sourceKey(entry?.sourceId, entry?.url);
    }

    function ownEntry() {
        return { sourceId: String(manga?.sourceId ?? ''), url: String(manga?.url ?? ''), title: manga?.title || '' };
    }

    /** The backups saved for this title. A note written for another entry does not apply to this one. */
    function backupEntries() {
        if (!isLinked(work)) return [];
        return entryKey(work.sources[0]) === entryKey(ownEntry()) ? work.sources.slice(1) : [];
    }

    /** The saved links when they are this entry's own; otherwise the note without them. */
    function ownWork() {
        if (!work) return null;
        return backupEntries().length > 0 ? work : { ...work, sources: [] };
    }

    function linkedMangas() {
        return linked.map((item) => item.manga).filter(Boolean);
    }

    /** Every chapter of the title, on all of its sources. */
    function allChapters() {
        return [manga, ...linkedMangas()].flatMap((m) => getChapters(m));
    }

    function findChapter(chapterId) {
        const id = Number(chapterId);
        return allChapters().find((c) => Number(c.id) === id) || null;
    }

    // A backup's chapters carry which entry they belong to and its place in the list, so a row can
    // open, download or mark the right copy.
    function tagLinkedChapters() {
        linked.forEach((item, i) => {
            for (const ch of item.manga ? getChapters(item.manga) : []) {
                ch.linkedMangaId = Number(item.manga.id);
                ch.linkedRank = i + 1;
            }
        });
    }

    let installedSources = null;
    async function getInstalledSources() {
        if (!installedSources) {
            const res = await api.getSources();
            installedSources = Array.isArray(res) ? res : (res?.nodes || []);
        }
        return installedSources;
    }

    // Loads one backup. With `online` off only what the engine already holds is read, which is quick;
    // a backup this PC has not seen, or has no chapters for, is then left `pending` for a second pass
    // that asks its source.
    async function loadLinkedSource(entry, { refresh = false, online = true } = {}) {
        try {
            let found = await api.resolveLinkedManga(entry, {
                searchTitle: online ? (entry.title || manga?.title || '') : '',
            });
            const empty = Boolean(found) && getChapters(found).length === 0;
            if (found && online && (refresh || empty)) {
                try {
                    found = (await api.refreshManga(found.id)) || found;
                    linkedCheckedAt.set(Number(found.id), Date.now());
                } catch {
                    // The chapters the engine already has stay listed.
                }
            }
            return { entry, manga: found, status: found ? 'ready' : 'missing', pending: !online && (!found || empty) };
        } catch {
            return { entry, manga: null, status: 'error', pending: !online };
        }
    }

    async function loadLinkedSources(options = {}) {
        const loaded = await Promise.all(backupEntries().map((entry) => loadLinkedSource(entry, options)));
        if (destroyed) return;
        linked = loaded;
        tagLinkedChapters();
        if (linked.some((item) => !item.manga && !item.pending)) {
            // Tells a backup whose source is not installed here from one that could not be found.
            await getInstalledSources().catch(() => []);
        }
    }

    // The second pass for backups the engine did not have: their source is asked for them. It runs
    // after the page is drawn, so a slow or missing source never holds the page back.
    async function completeLinkedSources() {
        const pending = linked.filter((item) => item.pending);
        if (pending.length === 0) return;
        await Promise.all(pending.map(async (item) => {
            const loaded = await loadLinkedSource(item.entry);
            const at = linked.indexOf(item);
            if (at >= 0) linked[at] = loaded;
        }));
        if (destroyed) return;
        tagLinkedChapters();
        if (linked.some((item) => !item.manga)) {
            await getInstalledSources().catch(() => []);
        }
        await markOtherUploadsOfReadChapters();
        if (destroyed) return;
        render();
        void refreshDriveBackups();
    }

    // One row per chapter: several groups' uploads of the same chapter are folded into one, and so are
    // the copies of a chapter on the title's other sources.
    function getArrangement() {
        const own = arrangeChapters(getChapters(manga), groupChoice);
        const backups = linkedMangas();
        if (backups.length === 0) {
            return { ...own, linked: false, orderById: null, copySets: [] };
        }
        const everyUpload = groupChoice === SHOW_EVERY_UPLOAD;
        const parts = [
            everyUpload ? arrangeChapters(getChapters(manga), BEST_AVAILABLE) : own,
            ...backups.map((m) => arrangeChapters(getChapters(m), BEST_AVAILABLE)),
        ];
        const merged = mergeLinkedChapters(
            parts.map((part) => ({ chapters: part.shown, uploadsByShownId: part.uploadsByShownId })),
        );
        if (!everyUpload) {
            return {
                ...own,
                linked: true,
                shown: merged.shown,
                uploadsByShownId: merged.copiesByShownId,
                orderById: merged.orderById,
                copySets: [...merged.copiesByShownId.values()],
            };
        }
        // "Every upload" lists each copy as its own row, in the place of the chapter it is a copy of.
        const shown = [];
        const orderById = new Map();
        for (const row of merged.shown) {
            const copies = merged.copiesByShownId.get(Number(row.id)) || [row];
            copies.forEach((copy, i) => {
                shown.push(copy);
                orderById.set(Number(copy.id), merged.orderById.get(Number(row.id)) + (i / (copies.length + 1)));
            });
        }
        return { ...own, linked: true, shown, uploadsByShownId: new Map(), orderById, copySets: [] };
    }

    /** Reading order of the listed chapters, oldest first: the merged order when sources are linked. */
    function orderOf(arrangement) {
        return (ch) => (arrangement.orderById
            ? (arrangement.orderById.get(Number(ch.id)) ?? 0)
            : (Number(ch.sourceOrder) || 0));
    }

    /** The other uploads and linked-source copies the row of `chapterId` stands for. */
    function otherCopiesOf(chapterId) {
        const id = Number(chapterId);
        const arrangement = getArrangement();
        if (arrangement.linked) {
            return (arrangement.uploadsByShownId.get(id) || []).filter((c) => Number(c.id) !== id);
        }
        return groupChoice === SHOW_EVERY_UPLOAD ? [] : otherUploadsOfSameChapter(getChapters(manga), id);
    }

    /** Where a chapter opens: in the entry that holds it, as part of this title when it is a copy. */
    function readerHash(chapterId) {
        const owner = Number(findChapter(chapterId)?.linkedMangaId) || mangaId;
        return `#reader/${owner}/${chapterId}${linkedMangas().length > 0 ? `?work=${mangaId}` : ''}`;
    }

    // Every copy of a chapter agrees on what was read: a chapter finished on one source is finished
    // on the others, so switching source never brings a read chapter back as unread.
    async function mirrorLinkedProgress() {
        const { copySets } = getArrangement();
        if (copySets.length === 0) return;
        const plan = progressMirrorPlan(copySets);
        try {
            if (plan.read.length > 0) {
                await api.updateChapters(plan.read.map((c) => Number(c.id)), { isRead: true });
                for (const c of plan.read) c.isRead = true;
            }
            if (plan.bookmark.length > 0) {
                await api.updateChapters(plan.bookmark.map((c) => Number(c.id)), { isBookmarked: true });
                for (const c of plan.bookmark) c.isBookmarked = true;
            }
            for (const { chapter, lastPageRead } of plan.pages) {
                await api.updateChapter(Number(chapter.id), { lastPageRead });
                chapter.lastPageRead = lastPageRead;
            }
        } catch {
            // The copies are brought into step on a later visit.
        }
    }

    // A chapter read in one group's upload is finished, so the other groups' uploads of it are marked
    // read too. Otherwise the uploads folded away keep counting as unread.
    async function markOtherUploadsOfReadChapters() {
        if (!manga || groupChoice === SHOW_EVERY_UPLOAD) return;
        const unread = [manga, ...linkedMangas()].flatMap((m) => unreadUploadsOfReadChapters(getChapters(m)));
        if (unread.length > 0) {
            try {
                await api.updateChapters(unread.map((c) => Number(c.id)), { isRead: true });
                for (const c of unread) c.isRead = true;
            } catch {
                // The list still shows each chapter once; the hidden uploads are marked on a later visit.
            }
        }
        await mirrorLinkedProgress();
    }

    // With "Check all linked sources" on, the backups are checked for new chapters in the background.
    async function recheckLinkedSources() {
        if (!ownWork()?.checkAllSources) return;
        const due = linked.filter((item) => item.manga
            && Date.now() - (linkedCheckedAt.get(Number(item.manga.id)) || 0) > LINKED_RECHECK_MS);
        if (due.length === 0) return;
        let changed = false;
        await Promise.all(due.map(async (item) => {
            linkedCheckedAt.set(Number(item.manga.id), Date.now());
            try {
                const fresh = await api.refreshManga(item.manga.id);
                if (fresh && linked.includes(item)) {
                    item.manga = fresh;
                    changed = true;
                }
            } catch {
                // The chapters already known stay listed.
            }
        }));
        if (destroyed || !changed) return;
        tagLinkedChapters();
        await markOtherUploadsOfReadChapters();
        if (!destroyed) render();
    }

    if (manga && !isMangaHiddenByVault(manga, vaultState)) {
        await loadLinkedSources({ online: false });
        if (destroyed) return () => {};
    }
    await markOtherUploadsOfReadChapters();
    if (destroyed) return () => {};

    function isHideDecimals() {
        return Boolean(manga && store.isDecimalChaptersHidden(manga.id));
    }

    function getFilteredChapters() {
        const arrangement = getArrangement();
        const order = orderOf(arrangement);
        const hideDecimals = isHideDecimals();
        const list = arrangement.shown.filter((ch) => {
            if (hideDecimals && isDecimalChapter(ch)) return false;
            if (chapterFilter === 'unread') return !ch.isRead;
            if (chapterFilter === 'downloaded') return Boolean(ch.isDownloaded);
            if (chapterFilter === 'bookmarked') return Boolean(ch.isBookmarked);
            if (chapterFilter === 'drive') return driveBackupMap.has(Number(ch.id));
            return true;
        });
        list.sort((a, b) => (sortNewestFirst ? order(b) - order(a) : order(a) - order(b)));
        return list;
    }

    function getChapterPair() {
        const arrangement = getArrangement();
        const order = orderOf(arrangement);
        const hideDecimals = isHideDecimals();
        const all = [...arrangement.shown]
            .filter((ch) => !(hideDecimals && isDecimalChapter(ch)))
            .sort((a, b) => order(a) - order(b));
        return selectResumeAndNextChapters(all);
    }

    /** How many listed chapters have a copy in Google Drive. */
    function driveRowCount() {
        return getArrangement().shown.filter((ch) => driveBackupMap.has(Number(ch.id))).length;
    }

    function renderChapterList() {
        const listEl = container.querySelector('#manga-chapter-list');
        if (!listEl) return;
        const list = getFilteredChapters();
        const arrangement = getArrangement();
        const uploadsByShownId = arrangement.uploadsByShownId;
        // With several sources, each row says which one its chapter is read from.
        const sourceNames = arrangement.linked
            ? [manga, ...linked.map((item) => item.manga)].map((m) => sourceNameOf(m))
            : [];
        const uploadsTitle = arrangement.linked
            ? 'Other copies of this chapter'
            : "Other groups' uploads of this chapter";
        const uploadsWord = (n) => (arrangement.linked
            ? (n === 1 ? 'copy' : 'copies')
            : (n === 1 ? 'upload' : 'uploads'));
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
            const sourceName = sourceNames[Number(ch.linkedRank) || 0] || '';
            if (sourceName) metaParts.push(sourceName);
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
                    ${ch.isDownloaded ? `<span class="chapter-state-icon is-local" data-local-badge="${ch.id}" title="Downloaded to this PC" aria-label="Downloaded to this PC" role="img">${CHECK_ICON}</span>` : ''}
                    ${driveEntry ? `<span class="chapter-state-icon is-drive" data-drive-badge="${ch.id}" title="In Google Drive" aria-label="In Google Drive" role="img">${DRIVE_ICON}</span>` : ''}
                    ${otherUploads > 0 ? `<button type="button" class="chapter-uploads-btn tnum" data-stop-row="1" data-chapter-uploads="${ch.id}" title="${uploadsTitle}" aria-label="${otherUploads} more ${uploadsWord(otherUploads)} of this chapter">+${otherUploads}</button>` : ''}
                  </div>
                  <div class="tnum" style="font-size:12px;color:var(--ink-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">
                    ${store.escapeHtml(metaParts.join(' · '))}${pageProgress ? `${metaParts.length ? ' · ' : ''}${store.escapeHtml(pageProgress)}` : ''}
                  </div>
                </div>
                <div style="flex:0 0 auto;display:flex;align-items:center;gap:4px;" data-stop-row="1">
                  ${canBackupToDrive ? `<button type="button" class="btn-ghost chapter-drive-btn" data-backup-drive="${ch.id}" title="Back up chapter to Google Drive">Back up to Drive</button>` : ''}
                  <button type="button" class="btn-ghost" data-toggle-read="${ch.id}" title="${ch.isRead ? 'Mark unread' : 'Mark read'}" aria-label="${ch.isRead ? 'Mark unread' : 'Mark read'}" style="width:34px;height:34px;padding:0;display:inline-flex;align-items:center;justify-content:center;color:${ch.isRead ? 'var(--primary)' : 'inherit'};">${CHECK_ICON}</button>
                  <button type="button" class="btn-ghost" data-toggle-bookmark="${ch.id}" title="${ch.isBookmarked ? 'Remove bookmark' : 'Bookmark'}" aria-label="${ch.isBookmarked ? 'Remove bookmark' : 'Bookmark'}" style="width:34px;height:34px;padding:0;display:inline-flex;align-items:center;justify-content:center;color:${ch.isBookmarked ? 'var(--primary)' : 'inherit'};">${ch.isBookmarked ? BOOKMARK_FILLED_ICON : BOOKMARK_ICON}</button>
                  <button type="button" class="btn-ghost" data-toggle-dl="${ch.id}" title="${ch.isDownloaded ? 'Delete download' : 'Download'}" aria-label="${ch.isDownloaded ? 'Delete download' : 'Download'}" style="width:34px;height:34px;padding:0;display:inline-flex;align-items:center;justify-content:center;color:${ch.isDownloaded ? 'var(--tertiary)' : 'inherit'};">${ch.isDownloaded ? TRASH_ICON : DOWNLOAD_ICON}</button>
                </div>
              </div>`;
        }).join('');

        const driveChip = container.querySelector('#manga-ch-filters [data-cf="drive"]');
        if (driveChip) {
            const inDrive = driveRowCount();
            driveChip.textContent = inDrive > 0 ? `In Drive (${inDrive})` : 'In Drive';
        }

        listEl.querySelectorAll('[data-chapter-row]').forEach((row) => {
            row.addEventListener('click', (e) => {
                if (e.target.closest('[data-stop-row]')) return;
                store.navigate(readerHash(row.dataset.chapterRow));
            });
        });

        listEl.querySelectorAll('[data-chapter-uploads]').forEach((btn) => {
            btn.addEventListener('click', () => openChapterUploadsModal(Number(btn.dataset.chapterUploads)));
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
                const ch = findChapter(chId);
                if (!ch) return;
                try {
                    // A row standing for several uploads or copies of one chapter marks all of them.
                    const next = !ch.isRead;
                    const others = otherCopiesOf(chId).filter((c) => Boolean(c.isRead) !== next);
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
                const ch = findChapter(chId);
                if (!ch) return;
                try {
                    const next = !ch.isBookmarked;
                    // The copies on the title's other sources follow, so the bookmark stays on the row
                    // whichever copy is listed.
                    const others = getArrangement().linked
                        ? otherCopiesOf(chId).filter((c) => Boolean(c.isBookmarked) !== next)
                        : [];
                    if (others.length > 0) {
                        await api.updateChapters([chId, ...others.map((c) => Number(c.id))], { isBookmarked: next });
                    } else {
                        await api.updateChapter(chId, { isBookmarked: next });
                    }
                    ch.isBookmarked = next;
                    for (const c of others) c.isBookmarked = next;
                    renderChapterList();
                } catch (err) {
                    store.showToast(err?.message || 'Could not update bookmark.', 'error');
                }
            });
        });

        listEl.querySelectorAll('[data-toggle-dl]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                const chId = Number(btn.dataset.toggleDl);
                const ch = findChapter(chId);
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
        const arrangement = getArrangement();
        const uploads = arrangement.uploadsByShownId.get(shownId) || [];
        if (uploads.length === 0) return;
        const sourceNames = [manga, ...linked.map((item) => item.manga)].map((m) => sourceNameOf(m));
        const copyName = (ch) => {
            const group = String(ch.scanlator || '').trim();
            if (!arrangement.linked) return group || 'Unknown group';
            const source = sourceNames[Number(ch.linkedRank) || 0] || 'Source';
            return group ? `${source} · ${group}` : source;
        };
        const first = uploads[0];
        const heading = first.name
            || (first.chapterNumber > 0 ? `Chapter ${store.formatChapterNum(first.chapterNumber)}` : 'Chapter');
        store.openModal(`
          <h2 style="margin:0 0 4px;font-size:18px;font-weight:600;">${arrangement.linked ? 'Copies of This Chapter' : 'Uploads of This Chapter'}</h2>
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
                    <span class="chapter-group-option-name">${store.escapeHtml(copyName(ch))}</span>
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
                    store.navigate(readerHash(btn.dataset.openUpload));
                });
            });
        });
    }

    function openCategoryPickerModal({ mode = 'edit' } = {}) {
        const isAdd = mode === 'add';
        const titleText = isAdd ? 'Choose Category to Add to Library' : 'Set Categories';
        const submitLabel = isAdd ? 'Add to Library' : 'Save';
        const helperText = isAdd
            ? 'Select at least one category to add to library'
            : 'Select at least one category';
        const selectedCatIds = new Set(
            (manga.categories?.nodes || manga.categories || [])
                .map((c) => Number(c.id))
                .filter((cid) => Number.isFinite(cid) && cid > 0),
        );

        const renderPicker = () => {
            const customCats = filterCategoriesByVault(categories, vaultState).filter((c) => Number(c.id) > 0);
            const hasSelection = hasRequiredCategorySelection([...selectedCatIds]);
            store.openModal(`
              <h2 style="margin:0 0 12px;font-size:18px;font-weight:600;">${store.escapeHtml(titleText)}</h2>
              <form id="cat-assign-form" style="display:flex;flex-direction:column;gap:10px;">
                <div class="cat-picker-list" style="display:flex;flex-direction:column;gap:4px;max-height:42vh;overflow-y:auto;">
                  ${customCats.length === 0
                      ? `<p style="margin:0;font-size:13px;color:var(--ink-muted);">No custom categories yet. Create one below.</p>`
                      : customCats.map((c) => `
                        <label style="display:flex;align-items:center;gap:10px;padding:6px 4px;cursor:pointer;font-size:14px;">
                          <input type="checkbox" name="catIds" value="${c.id}"${selectedCatIds.has(Number(c.id)) ? ' checked' : ''}/>
                          <span>${store.escapeHtml(c.name || 'Shelf')}</span>
                        </label>`).join('')}
                </div>
                <div class="cat-create-row">
                  <input id="cat-new-name" class="input-field" type="text" maxlength="60" placeholder="+ Create new category" aria-label="New category name"/>
                  <button type="button" class="btn-secondary" id="cat-new-add">Add</button>
                </div>
                <p class="cat-picker-helper" id="cat-picker-helper"${hasSelection ? ' hidden' : ''}>${store.escapeHtml(helperText)}</p>
                <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:4px;">
                  <button type="button" class="btn-secondary" id="cat-modal-close">Cancel</button>
                  <button type="submit" class="btn-primary" id="cat-modal-submit"${hasSelection ? '' : ' disabled'}>${store.escapeHtml(submitLabel)}</button>
                </div>
              </form>
            `, (modal) => {
                const syncValid = () => {
                    const checked = Array.from(modal.querySelectorAll('input[name="catIds"]:checked'))
                        .map((el) => Number(el.value));
                    selectedCatIds.clear();
                    for (const cid of checked) {
                        if (Number.isFinite(cid) && cid > 0) selectedCatIds.add(cid);
                    }
                    const valid = hasRequiredCategorySelection(checked);
                    const submitBtn = modal.querySelector('#cat-modal-submit');
                    const helper = modal.querySelector('#cat-picker-helper');
                    if (submitBtn) submitBtn.disabled = !valid;
                    if (helper) helper.hidden = valid;
                };
                modal.querySelectorAll('input[name="catIds"]').forEach((el) => {
                    el.addEventListener('change', syncValid);
                });
                const createNewCat = async () => {
                    const input = modal.querySelector('#cat-new-name');
                    const addBtn = modal.querySelector('#cat-new-add');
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
                        selectedCatIds.add(Number(created.id));
                        store.showToast(`Created "${created.name || name}".`, 'success');
                        renderPicker();
                    } catch (err) {
                        store.showToast(err?.message || 'Could not create category.', 'error');
                        if (addBtn) addBtn.disabled = false;
                    }
                };
                modal.querySelector('#cat-new-add')?.addEventListener('click', () => { void createNewCat(); });
                modal.querySelector('#cat-new-name')?.addEventListener('keydown', (ev) => {
                    if (ev.key === 'Enter') {
                        ev.preventDefault();
                        void createNewCat();
                    }
                });
                modal.querySelector('#cat-modal-close')?.addEventListener('click', () => store.closeModal());
                modal.querySelector('#cat-assign-form')?.addEventListener('submit', async (ev) => {
                    ev.preventDefault();
                    const allowedCatIds = new Set(
                        filterCategoriesByVault(categories, vaultState)
                            .map((c) => Number(c.id))
                            .filter((cid) => Number.isFinite(cid) && cid > 0),
                    );
                    const ids = Array.from(modal.querySelectorAll('input[name="catIds"]:checked'))
                        .map((el) => Number(el.value))
                        .filter((cid) => Number.isFinite(cid) && cid > 0 && allowedCatIds.has(cid));
                    if (!hasRequiredCategorySelection(ids)) {
                        syncValid();
                        return;
                    }
                    const submitBtn = modal.querySelector('#cat-modal-submit');
                    if (submitBtn) submitBtn.disabled = true;
                    try {
                        // Assign categories BEFORE setting inLibrary: true so an uncategorized entry is never created.
                        const updated = await api.setMangaCategories(mangaId, ids);
                        if (updated?.categories) manga.categories = updated.categories;
                        if (isAdd) {
                            await api.updateManga(mangaId, { inLibrary: true });
                            manga.inLibrary = true;
                            store.closeModal();
                            store.showToast('Added to library.', 'success');
                            triggerBackgroundScoreFetchOnAdd(manga, ids);
                            render();
                        } else {
                            store.closeModal();
                            store.showToast('Shelves updated.', 'success');
                        }
                    } catch (err) {
                        store.showToast(err?.message || (isAdd ? 'Could not add to library.' : 'Could not update shelves.'), 'error');
                        if (submitBtn) submitBtn.disabled = false;
                    }
                });
            });
        };

        renderPicker();
    }

    function openCategoriesModal() {
        openCategoryPickerModal({ mode: 'edit' });
    }

    async function markAllChaptersRead() {
        const ids = allChapters().filter((c) => !c.isRead).map((c) => Number(c.id));
        if (ids.length === 0) return;
        try {
            await api.updateChapters(ids, { isRead: true });
            for (const c of allChapters()) {
                c.isRead = true;
            }
            store.showToast('Marked all chapters read.', 'success');
            render();
        } catch (err) {
            store.showToast(err?.message || 'Could not update chapters.', 'error');
        }
    }

    // ---- Sources: the same series on other sources, linked into this title ----

    function chapterCountText(title) {
        const count = arrangeChapters(getChapters(title), BEST_AVAILABLE).shown.length;
        return `${count} chapter${count === 1 ? '' : 's'}`;
    }

    /** The title's sources in order, the title's own entry first, as rows for the page and the dialog. */
    function sourceRows() {
        const own = { name: sourceNameOf(manga) || 'Source', detail: chapterCountText(manga), ready: true };
        return [own, ...linked.map((item) => {
            if (item.manga) {
                return {
                    name: sourceNameOf(item.manga) || 'Source',
                    detail: item.pending ? 'Loading chapters...' : chapterCountText(item.manga),
                    ready: true,
                };
            }
            if (item.pending) {
                return { name: item.entry.title || 'Linked source', detail: 'Looking for it on its source...', ready: true };
            }
            const installed = (installedSources || []).find((s) => String(s.id) === item.entry.sourceId);
            if (!installed && installedSources) {
                return {
                    name: item.entry.title || 'Source not installed',
                    detail: 'Its source is not installed on this PC. Install the extension under Browse.',
                    ready: false,
                };
            }
            return {
                name: installed?.name || installed?.displayName || 'Source',
                detail: item.status === 'error'
                    ? 'Could not be loaded. Check the connection, then retry.'
                    : 'Not found on this PC yet.',
                ready: false,
            };
        })];
    }

    function sourceRowHtml(row, index, actionsHtml = '') {
        return `
          <div class="browse-row source-row${row.ready ? '' : ' is-missing'}" data-source-row="${index}">
            <span class="source-rank tnum" aria-hidden="true">${index + 1}</span>
            <div class="browse-row-text">
              <div class="browse-row-title-line">
                <span class="browse-row-title">${store.escapeHtml(row.name)}</span>
                <span class="browse-row-flag">${index === 0 ? 'Primary' : `Backup ${index}`}</span>
              </div>
              <div class="browse-row-meta">${store.escapeHtml(row.detail)}</div>
            </div>
            ${actionsHtml ? `<div class="browse-row-actions">${actionsHtml}</div>` : ''}
          </div>`;
    }

    function renderSourcesSection() {
        const slot = container.querySelector('#manga-sources-section');
        if (!slot || !manga) return;
        // Links belong to a library title: they are saved with it and synced with it.
        if (!manga.inLibrary) {
            slot.hidden = true;
            slot.innerHTML = '';
            return;
        }
        slot.hidden = false;
        const rows = sourceRows();
        const isLinkedTitle = rows.length > 1;
        const retryHtml = (i) => (rows[i].ready
            ? ''
            : `<button type="button" class="btn-secondary" data-retry-source="${i}">Retry</button>`);

        slot.innerHTML = `
          <div class="browse-group-head">
            <h2 class="more-group-label">Sources${isLinkedTitle ? ` <span class="tnum browse-count">${rows.length}</span>` : ''}</h2>
            ${isLinkedTitle ? `
              <div class="detail-head-actions">
                <button type="button" class="btn-ghost browse-head-action" id="sources-manage-btn">Manage</button>
                <button type="button" class="btn-ghost browse-head-action" id="sources-add-btn">Add Source</button>
                <button type="button" class="btn-ghost browse-head-action" id="sources-migrate-btn">Migrate</button>
              </div>` : ''}
          </div>
          <div class="settings-group source-list">
            ${isLinkedTitle
                ? rows.map((row, i) => sourceRowHtml(row, i, retryHtml(i))).join('')
                : `<div class="browse-row source-row">
                    <div class="browse-row-text">
                      <div class="browse-row-title">${store.escapeHtml(rows[0].name)}</div>
                      <div class="browse-row-meta">Add the same series from another source to fill in missing chapters, or migrate to replace this source.</div>
                    </div>
                    <div class="browse-row-actions">
                      <button type="button" class="btn-secondary" id="sources-add-btn">Add Source</button>
                      <button type="button" class="btn-secondary" id="sources-migrate-btn">Migrate</button>
                    </div>
                  </div>`}
          </div>
        `;

        slot.querySelector('#sources-manage-btn')?.addEventListener('click', openManageSourcesModal);
        slot.querySelector('#sources-add-btn')?.addEventListener('click', () => openFindSourceModal('link'));
        slot.querySelector('#sources-migrate-btn')?.addEventListener('click', () => openFindSourceModal('migrate'));
        slot.querySelectorAll('[data-retry-source]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                btn.disabled = true;
                btn.textContent = 'Retrying...';
                await retryLinkedSource(Number(btn.dataset.retrySource) - 1);
            });
        });
    }

    async function retryLinkedSource(linkedIndex) {
        const item = linked[linkedIndex];
        if (!item) return;
        installedSources = null;
        const loaded = await loadLinkedSource(item.entry);
        if (destroyed) return;
        if (linked[linkedIndex] === item) linked[linkedIndex] = loaded;
        tagLinkedChapters();
        await getInstalledSources().catch(() => []);
        if (destroyed) return;
        if (loaded.manga) {
            await markOtherUploadsOfReadChapters();
            if (destroyed) return;
            void refreshDriveBackups();
        } else {
            store.showToast('That source could not be loaded on this PC.', 'warning');
        }
        render();
    }

    async function saveWork(nextWork) {
        const note = serializeWork(nextWork);
        await api.setLinkedSources(mangaId, note);
        work = nextWork;
        const others = Array.isArray(manga.meta) ? manga.meta.filter((m) => m?.key !== LINKED_SOURCES_META_KEY) : [];
        manga.meta = [...others, { key: LINKED_SOURCES_META_KEY, value: note }];
    }

    // A title hidden in the Vault by itself, rather than through a shelf, is hidden by its address on
    // its source. The entry that replaces it has another address, so it would show in the library.
    function wouldLeaveVault(target) {
        const locked = { ...vaultState, isUnlocked: false };
        if (!isMangaHiddenByVault(manga, locked)) return false;
        return !isMangaHiddenByVault({ ...target, categories: manga.categories }, locked);
    }

    function triggerBackgroundScoreFetchOnAdd(addedManga, selectedCategoryIds = []) {
        if (!addedManga || typeof addedManga !== 'object') return;
        if (getMangaReviewScores(addedManga)?.reviewFetched) return;
        void (async () => {
            const vRes = await vaultBridge.getStatus().catch(() => null);
            if (
                !vRes
                || vRes.ok === false
                || vRes.offline
                || vRes.visibilityVerified === false
                || vRes.vault?.visibilityVerified === false
                || !vRes.vault
            ) {
                return;
            }
            const latestVault = vRes.vault;
            const catIds = Array.isArray(selectedCategoryIds) ? selectedCategoryIds : [];
            const selectedCats = catIds
                .map((cid) => categories.find((c) => Number(c?.id) === Number(cid)))
                .filter(Boolean);
            const candidate = selectedCats.length > 0
                ? { ...addedManga, categories: selectedCats }
                : addedManga;
            const lockedVault = { ...latestVault, isUnlocked: false };
            if (isMangaHiddenByVault(candidate, lockedVault)) {
                return;
            }
            await fetchAndCacheMangaScores(addedManga, { includeReview: true, saveMeta: true });
        })().catch(() => {});
    }

    // Makes `target` the title's library entry: it joins the library with this entry's shelves and
    // tracking. Shelves and tracking are a convenience; the move goes on without them.
    async function carryLibraryEntry(target) {
        await api.updateManga(target.id, { inLibrary: true });
        const shelfIds = (manga.categories?.nodes || manga.categories || [])
            .map((c) => Number(c.id))
            .filter((id) => Number.isFinite(id) && id !== 0);
        if (shelfIds.length > 0) {
            await api.setMangaCategories(target.id, shelfIds).catch(() => null);
        }
        triggerBackgroundScoreFetchOnAdd(target, shelfIds);
        const tracked = new Set(getTrackRecords(target).map((rec) => Number(rec.trackerId)));
        for (const rec of getTrackRecords(manga)) {
            if (tracked.has(Number(rec.trackerId)) || !rec.remoteId) continue;
            await api.bindTrack(target.id, rec.trackerId, rec.remoteId).catch(() => null);
        }
    }

    /** Adds a search result as the title's last backup. Returns true when it was linked. */
    async function linkCandidateSource(candidate) {
        const entry = {
            sourceId: String(candidate?.sourceId ?? ''),
            url: String(candidate?.url ?? ''),
            title: candidate?.title || '',
        };
        const before = ownWork();
        const nextWork = linkSource(before, ownEntry(), entry, Date.now());
        if (!nextWork || nextWork === before) {
            store.showToast(
                backupEntries().length + 1 >= MAX_LINKED_SOURCES
                    ? `A title can have up to ${MAX_LINKED_SOURCES} sources.`
                    : 'That source is already linked to this title.',
                'info',
            );
            return false;
        }
        try {
            let full = null;
            try {
                full = await api.refreshManga(candidate.id);
            } catch {
                full = await api.getManga(candidate.id);
            }
            if (!full) throw new Error('Could not load that title.');
            if (isLinked(workFromMeta(full.meta))) {
                store.showToast('That title has linked sources of its own. Unlink them on its page first.', 'warning');
                return false;
            }
            await saveWork(nextWork);
            // It is read as part of this title now, so it no longer needs its own place in the library.
            if (full.inLibrary) {
                await api.updateManga(full.id, { inLibrary: false });
                full.inLibrary = false;
            }
            linkedCheckedAt.set(Number(full.id), Date.now());
            linked = [...linked, { entry: nextWork.sources[nextWork.sources.length - 1], manga: full, status: 'ready' }];
            tagLinkedChapters();
            await markOtherUploadsOfReadChapters();
            if (destroyed) return true;
            store.closeModal();
            store.showToast(`Linked ${sourceNameOf(full) || 'the source'}.`, 'success');
            render();
            void refreshDriveBackups();
            return true;
        } catch (err) {
            store.showToast(err?.message || 'Could not link that source.', 'error');
            return false;
        }
    }

    async function unlinkSourceAt(sourceIndex) {
        const before = ownWork();
        const entry = before?.sources?.[sourceIndex];
        if (!entry || sourceIndex === 0) return false;
        try {
            await saveWork(unlinkSource(before, entry, Date.now()));
        } catch (err) {
            store.showToast(err?.message || 'Could not unlink that source.', 'error');
            return false;
        }
        linked = linked.filter((item) => entryKey(item.entry) !== entryKey(entry));
        tagLinkedChapters();
        store.showToast('Source unlinked.', 'info');
        return true;
    }

    // The first source is the title's library entry. Moving a backup to the top therefore moves the
    // entry: the backup joins the library, and this entry leaves it but stays linked as a backup.
    async function promoteFirstSource(moved) {
        const item = linked.find((l) => entryKey(l.entry) === entryKey(moved.sources[0]));
        if (!item?.manga) {
            store.showToast('That source is not loaded on this PC yet, so it cannot be first.', 'warning');
            return false;
        }
        const target = item.manga;
        if (wouldLeaveVault(target)) {
            store.showToast('This title is hidden in the Vault on its own. Hide it through a shelf first, so it stays hidden after the move.', 'warning');
            return false;
        }
        await carryLibraryEntry(target);
        await api.setLinkedSources(target.id, serializeWork(moved));
        await api.setLinkedSources(mangaId, serializeWork(clearedWork(work, Date.now())));
        await api.updateManga(mangaId, { inLibrary: false });
        if (destroyed) return true;
        store.closeModal();
        store.showToast(`${sourceNameOf(target) || 'That source'} is now the first source.`, 'success');
        store.navigate(`#manga/${target.id}`);
        return true;
    }

    /** Moves a source up (-1) or down (+1). Returns 'moved', 'promoted' or '' when nothing changed. */
    async function moveSourceAt(sourceIndex, delta) {
        const before = ownWork();
        const moved = moveSource(before, sourceIndex, delta, Date.now());
        if (!moved || moved === before) return '';
        try {
            if (entryKey(moved.sources[0]) !== entryKey(ownEntry())) {
                return (await promoteFirstSource(moved)) ? 'promoted' : '';
            }
            await saveWork(moved);
        } catch (err) {
            store.showToast(err?.message || 'Could not reorder the sources.', 'error');
            return '';
        }
        const byKey = new Map(linked.map((item) => [entryKey(item.entry), item]));
        linked = moved.sources.slice(1)
            .map((entry) => byKey.get(entryKey(entry)) || { entry, manga: null, status: 'missing' });
        tagLinkedChapters();
        return 'moved';
    }

    function openManageSourcesModal() {
        const rows = sourceRows();
        if (rows.length < 2) return;
        const current = ownWork();
        store.openModal(`
          <h2 class="modal-title">Manage Sources</h2>
          <p class="source-dialog-note">Each chapter is read from the first source that has it. Move a source up to prefer it. The first source is the title's place in your library.</p>
          <div class="settings-group source-list">
            ${rows.map((row, i) => sourceRowHtml(row, i, `
              <button type="button" class="btn-ghost source-icon-btn" data-move-source="${i}" data-move-delta="-1" title="Move up" aria-label="Move ${store.escapeHtml(row.name)} up"${i === 0 ? ' disabled' : ''}>${MOVE_UP_ICON}</button>
              <button type="button" class="btn-ghost source-icon-btn" data-move-source="${i}" data-move-delta="1" title="Move down" aria-label="Move ${store.escapeHtml(row.name)} down"${i === rows.length - 1 ? ' disabled' : ''}>${MOVE_DOWN_ICON}</button>
              ${i > 0 ? `<button type="button" class="btn-ghost source-unlink-btn" data-unlink-source="${i}">Unlink</button>` : ''}
            `)).join('')}
          </div>
          <label class="source-option">
            <span class="source-option-text">
              <span class="source-option-name">Downloads</span>
              <span class="source-option-hint">Which source a batch of downloads comes from.</span>
            </span>
            <select id="sources-mode-select" class="search-input">
              <option value="${DOWNLOAD_MODE_PRIORITY}"${current?.downloadMode === DOWNLOAD_MODE_SPREAD ? '' : ' selected'}>Priority: first source that has it</option>
              <option value="${DOWNLOAD_MODE_SPREAD}"${current?.downloadMode === DOWNLOAD_MODE_SPREAD ? ' selected' : ''}>Spread: share between sources</option>
            </select>
          </label>
          <label class="source-option">
            <span class="source-option-text">
              <span class="source-option-name">Check all linked sources</span>
              <span class="source-option-hint">Look for new chapters on the backups too, not only on the first source.</span>
            </span>
            <input type="checkbox" id="sources-check-all"${current?.checkAllSources ? ' checked' : ''}/>
          </label>
          <div class="modal-footer">
            <button type="button" class="btn-secondary" id="sources-manage-add">Add Source</button>
            <button type="button" class="btn-primary" id="sources-manage-done">Done</button>
          </div>
        `, (modal) => {
            const setBusy = (busy) => {
                modal.querySelectorAll('button, select, input').forEach((el) => { el.disabled = busy; });
            };
            modal.querySelector('#sources-manage-done')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#sources-manage-add')?.addEventListener('click', () => openFindSourceModal('link'));

            modal.querySelectorAll('[data-move-source]').forEach((btn) => {
                btn.addEventListener('click', async () => {
                    setBusy(true);
                    const result = await moveSourceAt(Number(btn.dataset.moveSource), Number(btn.dataset.moveDelta));
                    if (destroyed || result === 'promoted') return;
                    if (result === 'moved') render();
                    openManageSourcesModal();
                });
            });

            modal.querySelectorAll('[data-unlink-source]').forEach((btn) => {
                btn.addEventListener('click', async () => {
                    setBusy(true);
                    const done = await unlinkSourceAt(Number(btn.dataset.unlinkSource));
                    if (destroyed) return;
                    if (done) {
                        render();
                        void refreshDriveBackups();
                    }
                    if (linked.length > 0) {
                        openManageSourcesModal();
                    } else {
                        store.closeModal();
                    }
                });
            });

            modal.querySelector('#sources-mode-select')?.addEventListener('change', async (ev) => {
                try {
                    await saveWork(setDownloadMode(ownWork(), ev.target.value, Date.now()));
                } catch (err) {
                    store.showToast(err?.message || 'Could not save the download setting.', 'error');
                }
            });

            modal.querySelector('#sources-check-all')?.addEventListener('change', async (ev) => {
                try {
                    await saveWork(setCheckAllSources(ownWork(), ev.target.checked, Date.now()));
                    if (ev.target.checked) void recheckLinkedSources();
                } catch (err) {
                    store.showToast(err?.message || 'Could not save the setting.', 'error');
                }
            });
        });
    }

    /** The installed sources a title is searched on: the language chosen in Settings, not this source. */
    async function getSearchableSources() {
        const settings = typeof store.getAppSettings === 'function' ? store.getAppSettings() : {};
        const listed = filterSourcesByLanguage(
            await getInstalledSources(),
            normalizeLanguageChoice(settings?.preferredLanguage),
        ).shown;
        return listed.filter((s) => String(s.id) !== '0' && String(s.id) !== String(manga.sourceId));
    }

    function isSourceOfThisTitle(candidate) {
        const key = sourceKey(candidate?.sourceId, candidate?.url);
        return key === entryKey(ownEntry()) || backupEntries().some((entry) => entryKey(entry) === key);
    }

    // One dialog finds the series on the other sources, to link it ('link') or to move to it ('migrate').
    function openFindSourceModal(mode) {
        const migrating = mode === 'migrate';
        let results = [];
        let searchSeq = 0;
        let busy = false;
        const sourceLabel = (source) => source?.name || source?.displayName || 'Source';

        store.openModal(`
          <h2 class="modal-title">${migrating ? 'Migrate to Another Source' : 'Add a Source'}</h2>
          <p class="source-dialog-note">${migrating
              ? 'Pick the same series on another source. Your progress, bookmarks, shelves and tracking move to it, and the current source is removed from this title.'
              : 'Pick the same series on another source. Its chapters are merged into this title and fill in for the ones the first source is missing.'}</p>
          <form id="source-find-form" class="source-find-form">
            <input id="source-find-input" class="search-input" type="search" value="${store.escapeHtml(manga.title || '')}" placeholder="Search title" aria-label="Title to search for"/>
            <button type="submit" class="btn-primary" id="source-find-submit">Search</button>
          </form>
          <div id="source-find-results" class="source-find-results" aria-live="polite"></div>
          <div class="modal-footer">
            <button type="button" class="btn-secondary" id="source-find-close">Close</button>
          </div>
        `, (modal) => {
            const box = modal.querySelector('#source-find-results');
            const input = modal.querySelector('#source-find-input');
            const submit = modal.querySelector('#source-find-submit');
            const names = (list) => store.escapeHtml(list.map((entry) => sourceLabel(entry.source)).join(', '));

            const paint = () => {
                if (!box) return;
                const withMatches = results.filter((entry) => entry.status === 'done' && entry.mangas.length > 0);
                const searching = results.filter((entry) => entry.status === 'loading');
                const empty = results.filter((entry) => entry.status === 'done' && entry.mangas.length === 0);
                const failed = results.filter((entry) => entry.status === 'error');
                box.innerHTML = `
                  ${withMatches.map((entry) => `
                    <div class="source-find-group">
                      <div class="source-find-source">${store.escapeHtml(sourceLabel(entry.source))}</div>
                      ${entry.mangas.slice(0, 5).map((m, i) => {
                          const cover = resolveAssetUrl(m.thumbnailUrl);
                          return `
                            <div class="source-find-row">
                              ${cover
                                  ? `<img class="source-find-cover" src="${store.escapeHtml(cover)}" alt="" loading="lazy"/>`
                                  : `<div class="source-find-cover"></div>`}
                              <div class="source-find-title" title="${store.escapeHtml(m.title || '')}">${store.escapeHtml(m.title || 'Untitled')}</div>
                              ${isSourceOfThisTitle(m)
                                  ? `<span class="browse-row-flag">Linked</span>`
                                  : `<button type="button" class="btn-secondary" data-pick-source="${results.indexOf(entry)}:${i}"${busy ? ' disabled' : ''}>${migrating ? 'Migrate' : 'Link'}</button>`}
                            </div>`;
                      }).join('')}
                    </div>`).join('')}
                  ${searching.length > 0 ? `<div class="source-find-status">Searching ${searching.length} source${searching.length === 1 ? '' : 's'}...</div>` : ''}
                  ${results.length > 0 && searching.length === 0 && withMatches.length === 0 ? `<div class="source-find-status">No source has a match. Try a shorter or alternative title.</div>` : ''}
                  ${empty.length > 0 && withMatches.length > 0 ? `<div class="source-find-status">No match on ${names(empty)}.</div>` : ''}
                  ${failed.length > 0 ? `<div class="source-find-status is-error">Could not search ${names(failed)}.</div>` : ''}
                `;
                box.querySelectorAll('[data-pick-source]').forEach((btn) => {
                    btn.addEventListener('click', async () => {
                        if (busy) return;
                        const [entryIndex, mangaIndex] = btn.dataset.pickSource.split(':').map(Number);
                        const candidate = results[entryIndex]?.mangas[mangaIndex];
                        if (!candidate) return;
                        if (migrating) {
                            openMigrateConfirmModal(candidate, sourceLabel(results[entryIndex].source));
                            return;
                        }
                        busy = true;
                        paint();
                        const done = await linkCandidateSource(candidate);
                        busy = false;
                        if (!done && !destroyed) paint();
                    });
                });
            };

            const runSearch = async (query) => {
                const text = String(query || '').trim();
                if (!text) return;
                searchSeq += 1;
                const seq = searchSeq;
                if (submit) submit.disabled = true;
                try {
                    const sources = await getSearchableSources();
                    if (destroyed || seq !== searchSeq) return;
                    if (sources.length === 0) {
                        results = [];
                        if (box) box.innerHTML = `<div class="source-find-status">No other source is installed. Install one under Browse, then search again.</div>`;
                        return;
                    }
                    results = sources.map((source) => ({ source, status: 'loading', mangas: [] }));
                    paint();
                    await runInPool(results, 6, async (entry) => {
                        try {
                            const found = await api.fetchSourceManga(String(entry.source.id), 'SEARCH', 1, text);
                            entry.mangas = (found?.mangas || []).filter((m) => !isMangaHiddenByVault(m, vaultState));
                            entry.status = 'done';
                        } catch {
                            entry.status = 'error';
                        }
                        if (!destroyed && seq === searchSeq) paint();
                    });
                } catch (err) {
                    if (box && seq === searchSeq) {
                        box.innerHTML = `<div class="source-find-status is-error">${store.escapeHtml(err?.message || 'Could not load the installed sources.')}</div>`;
                    }
                } finally {
                    if (submit && seq === searchSeq) submit.disabled = false;
                }
            };

            modal.querySelector('#source-find-close')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#source-find-form')?.addEventListener('submit', (ev) => {
                ev.preventDefault();
                void runSearch(input?.value);
            });
            // The dialog opens already searching for the title; the box is for trying another spelling.
            void runSearch(manga.title);
        });
    }

    function openMigrateConfirmModal(candidate, targetSourceName) {
        store.openModal(`
          <h2 class="modal-title">Migrate This Title</h2>
          <p class="source-dialog-note">Move <strong>${store.escapeHtml(manga.title || 'this title')}</strong> from ${store.escapeHtml(sourceNameOf(manga) || 'its source')} to <strong>${store.escapeHtml(candidate.title || 'the selected title')}</strong> on ${store.escapeHtml(targetSourceName)}?</p>
          <p class="source-dialog-note">Read chapters, bookmarks, shelves and tracking move over. ${store.escapeHtml(sourceNameOf(manga) || 'The current source')} is removed from this title and from your library. Chapters already downloaded from it stay on this PC until you delete them.</p>
          <div class="modal-footer">
            <button type="button" class="btn-secondary" id="migrate-cancel">Cancel</button>
            <button type="button" class="btn-primary" id="migrate-confirm">Migrate</button>
          </div>
        `, (modal) => {
            modal.querySelector('#migrate-cancel')?.addEventListener('click', () => openFindSourceModal('migrate'));
            modal.querySelector('#migrate-confirm')?.addEventListener('click', async (ev) => {
                const btn = ev.currentTarget;
                btn.disabled = true;
                btn.textContent = 'Migrating...';
                const done = await migrateToSource(candidate);
                if (!done && !destroyed) {
                    btn.disabled = false;
                    btn.textContent = 'Migrate';
                }
            });
        });
    }

    /** Replaces this entry with `candidate`: the old source is dropped from the title entirely. */
    async function migrateToSource(candidate) {
        try {
            let target = null;
            try {
                target = await api.refreshManga(candidate.id);
            } catch {
                target = await api.getManga(candidate.id);
            }
            if (!target || getChapters(target).length === 0) {
                store.showToast('That source returned no chapters, so nothing was moved.', 'warning');
                return false;
            }
            const targetEntry = { sourceId: String(target.sourceId ?? ''), url: String(target.url ?? ''), title: target.title || '' };
            const isOwnBackup = backupEntries().some((entry) => entryKey(entry) === entryKey(targetEntry));
            if (!isOwnBackup && isLinked(workFromMeta(target.meta))) {
                store.showToast('That title has linked sources of its own. Unlink them on its page first.', 'warning');
                return false;
            }
            if (wouldLeaveVault(target)) {
                store.showToast('This title is hidden in the Vault on its own. Hide it through a shelf first, so it stays hidden after the move.', 'warning');
                return false;
            }

            // The new entry takes over what was read, on any of the title's sources.
            const plan = migrationProgressPlan(allChapters(), getChapters(target));
            if (plan.read.length > 0) {
                await api.updateChapters(plan.read.map((c) => Number(c.id)), { isRead: true });
            }
            if (plan.bookmark.length > 0) {
                await api.updateChapters(plan.bookmark.map((c) => Number(c.id)), { isBookmarked: true });
            }
            for (const { chapter, lastPageRead } of plan.pages) {
                await api.updateChapter(Number(chapter.id), { lastPageRead });
            }

            await carryLibraryEntry(target);
            const now = Date.now();
            const nextWork = migrateWork(ownWork(), ownEntry(), targetEntry, now);
            if (nextWork) await api.setLinkedSources(target.id, serializeWork(nextWork));
            if (work) await api.setLinkedSources(mangaId, serializeWork(clearedWork(work, now)));
            await api.updateManga(mangaId, { inLibrary: false });
            if (destroyed) return true;
            store.closeModal();
            store.showToast(`Migrated to ${sourceNameOf(target) || 'the new source'}.`, 'success');
            store.navigate(`#manga/${target.id}`);
            return true;
        } catch (err) {
            store.showToast(err?.message || 'Could not migrate this title.', 'error');
            return false;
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
        void hydrateLinkedSources();
        void hydrateSimilarWorks();
    }

    // The title's other sources are loaded with the page. A title that opened behind the Vault gate
    // loads them here, once it is unlocked.
    async function hydrateLinkedSources() {
        if (backupEntries().length > 0 && linked.length === 0) {
            await loadLinkedSources({ online: false });
            if (destroyed) return;
            await markOtherUploadsOfReadChapters();
            if (destroyed) return;
            render();
            void refreshDriveBackups();
        }
        await completeLinkedSources();
        if (destroyed) return;
        void recheckLinkedSources();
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
        const sourceName = sourceNameOf(manga);
        const statusRaw = manga.status ? String(manga.status).replace(/_/g, ' ').toLowerCase() : '';
        const status = statusRaw && statusRaw !== 'unknown' ? statusRaw.charAt(0).toUpperCase() + statusRaw.slice(1) : '';
        // Counts are per chapter, not per upload: a chapter ten groups uploaded is one chapter.
        const arrangement = getArrangement();
        const allChapters = arrangement.shown;
        const unreadCount = allChapters.filter((c) => !c.isRead).length;
        const { resumeChapter, nextUnreadChapter, startChapter } = getChapterPair();
        const showBothActions = Boolean(
            resumeChapter && nextUnreadChapter && Number(resumeChapter.id) !== Number(nextUnreadChapter.id),
        );
        const resumeBtnLabel = resumeChapter
            ? `Continue ${formatShortChapterLabel(resumeChapter)} (p. ${(Number(resumeChapter.lastPageRead) || 0) + 1})`
            : '';
        const hasReadAny = allChapters.some((c) => c.isRead || Number(c.lastPageRead) > 0);
        const nextBtnLabel = nextUnreadChapter
            ? `Next Unread (${formatShortChapterLabel(nextUnreadChapter)})`
            : (hasReadAny ? 'Resume Reading' : 'Start Reading');

        const facts = [sourceName, status, `${allChapters.length} chapter${allChapters.length === 1 ? '' : 's'}`].filter(Boolean);
        const prevRouteLabel = typeof store.previousRouteLabel === 'function' ? store.previousRouteLabel() : '';
        const backLabel = prevRouteLabel ? `Back to ${prevRouteLabel}` : 'Back';

        container.innerHTML = `
          <div class="manga-back-bar">
            <button type="button" class="manga-back-btn" id="manga-back-btn" title="${store.escapeHtml(backLabel)}" aria-label="${store.escapeHtml(backLabel)}">
              ${BACK_ARROW_ICON}
              <span>Back</span>
            </button>
          </div>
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
                ${showBothActions ? `
                  <button type="button" class="btn-primary detail-read-btn" id="manga-continue-btn">
                    ${PLAY_ICON}<span>${store.escapeHtml(resumeBtnLabel)}</span>
                  </button>
                  <button type="button" class="btn-secondary detail-read-btn" id="manga-start-btn">
                    <span>${store.escapeHtml(nextBtnLabel)}</span>
                  </button>` : (resumeChapter ? `
                  <button type="button" class="btn-primary detail-read-btn" id="manga-start-btn">
                    ${PLAY_ICON}<span>${store.escapeHtml(resumeBtnLabel)}</span>
                  </button>` : (startChapter ? `
                  <button type="button" class="btn-primary detail-read-btn" id="manga-start-btn">
                    ${PLAY_ICON}<span>${hasReadAny && nextUnreadChapter ? store.escapeHtml(nextBtnLabel) : (hasReadAny ? 'Resume Reading' : 'Start Reading')}</span>
                  </button>` : ''))}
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

              <div id="manga-tags-slot" class="detail-tags-wrap"></div>
            </div>
          </div>

          <section class="detail-section" id="manga-tracking-section"></section>

          <section class="detail-section" id="manga-sources-section"></section>

          <section class="detail-section" id="manga-similar-section" hidden></section>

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
                <button type="button" class="chip${chapterFilter === 'drive' ? ' active' : ''}" data-cf="drive">${driveRowCount() > 0 ? `In Drive (${driveRowCount()})` : 'In Drive'}</button>
                <button type="button" class="chip${isHideDecimals() ? ' active' : ''}" id="manga-hide-decimals-chip" aria-pressed="${isHideDecimals() ? 'true' : 'false'}">Hide decimals</button>
              </div>
              <div class="detail-head-actions">
                <button type="button" class="btn-ghost browse-head-action" id="manga-sort-btn">${sortNewestFirst ? 'Newest First' : 'Oldest First'}</button>
                <button type="button" class="btn-ghost browse-head-action" id="manga-mark-all-btn"${unreadCount === 0 ? ' disabled' : ''}>Mark All Read</button>
              </div>
            </div>
            <div class="chapter-list" id="manga-chapter-list"></div>
          </section>
        `;

        container.querySelector('#manga-back-btn')?.addEventListener('click', () => {
            store.goBack('#home');
        });

        container.querySelector('#manga-continue-btn')?.addEventListener('click', () => {
            if (resumeChapter) store.navigate(readerHash(resumeChapter.id));
        });

        container.querySelector('#manga-start-btn')?.addEventListener('click', () => {
            const target = showBothActions ? nextUnreadChapter : (resumeChapter || startChapter);
            if (target) store.navigate(readerHash(target.id));
        });

        container.querySelector('#manga-library-btn')?.addEventListener('click', async (e) => {
            if (!manga.inLibrary) {
                openCategoryPickerModal({ mode: 'add' });
                return;
            }
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                await api.updateManga(mangaId, { inLibrary: false });
                manga.inLibrary = false;
                store.showToast('Removed from library.', 'success');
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
                    work = workFromMeta(manga.meta);
                }
                // The title's other sources are checked for new chapters as well.
                await loadLinkedSources({ refresh: true });
                if (destroyed) return;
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
            const arrangement = getArrangement();
            const wanted = arrangement.shown.filter((c) => !c.isRead && !c.isDownloaded);
            // With several sources, the download setting decides which copy of each chapter is fetched.
            const ids = (arrangement.linked
                ? pickDownloadCopies(wanted, arrangement.uploadsByShownId, ownWork()?.downloadMode, (c) => Number(c.linkedRank) || 0)
                : wanted
            ).map((c) => Number(c.id));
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
            const decChip = e.target.closest?.('#manga-hide-decimals-chip');
            if (decChip) {
                store.setDecimalChaptersHidden(manga.id, !store.isDecimalChaptersHidden(manga.id));
                render();
                return;
            }
            const chip = e.target.closest('[data-cf]');
            if (!chip) return;
            chapterFilter = chip.dataset.cf;
            container.querySelectorAll('#manga-ch-filters [data-cf]').forEach((c) => {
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
        renderTagsSection();
        renderTrackingSection();
        renderSourcesSection();
        renderSimilarSection();
        renderChapterList();
        ensureUnlockedExtras();
    }

    function onGlobalViewportOrEscape(ev) {
        if (destroyed || !similarPopoverEl) return;
        if (ev?.type === 'keydown' && ev.key === 'Escape') {
            closeSimilarPopover(true);
            return;
        }
        if (ev?.type === 'scroll' || ev?.type === 'resize') {
            closeSimilarPopover(false);
        }
    }

    function onVaultChanged(event) {
        if (destroyed) return;
        if (event?.detail && typeof event.detail === 'object') {
            vaultState = event.detail;
            closeSimilarPopover(false);
            render();
        } else {
            void vaultBridge.getStatus().then((res) => {
                if (destroyed) return;
                vaultState = res.vault;
                closeSimilarPopover(false);
                render();
            });
        }
    }

    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
        window.addEventListener('tachimeowmi:vault-changed', onVaultChanged);
        window.addEventListener('keydown', onGlobalViewportOrEscape);
        window.addEventListener('scroll', onGlobalViewportOrEscape, true);
        window.addEventListener('resize', onGlobalViewportOrEscape);
    }

    render();

    return () => {
        destroyed = true;
        closeSimilarPopover(false);
        if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
            window.removeEventListener('tachimeowmi:vault-changed', onVaultChanged);
            window.removeEventListener('keydown', onGlobalViewportOrEscape);
            window.removeEventListener('scroll', onGlobalViewportOrEscape, true);
            window.removeEventListener('resize', onGlobalViewportOrEscape);
        }
    };
}
