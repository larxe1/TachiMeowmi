// TachiMeowmi Desktop v2 — Suwayomi v2.4.2373 GraphQL & Local Sync Bridge Client

import {
    CHOICE_AT_META_KEY,
    CHOICE_META_KEY,
    SHOW_EVERY_UPLOAD,
    choiceFromMeta,
    foldedCounts,
    hiddenUploadIds,
} from './chapter-groups.js';
import { LINKED_SOURCES_META_KEY } from './linked-sources.js';
import { READING_ANCHOR_KEY } from './reader-tools.js';
import { ACTIVITY_KEY } from './reading-activity.js';

const GRAPHQL_ENDPOINT = '/api/graphql';
const BACKUP_IMPORT_ENDPOINT = '/api/v1/backup/import/file';
const SYNC_CONFIG_ENDPOINT = '/sync-config.json';
const DEFAULT_BRIDGE_API_BASE = 'http://127.0.0.1:4568';

export const TRACKER_TAGS_META_KEY = 'meowmi_tracker_tags_v1';
export const REVIEW_SCORES_META_KEY = 'meowmi_review_scores_v1';

/**
 * Determines whether reading to [pageIndex] (0-based) in a chapter of [pageCount] pages
 * counts as read. Skips trailing credits pages while preserving exact resume position.
 */
export function shouldCountChapterRead(pageIndex, pageCount, advancingToNext = false) {
    const idx = Number(pageIndex);
    const count = Number(pageCount);
    if (!Number.isFinite(count) || count <= 0) return false;
    if (!Number.isFinite(idx)) return false;
    if (count === 1) return idx >= 0;
    if (advancingToNext) return idx >= 0;
    return idx >= 1;
}

/**
 * Returns true when at least one non-default custom category ID (> 0) is selected.
 */
export function hasRequiredCategorySelection(ids) {
    return Array.isArray(ids) && ids.some((id) => {
        const n = Number(id);
        return Number.isFinite(n) && n > 0;
    });
}

function dedupeTagStrings(list) {
    if (!Array.isArray(list)) return [];
    const seen = new Set();
    const out = [];
    for (const raw of list) {
        if (typeof raw !== 'string') continue;
        const clean = raw.replace(/\s+/g, ' ').trim();
        if (!clean) continue;
        const key = clean.toLowerCase();
        if (seen.has(key)) continue;
        seen.add(key);
        out.push(clean);
    }
    return out;
}

/**
 * Safely reads tracker tags saved in Suwayomi manga metadata under TRACKER_TAGS_META_KEY.
 */
export function trackerTagsFromMeta(meta) {
    if (!Array.isArray(meta)) return { tags: [], sources: [], updatedAt: 0 };
    const entry = meta.find((m) => m?.key === TRACKER_TAGS_META_KEY);
    if (!entry || typeof entry.value !== 'string' || !entry.value.trim()) {
        return { tags: [], sources: [], updatedAt: 0 };
    }
    try {
        const parsed = JSON.parse(entry.value);
        if (!parsed || typeof parsed !== 'object') {
            return { tags: [], sources: [], updatedAt: 0 };
        }
        const rawUpdated = Number(parsed.updatedAt);
        const updatedAt = Number.isFinite(rawUpdated) && rawUpdated > 0 ? Math.trunc(rawUpdated) : 0;
        return {
            tags: dedupeTagStrings(parsed.tags),
            sources: dedupeTagStrings(parsed.sources),
            updatedAt,
        };
    } catch {
        return { tags: [], sources: [], updatedAt: 0 };
    }
}

/**
 * Returns a case-insensitively deduplicated array combining manga.genre and fetched tracker tags,
 * preserving display casing.
 */
export function getAllMangaTags(manga) {
    const rawGenres = Array.isArray(manga?.genre)
        ? manga.genre
        : (typeof manga?.genre === 'string' && manga.genre.trim() ? [manga.genre] : []);
    const tracker = trackerTagsFromMeta(manga?.meta);
    return dedupeTagStrings([...rawGenres, ...tracker.tags]);
}

const ALLOWED_SOURCE_MANGA_TYPES = new Set(['POPULAR', 'LATEST', 'SEARCH']);
const UNSAFE_SCHEME_RE = /^(?:javascript|data|vbscript|file|blob):/i;

const OFFLINE_SYNC_STATUS = {
    available: false,
    hasCredentials: false,
    usingBuiltInCredentials: false,
    isSignedIn: false,
    hasDriveFileScope: false,
    backupDownloadedChapters: false,
    deleteDriveBackupOnLocalDelete: false,
    autoSync: false,
    autoSyncIntervalMinutes: 15,
    autoSynopsisEnabled: true,
    isBusy: false,
    authError: false,
    statusText: 'Standalone mode',
    lastSyncedAt: '',
    clientIdMasked: '',
    lastError: '',
    summary: null,
    backupStatus: null,
    pendingRemovalReview: null,
    oldWriterWarning: '',
};

const DEFAULT_VAULT_STATE = {
    enabled: false,
    hasPin: false,
    isUnlocked: false,
    acceptedLocalDbCaveat: false,
    hiddenCategoryNames: [],
    hiddenMangaKeys: [],
};

function createOfflineVaultResponse(offline = true, error = '') {
    const res = {
        ok: false,
        offline: Boolean(offline),
        vault: {
            ...DEFAULT_VAULT_STATE,
            hiddenCategoryNames: [],
            hiddenMangaKeys: [],
        },
    };
    if (error) {
        res.error = error;
    }
    return res;
}

function normalizeVaultState(raw) {
    const v = raw && typeof raw === 'object' ? raw : {};
    return {
        enabled: Boolean(v.enabled),
        hasPin: Boolean(v.hasPin),
        isUnlocked: Boolean(v.isUnlocked),
        acceptedLocalDbCaveat: Boolean(v.acceptedLocalDbCaveat),
        hiddenCategoryNames: Array.isArray(v.hiddenCategoryNames)
            ? v.hiddenCategoryNames.map((n) => String(n ?? '').trim()).filter(Boolean)
            : [],
        hiddenMangaKeys: Array.isArray(v.hiddenMangaKeys)
            ? v.hiddenMangaKeys.map((k) => String(k ?? '').trim()).filter(Boolean)
            : [],
    };
}

function buildVaultSets(vaultState) {
    const isUnlocked = vaultState?.isUnlocked === true;
    const rawCats = Array.isArray(vaultState?.hiddenCategoryNames) ? vaultState.hiddenCategoryNames : [];
    const rawKeys = Array.isArray(vaultState?.hiddenMangaKeys) ? vaultState.hiddenMangaKeys : [];
    const hiddenCatNames = new Set(
        rawCats.map((n) => String(n ?? '').trim().toLowerCase()).filter(Boolean),
    );
    const hiddenMangaKeys = new Set(
        rawKeys.map((k) => String(k ?? '').trim()).filter(Boolean),
    );
    return { isUnlocked, hiddenCatNames, hiddenMangaKeys };
}

function getMangaCategoryNames(manga) {
    const raw = manga?.categories?.nodes ?? manga?.categories ?? [];
    if (!Array.isArray(raw)) return [];
    return raw
        .map((c) => (typeof c === 'string' ? c : c?.name))
        .map((n) => String(n ?? '').trim().toLowerCase())
        .filter(Boolean);
}

/**
 * Returns the canonical `sourceId|url` key used by Vault filtering.
 */
export function getMangaVaultKey(manga) {
    if (!manga || typeof manga !== 'object') return '';
    const sourceId = String(manga.sourceId ?? manga.source?.id ?? '').trim();
    const url = String(manga.url ?? '').trim();
    if (!sourceId && !url) return '';
    return `${sourceId}|${url}`;
}

/**
 * Returns true when a category must be hidden because the Vault is not unlocked.
 */
export function isCategoryHiddenByVault(category, vaultState) {
    const { isUnlocked, hiddenCatNames } = buildVaultSets(vaultState);
    if (isUnlocked || hiddenCatNames.size === 0) return false;
    const name = typeof category === 'string' ? category : category?.name;
    const normalized = String(name ?? '').trim().toLowerCase();
    return Boolean(normalized && hiddenCatNames.has(normalized));
}

/**
 * Returns true when a manga must be hidden by Vault privacy-wins rules.
 * Mixed public+Vault category membership always stays hidden when locked.
 */
export function isMangaHiddenByVault(manga, vaultState) {
    const { isUnlocked, hiddenCatNames, hiddenMangaKeys } = buildVaultSets(vaultState);
    if (isUnlocked || !manga || typeof manga !== 'object') return false;
    if (hiddenCatNames.size === 0 && hiddenMangaKeys.size === 0) return false;

    const key = getMangaVaultKey(manga);
    if (key && hiddenMangaKeys.has(key)) return true;

    const catNames = getMangaCategoryNames(manga);
    for (const name of catNames) {
        if (hiddenCatNames.has(name)) return true;
    }
    return false;
}

/**
 * Returns true when a category, manga, or chapter-update item must be hidden by Vault rules.
 */
export function isItemHiddenByVault(item, vaultState) {
    if (!item || typeof item !== 'object') return false;
    if (isMangaHiddenByVault(item, vaultState)) return true;
    if (item.manga && isMangaHiddenByVault(item.manga, vaultState)) return true;
    if (!item.url && !item.sourceId && !item.categories && item.name) {
        return isCategoryHiddenByVault(item, vaultState);
    }
    return false;
}

export function filterCategoriesByVault(categories, vaultState) {
    if (!Array.isArray(categories)) return [];
    const { isUnlocked, hiddenCatNames } = buildVaultSets(vaultState);
    if (isUnlocked || hiddenCatNames.size === 0) return categories;
    return categories.filter((c) => !isCategoryHiddenByVault(c, vaultState));
}

export function filterMangasByVault(mangas, vaultState) {
    if (!Array.isArray(mangas)) return [];
    const { isUnlocked, hiddenCatNames, hiddenMangaKeys } = buildVaultSets(vaultState);
    if (isUnlocked || (hiddenCatNames.size === 0 && hiddenMangaKeys.size === 0)) return mangas;
    return mangas.filter((m) => !isMangaHiddenByVault(m, vaultState));
}

