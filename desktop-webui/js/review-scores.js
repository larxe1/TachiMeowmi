// TachiMeowmi Desktop v2 — Review Site Scores & Local Cache (MangaDex, AniList, MAL, MangaUpdates)

import { REVIEW_SCORES_META_KEY, api, scoreBridge } from './graphql.js';

export const REVIEW_SCORES_CACHE_KEY = 'tachimeowmi.reviewScoresCache.v1';
export const REVIEW_SCORES_SCHEMA_VERSION = 2;
export const REVIEW_SCORES_TTL_MS = 7 * 24 * 60 * 60 * 1000;
export const REVIEW_SCORES_PARTIAL_TTL_MS = 24 * 60 * 60 * 1000;
export const REVIEW_SCORES_MAX_ENTRIES = 500;
export const SCORE_CACHE_TTL_MS = 14 * 24 * 60 * 60 * 1000;

export function normalizeScoreCacheTitleKey(title) {
    if (typeof title !== 'string' || !title) return '';
    return title
        .normalize('NFKC')
        .toLowerCase()
        .replace(/[^a-z0-9]+/g, ' ')
        .trim()
        .slice(0, 160)
        .trim();
}

const VALID_SITES = ['mangadex', 'anilist', 'mal', 'mangaupdates'];
const REVIEW_SORT_SITE_MAP = Object.freeze({
    reviewAvg: 'average',
    reviewMangadex: 'mangadex',
    reviewAnilist: 'anilist',
    reviewMal: 'mal',
    reviewMu: 'mangaupdates',
});
const MANGADEX_UUID_RE = /\/(?:title|manga)\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(?:[/?#]|$)/i;

const inFlightLookups = new Map();

function hasStorage() {
    try {
        return typeof localStorage !== 'undefined' && localStorage !== null;
    } catch {
        return false;
    }
}

function round2(value) {
    return Math.round(value * 100) / 100;
}

function normalizePositiveScore(raw) {
    const num = Number(raw);
    if (!Number.isFinite(num) || num <= 0) return null;
    if (num > 10) {
        // Guard against unnormalized 0-100 scores sneaking in.
        return num <= 100 ? round2(num / 10) : null;
    }
    return round2(num);
}

function normalizeSiteEntry(entry) {
    if (!entry || typeof entry !== 'object') return null;
    const score = normalizePositiveScore(entry.score);
    if (score === null) return null;
    const rawScore = Number(entry.rawScore);
    const scale = Number(entry.scale);
    const votes = Number(entry.votes);
    const out = { score };
    if (Number.isFinite(rawScore) && rawScore > 0) out.rawScore = round2(rawScore);
    if (Number.isFinite(scale) && scale > 0) out.scale = Math.trunc(scale);
    if (Number.isFinite(votes) && votes > 0) out.votes = Math.trunc(votes);
    if (typeof entry.remoteId === 'string') {
        const trimmedId = entry.remoteId.trim();
        if (trimmedId && trimmedId !== '0') {
            if (/^\d+$/.test(trimmedId)) {
                const numId = Number(trimmedId);
                if (Number.isFinite(numId) && numId > 0) out.remoteId = Math.trunc(numId);
            } else {
                out.remoteId = trimmedId;
            }
        }
    } else {
        const remoteId = Number(entry.remoteId);
        if (Number.isFinite(remoteId) && remoteId > 0) out.remoteId = Math.trunc(remoteId);
    }
    if (typeof entry.url === 'string' && /^https?:\/\//i.test(entry.url.trim())) {
        out.url = entry.url.trim();
    }
    return out;
}

export function sanitizeReviewSummary(raw) {
    if (typeof raw !== 'string') return '';
    let text = raw
        // Strip AniList spoiler blocks ~! ... !~
        .replace(/~![\s\S]*?!~/g, '')
        // Strip basic HTML tags
        .replace(/<[^>]+>/g, ' ')
        // Strip common markdown links/formatting noise
        .replace(/\[([^\]]+)\]\([^)]*\)/g, '$1')
        .replace(/[*_`>#~]+/g, ' ')
        .replace(/\s+/g, ' ')
        .trim();
    if (text.length > 260) {
        text = `${text.slice(0, 257).trimEnd()}...`;
    }
    return text;
}

function normalizeReview(raw) {
    if (!raw || typeof raw !== 'object') return null;
    const summary = sanitizeReviewSummary(raw.summary || raw.body || '');
    if (!summary) return null;
    const ratingNum = Number(raw.rating);
    const out = {
        source: typeof raw.source === 'string' && raw.source.trim() ? raw.source.trim() : 'AniList',
        summary,
    };
    if (Number.isFinite(ratingNum) && ratingNum > 0) {
        out.rating = Math.round(ratingNum);
    }
    if (typeof raw.author === 'string' && raw.author.trim()) {
        out.author = raw.author.trim();
    }
    if (typeof raw.url === 'string' && /^https?:\/\//i.test(raw.url.trim())) {
        out.url = raw.url.trim();
    }
    return out;
}

export function normalizeReviewScoresData(raw) {
    if (!raw || typeof raw !== 'object') return null;
    const sitesRaw = raw.sites && typeof raw.sites === 'object' ? raw.sites : {};
    const sites = {};
    const values = [];
    for (const siteKey of VALID_SITES) {
        const entry = normalizeSiteEntry(sitesRaw[siteKey]);
        if (entry) {
            sites[siteKey] = entry;
            values.push(entry.score);
        }
    }
    const averageScore = values.length > 0
        ? round2(values.reduce((sum, val) => sum + val, 0) / values.length)
        : null;
    const rawUpdated = Number(raw.updatedAt);
    const updatedAt = Number.isFinite(rawUpdated) && rawUpdated > 0 ? Math.trunc(rawUpdated) : Date.now();
    const rawVersion = Number(raw.version);
    const version = Number.isFinite(rawVersion) && rawVersion > 0 ? Math.trunc(rawVersion) : 1;
    const review = normalizeReview(raw.review);
    return {
        version,
        updatedAt,
        reviewFetched: Boolean(raw.reviewFetched),
        partial: Boolean(raw.partial),
        averageScore,
        sites,
        review,
    };
}

function isStaleSchemaEntry(entry) {
    if (!entry || typeof entry !== 'object') return true;
    const version = Number(entry.version) || 1;
    return version < REVIEW_SCORES_SCHEMA_VERSION && (entry.averageScore === null || !entry.sites?.mangadex);
}

export function reviewScoresFromMeta(meta) {
    if (!Array.isArray(meta)) return null;
    const entry = meta.find((m) => m?.key === REVIEW_SCORES_META_KEY);
    if (!entry || typeof entry.value !== 'string' || !entry.value.trim()) return null;
    try {
        const normalized = normalizeReviewScoresData(JSON.parse(entry.value));
        if (!normalized || isStaleSchemaEntry(normalized)) return null;
        return normalized;
    } catch {
        return null;
    }
}

export function getReviewScoresCacheKey(manga) {
    if (!manga || typeof manga !== 'object') return '';
    const sourceId = String(manga.sourceId ?? manga.source?.id ?? '').trim();
    const url = String(manga.url ?? '').trim();
    if (sourceId && url) return `${sourceId}|${url}`;
    const id = Number(manga.id);
    if (Number.isFinite(id) && id > 0) return `id:${Math.trunc(id)}`;
    const title = String(manga.title ?? '').trim().toLowerCase();
    return title ? `title:${title}` : '';
}

function readCacheMap() {
    if (!hasStorage()) return {};
    try {
        const raw = localStorage.getItem(REVIEW_SCORES_CACHE_KEY);
        if (!raw) return {};
        const parsed = JSON.parse(raw);
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
        return parsed;
    } catch {
        return {};
    }
}

function writeCacheMap(map) {
    if (!hasStorage()) return;
    try {
        localStorage.setItem(REVIEW_SCORES_CACHE_KEY, JSON.stringify(map));
    } catch {
        // Ignore storage quota or privacy-mode errors.
    }
}

function ttlForScoresEntry(entry) {
    return entry?.partial ? REVIEW_SCORES_PARTIAL_TTL_MS : REVIEW_SCORES_TTL_MS;
}

export function readCachedReviewScores(manga, now = Date.now()) {
    const key = getReviewScoresCacheKey(manga);
    if (!key) return null;
    const cache = readCacheMap();
    const entry = cache[key];
    if (!entry || typeof entry !== 'object') return null;
    const normalized = normalizeReviewScoresData(entry);
    if (!normalized) return null;
    if (isStaleSchemaEntry(normalized)) return null;
    if (now - normalized.updatedAt > ttlForScoresEntry(normalized)) return null;
    return normalized;
}

export function writeCachedReviewScores(manga, data, now = Date.now()) {
    const key = getReviewScoresCacheKey(manga);
    const normalized = normalizeReviewScoresData(data);
    if (!key || !normalized) return null;
    const cache = readCacheMap();
    cache[key] = normalized;
    const keys = Object.keys(cache);
    for (const k of keys) {
        const ts = Number(cache[k]?.updatedAt) || 0;
        if (ts > 0 && now - ts > ttlForScoresEntry(cache[k])) {
            delete cache[k];
        }
    }
    const remaining = Object.keys(cache);
    if (remaining.length > REVIEW_SCORES_MAX_ENTRIES) {
        remaining.sort((a, b) => (Number(cache[a]?.updatedAt) || 0) - (Number(cache[b]?.updatedAt) || 0));
        const removeCount = remaining.length - REVIEW_SCORES_MAX_ENTRIES;
        for (let i = 0; i < removeCount; i += 1) {
            delete cache[remaining[i]];
        }
    }
    writeCacheMap(cache);
    return normalized;
}

export function getMangaReviewScores(manga, now = Date.now()) {
    const fromMeta = reviewScoresFromMeta(manga?.meta);
    const fromCache = readCachedReviewScores(manga, now);
    if (fromMeta && fromCache) {
        const preferred = fromCache.updatedAt > fromMeta.updatedAt ? fromCache : fromMeta;
        const fallback = preferred === fromCache ? fromMeta : fromCache;
        const reviewFetched = Boolean(preferred.reviewFetched || fallback.reviewFetched);
        if (!preferred.review && fallback.review) {
            return { ...preferred, review: fallback.review, reviewFetched };
        }
        if (preferred.reviewFetched !== reviewFetched) {
            return { ...preferred, reviewFetched };
        }
        return preferred;
    }
    return fromMeta || fromCache || null;
}

export function isReviewSortKey(sortBy) {
    return Object.prototype.hasOwnProperty.call(REVIEW_SORT_SITE_MAP, sortBy);
}

export function reviewSortSiteKey(sortBy) {
    return REVIEW_SORT_SITE_MAP[sortBy] || 'average';
}

export function getReviewScoreValue(manga, siteKey = 'average', now = Date.now()) {
    const scores = getMangaReviewScores(manga, now);
    if (!scores) return null;
    if (siteKey === 'average') {
        return normalizePositiveScore(scores.averageScore);
    }
    if (!VALID_SITES.includes(siteKey)) return null;
    return normalizePositiveScore(scores.sites?.[siteKey]?.score);
}

export function extractTrackerIdsForScores(manga) {
    const records = manga?.trackRecords?.nodes || manga?.trackRecords || [];
    let malId = 0;
    let anilistId = 0;
    let mangaUpdatesId = 0;
    if (!Array.isArray(records)) return { malId, anilistId, mangaUpdatesId };
    for (const rec of records) {
        const tid = Number(rec?.trackerId);
        const rid = Math.trunc(Number(rec?.remoteId));
        if (!Number.isFinite(rid) || rid <= 0) continue;
        if (tid === 1 && !malId) malId = rid;
        else if (tid === 2 && !anilistId) anilistId = rid;
        else if (tid === 7 && !mangaUpdatesId) mangaUpdatesId = rid;
    }
    return { malId, anilistId, mangaUpdatesId };
}

export function extractMangaDexIdFromManga(manga) {
    if (!manga || typeof manga !== 'object') return '';
    for (const candidate of [manga.realUrl, manga.url]) {
        if (typeof candidate !== 'string' || !candidate.trim()) continue;
        const match = MANGADEX_UUID_RE.exec(candidate.trim());
        if (match?.[1]) return match[1].toLowerCase();
    }
    return '';
}

export function classifyLibraryScoreCoverage(list, now = Date.now()) {
    const items = Array.isArray(list) ? list : [];
    let total = 0;
    let scored = 0;
    let checkedUnrated = 0;
    let unchecked = 0;
    const uncheckedIds = [];
    const unratedIds = [];
    for (const manga of items) {
        if (!manga || typeof manga !== 'object') continue;
        total += 1;
        const record = getMangaReviewScores(manga, now);
        const id = Number(manga.id);
        const validId = Number.isFinite(id) && id > 0 ? Math.trunc(id) : 0;
        if (!record) {
            unchecked += 1;
            if (validId) uncheckedIds.push(validId);
        } else if (normalizePositiveScore(record.averageScore) !== null) {
            scored += 1;
        } else {
            checkedUnrated += 1;
            if (validId) unratedIds.push(validId);
        }
    }
    return { total, scored, checkedUnrated, unchecked, uncheckedIds, unratedIds };
}

export async function fetchAndCacheMangaScores(
    manga,
    {
        includeReview = false,
        saveMeta = true,
        forceRefresh = false,
        allowSharedCache = false,
        timeoutMs = 12000,
    } = {},
) {
    if (!manga || typeof manga !== 'object') {
        return { ok: false, offline: false, error: 'Missing series data.', data: null };
    }
    const baseKey = getReviewScoresCacheKey(manga);
    const flightKey = `${baseKey}|r:${includeReview ? 1 : 0}|f:${forceRefresh ? 1 : 0}`;
    if (inFlightLookups.has(flightKey)) {
        return inFlightLookups.get(flightKey);
    }

    const promise = (async () => {
        const { malId, anilistId, mangaUpdatesId } = extractTrackerIdsForScores(manga);
        const mangadexId = extractMangaDexIdFromManga(manga);
        const sourceUrl = String(manga.realUrl || manga.url || '').trim();
        const payload = {
            title: String(manga.title ?? '').trim(),
            includeReview: Boolean(includeReview),
        };
        if (malId > 0) payload.malId = malId;
        if (anilistId > 0) payload.anilistId = anilistId;
        if (mangaUpdatesId > 0) payload.mangaUpdatesId = mangaUpdatesId;
        if (mangadexId) payload.mangadexId = mangadexId;
        if (sourceUrl) payload.sourceUrl = sourceUrl;
        if (forceRefresh) payload.forceRefresh = true;
        if (allowSharedCache === true) payload.allowSharedCache = true;

        if (!payload.title && !payload.malId && !payload.anilistId && !payload.mangaUpdatesId && !payload.mangadexId) {
            return { ok: false, offline: false, error: 'No title or tracker ID to look up.', data: null };
        }

        const safeTimeoutMs = Number.isFinite(Number(timeoutMs)) && Number(timeoutMs) > 0
            ? Math.trunc(Number(timeoutMs))
            : 12000;
        let timer = null;
        let res;
        try {
            res = await Promise.race([
                scoreBridge.lookup(payload).catch((err) => ({
                    ok: false,
                    offline: false,
                    error: err?.message || 'Score lookup failed.',
                })),
                new Promise((resolve) => {
                    timer = setTimeout(() => {
                        resolve({
                            ok: false,
                            offline: false,
                            timedOut: true,
                            error: 'Score lookup timed out.',
                        });
                    }, safeTimeoutMs);
                    if (timer && typeof timer.unref === 'function') timer.unref();
                }),
            ]);
        } finally {
            if (timer !== null) clearTimeout(timer);
        }
        if (!res || res.offline) {
            return {
                ok: false,
                offline: Boolean(res?.offline),
                error: res?.error || 'Desktop bridge is offline.',
                data: null,
            };
        }
        if (!res.ok || !res.data) {
            return {
                ok: false,
                offline: false,
                timedOut: Boolean(res.timedOut),
                error: res.error || 'No scores found.',
                data: null,
            };
        }
        const normalized = normalizeReviewScoresData(res.data);
        if (!normalized) {
            return { ok: false, offline: false, error: 'Invalid score response.', data: null };
        }
        normalized.version = REVIEW_SCORES_SCHEMA_VERSION;
        const existing = getMangaReviewScores(manga);
        if (!normalized.review && existing?.review) {
            normalized.review = existing.review;
        }
        if (includeReview || existing?.reviewFetched) {
            normalized.reviewFetched = true;
        }
        writeCachedReviewScores(manga, normalized);

        const existingMeta = Array.isArray(manga.meta) ? manga.meta : [];
        manga.meta = [
            ...existingMeta.filter((m) => m?.key !== REVIEW_SCORES_META_KEY),
            { key: REVIEW_SCORES_META_KEY, value: JSON.stringify(normalized) },
        ];

        if (saveMeta && Number(manga.id) > 0 && typeof api.saveMangaReviewScores === 'function') {
            await api.saveMangaReviewScores(manga.id, normalized).catch(() => null);
        }

        return { ok: true, offline: false, error: '', data: normalized };
    })().finally(() => {
        inFlightLookups.delete(flightKey);
    });

    inFlightLookups.set(flightKey, promise);
    return promise;
}

export function formatScoreBadge(scores, sortBy = 'reviewAvg') {
    if (!scores || typeof scores !== 'object') return null;
    const siteKey = reviewSortSiteKey(sortBy);
    let value = null;
    let prefix = 'Avg';
    let label = 'Average score';
    if (siteKey === 'mangadex') {
        value = normalizePositiveScore(scores.sites?.mangadex?.score);
        prefix = 'MD';
        label = 'MangaDex score';
    } else if (siteKey === 'anilist') {
        value = normalizePositiveScore(scores.sites?.anilist?.score);
        prefix = 'AL';
        label = 'AniList score';
    } else if (siteKey === 'mal') {
        value = normalizePositiveScore(scores.sites?.mal?.score);
        prefix = 'MAL';
        label = 'MyAnimeList score';
    } else if (siteKey === 'mangaupdates') {
        value = normalizePositiveScore(scores.sites?.mangaupdates?.score);
        prefix = 'MU';
        label = 'MangaUpdates score';
    } else {
        value = normalizePositiveScore(scores.averageScore);
        prefix = '\u2605';
        label = 'Average review score';
    }
    if (value === null) return null;
    const formatted = Number.isInteger(value) ? `${value}.0` : value.toFixed(1);
    return {
        text: `${prefix} ${formatted}`,
        title: `${label}: ${value.toFixed(2)} / 10`,
        site: siteKey,
        value,
    };
}
