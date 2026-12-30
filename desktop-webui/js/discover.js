import { getMangaVaultKey, isMangaHiddenByVault } from './graphql.js';
import { workFromMeta } from './linked-sources.js';
import { matchesLanguageChoice } from './source-languages.js';
import { store } from './state.js';

const KEY = 'tachimeowmi.discover.v1';
const MAX_SOURCES = 8;
const MAX_SEARCHES = 40;
const LOCAL = '/api/graphql';
const ANILIST = 'https://graphql.anilist.co';
const esc = store.escapeHtml;
const key = (text) => String(text || '').normalize('NFKC').toLowerCase().replace(/[^\p{L}\p{N}]+/gu, '');
const sourceName = (s) => s.displayName || s.name || String(s.id);
const list = (v) => Array.isArray(v) ? v : [];
const sourceIds = (ids) => [...new Set(list(ids).filter((id) => typeof id === 'string' && /^-?\d+$/.test(id)))]
    .slice(0, MAX_SOURCES);

// Only deliberate choices are durable. Never persist a library profile, a result or the related title.
export function readDiscovery() {
    let raw;
    try {
        raw = JSON.parse(localStorage.getItem(KEY));
    } catch {
        raw = null;
    }
    const searches = [];
    for (const item of list(raw?.searches)) {
        if (typeof item?.name !== 'string' || typeof item.query !== 'string') continue;
        const name = item.name.trim().slice(0, 64);
        const query = item.query.trim().slice(0, 180);
        const sources = sourceIds(item.sources);
        if (name && query && sources.length) searches.push({ name, query, sources });
        if (searches.length === MAX_SEARCHES) break;
    }
    return { sources: raw?.sources == null ? null : sourceIds(raw.sources), searches };
}

function saveDiscovery(next) {
    try {
        localStorage.setItem(KEY, JSON.stringify(next));
        return true;
    } catch {
        store.showToast('Could not save Discover settings on this device.', 'error');
        return false;
    }
}

const SOURCES = `query DiscoverSources {
    sources { nodes {
        id displayName name lang supportsLatest contentWarning meta { key value }
        extension { isInstalled isObsolete contentWarning }
    } }
}`;
const FIELDS = 'id title thumbnailUrl inLibrary sourceId url genre author categories { nodes { name } }';
const CONTEXT = `query DiscoverContext($id: Int!) {
    manga(id: $id) { ${FIELDS} meta { key value } }
}`;
const PAGE = `mutation DiscoverPage($source: LongString!, $type: FetchSourceMangaType!, $query: String) {
    fetchSourceManga(input: { source: $source, type: $type, page: 1, query: $query }) {
        mangas { ${FIELDS} }
    }
}`;
const DETAILS = `mutation DiscoverDetails($id: Int!) {
    fetchMangaAndChapters(input: { id: $id, fetchManga: true, fetchChapters: false }) {
        manga { ${FIELDS} }
    }
}`;
const RELATED = `query RelatedWorks($title: String!) {
    Page(page: 1, perPage: 4) {
        media(search: $title, type: MANGA, isAdult: false, sort: SEARCH_MATCH) {
            ...work
            relations { edges { relationType(version: 3) node { ...work } } }
            recommendations(sort: RATING_DESC, perPage: 10) { nodes { mediaRecommendation { ...work } } }
        }
    }
}
fragment work on Media { id type format isAdult synonyms title { english romaji native } }`;

// A feed can be replaced mid-request. Abort the transport too, not just the eventual DOM write.
// No cookies, tracker token, bridge configuration, origin path or local IDs go to AniList.
async function request(endpoint, query, variables, signal) {
    const response = await fetch(endpoint, {
        method: 'POST', credentials: 'omit', referrerPolicy: 'no-referrer', redirect: 'error', cache: 'no-store',
        headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        body: JSON.stringify({ query, variables }),
        signal: AbortSignal.any([signal, AbortSignal.timeout(15000)]),
    });
    if (!response.ok) throw new Error('Request failed');
    const json = await response.json();
    if (!json?.data || json.errors?.length) throw new Error('Incomplete response');
    return json.data;
}