const OFFLINE_UPDATE_STATUS = {
    available: false,
    currentVersion: '',
    currentBuild: 0,
    state: 'idle',
    latestVersion: '',
    latestBuild: 0,
    releaseNotes: '',
    downloadProgress: 0,
    downloadedBytes: 0,
    totalBytes: 0,
    statusText: '',
    error: '',
    checkedAt: '',
    authError: false,
};

let activeBridgeApiBase = DEFAULT_BRIDGE_API_BASE;

function isLoopbackHost(hostname) {
    return hostname === '127.0.0.1' || hostname === 'localhost';
}

/**
 * Normalizes Suwayomi relative proxy asset URLs and local bridge Drive page URLs,
 * while strictly rejecting unsafe schemes and arbitrary external origins.
 */
export function resolveAssetUrl(url) {
    if (typeof url !== 'string') return '';
    // eslint-disable-next-line no-control-regex
    const cleaned = url.replace(/[\u0000-\u001F\u007F]+/g, '').trim();
    if (!cleaned) return '';
    if (UNSAFE_SCHEME_RE.test(cleaned)) return '';
    if (cleaned.startsWith('//')) return '';

    if (cleaned.startsWith('/')) {
        return cleaned;
    }

    if (/^https?:\/\//i.test(cleaned)) {
        try {
            const parsed = new URL(cleaned);
            const currentOrigin = typeof window !== 'undefined' && window.location ? window.location.origin : '';
            const isLocalOrigin =
                parsed.origin === currentOrigin ||
                isLoopbackHost(parsed.hostname);
            if (isLocalOrigin && parsed.pathname.startsWith('/api/')) {
                return `${parsed.pathname}${parsed.search}`;
            }

            if (parsed.pathname.startsWith('/drive/chapter/page/')) {
                const bridgeUrl = new URL(activeBridgeApiBase || DEFAULT_BRIDGE_API_BASE);
                const sameScheme = parsed.protocol === bridgeUrl.protocol;
                const samePort = parsed.port === bridgeUrl.port;
                const sameLoopback =
                    parsed.hostname === bridgeUrl.hostname ||
                    (isLoopbackHost(parsed.hostname) && isLoopbackHost(bridgeUrl.hostname));
                if (sameScheme && samePort && sameLoopback) {
                    return parsed.href;
                }
            }
        } catch {
            return '';
        }
    }

    return '';
}

/**
 * Strips GraphQL wrappers, Java/Kotlin exception class names, and stack trace lines from source
 * errors and maps known failure classes to concise plain-English messages.
 */
export function formatSourceError(err) {
    const raw = typeof err === 'string' ? err : String(err?.message ?? err ?? '');
    const trimmed = raw.trim();
    if (!trimmed) return 'Failed to load from source.';

    if (/cloudflare bypass currently disabled|cloudflare/i.test(trimmed)) {
        return 'Blocked by Cloudflare protection on PC (try another source or open on Android).';
    }
    if (/HTTP error 403|\b403\b/i.test(trimmed)) {
        return 'Access blocked by source (HTTP 403).';
    }
    if (/HTTP error 404|\b404\b/i.test(trimmed)) {
        return 'Source page not found (HTTP 404).';
    }
    if (/HTTP error 429|Too Many Requests/i.test(trimmed)) {
        return 'Rate limited by source (HTTP 429). Try again shortly.';
    }
    const serverErr = /HTTP error (5\d\d)/i.exec(trimmed);
    if (serverErr) {
        return `Source server error (HTTP ${serverErr[1]}).`;
    }
    if (/SocketTimeoutException|timed out|timeout/i.test(trimmed)) {
        return 'Source timed out.';
    }
    if (/UnknownHostException|ConnectException|Unable to resolve host/i.test(trimmed)) {
        return 'Could not reach source.';
    }

    const lines = trimmed
        .split(/\r?\n/)
        .map((line) => line.trim())
        .filter((line) => line && !/^at\s+/.test(line) && !/^\.\.\.\s*\d+\s+more$/i.test(line));
    const preferred = lines.find((line) => !/^Caused by:/i.test(line)) || lines[0] || '';
    let clean = preferred
        .replace(/^Caused by:\s*/i, '')
        .replace(/^(?:Exception while fetching data \([^)]*\)\s*:\s*)+/i, '');
    while (/^(?:[a-z_][\w$]*\.)+[A-Z][\w$]*(?:Exception|Error)?\s*:\s*/.test(clean)) {
        clean = clean.replace(/^(?:[a-z_][\w$]*\.)+[A-Z][\w$]*(?:Exception|Error)?\s*:\s*/, '');
    }
    clean = clean.replace(/\s+/g, ' ').trim();
    if (!clean) return 'Failed to load from source.';
    return clean.length > 140 ? `${clean.slice(0, 137).trimEnd()}...` : clean;
}

/**
 * Executes a GraphQL operation against Suwayomi's /api/graphql endpoint.
 */
export async function gql(query, variables = {}) {
    const response = await fetch(GRAPHQL_ENDPOINT, {
        method: 'POST',
        headers: {
            'Content-Type': 'application/json',
            Accept: 'application/json',
        },
        body: JSON.stringify({ query, variables }),
    });

    if (!response.ok) {
        let detail = `HTTP ${response.status}`;
        try {
            const text = await response.text();
            if (text) {
                const maybeJson = JSON.parse(text);
                if (Array.isArray(maybeJson.errors) && maybeJson.errors.length > 0) {
                    detail = maybeJson.errors.map((e) => e.message || 'GraphQL error').join('; ');
                } else {
                    detail = `${detail}: ${text.slice(0, 180)}`;
                }
            }
        } catch {
            // Keep default HTTP status detail.
        }
        throw new Error(detail);
    }

    const payload = await response.json();
    if (Array.isArray(payload?.errors) && payload.errors.length > 0) {
        const message = payload.errors.map((e) => e.message || 'GraphQL error').join('; ');
        throw new Error(message);
    }

    return payload?.data ?? {};
}

function buildPatchLiteral(patch, spec) {
    const parts = [];
    for (const [key, kind] of Object.entries(spec)) {
        if (!patch || !Object.prototype.hasOwnProperty.call(patch, key) || patch[key] === undefined) {
            continue;
        }
        const value = patch[key];
        if (kind === 'boolean') {
            parts.push(`${key}: ${Boolean(value)}`);
        } else if (kind === 'int') {
            const parsed = Math.trunc(Number(value));
            if (Number.isFinite(parsed)) {
                parts.push(`${key}: ${parsed}`);
            }
        }
    }
    return parts.join(', ');
}

function normalizeIntId(value) {
    const parsed = Number.parseInt(String(value), 10);
    if (!Number.isFinite(parsed)) {
        throw new Error(`Invalid numeric ID: ${value}`);
    }
    return parsed;
}

const LIBRARY_QUERY = `
query LibraryMangas {
    mangas(condition: { inLibrary: true }) {
        nodes {
            id
            title
            artist
            author
            description
            genre
            status
            thumbnailUrl
            inLibrary
            inLibraryAt
            sourceId
            url
            unreadCount
            downloadCount
            bookmarkCount
            libraryChapters: chapters { totalCount }
            hasDuplicateChapters
            meta {
                key
                value
            }
            lastReadChapter {
                id
                name
                chapterNumber
                lastReadAt
                lastPageRead
                pageCount
            }
            latestUploadedChapter {
                id
                name
                chapterNumber
                uploadDate
            }
            highestNumberedChapter {
                id
                name
                chapterNumber
            }
            trackRecords {
                nodes {
                    id
                    trackerId
                    remoteId
                }
            }
            categories {
                nodes {
                    id
                    name
                }
            }
            source {
                id
                displayName
                lang
            }
        }
    }
}`;

const CATEGORIES_QUERY = `
query Categories {
    categories {
        nodes {
            id
            name
            order
            default
            mangas {
                totalCount
            }
        }
    }
}`;

const MANGA_QUERY = `
query MangaDetail($id: Int!) {
    manga(id: $id) {
        id
        title
        artist
        author
        description
        genre
        status
        thumbnailUrl
        inLibrary
        sourceId
        url
        unreadCount
        downloadCount
        meta {
            key
            value
        }
        categories {
            nodes {
                id
                name
            }
        }
        source {
            id
            displayName
            lang
        }
        chapters {
            nodes {
                id
                url
                name
                chapterNumber
                scanlator
                uploadDate
                isRead
                isBookmarked
                isDownloaded
                lastReadAt
                lastPageRead
                pageCount
                sourceOrder
            }
        }
        trackRecords {
            nodes {
                id
                trackerId
                remoteId
                title
                status
                lastChapterRead
                totalChapters
                score
                remoteUrl
            }
        }
    }
}`;

const RECENT_UPDATES_QUERY = `
query RecentChapters($first: Int!) {
    chapters(orderBy: UPLOAD_DATE, orderByType: DESC, first: $first, filter: { inLibrary: { equalTo: true } }) {
        nodes {
            id
            name
            chapterNumber
            scanlator
            fetchedAt
            uploadDate
            isRead
            isBookmarked
            isDownloaded
            lastPageRead
            pageCount
            sourceOrder
            manga {
                id
                title
                thumbnailUrl
                inLibrary
                sourceId
                url
                hasDuplicateChapters
                meta {
                    key
                    value
                }
                categories {
                    nodes {
                        id
                        name
                    }
                }
                source {
                    id
                    displayName
                }
            }
        }
    }
}`;

const SOURCES_QUERY = `
query Sources {
    sources {
        nodes {
            id
            name
            displayName
            lang
            iconUrl
            supportsLatest
            extension { pkgName }
        }
    }
}`;

const EXTENSIONS_QUERY = `
query Extensions {
    extensions {
        nodes {
            pkgName
            name
            lang
            versionName
            iconUrl
            isInstalled
            hasUpdate
            isObsolete
            contentWarning
            storeIndexUrl
        }
    }
}`;

