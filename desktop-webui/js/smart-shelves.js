import { trackerTagsFromMeta } from './graphql.js';
import { VALID_SORT_KEYS, normalizeSortDir } from './state.js';

// Rules, not title lists: never send these to Suwayomi, source search or sync.
const STORAGE_KEY = 'tachimeowmi.smartShelves.v1';
export const KNOWN_SHELF_FIELDS = new Set([
    'unread',
    'progress',
    'status',
    'downloaded',
    'bookmarked',
    'added',
    'src',
    'source',
    'srcid',
    'src_id',
    'sourceid',
    'source_id',
    'lang',
    'language',
    'desc',
    'description',
    'tag',
    'genre',
    'artist',
    'title',
    'author',
]);

export function isSourceSearchableQuery(query) {
    const trimmed = String(query ?? '').trim();
    if (!trimmed || trimmed.length > 4096) return false;
    if (trimmed.includes('||') || trimmed.includes('&&')) return false;
    const fieldOpRe = /(?:^|[\s,(])-*([a-z_][a-z_0-9]*)(?::|>=|<=|=|>|<)/gi;
    let match;
    while ((match = fieldOpRe.exec(trimmed)) !== null) {
        if (KNOWN_SHELF_FIELDS.has(match[1].toLowerCase())) {
            return false;
        }
    }
    return true;
}

export const PROGRESS_SHELVES = [
    { name: 'Plan to read', query: 'progress:planned' },
    { name: 'Reading', query: 'progress:reading' },
    { name: 'Caught up', query: 'progress:caughtup' },
    { name: 'Completed', query: 'progress:completed' },
];

export function readSmartShelves() {
    try {
        const saved = JSON.parse(localStorage.getItem(STORAGE_KEY));
        const shelves = Array.isArray(saved?.shelves) ? saved.shelves : [];
        return {
            autoOrganize: saved?.autoOrganize === true,
            shelves: shelves.filter((s) => typeof s?.name === 'string' && s.name.trim()
                && typeof s.query === 'string' && s.query.trim())
                .map((s) => {
                    const entry = { name: s.name.trim(), query: s.query.trim() };
                    if (typeof s.sortBy === 'string' && VALID_SORT_KEYS.has(s.sortBy)) {
                        entry.sortBy = s.sortBy;
                        entry.sortDir = normalizeSortDir(s.sortDir, s.sortBy);
                    }
                    return entry;
                }),
        };
    } catch {
        return { autoOrganize: false, shelves: [] };
    }
}

export function writeSmartShelves(settings) {
    try {
        localStorage.setItem(STORAGE_KEY, JSON.stringify(settings));
        return true;
    } catch {
        return false;
    }
}

export function toEpochMs(value) {
    const n = Number(value);
    if (!Number.isFinite(n) || n <= 0) return 0;
    // Suwayomi returns unix seconds on some timestamps and ms on others.
    return n < 1e12 ? n * 1000 : n;
}

const lower = (value) => String(value ?? '').toLowerCase();
const sourceId = (m) => String(m.sourceId ?? m.source?.id ?? '');
const sourceMatches = (m, value) => lower(m.source?.displayName ?? m.source?.name).includes(value)
    || (value === 'local' && sourceId(m) === '0');
const genreMatches = (m, value) => {
    const genres = Array.isArray(m?.genre)
        ? m.genre
        : (typeof m?.genre === 'string' && m.genre.trim() ? [m.genre] : []);
    const trackerTags = trackerTagsFromMeta(m?.meta).tags;
    return genres.some((genre) => lower(genre).includes(value))
        || trackerTags.some((tag) => lower(tag).includes(value));
};

export function isDownloaded(manga) {
    return manga.downloadCount > 0 || sourceId(manga) === '0';
}

export function readingProgress(manga) {
    // Compare raw totals to raw unread uploads, not to the folded chapter count.
    const unread = Number(manga.unreadCount) || 0;
    const started = manga.lastReadChapter?.lastReadAt > 0
        || manga.libraryChapters?.totalCount > Number(manga.uploadUnreadCount ?? unread);
    if (!started) return 'planned';
    if (unread > 0) return 'reading';
    return lower(manga.status) === 'completed' ? 'completed' : 'caughtup';
}

function unreadTest(value) {
    const match = /^(>=|<=|>|<|=)?(\d+)$/.exec(value);
    if (!match) return () => false;
    const n = Number(match[2]);
    return (m) => {
        const count = Number(m.unreadCount) || 0;
        switch (match[1]) {
            case '>=': return count >= n;
            case '<=': return count <= n;
            case '>': return count > n;
            case '<': return count < n;
            default: return count === n;
        }
    };
}

function fieldTest(field, value, now) {
    if (!value) return () => false;
    switch (field) {
        case 'unread': return unreadTest(value);
        case 'progress': return (m) => readingProgress(m) === value;
        case 'status': return (m) => lower(m.status) === value;
        case 'downloaded': return (m) => String(isDownloaded(m)) === value;
        case 'bookmarked': return (m) => String(m.bookmarkCount > 0) === value;
        case 'added': {
            if (!/^[1-9]\d*d$/.test(value)) return () => false;
            const earliest = now - Number(value.slice(0, -1)) * 86400000;
            return (m) => {
                const added = toEpochMs(m.inLibraryAt);
                return added > 0 && added >= earliest && added <= now;
            };
        }
        case 'src':
        case 'source': return (m) => sourceMatches(m, value);
        case 'srcid':
        case 'src_id':
        case 'sourceid':
        case 'source_id': return (m) => sourceId(m) === value;
        case 'lang':
        case 'language': return (m) => lower(m.source?.lang).includes(value);
        case 'desc':
        case 'description': return (m) => lower(m.description).includes(value);
        case 'tag':
        case 'genre': return (m) => genreMatches(m, value);
        case 'artist':
        case 'title':
        case 'author': return (m) => lower(m[field]).includes(value);
        default: {
            const text = field ? field + ':' + value : value;
            return (m) => [m.title, m.author, m.artist, m.description].some((v) => lower(v).includes(text))
                || sourceMatches(m, text) || genreMatches(m, text);
        }
    }
}

// Match the Android library grammar. Keep incomplete, unsupported and over-limit queries local.
const INVALID_QUERY = { structured: true, matches: () => false };

export function compileShelfQuery(query, now = Date.now()) {
    if (query.length > 4096) return INVALID_QUERY;
    const input = lower(query);
    const tokens = [];
    let structured = false;
    // Sticky matching consumes the input once. A quote only starts a phrase at a value boundary,
    // so ordinary titles containing an apostrophe still go to source search on Enter.
    const lexer = /([\s,]+)|(\(|\)|-(?![\s,])|\|\||&&)|(?:([a-z_][a-z_0-9]*)(:|>=|<=|=|>|<))?("[^"]*"?|'[^']*'?|(?:(?!\|\||&&)[^\s,()])*)/y;
    while (lexer.lastIndex < input.length) {
        if (tokens.length >= 256) return INVALID_QUERY;
        const match = lexer.exec(input);
        if (!match?.[0]) return INVALID_QUERY;
        const [, separator, operator, field, comparator, raw] = match;
        if (separator) {
            if (separator.includes(',')) structured = true;
        } else if (operator) {
            structured = true;
            tokens.push(operator);
        } else {
            const quoted = raw.startsWith('"') || raw.startsWith("'");
            if (field || quoted) structured = true;
            const value = quoted ? raw.slice(1, raw.endsWith(raw[0]) ? -1 : undefined) : raw;
            if (!comparator || comparator === ':') tokens.push(fieldTest(field, value, now));
            else if (field === 'unread') tokens.push(unreadTest(comparator + value));
            else tokens.push(fieldTest(null, field + comparator + value, now));
        }
    }

    let index = 0;
    function parseGroup(depth) {
        if (depth > 16) return null;
        const alternatives = [];
        let terms = [];
        while (index < tokens.length && tokens[index] !== ')') {
            if (tokens[index] === '||' || tokens[index] === '&&') {
                if (!terms.length) return null;
                if (tokens[index++] === '||') {
                    alternatives.push(terms);
                    terms = [];
                }
            }
            let negate = false;
            while (tokens[index] === '-') {
                index++;
                negate = !negate;
            }
            let test = tokens[index++];
            if (test === '(') {
                test = parseGroup(depth + 1);
                if (tokens[index++] !== ')') return null;
            }
            if (typeof test !== 'function') return null;
            terms.push(negate ? (m) => !test(m) : test);
        }
        if (!terms.length) return null;
        alternatives.push(terms);
        return (m) => alternatives.some((group) => group.every((test) => test(m)));
    }
    if (!tokens.length) return { structured, matches: () => true };
    const matches = parseGroup(0);
    return matches && index === tokens.length ? { structured, matches } : INVALID_QUERY;
}

const VALID_PROGRESS_VALUES = new Set(['planned', 'reading', 'caughtup', 'completed']);
const VALID_STATUS_VALUES = new Set(['ongoing', 'completed', 'on_hiatus']);
const VALID_UNREAD_VALUES = new Set(['>=1', '>=5', '>=10', '=0']);
const VALID_ADDED_VALUES = new Set(['7d', '30d']);

function formatShelfTagValue(raw) {
    const cleaned = String(raw ?? '').trim().toLowerCase();
    if (!cleaned) return '';
    if (/[\s,():"'|&<>=]/.test(cleaned) || cleaned.startsWith('-')) {
        if (!cleaned.includes('"')) return `"${cleaned}"`;
        if (!cleaned.includes("'")) return `'${cleaned}'`;
        return `"${cleaned.replace(/"/g, '')}"`;
    }
    return cleaned;
}

export function buildSmartShelfQuery(rules = {}) {
    const src = rules && typeof rules === 'object' ? rules : {};
    const parts = [];
    const progress = String(src.progress ?? '').trim().toLowerCase();
    if (VALID_PROGRESS_VALUES.has(progress)) parts.push(`progress:${progress}`);
    const status = String(src.status ?? '').trim().toLowerCase();
    if (VALID_STATUS_VALUES.has(status)) parts.push(`status:${status}`);
    const unread = String(src.unread ?? '').trim();
    if (VALID_UNREAD_VALUES.has(unread)) parts.push(`unread:${unread}`);
    const includeTag = formatShelfTagValue(src.includeTag);
    if (includeTag) parts.push(`tag:${includeTag}`);
    const excludeTag = formatShelfTagValue(src.excludeTag);
    if (excludeTag) parts.push(`-tag:${excludeTag}`);
    if (src.downloaded === true) parts.push('downloaded:true');
    if (src.bookmarked === true) parts.push('bookmarked:true');
    const added = String(src.added ?? '').trim().toLowerCase();
    if (VALID_ADDED_VALUES.has(added)) parts.push(`added:${added}`);
    return parts.join(' ');
}

export function parseSmartShelfRules(query = '') {
    const rules = {
        progress: '',
        status: '',
        unread: '',
        includeTag: '',
        excludeTag: '',
        downloaded: false,
        bookmarked: false,
        added: '',
    };
    const trimmed = String(query ?? '').trim();
    if (!trimmed) return { rules, hasCustomText: false };
    let hasCustomText = false;
    const tokenRe = /(-?)([a-z_][a-z_0-9]*)(:|>=|<=|=|>|<)("[^"]*"|'[^']*'|[^\s,()]+)|(\|\||&&|\(|\)|[^\s,()]+)/gi;
    let match;
    while ((match = tokenRe.exec(trimmed)) !== null) {
        const [, neg, rawField, rawOp, rawVal, bare] = match;
        if (bare !== undefined) {
            hasCustomText = true;
            continue;
        }
        const field = rawField.toLowerCase();
        const op = rawOp;
        const isNegated = neg === '-';
        const unquoted = (rawVal.startsWith('"') && rawVal.endsWith('"'))
            || (rawVal.startsWith("'") && rawVal.endsWith("'"))
            ? rawVal.slice(1, -1)
            : rawVal;
        const value = unquoted.trim().toLowerCase();
        if (!value) {
            hasCustomText = true;
            continue;
        }
        if (field === 'progress' && op === ':' && !isNegated && VALID_PROGRESS_VALUES.has(value) && !rules.progress) {
            rules.progress = value;
        } else if (field === 'status' && op === ':' && !isNegated && VALID_STATUS_VALUES.has(value) && !rules.status) {
            rules.status = value;
        } else if (field === 'unread' && !isNegated && !rules.unread) {
            const expr = op === ':' ? value : `${op}${value}`;
            if (expr === '0' || expr === '=0') rules.unread = '=0';
            else if (VALID_UNREAD_VALUES.has(expr)) rules.unread = expr;
            else hasCustomText = true;
        } else if ((field === 'tag' || field === 'genre') && op === ':') {
            if (isNegated) {
                if (!rules.excludeTag) rules.excludeTag = value;
                else hasCustomText = true;
            } else if (!rules.includeTag) {
                rules.includeTag = value;
            } else {
                hasCustomText = true;
            }
        } else if (field === 'downloaded' && op === ':' && !isNegated && value === 'true') {
            rules.downloaded = true;
        } else if (field === 'bookmarked' && op === ':' && !isNegated && value === 'true') {
            rules.bookmarked = true;
        } else if (field === 'added' && op === ':' && !isNegated && VALID_ADDED_VALUES.has(value) && !rules.added) {
            rules.added = value;
        } else {
            hasCustomText = true;
        }
    }
    return { rules, hasCustomText };
}