export function eligibleSources(sources, settings = {}) {
    return list(sources).filter((source) => {
        if (!source?.id || source.lang === 'localsourcelang' || !matchesLanguageChoice(source.lang, settings.preferredLanguage)) return false;
        if (!source.extension?.isInstalled || source.extension.isObsolete || source.disabled ||
            source.isDisabled || source.enabled === false || source.isEnabled === false) return false;
        // A mixed catalogue cannot guarantee item-level ratings, even if normal Browse allows it.
        if (source.contentWarning !== 'SAFE' || source.extension.contentWarning !== 'SAFE') return false;
        return !list(source.meta).some(({ key, value }) =>
            (/(^|[._-])disabled$/i.test(key) && /^(true|1)$/i.test(value)) ||
            (/(^|[._-])enabled$/i.test(key) && /^(false|0)$/i.test(value)));
    });
}

const genres = (m) => list(m.genre).filter((g) => typeof g === 'string' && key(g));
const authors = (m) => String(m.author || '').split(/[,;&]/).map((a) => a.trim())
    .filter((a) => key(a) && !['unknown', 'na'].includes(key(a)));

// Always apply the locked policy. Source hits have less metadata than library rows, so also
// exclude by ID, canonical address and title (including copies from a different translation).
export function discoveryIndex(library, sources, vaultState, context) {
    const locked = { ...vaultState, isUnlocked: false };
    const allowed = new Set(sources.map((s) => String(s.id)));
    const owned = new Set();
    const blocked = new Set();
    const visible = new Map();
    const aliases = new Map();
    const keys = (m) => [
        m.id != null && `id:${m.id}`, m.url && `url:${getMangaVaultKey(m)}`,
        key(m.title) && `title:${key(m.title)}`,
    ].filter(Boolean);
    const safe = (m) => m && key(m.title) && allowed.has(String(m.sourceId)) &&
        !m.hidden && !m.isHidden && !m.isAdult && !m.incognito && !isMangaHiddenByVault(m, locked) &&
        !genres(m).some((g) => /^(adult|hentai|18\+|nsfw|smut|pornographic|erotica)$/i.test(g.trim()));
    // A linked work can have a translated title, or just an address when the note was compacted.
    // Connect its identities before propagating privacy so the order of library rows cannot matter.
    const byIdentity = new Map();
    const works = new Map();
    for (const m of [...library, context]) {
        if (!m) continue;
        const editions = [m, ...(workFromMeta(m.meta)?.sources ?? [])];
        const identities = new Set(editions.flatMap(keys));
        works.set(m, editions);
        const hidden = !safe(m) || editions.some((edition) => isMangaHiddenByVault(edition, locked));
        for (const k of identities) {
            owned.add(k);
            if (hidden) blocked.add(k);
            if (!byIdentity.has(k)) byIdentity.set(k, []);
            byIdentity.get(k).push(identities);
        }
    }
    // Set iteration also visits newly added aliases, including copies linked through another row.
    for (const k of blocked) {
        for (const identities of byIdentity.get(k)) {
            for (const alias of identities) blocked.add(alias);
        }
    }
    const publicTitle = (m) => safe(m) && !keys(m).some((k) => blocked.has(k));
    for (const m of library) {
        if (!publicTitle(m)) continue;
        visible.set(key(m.title), m);
        for (const edition of works.get(m)) if (key(edition.title)) aliases.set(key(edition.title), m);
    }
    return {
        visible, publicTitle,
        libraryMatch: (title) => visible.get(key(title)) ?? aliases.get(key(title)),
        isBlocked: (title) => blocked.has(`title:${key(title)}`),
        candidate: (m) => publicTitle(m) && !m.inLibrary && !keys(m).some((k) => owned.has(k)),
    };
}

export function matchProfile(titles) {
    const genresByCount = new Map();
    const byAuthor = new Set();
    for (const title of titles) {
        for (const g of genres(title)) genresByCount.set(key(g), (genresByCount.get(key(g)) || 0) + 1);
        for (const a of authors(title)) byAuthor.add(key(a));
    }
    if (!genresByCount.size && !byAuthor.size) return null;
    return (m) => {
        const author = authors(m).find((a) => byAuthor.has(key(a)));
        const weight = (g) => Math.min(5, genresByCount.get(key(g)) || 0);
        const shared = genres(m).filter(weight).sort((a, b) => weight(b) - weight(a));
        return {
            score: shared.reduce((n, g) => n + weight(g), author ? 24 : 0),
            reason: author || shared.slice(0, 2).join(' · '),
        };
    };
}