const EXTENSION_STORES_QUERY = `
query ExtensionStores {
    extensionStores {
        nodes {
            indexUrl
            name
            badgeLabel
            signingKey
        }
    }
}`;

const DOWNLOAD_STATUS_QUERY = `
query DownloadStatus {
    downloadStatus {
        state
        queue {
            position
            progress
            state
            tries
            chapter {
                id
                name
                chapterNumber
            }
            manga {
                id
                title
                thumbnailUrl
            }
        }
    }
}`;

const LIBRARY_UPDATE_STATUS_QUERY = `
query LibraryUpdateStatus {
    libraryUpdateStatus {
        jobsInfo {
            isRunning
            totalJobs
            finishedJobs
        }
    }
}`;

// Several translation groups can upload the same chapter, and the engine counts and lists every upload.
// The helpers below make the library and the Updates list count and show each chapter once, by the
// rules in chapter-groups.js. Only titles the engine flags as having repeated chapter numbers are
// looked at, so a library without such titles costs nothing extra.

const UPLOADS_FOR_FOLDING_QUERY = `
query UploadsForGroupFolding($ids: [Int!]!) {
    chapters(filter: { mangaId: { in: $ids } }) {
        nodes {
            id
            mangaId
            chapterNumber
            scanlator
            isRead
            isBookmarked
            isDownloaded
            lastPageRead
        }
    }
}`;

/** The most rows the Updates list asks the engine for while replacing uploads that were folded away. */
const RECENT_UPDATES_FETCH_MAX = 1000;

function foldsUploads(manga) {
    return Boolean(manga?.hasDuplicateChapters) && choiceFromMeta(manga?.meta) !== SHOW_EVERY_UPLOAD;
}

/** Adds every upload of the given titles to `uploadsByMangaId`, skipping titles it already holds. */
async function loadUploadsForFolding(mangaIds, uploadsByMangaId) {
    const missing = [...new Set(mangaIds.map((id) => Number(id)))]
        .filter((id) => Number.isFinite(id) && !uploadsByMangaId.has(id));
    if (missing.length === 0) return;
    const data = await gql(UPLOADS_FOR_FOLDING_QUERY, { ids: missing });
    for (const id of missing) uploadsByMangaId.set(id, []);
    for (const ch of data?.chapters?.nodes ?? []) {
        uploadsByMangaId.get(Number(ch?.mangaId))?.push(ch);
    }
}

/**
 * Replaces the engine's per-upload unread and bookmark counts with per-chapter ones on titles whose
 * uploads are folded. The engine's own count stays available as `uploadUnreadCount`.
 */
async function applyGroupFoldingToLibrary(mangas) {
    const folding = mangas.filter(foldsUploads);
    if (folding.length === 0) return;
    const uploadsByMangaId = new Map();
    try {
        await loadUploadsForFolding(folding.map((m) => m.id), uploadsByMangaId);
    } catch {
        // The library still opens, with the engine's per-upload counts.
        return;
    }
    for (const manga of folding) {
        const counts = foldedCounts(uploadsByMangaId.get(Number(manga.id)) || [], choiceFromMeta(manga.meta));
        if (!counts) continue;
        manga.uploadUnreadCount = manga.unreadCount;
        manga.unreadCount = counts.unread;
        manga.bookmarkCount = counts.bookmarked;
    }
}

/**
 * Drops the uploads folded away on each title's page, so a chapter several groups uploaded appears
 * once, as the same upload its title page shows. Returns the rows to list and how many were dropped.
 */
async function withoutFoldedUploads(chapters, uploadsByMangaId) {
    const folding = new Map();
    for (const ch of chapters) {
        if (foldsUploads(ch?.manga)) folding.set(Number(ch.manga.id), ch.manga);
    }
    if (folding.size === 0) return { shown: chapters, dropped: 0 };
    try {
        await loadUploadsForFolding([...folding.keys()], uploadsByMangaId);
    } catch {
        // The list still opens, with every upload on its own row.
        return { shown: chapters, dropped: 0 };
    }
    const hidden = new Set();
    for (const [mangaId, manga] of folding) {
        const ids = hiddenUploadIds(uploadsByMangaId.get(mangaId) || [], choiceFromMeta(manga.meta));
        for (const id of ids) hidden.add(id);
    }
    const shown = chapters.filter((ch) => !hidden.has(Number(ch.id)));
    return { shown, dropped: chapters.length - shown.length };
}