async function pool(items, signal, task) {
    let next = 0;
    const worker = async () => {
        while (!signal.aborted && next < items.length) {
            const i = next++;
            await task(items[i], i);
        }
    };
    await Promise.all(Array.from({ length: Math.min(3, items.length) }, worker));
}

function uniqueTitles(rows) {
    const seen = new Set();
    return rows.filter(({ manga }) => {
        const title = key(manga.title);
        if (seen.has(title)) return false;
        seen.add(title);
        return true;
    });
}

// Interleave by source rank rather than network arrival time. One unavailable provider should
// neither hide the others nor affect which edition wins a tie.
export async function loadFeed({ sources, type, query = null, index, profile, signal, progress }) {
    const pages = [];
    const errors = [];
    await pool(sources, signal, async (source, i) => {
        try {
            const data = await request(LOCAL, PAGE, { source: String(source.id), type, query }, signal);
            pages[i] = data.fetchSourceManga.mangas.slice(0, 30)
                .filter((m) => String(m?.sourceId) === String(source.id) && index.candidate(m))
                .map((manga, rank) => ({ manga, rank, source }));
        } catch {
            errors.push(sourceName(source));
        }
        if (!signal.aborted) progress?.();
    });
    const results = uniqueTitles(pages.flat().sort((a, b) => a.rank - b.rank));
    if (!profile) return { results, errors };
    // Most extensions return only a title and thumbnail. Enrich a small, evenly mixed sample
    // on demand, never fetching chapters or sending a reader's library terms to the sources.
    const cold = results.filter(({ manga }) => !genres(manga).length && !authors(manga).length);
    await pool(cold.slice(0, 12), signal, async (row) => {
        try {
            const data = await request(LOCAL, DETAILS, { id: row.manga.id }, signal);
            const full = data.fetchMangaAndChapters.manga;
            if (full.id === row.manga.id && full.sourceId === row.manga.sourceId && index.candidate(full)) {
                row.manga = full;
            }
        } catch {
            if (!errors.includes(sourceName(row.source))) errors.push(sourceName(row.source));
        }
    });
    const ranked = results.map((row) => ({ ...row, ...profile(row.manga) }))
        .filter((row) => row.score > 0).sort((a, b) => b.score - a.score);
    // Some providers change the display title when details are fetched.
    return { results: uniqueTitles(ranked), errors };
}

const RELATIONS = {
    PREQUEL: 'Prequel', SEQUEL: 'Sequel', SIDE_STORY: 'Side story', ADAPTATION: 'Adaptation',
    SPIN_OFF: 'Spin-off', PARENT: 'Parent story', SOURCE: 'Source material',
    ALTERNATIVE: 'Alternative', SUMMARY: 'Summary', OTHER: 'Related',
};
const names = (m) => [m?.title?.english, m?.title?.romaji, m?.title?.native, ...list(m?.synonyms)]
    .filter((s) => typeof s === 'string' && key(s));

export function relatedWorks(media, title, index) {
    const matches = list(media).filter((m) => m?.type === 'MANGA' && m.isAdult === false &&
        names(m).some((name) => key(name) === key(title)));
    if (matches.length !== 1 || names(matches[0]).some(index.isBlocked)) return null;
    const [matched] = matches;
    const seen = new Set([matched.id]);
    const rows = [];
    function add(work, relation) {
        if (!work?.id || seen.has(work.id) || work.isAdult !== false || !names(work).length) return;
        if (names(work).some(index.isBlocked)) return;
        seen.add(work.id);
        const anime = work.type === 'ANIME';
        const owned = !anime && names(work).map(index.libraryMatch).find(Boolean);
        rows.push({ id: work.id, title: names(work)[0], anime, relation, owned });
    }
    for (const edge of list(matched.relations?.edges)) add(edge?.node, RELATIONS[edge?.relationType] || 'Related');
    for (const rec of list(matched.recommendations?.nodes)) add(rec?.mediaRecommendation, 'Recommended');
    return rows;
}