export const api = {
    async getLibrary() {
        const data = await gql(LIBRARY_QUERY);
        const mangas = data?.mangas?.nodes ?? [];
        await applyGroupFoldingToLibrary(mangas);
        return mangas;
    },

    async getCategories() {
        const data = await gql(CATEGORIES_QUERY);
        return data?.categories?.nodes ?? [];
    },

    async getManga(id) {
        const data = await gql(MANGA_QUERY, { id: normalizeIntId(id) });
        return data?.manga ?? null;
    },

    async refreshManga(id) {
        const mangaId = normalizeIntId(id);
        await gql(
            `mutation RefreshManga($id: Int!) {
                fetchMangaAndChapters(input: { id: $id, fetchManga: true, fetchChapters: true }) {
                    manga { id }
                    chapters { id }
                }
            }`,
            { id: mangaId },
        );
        return this.getManga(mangaId);
    },

    async getRecentUpdates(first = 80) {
        const limit = Math.max(1, Math.min(200, Math.trunc(Number(first) || 80)));
        const uploadsByMangaId = new Map();
        let fetchCount = limit;
        for (;;) {
            const data = await gql(RECENT_UPDATES_QUERY, { first: fetchCount });
            const nodes = data?.chapters?.nodes ?? [];
            const inLibrary = nodes.filter((ch) => ch?.manga?.inLibrary === true);
            const { shown, dropped } = await withoutFoldedUploads(inLibrary, uploadsByMangaId);
            // Folding can leave the list short (one title's uploads may fill the whole page), so ask
            // for more rows until it is full again or the engine has no more.
            const full = dropped === 0 || shown.length >= limit;
            if (full || nodes.length < fetchCount || fetchCount >= RECENT_UPDATES_FETCH_MAX) {
                return shown.slice(0, limit);
            }
            fetchCount = Math.min(RECENT_UPDATES_FETCH_MAX, fetchCount * 4);
        }
    },

    /**
     * Saves which translation group a title shows, with the time it was chosen, in the entry's notes.
     * Sync reads both and carries the latest choice to the other devices.
     */
    async setChapterGroupChoice(mangaId, choice) {
        const id = normalizeIntId(mangaId);
        await gql(
            `mutation SetChapterGroupChoice($choice: SetMangaMetaInput!, $chosenAt: SetMangaMetaInput!) {
                choice: setMangaMeta(input: $choice) {
                    meta { key value }
                }
                chosenAt: setMangaMeta(input: $chosenAt) {
                    meta { key value }
                }
            }`,
            {
                choice: { meta: { mangaId: id, key: CHOICE_META_KEY, value: String(choice ?? '') } },
                chosenAt: { meta: { mangaId: id, key: CHOICE_AT_META_KEY, value: String(Date.now()) } },
            },
        );
        return true;
    },

    // Re-read only the fields needed by the activity writer, not every chapter.
    async setReadingActivity(mangaId, derive) {
        const id = normalizeIntId(mangaId);
        const fresh = await gql(
            `query ReadingActivity($id: Int!) {
                manga(id: $id) {
                    id sourceId url inLibrary categories { nodes { name } } meta { key value }
                }
            }`,
            { id },
        );
        if (Number(fresh?.manga?.id) !== id) return false;
        const value = derive(fresh.manga);
        if (!value) return true;
        const result = await gql(
            `mutation SetReadingActivity($input: SetMangaMetaInput!) {
                setMangaMeta(input: $input) { meta { key value } }
            }`,
            { input: { meta: { mangaId: id, key: ACTIVITY_KEY, value } } },
        );
        return result?.setMangaMeta?.meta?.value === value;
    },

    async setReadingAnchor(mangaId, raw) {
        await gql(
            `mutation SetReadingAnchor($input: SetMangaMetaInput!) {
                setMangaMeta(input: $input) {
                    meta { key value }
                }
            }`,
            { input: { meta: { mangaId: normalizeIntId(mangaId), key: READING_ANCHOR_KEY, value: raw } } },
        );
        return true;
    },

    /**
     * Saves the sources a title is read from in the entry's notes. Sync reads the note and carries the
     * links to the other devices. `note` comes from serializeWork in linked-sources.js.
     */
    async setLinkedSources(mangaId, note) {
        await gql(
            `mutation SetLinkedSources($input: SetMangaMetaInput!) {
                setMangaMeta(input: $input) {
                    meta { key value }
                }
            }`,
            { input: { meta: { mangaId: normalizeIntId(mangaId), key: LINKED_SOURCES_META_KEY, value: String(note ?? '') } } },
        );
        return true;
    },

    /**
     * Stores normalized AniList / MangaUpdates / MyAnimeList tags in Suwayomi manga metadata.
     */
    async setMangaTrackerTags(mangaId, payload = {}) {
        const rawUpdated = Number(payload?.updatedAt);
        const normalized = {
            tags: dedupeTagStrings(payload?.tags),
            sources: dedupeTagStrings(payload?.sources),
            updatedAt: Number.isFinite(rawUpdated) && rawUpdated > 0 ? Math.trunc(rawUpdated) : Date.now(),
        };
        const value = JSON.stringify(normalized);
        await gql(
            `mutation SetMangaTrackerTags($input: SetMangaMetaInput!) {
                setMangaMeta(input: $input) {
                    meta { key value }
                }
            }`,
            { input: { meta: { mangaId: normalizeIntId(mangaId), key: TRACKER_TAGS_META_KEY, value } } },
        );
        return normalized;
    },

    /**
     * Stores normalized MangaDex / AniList / MyAnimeList / MangaUpdates review scores in Suwayomi manga metadata.
     */
    async saveMangaReviewScores(mangaId, scoresPayload = {}) {
        const value = JSON.stringify(scoresPayload && typeof scoresPayload === 'object' ? scoresPayload : {});
        await gql(
            `mutation SaveMangaReviewScores($input: SetMangaMetaInput!) {
                setMangaMeta(input: $input) {
                    meta { key value }
                }
            }`,
            { input: { meta: { mangaId: normalizeIntId(mangaId), key: REVIEW_SCORES_META_KEY, value } } },
        );
        return scoresPayload;
    },

    /**
     * Marks chapters read or unread across multiple manga IDs in chunked GraphQL batches.
     */
    async markMangasRead(mangaIds, isRead = true, onProgress = null) {
        const targetRead = Boolean(isRead);
        const uniqueIds = [...new Set((Array.isArray(mangaIds) ? mangaIds : [])
            .map((id) => Number.parseInt(String(id), 10))
            .filter((id) => Number.isFinite(id) && id > 0))];
        if (uniqueIds.length === 0) {
            return { updatedChapters: 0, updatedMangas: 0 };
        }

        const CHAPTER_FETCH_CHUNK = 50;
        const CHAPTER_UPDATE_CHUNK = 400;
        const toUpdate = [];
        const affectedMangas = new Set();
        const fetchTotal = uniqueIds.length;
        let fetchedCount = 0;

        for (let i = 0; i < uniqueIds.length; i += CHAPTER_FETCH_CHUNK) {
            const batch = uniqueIds.slice(i, i + CHAPTER_FETCH_CHUNK);
            const data = await gql(
                `query ChaptersForMarkRead($ids: [Int!]!) {
                    chapters(filter: { mangaId: { in: $ids } }) {
                        nodes {
                            id
                            mangaId
                            isRead
                        }
                    }
                }`,
                { ids: batch },
            );
            for (const ch of data?.chapters?.nodes ?? []) {
                const chId = Number(ch?.id);
                if (!Number.isFinite(chId) || chId <= 0) continue;
                if (Boolean(ch.isRead) !== targetRead) {
                    toUpdate.push(Math.trunc(chId));
                    const mId = Number(ch?.mangaId);
                    if (Number.isFinite(mId) && mId > 0) affectedMangas.add(Math.trunc(mId));
                }
            }
            fetchedCount += batch.length;
            if (typeof onProgress === 'function') {
                onProgress({ phase: 'fetch', done: fetchedCount, total: fetchTotal });
            }
        }

        let updatedCount = 0;
        for (let i = 0; i < toUpdate.length; i += CHAPTER_UPDATE_CHUNK) {
            const chunk = toUpdate.slice(i, i + CHAPTER_UPDATE_CHUNK);
            await this.updateChapters(chunk, { isRead: targetRead });
            updatedCount += chunk.length;
            if (typeof onProgress === 'function') {
                onProgress({ phase: 'update', done: updatedCount, total: toUpdate.length });
            }
        }

        return {
            updatedChapters: toUpdate.length,
            updatedMangas: affectedMangas.size,
        };
    },

    /**
     * The engine's entry for a title on a source, by its address there, or null when the engine has
     * never seen it. A title linked on another device is found this way.
     */
    async findMangaBySource(sourceId, url) {
        const data = await gql(
            `query FindMangaBySource($sourceId: LongString!, $url: String!) {
                mangas(condition: { sourceId: $sourceId, url: $url }) {
                    nodes { id title inLibrary sourceId url }
                }
            }`,
            { sourceId: String(sourceId), url: String(url ?? '') },
        );
        const nodes = data?.mangas?.nodes ?? [];
        return nodes.length > 0 ? nodes[0] : null;
    },

    /**
     * The engine's full entry for a linked source, or null when it cannot be found. A title linked on
     * the phone may never have been opened on this PC: with `searchTitle`, the source is searched for
     * it, which is what makes the engine record the title.
     */
    async resolveLinkedManga(entry, { searchTitle = '' } = {}) {
        let row = await this.findMangaBySource(entry?.sourceId, entry?.url);
        if (!row && String(searchTitle || '').trim()) {
            const found = await this.fetchSourceManga(String(entry.sourceId), 'SEARCH', 1, String(searchTitle).trim());
            row = (found?.mangas || []).find((m) => String(m?.url ?? '') === String(entry.url)) || null;
        }
        return row ? this.getManga(row.id) : null;
    },

    async getSources() {
        const data = await gql(SOURCES_QUERY);
        return data?.sources?.nodes ?? [];
    },

    /** Installed sources with the package of the extension that provides each one. */
    async getSourcesWithPackage() {
        const data = await gql(
            `query SourcesWithPackage {
                sources {
                    nodes { id name lang extension { pkgName } }
                }
            }`,
        );
        return (data?.sources?.nodes ?? []).map((node) => ({
            id: String(node?.id ?? ''),
            name: node?.name || '',
            lang: node?.lang || '',
            pkgName: node?.extension?.pkgName || '',
        }));
    },

    /** The source's filter list in engine order, so a list index is the filter's position. */
    async getSourceFilters(sourceId) {
        const data = await gql(
            `query SourceFilters($id: LongString!) {
                source(id: $id) {
                    id
                    filters {
                        __typename
                        ... on CheckBoxFilter { name }
                        ... on GroupFilter {
                            name
                            filters {
                                __typename
                                ... on CheckBoxFilter { name }
                            }
                        }
                    }
                }
            }`,
            { id: String(sourceId) },
        );
        return data?.source?.filters ?? [];
    },

    /**
     * The source's own settings in engine order. Saved text values (such as an API key) are reduced
     * to "hasValue" here so they are never handed to the screens.
     */
    async getSourcePreferences(sourceId) {
        const data = await gql(
            `query SourcePreferences($id: LongString!) {
                source(id: $id) {
                    id
                    preferences {
                        __typename
                        ... on EditTextPreference { key title currentValue }
                    }
                }
            }`,
            { id: String(sourceId) },
        );
        return (data?.source?.preferences ?? []).map((pref, position) => ({
            position,
            type: pref?.__typename || '',
            key: pref?.key || '',
            title: pref?.title || '',
            hasValue: typeof pref?.currentValue === 'string' && pref.currentValue.trim().length > 0,
        }));
    },

    async setSourceTextPreference(sourceId, position, value) {
        await gql(
            `mutation UpdateSourcePreference($input: UpdateSourcePreferenceInput!) {
                updateSourcePreference(input: $input) {
                    source { id }
                }
            }`,
            {
                input: {
                    source: String(sourceId),
                    change: { position: normalizeIntId(position), editTextState: String(value ?? '') },
                },
            },
        );
        return true;
    },

    async fetchSourceManga(sourceId, type = 'POPULAR', page = 1, query = null, filters = null) {
        const normalizedType = String(type || 'POPULAR').toUpperCase();
        if (!ALLOWED_SOURCE_MANGA_TYPES.has(normalizedType)) {
            throw new Error(`Unsupported source browse type: ${type}`);
        }
        const safePage = Math.max(1, Math.trunc(Number(page) || 1));
        if (Array.isArray(filters) && filters.length > 0) {
            // The engine only applies source filters to a search request.
            if (normalizedType !== 'SEARCH') {
                throw new Error('Source filters need the SEARCH browse type.');
            }
            const filtered = await gql(
                `mutation FetchSourceMangaFiltered($source: LongString!, $page: Int!, $query: String, $filters: [FilterChangeInput!]) {
                    fetchSourceManga(input: { source: $source, type: SEARCH, page: $page, query: $query, filters: $filters }) {
                        hasNextPage
                        mangas {
                            id
                            title
                            thumbnailUrl
                            inLibrary
                            sourceId
                            url
                            chapters { totalCount }
                            latestUploadedChapter { id name chapterNumber uploadDate }
                            highestNumberedChapter { id name chapterNumber }
                        }
                    }
                }`,
                { source: String(sourceId), page: safePage, query: String(query ?? ''), filters },
            );
            return filtered?.fetchSourceManga ?? { hasNextPage: false, mangas: [] };
        }
        const hasQuery = normalizedType === 'SEARCH' || (typeof query === 'string' && query.length > 0);
        const mutation = hasQuery
            ? `mutation FetchSourceManga($source: LongString!, $page: Int!, $query: String) {
                fetchSourceManga(input: { source: $source, type: ${normalizedType}, page: $page, query: $query }) {
                    hasNextPage
                    mangas {
                        id
                        title
                        thumbnailUrl
                        inLibrary
                        sourceId
                        url
                        chapters { totalCount }
                        latestUploadedChapter { id name chapterNumber uploadDate }
                        highestNumberedChapter { id name chapterNumber }
                    }
                }
            }`
            : `mutation FetchSourceManga($source: LongString!, $page: Int!) {
                fetchSourceManga(input: { source: $source, type: ${normalizedType}, page: $page }) {
                    hasNextPage
                    mangas {
                        id
                        title
                        thumbnailUrl
                        inLibrary
                        sourceId
                        url
                        chapters { totalCount }
                        latestUploadedChapter { id name chapterNumber uploadDate }
                        highestNumberedChapter { id name chapterNumber }
                    }
                }
            }`;
        const variables = hasQuery
            ? { source: String(sourceId), page: safePage, query: String(query ?? '') }
            : { source: String(sourceId), page: safePage };
        const data = await gql(mutation, variables);
        return data?.fetchSourceManga ?? { hasNextPage: false, mangas: [] };
    },

    async fetchMangaChaptersSummary(id) {
        const parseEpochMs = (value) => {
            if (value === null || value === undefined || value === '') return 0;
            const n = Number(value);
            if (!Number.isFinite(n) || n <= 0) return 0;
            return n < 1e12 ? Math.trunc(n * 1000) : Math.trunc(n);
        };
        const validChapterNumber = (value) => {
            if (value === null || value === undefined || value === '') return null;
            const n = Number(value);
            return Number.isFinite(n) && n >= 0 ? n : null;
        };

        const data = await gql(
            `mutation FetchMangaChaptersSummary($id: Int!) {
                fetchMangaAndChapters(input: { id: $id, fetchManga: false, fetchChapters: true }) {
                    manga {
                        id
                        chapters { totalCount }
                        latestUploadedChapter { id name chapterNumber uploadDate }
                        highestNumberedChapter { id name chapterNumber }
                    }
                    chapters { id name chapterNumber uploadDate }
                }
            }`,
            { id: normalizeIntId(id) },
        );

        const payload = data?.fetchMangaAndChapters ?? {};
        const manga = payload.manga ?? {};
        const chapters = Array.isArray(payload.chapters) ? payload.chapters : [];

        const rawTotal = manga?.chapters?.totalCount;
        const totalNum = rawTotal === null || rawTotal === undefined || rawTotal === '' ? NaN : Number(rawTotal);
        const totalCount = Number.isFinite(totalNum) && totalNum > 0
            ? Math.trunc(totalNum)
            : chapters.length;

        let latestChapterNumber = validChapterNumber(manga?.highestNumberedChapter?.chapterNumber);
        let fallbackHighestChapter = null;
        let fallbackLatestChapter = null;
        let fallbackLatestMs = 0;

        for (const ch of chapters) {
            if (!ch) continue;
            const chNum = validChapterNumber(ch.chapterNumber);
            if (chNum !== null) {
                if (latestChapterNumber === null || chNum > latestChapterNumber) {
                    latestChapterNumber = chNum;
                }
                if (
                    !fallbackHighestChapter
                    || chNum > (validChapterNumber(fallbackHighestChapter.chapterNumber) ?? -1)
                ) {
                    fallbackHighestChapter = ch;
                }
            }
            const chMs = parseEpochMs(ch.uploadDate);
            if (chMs > fallbackLatestMs) {
                fallbackLatestMs = chMs;
                fallbackLatestChapter = ch;
            }
        }

        if (latestChapterNumber === null) {
            latestChapterNumber = validChapterNumber(manga?.latestUploadedChapter?.chapterNumber);
        }

        const mangaHighestNum = validChapterNumber(manga?.highestNumberedChapter?.chapterNumber);
        const latestUploadDate = parseEpochMs(manga?.latestUploadedChapter?.uploadDate) || fallbackLatestMs;
        const latestChapterName = String(
            manga?.latestUploadedChapter?.name
            || fallbackLatestChapter?.name
            || (mangaHighestNum !== null ? manga?.highestNumberedChapter?.name : '')
            || fallbackHighestChapter?.name
            || manga?.highestNumberedChapter?.name
            || '',
        ).trim();

        return {
            totalCount,
            latestChapterNumber,
            latestChapterName,
            latestUploadDate,
        };
    },

    async getExtensions() {
        const data = await gql(EXTENSIONS_QUERY);
        return data?.extensions?.nodes ?? [];
    },

    async refreshExtensions() {
        const data = await gql(
            `mutation RefreshExtensions {
                fetchExtensions(input: {}) {
                    extensions {
                        pkgName
                        name
                        lang
                        versionName
                        iconUrl
                        isInstalled
                        hasUpdate
                        isObsolete
                        contentWarning
                        storeIndexUrl
                    }
                }
            }`,
        );
        return data?.fetchExtensions?.extensions ?? [];
    },

    async updateExtension(pkgName, patch = {}) {
        const patchLiteral = buildPatchLiteral(patch, {
            install: 'boolean',
            uninstall: 'boolean',
            update: 'boolean',
        });
        if (!patchLiteral) {
            throw new Error('updateExtension requires at least one patch flag.');
        }
        const data = await gql(
            `mutation UpdateExtension($id: String!) {
                updateExtension(input: { id: $id, patch: { ${patchLiteral} } }) {
                    extension {
                        pkgName
                        name
                        isInstalled
                        hasUpdate
                        versionName
                    }
                }
            }`,
            { id: String(pkgName) },
        );
        return data?.updateExtension?.extension ?? null;
    },

    async getExtensionStores() {
        const data = await gql(EXTENSION_STORES_QUERY);
        return data?.extensionStores?.nodes ?? [];
    },

    async addExtensionStore(indexUrl) {
        const data = await gql(
            `mutation AddExtensionStore($indexUrl: String!) {
                addExtensionStore(input: { indexUrl: $indexUrl }) {
                    extensionStore {
                        indexUrl
                        name
                        badgeLabel
                        signingKey
                    }
                }
            }`,
            { indexUrl: String(indexUrl).trim() },
        );
        return data?.addExtensionStore?.extensionStore ?? null;
    },

    async removeExtensionStore(indexUrl) {
        const data = await gql(
            `mutation RemoveExtensionStore($indexUrl: String!) {
                removeExtensionStore(input: { indexUrl: $indexUrl }) {
                    extensionStore {
                        indexUrl
                    }
                }
            }`,
            { indexUrl: String(indexUrl) },
        );
        return data?.removeExtensionStore?.extensionStore ?? null;
    },

    async updateManga(id, patch = {}) {
        const patchLiteral = buildPatchLiteral(patch, {
            inLibrary: 'boolean',
        });
        if (!patchLiteral) {
            throw new Error('updateManga requires at least one patch field.');
        }
        const data = await gql(
            `mutation UpdateManga($id: Int!) {
                updateManga(input: { id: $id, patch: { ${patchLiteral} } }) {
                    manga {
                        id
                        inLibrary
                    }
                }
            }`,
            { id: normalizeIntId(id) },
        );
        return data?.updateManga?.manga ?? null;
    },

    async setMangaCategories(id, categoryIds = []) {
        const normalizedIds = Array.isArray(categoryIds)
            ? categoryIds.map((catId) => normalizeIntId(catId))
            : [];
        const data = await gql(
            `mutation SetMangaCategories($id: Int!, $addToCategories: [Int!]) {
                updateMangaCategories(input: {
                    id: $id,
                    patch: { clearCategories: true, addToCategories: $addToCategories }
                }) {
                    manga {
                        id
                        categories {
                            nodes {
                                id
                                name
                            }
                        }
                    }
                }
            }`,
            { id: normalizeIntId(id), addToCategories: normalizedIds },
        );
        return data?.updateMangaCategories?.manga ?? null;
    },

    async updateChapter(id, patch = {}) {
        const patchLiteral = buildPatchLiteral(patch, {
            isRead: 'boolean',
            isBookmarked: 'boolean',
            lastPageRead: 'int',
        });
        if (!patchLiteral) {
            throw new Error('updateChapter requires at least one patch field.');
        }
        const data = await gql(
            `mutation UpdateChapter($id: Int!) {
                updateChapter(input: { id: $id, patch: { ${patchLiteral} } }) {
                    chapter {
                        id
                        isRead
                        isBookmarked
                        lastPageRead
                    }
                }
            }`,
            { id: normalizeIntId(id) },
        );
        return data?.updateChapter?.chapter ?? null;
    },

    async updateChapters(ids = [], patch = {}) {
        const normalizedIds = Array.isArray(ids) ? ids.map((chId) => normalizeIntId(chId)) : [];
        if (normalizedIds.length === 0) return [];
        const patchLiteral = buildPatchLiteral(patch, {
            isRead: 'boolean',
            isBookmarked: 'boolean',
        });
        if (!patchLiteral) {
            throw new Error('updateChapters requires at least one patch field.');
        }
        const data = await gql(
            `mutation UpdateChapters($ids: [Int!]!) {
                updateChapters(input: { ids: $ids, patch: { ${patchLiteral} } }) {
                    chapters {
                        id
                        isRead
                        isBookmarked
                    }
                }
            }`,
            { ids: normalizedIds },
        );
        return data?.updateChapters?.chapters ?? [];
    },

    async fetchChapterPages(chapterId) {
        const data = await gql(
            `mutation FetchChapterPages($chapterId: Int!) {
                fetchChapterPages(input: { chapterId: $chapterId }) {
                    chapter {
                        id
                        pageCount
                    }
                    pages
                }
            }`,
            { chapterId: normalizeIntId(chapterId) },
        );
        return data?.fetchChapterPages ?? { chapter: null, pages: [] };
    },

    async triggerLibraryUpdate() {
        const data = await gql(
            `mutation TriggerLibraryUpdate {
                updateLibrary(input: {}) {
                    updateStatus {
                        jobsInfo {
                            isRunning
                            totalJobs
                            finishedJobs
                        }
                    }
                }
            }`,
        );
        return data?.updateLibrary?.updateStatus ?? null;
    },

    async getLibraryUpdateStatus() {
        const data = await gql(LIBRARY_UPDATE_STATUS_QUERY);
        return data?.libraryUpdateStatus ?? null;
    },

    async getDownloadStatus() {
        const data = await gql(DOWNLOAD_STATUS_QUERY);
        return data?.downloadStatus ?? null;
    },

    async enqueueDownloads(ids = []) {
        const normalizedIds = Array.isArray(ids) ? ids.map((chId) => normalizeIntId(chId)) : [];
        if (normalizedIds.length === 0) return null;
        const data = await gql(
            `mutation EnqueueDownloads($ids: [Int!]!) {
                enqueueChapterDownloads(input: { ids: $ids }) {
                    downloadStatus {
                        state
                    }
                }
            }`,
            { ids: normalizedIds },
        );
        return data?.enqueueChapterDownloads?.downloadStatus ?? null;
    },

    async deleteDownloads(ids = []) {
        const normalizedIds = Array.isArray(ids) ? ids.map((chId) => normalizeIntId(chId)) : [];
        if (normalizedIds.length === 0) return [];
        const data = await gql(
            `mutation DeleteDownloads($ids: [Int!]!) {
                deleteDownloadedChapters(input: { ids: $ids }) {
                    chapters {
                        id
                        isDownloaded
                    }
                }
            }`,
            { ids: normalizedIds },
        );
        return data?.deleteDownloadedChapters?.chapters ?? [];
    },

    async startDownloader() {
        const data = await gql(
            `mutation StartDownloader {
                startDownloader(input: {}) {
                    downloadStatus { state }
                }
            }`,
        );
        return data?.startDownloader?.downloadStatus ?? null;
    },

    async stopDownloader() {
        const data = await gql(
            `mutation StopDownloader {
                stopDownloader(input: {}) {
                    downloadStatus { state }
                }
            }`,
        );
        return data?.stopDownloader?.downloadStatus ?? null;
    },

    async clearDownloader() {
        const data = await gql(
            `mutation ClearDownloader {
                clearDownloader(input: {}) {
                    downloadStatus { state }
                }
            }`,
        );
        return data?.clearDownloader?.downloadStatus ?? null;
    },

    async createCategory(name) {
        const data = await gql(
            `mutation CreateCategory($name: String!) {
                createCategory(input: { name: $name }) {
                    category {
                        id
                        name
                        order
                        default
                    }
                }
            }`,
            { name: String(name).trim() },
        );
        return data?.createCategory?.category ?? null;
    },

    async renameCategory(id, name) {
        const data = await gql(
            `mutation RenameCategory($id: Int!, $name: String!) {
                updateCategory(input: { id: $id, patch: { name: $name } }) {
                    category {
                        id
                        name
                        order
                        default
                    }
                }
            }`,
            { id: normalizeIntId(id), name: String(name).trim() },
        );
        return data?.updateCategory?.category ?? null;
    },

    async deleteCategory(id) {
        const data = await gql(
            `mutation DeleteCategory($categoryId: Int!) {
                deleteCategory(input: { categoryId: $categoryId }) {
                    category { id }
                }
            }`,
            { categoryId: normalizeIntId(id) },
        );
        return data?.deleteCategory?.category ?? null;
    },

    async createBackupUrl() {
        const data = await gql(
            `mutation CreateBackup {
                createBackup(input: {}) {
                    url
                }
            }`,
        );
        return resolveAssetUrl(data?.createBackup?.url ?? '');
    },

    async restoreBackupFile(file) {
        if (!file) {
            throw new Error('No backup file selected.');
        }
        const formData = new FormData();
        formData.append('backup.proto.gz', file, file.name || 'backup.tachibk');

        const response = await fetch(BACKUP_IMPORT_ENDPOINT, {
            method: 'POST',
            body: formData,
        });

        if (!response.ok) {
            let detail = '';
            try {
                detail = (await response.text()).slice(0, 200);
            } catch {
                detail = '';
            }
            throw new Error(
                detail
                    ? `Backup restore failed (HTTP ${response.status}): ${detail}`
                    : `Backup restore failed (HTTP ${response.status}). This server version may not support REST import.`,
            );
        }

        const contentType = response.headers.get('content-type') || '';
        if (contentType.includes('application/json')) {
            return response.json();
        }
        return { ok: true };
    },

    async getTrackers() {
        try {
            const data = await gql(
                `query Trackers {
                    trackers {
                        nodes {
                            id
                            name
                            icon
                            isLoggedIn
                            isTokenExpired
                            authUrl
                        }
                    }
                }`,
            );
            return data?.trackers?.nodes ?? [];
        } catch {
            const data = await gql(
                `query TrackersFallback {
                    trackers {
                        nodes {
                            id
                            name
                            isLoggedIn
                        }
                    }
                }`,
            );
            return data?.trackers?.nodes ?? [];
        }
    },

    /** Finishes a browser sign-in. callbackUrl is the full address the tracker sent the browser back to. */
    async loginTrackerOAuth(trackerId, callbackUrl) {
        const data = await gql(
            `mutation LoginTrackerOAuth($input: LoginTrackerOAuthInput!) {
                loginTrackerOAuth(input: $input) {
                    isLoggedIn
                    tracker { id name isLoggedIn }
                }
            }`,
            { input: { trackerId: normalizeIntId(trackerId), callbackUrl: String(callbackUrl ?? '') } },
        );
        return data?.loginTrackerOAuth ?? { isLoggedIn: false };
    },

    /** Value of an engine-wide note, or null when it was never written. */
    async getGlobalMeta(key) {
        // "meta(key)" fails for a missing key, so ask for the list filtered to this key instead.
        const data = await gql(
            `query GlobalMeta($key: String!) {
                metas(condition: { key: $key }) {
                    nodes { key value }
                }
            }`,
            { key: String(key) },
        );
        const node = (data?.metas?.nodes ?? []).find((n) => n?.key === String(key));
        return typeof node?.value === 'string' ? node.value : null;
    },

    async setGlobalMeta(key, value) {
        await gql(
            `mutation SetGlobalMeta($input: SetGlobalMetaInput!) {
                setGlobalMeta(input: $input) {
                    meta { key value }
                }
            }`,
            { input: { meta: { key: String(key), value: String(value ?? '') } } },
        );
        return true;
    },

    async deleteGlobalMeta(key) {
        await gql(
            `mutation DeleteGlobalMeta($input: DeleteGlobalMetaInput!) {
                deleteGlobalMeta(input: $input) {
                    meta { key }
                }
            }`,
            { input: { key: String(key) } },
        );
        return true;
    },

    async searchTracker(trackerId, query) {
        const data = await gql(
            `query SearchTracker($input: SearchTrackerInput!) {
                searchTracker(input: $input) {
                    trackSearches {
                        remoteId
                        title
                        coverUrl
                        summary
                        publishingStatus
                        totalChapters
                        trackingUrl
                    }
                }
            }`,
            {
                input: {
                    trackerId: normalizeIntId(trackerId),
                    query: String(query ?? ''),
                },
            },
        );
        return data?.searchTracker?.trackSearches ?? [];
    },

    async bindTrack(mangaId, trackerId, remoteId) {
        const data = await gql(
            `mutation BindTrack($input: BindTrackInput!) {
                bindTrack(input: $input) {
                    trackRecord {
                        id
                        mangaId
                        trackerId
                        remoteId
                        title
                        status
                        lastChapterRead
                        totalChapters
                        score
                        remoteUrl
                    }
                }
            }`,
            {
                input: {
                    mangaId: normalizeIntId(mangaId),
                    trackerId: normalizeIntId(trackerId),
                    remoteId: String(remoteId ?? ''),
                },
            },
        );
        return data?.bindTrack?.trackRecord ?? null;
    },

    async updateTrack(recordId, patch = {}) {
        const input = { recordId: normalizeIntId(recordId) };
        if (patch && typeof patch === 'object') {
            if (Object.prototype.hasOwnProperty.call(patch, 'status') && patch.status !== undefined) {
                const parsed = Math.trunc(Number(patch.status));
                if (Number.isFinite(parsed)) input.status = parsed;
            }
            if (Object.prototype.hasOwnProperty.call(patch, 'lastChapterRead') && patch.lastChapterRead !== undefined) {
                const parsed = Number(patch.lastChapterRead);
                if (Number.isFinite(parsed)) input.lastChapterRead = parsed;
            }
            if (Object.prototype.hasOwnProperty.call(patch, 'score') && patch.score !== undefined) {
                const parsed = Number(patch.score);
                if (Number.isFinite(parsed)) input.score = parsed;
            }
            if (Object.prototype.hasOwnProperty.call(patch, 'startDate') && patch.startDate !== undefined) {
                input.startDate = patch.startDate === null ? null : String(patch.startDate);
            }
            if (Object.prototype.hasOwnProperty.call(patch, 'finishDate') && patch.finishDate !== undefined) {
                input.finishDate = patch.finishDate === null ? null : String(patch.finishDate);
            }
        }
        const data = await gql(
            `mutation UpdateTrack($input: UpdateTrackInput!) {
                updateTrack(input: $input) {
                    trackRecord {
                        id
                        status
                        lastChapterRead
                        score
                    }
                }
            }`,
            { input },
        );
        return data?.updateTrack?.trackRecord ?? null;
    },

    async unbindTrack(recordId) {
        const data = await gql(
            `mutation UnbindTrack($input: UnbindTrackInput!) {
                unbindTrack(input: $input) {
                    trackRecord {
                        id
                    }
                }
            }`,
            {
                input: {
                    recordId: normalizeIntId(recordId),
                },
            },
        );
        return data?.unbindTrack?.trackRecord ?? null;
    },

    async loginTrackerCredentials(trackerId, username, password) {
        const data = await gql(
            `mutation LoginTrackerCredentials($input: LoginTrackerCredentialsInput!) {
                loginTrackerCredentials(input: $input) {
                    isLoggedIn
                    tracker {
                        id
                        name
                        isLoggedIn
                    }
                }
            }`,
            {
                input: {
                    trackerId: normalizeIntId(trackerId),
                    username: String(username ?? ''),
                    password: String(password ?? ''),
                },
            },
        );
        return data?.loginTrackerCredentials ?? null;
    },

    async logoutTracker(trackerId) {
        const data = await gql(
            `mutation LogoutTracker($input: LogoutTrackerInput!) {
                logoutTracker(input: $input) {
                    isLoggedIn
                    tracker {
                        id
                        name
                        isLoggedIn
                    }
                }
            }`,
            {
                input: {
                    trackerId: normalizeIntId(trackerId),
                },
            },
        );
        return data?.logoutTracker ?? null;
    },
};