const empty = (message) => `<div class="empty-state discover-status" role="status">
    <img src="icons/icon-192.png" width="72" height="72" alt=""/><span>${esc(message)}</span></div>`;
const button = (command, label, kind = 'btn-ghost') =>
    `<button type="button" class="${kind}" data-discover="${command}">${esc(label)}</button>`;

function picker(sources, ids) {
    return `<fieldset class="discover-picker">
        <legend class="more-group-label">Choose up to ${MAX_SOURCES} sources</legend>
        <div>${sources.map((s) => `<label>
            <input type="checkbox" name="sources" value="${esc(s.id)}"${ids.includes(String(s.id)) ? ' checked' : ''}/>
            <span>${esc(sourceName(s))}</span></label>`).join('')}</div>
    </fieldset>`;
}

function relationRows(rows) {
    if (!rows) return empty('No unique title match on AniList.');
    if (!rows.length) return empty('No related works on AniList.');
    return `<div class="settings-group">${rows.map((row, i) => `
        <div class="browse-row">
            <div class="browse-row-text">
                <span class="browse-row-title">${esc(row.title)}</span>
                <span class="browse-row-meta">${esc(row.relation)}${row.anime ? ' · Anime' : ''}</span>
            </div>
            ${row.anime
                ? `<a class="btn-ghost" target="_blank" rel="noopener noreferrer" href="https://anilist.co/anime/${encodeURIComponent(row.id)}">AniList</a>`
                : row.owned
                    ? `<a class="btn-ghost" href="#manga/${encodeURIComponent(row.owned.id)}">Open in library</a>`
                    : button(`find:${i}`, 'Search sources')}
        </div>`).join('')}</div>`;
}