let cachedSyncConfigPromise = null;

function normalizeBridgeConfig(raw, fallbackApiBase = DEFAULT_BRIDGE_API_BASE) {
    if (!raw || typeof raw.token !== 'string' || !raw.token) {
        return null;
    }
    const rawBase = typeof raw.apiBase === 'string' && raw.apiBase.trim()
        ? raw.apiBase.trim()
        : fallbackApiBase;
    const normalizedBase = rawBase.replace(/\/+$/, '');
    activeBridgeApiBase = normalizedBase;
    return {
        apiBase: normalizedBase,
        token: raw.token,
        version: raw.version || '',
        build: Number.isFinite(Number(raw.build)) ? Math.trunc(Number(raw.build)) : 0,
        suwayomiVersion: raw.suwayomiVersion || '',
    };
}

async function fetchSyncHandshake(apiBase) {
    try {
        const base = (apiBase || DEFAULT_BRIDGE_API_BASE).replace(/\/+$/, '');
        const response = await fetch(`${base}/sync/handshake?_t=${Date.now()}`, {
            cache: 'no-store',
            mode: 'cors',
            headers: { Accept: 'application/json' },
        });
        if (!response.ok) return null;
        const data = await response.json();
        if (!data || data.ok !== true || typeof data.token !== 'string' || !data.token) {
            return null;
        }
        return normalizeBridgeConfig(data, base);
    } catch {
        return null;
    }
}