export async function renderDiscover(body, { contextId, library, vaultState, renderCard, signal }) {
    const settings = store.getAppSettings();
    if (settings.incognitoMode || settings.downloadedOnly) {
        body.innerHTML = empty(settings.incognitoMode ? 'Discover is off in Incognito.' : 'Downloaded only is on.');
        return;
    }
    const validList = (items) => Array.isArray(items) && items.every((s) => typeof s === 'string' && s.trim());
    if (typeof vaultState?.enabled !== 'boolean' || typeof vaultState.isUnlocked !== 'boolean' ||
        !validList(vaultState.hiddenMangaKeys) || !validList(vaultState.hiddenCategoryNames)) {
        body.innerHTML = empty('Could not verify library privacy. Reopen Browse to retry.');
        return;
    }
    body.innerHTML = empty('Loading sources…');
    let sources, context;
    try {
        const data = await request(LOCAL, SOURCES, {}, signal);
        if (signal.aborted) return;
        sources = eligibleSources(data.sources.nodes, settings);
        if (contextId && /^\d+$/.test(contextId)) {
            context = library.find((m) => String(m.id) === String(contextId));
            if (!context) {
                const result = await request(LOCAL, CONTEXT, { id: Number(contextId) }, signal);
                if (String(result.manga?.id) === String(contextId)) context = result.manga;
            }
        }
    } catch {
        if (!signal.aborted) body.innerHTML = empty('Could not load Discover. Reopen Discover to retry.');
        return;
    }
    if (signal.aborted) return;
    const index = discoveryIndex(library, sources, vaultState, context);
    if (contextId && !index.publicTitle(context)) {
        body.innerHTML = empty('Related works unavailable for this title.');
        return;
    }
    if (!sources.length) {
        body.innerHTML = empty('No sources match your settings.') +
            '<a class="btn-secondary" href="#browse/extensions">Extensions</a>';
        return;
    }

    let prefs = readDiscovery();
    const defaults = sources.slice(0, 3).map((s) => String(s.id));
    const select = (ids = prefs.sources ?? defaults) => sources.filter((s) => ids.includes(String(s.id)));
    const profile = matchProfile(context ? [context] : index.visible.values());
    const modes = { LATEST: 'Latest', POPULAR: 'Popular', PICKS: context ? 'Similar titles' : 'For you', SAVED: 'Saved searches' };
    let mode = context ? 'PICKS' : select().some((s) => s.supportsLatest) ? 'LATEST' : 'POPULAR';
    let feed;
    let related = [];
    let search;
    body.innerHTML = `<div class="discover browse-groups">
        ${context ? `<section class="browse-group">
            <div class="browse-group-head">
                <h2 class="discover-heading">Related to ${esc(context.title)}</h2>
                ${button('anilist', 'Find on AniList', 'btn-secondary')}
            </div>
            <div id="discover-related"></div>
        </section>` : ''}
        <div id="discover-toolbar"></div>
        <div id="discover-pane" class="browse-group"></div>
        <div id="discover-results"></div>
    </div>`;
    const root = body.querySelector('.discover');
    const toolbar = root.querySelector('#discover-toolbar');
    const pane = root.querySelector('#discover-pane');
    const output = root.querySelector('#discover-results');
    signal.addEventListener('abort', () => feed?.abort(), { once: true });

    function drawToolbar() {
        toolbar.innerHTML = `<div class="browse-group-head">
            <div class="chip-row">${Object.entries(modes).map(([id, label]) => `
                <button type="button" class="chip${id === mode ? ' active' : ''}" aria-pressed="${id === mode}"
                    data-discover="mode:${id}">${label}</button>`).join('')}</div>
            ${button('sources', `Sources (${select().length})`)}
        </div>`;
    }

    function stopFeed() {
        feed?.abort();
        output.innerHTML = '';
        pane.innerHTML = '';
    }

    function saved() {
        stopFeed();
        const visible = prefs.searches.map((item, i) => ({ item, i }))
            .filter(({ item }) => !index.isBlocked(item.query) && !index.isBlocked(item.name));
        pane.innerHTML = `<div class="browse-group-head">
            <h2 class="more-group-label">Saved searches</h2>${button('new', 'New search', 'btn-secondary')}</div>
            ${!visible.length ? empty('No saved searches') : `<div class="settings-group">
                ${visible.map(({ item, i }) => `<div class="browse-row">
                    <div class="browse-row-text">
                        <span class="browse-row-title">${esc(item.name)}</span>
                        <span class="browse-row-meta">${esc(item.query)} · ${select(item.sources).length} ${select(item.sources).length === 1 ? 'source' : 'sources'}</span>
                    </div>
                    <div class="browse-row-actions">${button(`run:${i}`, 'Run')}${button(`edit:${i}`, 'Edit')}
                        ${button(`delete:${i}`, 'Delete')}</div>
                </div>`).join('')}</div>`}`;
    }

    function editor(i) {
        stopFeed();
        const item = prefs.searches[i];
        const editing = i !== undefined;
        pane.innerHTML = `<form class="browse-group" data-edit="${editing ? i : 'sources'}" autocomplete="off">
            ${editing ? `<div class="discover-inputs">
                <label>Name<input class="input-field" name="label" maxlength="64" value="${esc(item?.name)}" required/></label>
                <label>Search terms<input class="input-field" name="query" maxlength="180" value="${esc(item?.query)}" required/></label>
            </div>` : ''}
            ${picker(sources, item?.sources ?? prefs.sources ?? defaults)}
            <div class="discover-actions"><button type="submit" class="btn-primary">${editing ? 'Save search' : 'Apply'}</button>
                ${button('cancel', 'Cancel')}</div>
        </form>`;
        pane.querySelector('input')?.focus();
    }

    async function run(item) {
        stopFeed();
        drawToolbar();
        search = item;
        if (mode === 'SAVED' && !item) return saved();
        const picks = !item && mode === 'PICKS';
        const type = item ? 'SEARCH' : mode === 'LATEST' ? 'LATEST' : 'POPULAR';
        const targets = select(item?.sources).filter((s) => type !== 'LATEST' || s.supportsLatest);
        pane.innerHTML = `<div class="browse-group-head">
            <h2 class="more-group-label">${esc(item?.name || modes[mode])}</h2>
            <div class="discover-actions">${item ? button('back', 'Back') : ''}${button('retry', 'Refresh')}</div>
        </div>`;
        if (!targets.length) {
            output.innerHTML = empty(type === 'LATEST' ? 'No selected source supports Latest.' : 'No selected source is available.');
            return;
        }
        if (picks && !profile) {
            output.innerHTML = empty(context ? 'No author or genre to match.' : 'No library authors or genres to match yet.');
            return;
        }
        feed = new AbortController();
        const current = feed.signal;
        let done = 0;
        output.innerHTML = empty('Loading titles…');
        const { results, errors } = await loadFeed({
            sources: targets, type, query: item?.query, index, profile: picks ? profile : null, signal: current,
            progress: () => {
                done++;
                const line = output.querySelector('[role="status"] span');
                if (line) line.textContent = done === targets.length && picks ? 'Matching titles…' : `Sources: ${done} / ${targets.length}`;
            },
        });
        if (current.aborted) return;
        const cards = results.map(({ manga, source, reason }) => `<div class="discover-tile">
            ${renderCard(manga)}<span>${esc([sourceName(source), reason].filter(Boolean).join(' · '))}</span>
        </div>`);
        output.innerHTML = (errors.length ? `<p class="browse-note" role="status">Incomplete results: ${esc(errors.join(', '))}</p>` : '') +
            (cards.length ? `<div class="manga-grid">${cards.join('')}</div>` : empty(errors.length === targets.length
                ? 'Could not load titles. Try Refresh.' : 'No new matches'));
    }

    async function findRelated(btn) {
        const slot = root.querySelector('#discover-related');
        btn.disabled = true;
        slot.innerHTML = empty('Checking AniList…');
        try {
            const data = await request(ANILIST, RELATED, { title: context.title }, signal);
            if (signal.aborted) return;
            related = relatedWorks(data.Page.media, context.title, index);
            slot.innerHTML = relationRows(related);
        } catch {
            if (!signal.aborted) slot.innerHTML = empty('AniList unavailable. Try again later.');
        } finally {
            if (!signal.aborted) btn.disabled = false;
        }
    }

    root.addEventListener('submit', (event) => {
        event.preventDefault();
        const form = event.target;
        const fields = new FormData(form);
        const ids = fields.getAll('sources');
        if (!ids.length || ids.length > MAX_SOURCES) {
            return store.showToast(`Choose 1 to ${MAX_SOURCES} sources.`, 'warning');
        }
        const next = { ...prefs, searches: prefs.searches.slice() };
        if (form.dataset.edit === 'sources') {
            next.sources = ids;
        } else {
            const i = Number(form.dataset.edit);
            const name = fields.get('label').trim();
            const query = fields.get('query').trim();
            if (!name || !query) return store.showToast('Enter a name and search terms.', 'warning');
            if (index.isBlocked(query) || index.isBlocked(name)) {
                return store.showToast('This search is unavailable in Discover.', 'warning');
            }
            if (next.searches.some((s, j) => j !== i && s.name.toLowerCase() === name.toLowerCase())) {
                return store.showToast('Choose a different search name.', 'warning');
            }
            next.searches[i] = { name, query, sources: ids };
        }
        if (saveDiscovery(next)) {
            prefs = next;
            void run();
        }
    }, { signal });

    root.addEventListener('click', (event) => {
        const btn = event.target.closest('[data-discover]');
        if (!btn) return;
        const [action, value] = btn.dataset.discover.split(':');
        const i = Number(value);
        switch (action) {
            case 'mode': mode = value; return run();
            case 'sources': return editor();
            case 'new':
                if (prefs.searches.length >= MAX_SEARCHES) return store.showToast('Saved search limit reached.', 'warning');
                return editor(prefs.searches.length);
            case 'edit': return editor(i);
            case 'delete': {
                if (!window.confirm(`Delete “${prefs.searches[i].name}”?`)) return;
                const next = { ...prefs, searches: prefs.searches.filter((_, j) => j !== i) };
                if (saveDiscovery(next)) {
                    prefs = next;
                    saved();
                }
                return;
            }
            case 'run': return run(prefs.searches[i]);
            case 'cancel': return run(search);
            case 'back': return run();
            case 'retry': return run(search);
            case 'anilist': return findRelated(btn);
            case 'find': {
                const title = related[i].title;
                void run({ name: title, query: title });
                pane.scrollIntoView?.({ block: 'nearest' });
            }
        }
    }, { signal });
    await run();
}