async function fetchSyncConfig(force = false) {
    let apiBase = DEFAULT_BRIDGE_API_BASE;
    let fileConfig = null;
    try {
        const separator = SYNC_CONFIG_ENDPOINT.includes('?') ? '&' : '?';
        const response = await fetch(`${SYNC_CONFIG_ENDPOINT}${separator}_t=${Date.now()}`, {
            cache: 'no-store',
        });
        if (response.ok) {
            const cfg = await response.json();
            if (cfg && typeof cfg.apiBase === 'string' && cfg.apiBase.trim()) {
                apiBase = cfg.apiBase.trim().replace(/\/+$/, '');
            }
            fileConfig = normalizeBridgeConfig(cfg, apiBase);
        }
    } catch {
        fileConfig = null;
    }

    if (force || !fileConfig) {
        const liveConfig = await fetchSyncHandshake(apiBase);
        if (liveConfig) {
            return liveConfig;
        }
    }

    return fileConfig;
}

async function syncRequest(path, { method = 'GET', body } = {}, hasRetried = false) {
    const config = await syncBridge.loadConfig();
    if (!config) {
        return {
            ok: false,
            offline: true,
            error: 'Desktop sync bridge is not running.',
            status: { ...OFFLINE_SYNC_STATUS },
        };
    }

    const headers = {
        Accept: 'application/json',
        'X-Meowmi-Token': config.token,
    };
    const init = { method, headers };
    if (body !== undefined) {
        headers['Content-Type'] = 'application/json';
        init.body = JSON.stringify(body);
    }

    try {
        const response = await fetch(`${config.apiBase}${path}`, init);
        const text = await response.text();
        let data = null;
        try {
            data = text ? JSON.parse(text) : null;
        } catch {
            data = null;
        }
        if (!response.ok) {
            const isAuthStatus = response.status === 403 || response.status === 401;
            if (isAuthStatus && !hasRetried) {
                const refreshed = await syncBridge.loadConfig(true);
                if (refreshed) {
                    return syncRequest(path, { method, body }, true);
                }
            }
            const message = data?.error || (isAuthStatus
                ? 'Bridge authorization failed. Click Reconnect.'
                : `Sync bridge returned HTTP ${response.status}`);
            const code = data?.code || (isAuthStatus ? 'INVALID_TOKEN' : `HTTP_${response.status}`);
            const fallbackStatus = {
                ...OFFLINE_SYNC_STATUS,
                available: true,
                authError: isAuthStatus,
                statusText: message,
                lastError: message,
            };
            return {
                ok: false,
                offline: false,
                httpStatus: response.status,
                code,
                authError: isAuthStatus,
                error: message,
                status: data?.status
                    ? {
                        ...data.status,
                        available: true,
                        authError: isAuthStatus || Boolean(data.status.authError),
                        lastError: data.status.lastError || message,
                    }
                    : fallbackStatus,
            };
        }
        return data ?? { ok: true };
    } catch {
        return {
            ok: false,
            offline: true,
            error: 'Cannot reach local sync bridge.',
            status: { ...OFFLINE_SYNC_STATUS },
        };
    }
}

export const syncBridge = {
    loadConfig(force = false) {
        if (force || !cachedSyncConfigPromise) {
            const p = fetchSyncConfig(force).then((cfg) => {
                if (!cfg && cachedSyncConfigPromise === p) {
                    cachedSyncConfigPromise = null;
                }
                return cfg;
            }).catch(() => {
                if (cachedSyncConfigPromise === p) {
                    cachedSyncConfigPromise = null;
                }
                return null;
            });
            cachedSyncConfigPromise = p;
        }
        return cachedSyncConfigPromise;
    },

    async getStatus() {
        const result = await syncRequest('/sync/status', { method: 'GET' });
        if (result && result.available === true) {
            return result;
        }
        if (result && result.status && result.status.available === true) {
            return result.status;
        }
        return { ...OFFLINE_SYNC_STATUS };
    },

    async saveCredentials(clientId, clientSecret) {
        return syncRequest('/sync/credentials', {
            method: 'POST',
            body: { clientId: String(clientId ?? ''), clientSecret: String(clientSecret ?? '') },
        });
    },

    async login() {
        return syncRequest('/sync/login', { method: 'POST' });
    },

    async logout() {
        return syncRequest('/sync/logout', { method: 'POST' });
    },

    async runSync() {
        return syncRequest('/sync/run', { method: 'POST' });
    },

    async setAutoSync(enabled) {
        return syncRequest('/sync/autosync', {
            method: 'POST',
            body: { enabled: Boolean(enabled) },
        });
    },

    async updateSettings(patch = {}) {
        const body = {};
        if (patch && typeof patch === 'object') {
            if (Object.prototype.hasOwnProperty.call(patch, 'backupDownloadedChapters')) {
                body.backupDownloadedChapters = Boolean(patch.backupDownloadedChapters);
            }
            if (Object.prototype.hasOwnProperty.call(patch, 'deleteDriveBackupOnLocalDelete')) {
                body.deleteDriveBackupOnLocalDelete = Boolean(patch.deleteDriveBackupOnLocalDelete);
            }
            if (Object.prototype.hasOwnProperty.call(patch, 'autoSyncIntervalMinutes')) {
                const parsed = Math.trunc(Number(patch.autoSyncIntervalMinutes));
                if (Number.isFinite(parsed)) {
                    body.autoSyncIntervalMinutes = parsed;
                }
            }
            if (Object.prototype.hasOwnProperty.call(patch, 'autoSynopsisEnabled')) {
                body.autoSynopsisEnabled = Boolean(patch.autoSynopsisEnabled);
            }
        }
        return syncRequest('/sync/settings', {
            method: 'POST',
            body,
        });
    },

    async confirmRemoval(token, action) {
        const normalizedAction = String(action ?? '').trim();
        if (normalizedAction !== 'confirm' && normalizedAction !== 'cancel') {
            throw new Error("confirmRemoval action must be 'confirm' or 'cancel'.");
        }
        return syncRequest('/sync/confirm-removal', {
            method: 'POST',
            body: {
                token: String(token ?? ''),
                action: normalizedAction,
            },
        });
    },
};

/**
 * MangaDex Follows. The launcher talks to MangaDex; this page only ever receives lists and short
 * failure codes, never a token. Nothing here changes anything on the MangaDex account.
 */
export const mangaDexBridge = {
    getStatus() {
        return syncRequest('/mangadex/status', { method: 'GET' });
    },

    getLibrary() {
        return syncRequest('/mangadex/library', { method: 'GET' });
    },

    signIn({ username, password, clientId, clientSecret } = {}) {
        return syncRequest('/mangadex/sign-in', {
            method: 'POST',
            body: {
                username: String(username ?? ''),
                password: String(password ?? ''),
                clientId: String(clientId ?? ''),
                clientSecret: String(clientSecret ?? ''),
            },
        });
    },

    signOut() {
        return syncRequest('/mangadex/sign-out', { method: 'POST' });
    },

    fetchPublicList(listIdOrUrl) {
        return syncRequest('/mangadex/public-list', {
            method: 'POST',
            body: { listIdOrUrl: String(listIdOrUrl ?? '') },
        });
    },

    fetchPublicDetails(ids) {
        return syncRequest('/mangadex/public-details', {
            method: 'POST',
            body: { ids: Array.isArray(ids) ? ids : [] },
        });
    },
};

export const vaultBridge = {
    async getStatus() {
        const result = await syncRequest('/vault/status', { method: 'GET' });
        // Missing visibility lists must not become a successful "everything is public" response.
        const v = result?.vault;
        const names = list => Array.isArray(list) && list.every(name => typeof name === 'string');
        if (result?.ok === true && v?.visibilityVerified !== false &&
            typeof v?.enabled === 'boolean' && typeof v.isUnlocked === 'boolean'
            && names(v.hiddenCategoryNames) && names(v.hiddenMangaKeys)) {
            return {
                ok: true,
                vault: normalizeVaultState(v),
            };
        }
        if (result && result.offline) {
            return createOfflineVaultResponse(true);
        }
        return createOfflineVaultResponse(false, result?.error || '');
    },

    async setup(pin, acceptedLocalDbCaveat) {
        return syncRequest('/vault/setup', {
            method: 'POST',
            body: {
                pin: String(pin ?? ''),
                acceptedLocalDbCaveat: Boolean(acceptedLocalDbCaveat),
            },
        });
    },

    async unlock(pin) {
        return syncRequest('/vault/unlock', {
            method: 'POST',
            body: {
                pin: String(pin ?? ''),
            },
        });
    },

    async lock() {
        return syncRequest('/vault/lock', {
            method: 'POST',
        });
    },

    async disable(pin) {
        return syncRequest('/vault/disable', {
            method: 'POST',
            body: {
                pin: String(pin ?? ''),
            },
        });
    },
};

export const driveBridge = {
    async listLibrary(folderId = '') {
        const cleanId = String(folderId ?? '').trim();
        const qs = cleanId ? `?folderId=${encodeURIComponent(cleanId)}` : '';
        return syncRequest(`/drive/library${qs}`, { method: 'GET' });
    },

    async getMangaBackups(mangaKey = '', title = '') {
        const params = new URLSearchParams();
        if (mangaKey !== undefined && mangaKey !== null && String(mangaKey).trim()) {
            params.set('mangaKey', String(mangaKey).trim());
        }
        if (title !== undefined && title !== null && String(title).trim()) {
            params.set('title', String(title).trim());
        }
        const qs = params.toString();
        return syncRequest(`/drive/manga${qs ? `?${qs}` : ''}`, { method: 'GET' });
    },

    async getChapterPages(opts = {}) {
        const params = new URLSearchParams();
        if (opts && typeof opts === 'object') {
            if (opts.fileId !== undefined && opts.fileId !== null && String(opts.fileId).trim()) {
                params.set('fileId', String(opts.fileId).trim());
            } else {
                if (opts.mangaKey !== undefined && opts.mangaKey !== null && String(opts.mangaKey).trim()) {
                    params.set('mangaKey', String(opts.mangaKey).trim());
                }
                if (opts.chapterUrl !== undefined && opts.chapterUrl !== null && String(opts.chapterUrl).trim()) {
                    params.set('chapterUrl', String(opts.chapterUrl).trim());
                }
                if (opts.title !== undefined && opts.title !== null && String(opts.title).trim()) {
                    params.set('title', String(opts.title).trim());
                }
                if (opts.chapterName !== undefined && opts.chapterName !== null && String(opts.chapterName).trim()) {
                    params.set('chapterName', String(opts.chapterName).trim());
                }
                if (opts.chapterNum !== undefined && opts.chapterNum !== null && String(opts.chapterNum).trim() !== '') {
                    params.set('chapterNum', String(opts.chapterNum));
                }
            }
        }
        const qs = params.toString();
        return syncRequest(`/drive/chapter/pages${qs ? `?${qs}` : ''}`, { method: 'GET' });
    },

    async backupChapter(chapterId) {
        return syncRequest('/drive/chapter/backup', {
            method: 'POST',
            body: { chapterId: normalizeIntId(chapterId) },
        });
    },

    async deleteChapterBackup(opts = {}) {
        const body = {};
        if (opts && typeof opts === 'object') {
            if (opts.fileId !== undefined && opts.fileId !== null && String(opts.fileId).trim()) {
                body.fileId = String(opts.fileId).trim();
            }
            if (opts.chapterHash !== undefined && opts.chapterHash !== null && String(opts.chapterHash).trim()) {
                body.chapterHash = String(opts.chapterHash).trim();
            }
        }
        return syncRequest('/drive/chapter/delete', {
            method: 'POST',
            body,
        });
    },

    async getBackupStatus() {
        return syncRequest('/drive/backup/status', { method: 'GET' });
    },

    async backupAllDownloads() {
        return syncRequest('/drive/backup/all', { method: 'POST' });
    },
};

export const synopsisBridge = {
    async lookup(title, { malId, muId } = {}) {
        const params = new URLSearchParams();
        if (title !== undefined && title !== null && String(title).trim()) {
            params.set('title', String(title).trim());
        }
        if (malId !== undefined && malId !== null && String(malId).trim()) {
            params.set('malId', String(malId).trim());
        }
        if (muId !== undefined && muId !== null && String(muId).trim()) {
            params.set('muId', String(muId).trim());
        }
        const qs = params.toString();
        return syncRequest(`/synopsis/lookup${qs ? `?${qs}` : ''}`, { method: 'GET' });
    },

    async getSaved(mangaKey) {
        const key = String(mangaKey ?? '').trim();
        const qs = key ? `?mangaKey=${encodeURIComponent(key)}` : '';
        return syncRequest(`/synopsis/get${qs}`, { method: 'GET' });
    },

    async save(mangaKey, synopsis, source) {
        return syncRequest('/synopsis/save', {
            method: 'POST',
            body: {
                mangaKey: String(mangaKey ?? ''),
                synopsis: String(synopsis ?? ''),
                source: String(source ?? ''),
            },
        });
    },
};

export const tagsBridge = {
    lookup({ title, anilistId, malId, muId } = {}) {
        const body = {
            title: String(title ?? '').trim(),
        };
        const cleanAnilist = Math.trunc(Number(anilistId) || 0);
        const cleanMal = Math.trunc(Number(malId) || 0);
        const cleanMu = Math.trunc(Number(muId) || 0);
        if (cleanAnilist > 0) body.anilistId = cleanAnilist;
        if (cleanMal > 0) body.malId = cleanMal;
        if (cleanMu > 0) body.muId = cleanMu;
        return syncRequest('/tags/lookup', {
            method: 'POST',
            body,
        });
    },
};

export const similarBridge = {
    lookup({ title, anilistId } = {}) {
        return syncRequest('/similar/lookup', {
            method: 'POST',
            body: {
                title: String(title ?? ''),
                anilistId: Number(anilistId) || 0,
            },
        });
    },
};

export const scoreBridge = {
    lookup(payload = {}) {
        const src = payload && typeof payload === 'object' ? payload : {};
        const body = {
            title: String(src.title ?? '').trim(),
        };
        if (Array.isArray(src.alternativeTitles) && src.alternativeTitles.length > 0) {
            body.alternativeTitles = src.alternativeTitles
                .filter((t) => typeof t === 'string' && t.trim())
                .map((t) => t.trim());
        }
        const malId = Math.trunc(Number(src.malId) || 0);
        const anilistId = Math.trunc(Number(src.anilistId) || 0);
        const mangaUpdatesId = Math.trunc(Number(src.mangaUpdatesId) || 0);
        if (malId > 0) body.malId = malId;
        if (anilistId > 0) body.anilistId = anilistId;
        if (mangaUpdatesId > 0) body.mangaUpdatesId = mangaUpdatesId;
        if (typeof src.mangadexId === 'string' && src.mangadexId.trim()) {
            body.mangadexId = src.mangadexId.trim();
        }
        if (typeof src.sourceUrl === 'string' && src.sourceUrl.trim()) {
            body.sourceUrl = src.sourceUrl.trim();
        }
        if (src.includeReview !== undefined) {
            body.includeReview = Boolean(src.includeReview);
        }
        if (src.forceRefresh === true) {
            body.forceRefresh = true;
        }
        if (src.allowSharedCache === true) {
            body.allowSharedCache = true;
        }
        return syncRequest('/scores/lookup', {
            method: 'POST',
            body,
        });
    },
};

export const supabaseBridge = {
    async getStatus() {
        try {
            const result = await syncRequest('/supabase/status', { method: 'GET' });
            if (!result || result.offline || result.ok === false) {
                return {
                    ok: false,
                    offline: Boolean(result?.offline),
                    configured: false,
                    liveConnected: false,
                    lastRemotePulse: null,
                    lastPulseSentAt: '',
                };
            }
            return {
                ok: true,
                offline: false,
                configured: Boolean(result.configured),
                liveConnected: Boolean(result.liveConnected),
                lastRemotePulse: result.lastRemotePulse || null,
                lastPulseSentAt: typeof result.lastPulseSentAt === 'string' ? result.lastPulseSentAt : '',
            };
        } catch {
            return {
                ok: false,
                offline: true,
                configured: false,
                liveConnected: false,
                lastRemotePulse: null,
                lastPulseSentAt: '',
            };
        }
    },

    async sendReadingPulse(payload = {}) {
        try {
            const src = payload && typeof payload === 'object' ? payload : {};
            const body = {
                event_kind: 'reading_position',
                manga_key: String(src.manga_key ?? src.mangaKey ?? '').trim(),
                manga_title: String(src.manga_title ?? src.mangaTitle ?? '').trim(),
                chapter_number: Number(src.chapter_number ?? src.chapterNumber) || 0,
                page_index: Math.max(0, Math.trunc(Number(src.page_index ?? src.pageIndex) || 0)),
                page_count: Math.max(0, Math.trunc(Number(src.page_count ?? src.pageCount) || 0)),
            };
            if (!body.manga_key && !body.manga_title) {
                return { ok: false, skipped: true };
            }
            const result = await syncRequest('/supabase/pulse', {
                method: 'POST',
                body,
            });
            return result || { ok: false, offline: true };
        } catch {
            return { ok: false, offline: true };
        }
    },

    async batchLookupScores(titles = []) {
        try {
            const clean = [];
            const seen = new Set();
            for (const raw of Array.isArray(titles) ? titles : []) {
                const t = String(raw ?? '').trim();
                if (!t || seen.has(t)) continue;
                seen.add(t);
                clean.push(t);
            }
            if (clean.length === 0) {
                return { ok: true, hits: {} };
            }
            const result = await syncRequest('/scores/cache-batch', {
                method: 'POST',
                body: { titles: clean },
            });
            if (!result || result.offline || result.ok === false) {
                return { ok: false, offline: Boolean(result?.offline), hits: {} };
            }
            return {
                ok: true,
                offline: false,
                hits: result.hits && typeof result.hits === 'object' ? result.hits : {},
            };
        } catch {
            return { ok: false, offline: true, hits: {} };
        }
    },
};

export const bookmarksBridge = {
    async list() {
        return syncRequest('/bookmarks/panel', { method: 'GET' });
    },

    async add(entry = {}) {
        return syncRequest('/bookmarks/panel', {
            method: 'POST',
            body: entry && typeof entry === 'object' ? entry : {},
        });
    },

    async remove(id) {
        return syncRequest('/bookmarks/panel/delete', {
            method: 'POST',
            body: { id },
        });
    },
};

export const updaterBridge = {
    async getStatus() {
        const result = await syncRequest('/update/status', { method: 'GET' });
        if (result && result.update && typeof result.update === 'object') {
            return { ...OFFLINE_UPDATE_STATUS, ...result.update, available: result.update.available !== false };
        }
        if (result && result.available === true && typeof result.state === 'string') {
            return { ...OFFLINE_UPDATE_STATUS, ...result };
        }
        if (result && result.offline) {
            return { ...OFFLINE_UPDATE_STATUS };
        }
        if (result && result.ok === false) {
            return {
                ...OFFLINE_UPDATE_STATUS,
                available: true,
                authError: Boolean(result.authError),
                state: 'error',
                statusText: result.error || 'Could not reach desktop updater.',
                error: result.error || 'Could not reach desktop updater.',
            };
        }
        return { ...OFFLINE_UPDATE_STATUS };
    },

    async checkForUpdates() {
        return syncRequest('/update/check', { method: 'POST' });
    },

    async installUpdate() {
        return syncRequest('/update/install', { method: 'POST' });
    },

    async cancelUpdate() {
        return syncRequest('/update/cancel', { method: 'POST' });
    },
};
