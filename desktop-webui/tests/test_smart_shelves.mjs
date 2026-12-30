import test from 'node:test';
import assert from 'node:assert/strict';
import { TRACKER_TAGS_META_KEY, api, vaultBridge } from '../js/graphql.js';
import { store } from '../js/state.js';
import {
    buildSmartShelfQuery,
    compileShelfQuery,
    isSourceSearchableQuery,
    KNOWN_SHELF_FIELDS,
    parseSmartShelfRules,
    readingProgress,
    readSmartShelves,
} from '../js/smart-shelves.js';
import { renderHomeView } from '../js/views/home.js';

const key = 'tachimeowmi.smartShelves.v1';
const now = 1800000000000;
const week = 7 * 86400000;
const blue = {
    id: 1, title: 'Blue Sky', author: 'Aya Lee', artist: 'Kim', genre: ['Science Fiction', 'Fantasy'],
    source: { displayName: 'Local Books' }, status: 'ONGOING', unreadCount: 10, downloadCount: 1,
    bookmarkCount: 0, inLibraryAt: (now - week) / 1000, libraryChapters: { totalCount: 15 },
};
const matches = (query, manga = blue) => compileShelfQuery(query, now).matches(manga);

test('text, quoted phrases, negation and field predicates compose with AND', () => {
    assert.ok(matches('sky "Aya Lee" -genre:horror -title:"Blue Night"'));
    assert.ok(matches('TITLE:"blue sky" author:aya artist:KIM genre:"science fiction" source:"Local Books"'));
    assert.ok(matches('status:ongoing downloaded:true bookmarked:false added:7d progress:reading'));
    assert.ok(matches('unread:>=10 unread>=10 unread:10 unread<11 -unread:>10'));
    assert.ok(matches('status:completed downloaded:false bookmarked:true', { status: 'COMPLETED', bookmarkCount: 2 }));
    for (const query of ['unread>10', 'unread:bad', 'title:sky -artist:kim', 'status:completed',
        'artist:Lee', 'added:6d', 'added:0d', 'bookmarked:true', '"Sky Blue"']) {
        assert.equal(matches(query), false, query);
    }
    assert.ok(matches('added:7d', { inLibraryAt: now - 1 }));
    assert.equal(matches('added:7d', { inLibraryAt: now + 1 }), false);
    assert.equal(matches('added:7d', {}), false);
    for (const query of ['genre:', '-fantasy', 'unread>=', '"Blue Sky"', 'progress:reading']) {
        assert.equal(compileShelfQuery(query).structured, true, query);
    }
    assert.equal(compileShelfQuery('Blue Sky').structured, false);
});

test('progress uses history or raw reads without counting folded-away uploads as reads', () => {
    const manga = { ...blue, status: 'COMPLETED', uploadUnreadCount: 15 };
    assert.equal(readingProgress(manga), 'planned');
    assert.equal(readingProgress({ ...manga, uploadUnreadCount: 14 }), 'reading');
    manga.lastReadChapter = { lastReadAt: 42 };
    assert.equal(readingProgress(manga), 'reading');
    manga.unreadCount = 0;
    assert.equal(readingProgress(manga), 'completed');
    manga.status = 'ONGOING';
    assert.equal(readingProgress(manga), 'caughtup');
    assert.equal(readingProgress({ unreadCount: 0, status: 'COMPLETED' }), 'planned');
});

test('Android aliases, single quotes, genre boundaries and local sources', () => {
    const local = { ...blue, sourceId: '0', source: { lang: 'en' }, downloadCount: 0, description: 'A space odyssey' };
    assert.ok(matches("src:local,tag:'Science Fiction' lang:en desc:'space odyssey' downloaded:true", local));
    assert.ok(matches("source_id:0 local 'space odyssey' language:en", local));
    assert.equal(matches('downloaded:false', local), false);
    assert.equal(matches('tag:"Fiction,Fantasy"'), false);
    assert.equal(matches('"Fiction,Fantasy"'), false);
    assert.ok(matches('downloaded:true', { source: { id: 0 } }));
    assert.equal(matches('downloaded:true', {}), false);
    assert.equal(compileShelfQuery("King's game").structured, false);
});

test('tag: and genre: match both manga.genre and fetched tracker tags', () => {
    const tagged = {
        ...blue,
        genre: ['Action'],
        meta: [{
            key: TRACKER_TAGS_META_KEY,
            value: JSON.stringify({
                tags: ['Isekai', 'Reincarnation'],
                sources: ['AniList', 'MangaUpdates'],
                updatedAt: 1735536000000,
            }),
        }],
    };
    assert.ok(matches('tag:isekai', tagged));
    assert.ok(matches('genre:reincarnation', tagged));
    assert.ok(matches('tag:action && tag:isekai', tagged));
    assert.ok(matches('-tag:horror && tag:isekai', tagged));
    assert.equal(matches('tag:sci-fi', tagged), false);
    // Corrupt tracker tag metadata degrades cleanly and still matches manga.genre.
    const corrupt = { ...blue, genre: ['Mystery'], meta: [{ key: TRACKER_TAGS_META_KEY, value: '{bad json' }] };
    assert.ok(matches('tag:mystery', corrupt));
    assert.equal(matches('tag:isekai', corrupt), false);
});

test('AND binds more tightly than OR, groups support negation, invalid or oversized queries stay local', () => {
    assert.ok(matches('title:Blue || title:Red && author:other'));
    assert.equal(matches('(title:Blue || title:Red) && author:other'), false);
    assert.ok(matches("-(title:'Blue Night'||tag:horror) && (unread>=10, --progress:reading)"));
    assert.equal(matches('-(title:Blue || tag:horror)'), false);
    for (const query of ['(Blue', 'Blue ||', 'Blue)', '('.repeat(17) + 'Blue' + ')'.repeat(17),
        '-'.repeat(300) + 'Blue', 'a'.repeat(5000)]) {
        assert.equal(compileShelfQuery(query).structured, true);
        assert.equal(matches(query), false);
    }
});

// Same isolated EventTarget stage as test_pc_parity, replacing controls when their parent redraws.
async function stage(t, { saved, downloadedOnly = false, unlocked = false, failWrite = false } = {}) {
    const elements = new Map();
    const routes = [];
    const errors = [];
    const backing = new Map([[key, saved]]);
    const vault = { enabled: true, isUnlocked: unlocked, hiddenCategoryNames: ['Vault'], hiddenMangaKeys: ['9|/x'] };
    const publicCat = { id: 1, name: 'Public' };
    const library = [
        { ...blue, categories: [publicCat] },
        { ...blue, id: 2, title: 'Red Sky', downloadCount: 0, categories: [publicCat] },
        { ...blue, id: 3, title: 'Outside category' },
        { ...blue, id: 4, title: 'Private', categories: [publicCat, { id: 2, name: 'Vault' }] },
        { ...blue, id: 5, title: 'Hidden', sourceId: 9, url: '/x', categories: [publicCat] },
    ];
    for (const [name, value] of Object.entries({
        window: new EventTarget(),
        localStorage: {
            getItem: (k) => backing.get(k) ?? null,
            setItem: (k, v) => {
                if (failWrite) throw new Error('No storage');
                backing.set(k, v);
            },
        },
    })) {
        const previous = Object.getOwnPropertyDescriptor(globalThis, name);
        Object.defineProperty(globalThis, name, { configurable: true, value });
        t.after(() => {
            if (previous) Object.defineProperty(globalThis, name, previous);
            else delete globalThis[name];
        });
    }
    t.mock.method(api, 'getLibrary', async () => library);
    t.mock.method(api, 'getCategories', async () => [publicCat, { id: 2, name: 'Vault' }]);
    t.mock.method(vaultBridge, 'getStatus', async () => ({ ok: true, vault }));
    t.mock.method(store, 'getAppSettings', () => ({ downloadedOnly }));
    t.mock.method(store, 'navigate', (hash) => routes.push(hash));
    t.mock.method(store, 'showToast', (message) => errors.push(message));

    const el = (selector) => elements.get(selector) ?? null;
    function element(selector) {
        const node = Object.assign(new EventTarget(), {
            dataset: {}, value: '', focus() {}, setAttribute() {}, querySelector: el,
            querySelectorAll: (s) => s === '[data-smart-index]' ? node.chips : [],
        });
        elements.set(selector, node);
        let html = '';
        Object.defineProperty(node, 'innerHTML', {
            get: () => html,
            set: (value) => {
                html = value;
                for (const [, id] of html.matchAll(/\bid="([a-z][\w-]*)"/g)) element('#' + id);
                node.chips = [...html.matchAll(/data-smart-index="(\d+)"/g)].map(([, index]) => {
                    const chip = element(`[data-smart-index="${index}"]`);
                    chip.dataset.smartIndex = index;
                    return chip;
                });
            },
        });
        return node;
    }
    const cleanup = await renderHomeView(element('root'));
    t.after(cleanup);
    function fire(selector, type = 'click', props = {}) {
        const target = el(selector);
        assert.ok(target, selector);
        target.dispatchEvent(Object.assign(new Event(type), props));
    }
    const type = (query) => {
        el('#home-search').value = query;
        fire('#home-search', 'input');
    };
    const submit = (name, query) => {
        el('#smart-shelf-name').value = name;
        el('#smart-shelf-query').value = query;
        fire('#smart-shelf-form', 'submit');
    };
    const ids = () => [...el('#home-grid-container').innerHTML.matchAll(/data-manga-id="(\d+)"/g)].map((m) => m[1]);
    return { el, fire, type, submit, ids, routes, backing, errors, vault };
}

test('isSourceSearchableQuery allows real manga titles and blocks smart-shelf syntax', () => {
    for (const field of [
        'unread', 'progress', 'status', 'downloaded', 'bookmarked', 'added',
        'src', 'source', 'srcid', 'src_id', 'sourceid', 'source_id',
        'lang', 'language', 'desc', 'description', 'tag', 'genre',
        'artist', 'title', 'author',
    ]) {
        assert.ok(KNOWN_SHELF_FIELDS.has(field), field);
    }
    for (const title of [
        'Re:Zero',
        'Solo Leveling: Ragnarok',
        '86 -Eighty Six-',
        "So I'm a Spider, So What?",
        'Oshi no Ko (Manga)',
        '\'Tis Time for "Torture," Princess',
    ]) {
        assert.equal(isSourceSearchableQuery(title), true, title);
    }
    for (const query of [
        'genre:fantasy',
        '-genre:horror',
        '--genre:horror',
        'unread:>=10',
        'progress:reading',
        'status:completed',
        'downloaded:true',
        'bookmarked:false',
        'added:7d',
        'source:Local',
        'a || b',
        'a && b',
        '',
        '   ',
        'a'.repeat(4097),
    ]) {
        assert.equal(isSourceSearchableQuery(query), false, query);
    }
});

test('buildSmartShelfQuery and parseSmartShelfRules handle visual controls, quoting, and custom rules', () => {
    assert.equal(buildSmartShelfQuery({}), '');
    assert.equal(buildSmartShelfQuery({
        progress: '',
        status: '',
        unread: '',
        includeTag: '   ',
        excludeTag: '',
        downloaded: false,
        bookmarked: false,
        added: '',
    }), '');

    const fullRules = {
        progress: 'reading',
        status: 'ongoing',
        unread: '>=10',
        includeTag: 'Slice of Life',
        excludeTag: 'Horror',
        downloaded: true,
        bookmarked: true,
        added: '30d',
    };
    const built = buildSmartShelfQuery(fullRules);
    assert.equal(
        built,
        'progress:reading status:ongoing unread:>=10 tag:"slice of life" -tag:horror downloaded:true bookmarked:true added:30d',
    );
    assert.deepEqual(parseSmartShelfRules(built), {
        rules: {
            progress: 'reading',
            status: 'ongoing',
            unread: '>=10',
            includeTag: 'slice of life',
            excludeTag: 'horror',
            downloaded: true,
            bookmarked: true,
            added: '30d',
        },
        hasCustomText: false,
    });

    assert.equal(buildSmartShelfQuery({ unread: '=0', includeTag: 'Fantasy', excludeTag: 'Slice of Life' }), 'unread:=0 tag:fantasy -tag:"slice of life"');
    assert.deepEqual(parseSmartShelfRules('genre:fantasy -genre:horror unread:0'), {
        rules: {
            progress: '',
            status: '',
            unread: '=0',
            includeTag: 'fantasy',
            excludeTag: 'horror',
            downloaded: false,
            bookmarked: false,
            added: '',
        },
        hasCustomText: false,
    });
    assert.equal(parseSmartShelfRules('genre:fantasy author:oda').hasCustomText, true);
    assert.equal(parseSmartShelfRules('title:"Blue Sky"').hasCustomText, true);
    assert.equal(parseSmartShelfRules('genre:fantasy || genre:action').hasCustomText, true);
    assert.equal(parseSmartShelfRules('tag:a tag:b').hasCustomText, true);
    assert.equal(parseSmartShelfRules('').hasCustomText, false);
});

test('visual smart shelf builder updates query, preview count, and guards empty filters', async (t) => {
    const { el, fire, ids, errors } = await stage(t);
    fire('#smart-shelf-toggle');
    assert.match(el('#smart-shelf-editor').innerHTML, /class="smart-shelf-builder-grid"/);
    assert.match(el('#smart-shelf-editor').innerHTML, /<details class="smart-shelf-advanced smart-shelf-help">/);
    assert.match(el('#smart-shelf-preview').textContent || '', /^$/);
    assert.match(el('#smart-shelf-editor').innerHTML, /Matches 3 series in your library/);

    el('#smart-shelf-name').value = 'Empty Test';
    el('#smart-shelf-query').value = '';
    fire('#smart-shelf-form', 'submit');
    assert.match(errors.at(-1), /Pick at least one filter for this shelf\./);

    el('#smart-shelf-downloaded').checked = true;
    fire('#smart-shelf-downloaded', 'change');
    assert.equal(el('#smart-shelf-query').value, 'downloaded:true');
    assert.equal(el('#smart-shelf-preview').textContent, 'Matches 2 series in your library');

    el('#smart-shelf-include-tag').value = 'fantasy';
    fire('#smart-shelf-include-tag', 'change');
    assert.equal(el('#smart-shelf-query').value, 'tag:fantasy downloaded:true');

    el('#smart-shelf-name').value = 'Offline Fantasy';
    fire('#smart-shelf-form', 'submit');
    assert.deepEqual(ids(), ['1', '3']);
});

test('Home keeps structured expressions local, allows titled punctuation to browse, and hides search on active shelves', async (t) => {
    const { el, fire, type, ids, routes } = await stage(t);
    type('author:"Aya Lee" -title:red');
    assert.deepEqual(ids(), ['1', '3']);
    type('genre:horror');
    assert.equal(el('#home-find-row').innerHTML, '');
    assert.doesNotMatch(el('#home-grid-container').innerHTML, /home-grid-find/);
    assert.equal(el('#smart-shelf-random').disabled, true);
    fire('#smart-shelf-random');
    fire('#home-search', 'keydown', { key: 'Enter' });
    for (const local of ['genre:fantasy', '-genre:horror', 'unread:>=10', 'author:Lee ||', 'a && b']) {
        type(local);
        fire('#home-search', 'keydown', { key: 'Enter' });
        assert.equal(el('#home-find-row').innerHTML, '', local);
        assert.doesNotMatch(el('#home-grid-container').innerHTML, /home-grid-find/, local);
    }
    assert.deepEqual(routes, []);
    for (const title of ['Re:Zero', 'Solo Leveling: Ragnarok']) {
        type(title);
        assert.match(el('#home-find-row').innerHTML, /Search sources for/, title);
        assert.match(el('#home-grid-container').innerHTML, /id="home-grid-find"/, title);
        fire('#home-search', 'keydown', { key: 'Enter' });
    }
    type('Blue Sky');
    fire('#home-search', 'keydown', { key: 'Enter' });
    assert.deepEqual(routes, [
        '#browse?q=Re%3AZero',
        '#browse?q=Solo%20Leveling%3A%20Ragnarok',
        '#browse?q=Blue%20Sky',
    ]);
});

test('a smart shelf spans all categories and a physical category clears the active shelf', async (t) => {
    const saved = JSON.stringify({ shelves: [{ name: 'Not red', query: '-title:red' }] });
    const { el, fire, ids } = await stage(t, { saved });
    el('#home-chip-row').closest = () => ({ dataset: { catId: '1' } });
    fire('#home-chip-row');
    assert.deepEqual(ids(), ['1', '2']);
    assert.match(el('#smart-shelf-row').innerHTML, /Not red<\/span><span class="tnum">2</);
    fire('[data-smart-index="0"]');
    assert.deepEqual(ids(), ['1', '3']);
    assert.match(el('#smart-shelf-row').innerHTML, /aria-pressed="true"/);
    fire('#home-chip-row');
    assert.equal(el('#home-search').value, '');
    assert.match(el('#smart-shelf-row').innerHTML, /aria-pressed="false"/);
    assert.deepEqual(ids(), ['1', '2']);
});

test('save, reapply, edit, clear and confirm deletion store only escaped-at-render definitions', async (t) => {
    const { el, fire, submit, ids, routes, errors, backing } = await stage(t);
    const name = '<img src=x onerror="bad">';
    fire('#smart-shelf-toggle');
    submit(name, 'Blue');
    assert.deepEqual(ids(), ['1']);
    assert.deepEqual(JSON.parse(backing.get(key)), { autoOrganize: false, shelves: [{ name, query: 'Blue' }] });
    assert.doesNotMatch(el('#smart-shelf-row').innerHTML, /<img/);
    fire('#home-search', 'keydown', { key: 'Enter' });
    assert.deepEqual(routes, []);
    fire('#smart-shelf-toggle');
    assert.match(el('#smart-shelf-editor').innerHTML, /&lt;img/);
    submit('New', 'title:red');
    assert.deepEqual(ids(), ['2']);
    fire('#smart-shelf-toggle');
    fire('#smart-shelf-clear');
    assert.deepEqual(ids(), ['1', '3', '2']);
    submit('NEW', 'title:blue');
    assert.match(errors.at(-1), /another shelf name/);
    fire('[data-smart-index="0"]');
    assert.deepEqual(ids(), ['2']);
    fire('#smart-shelf-delete');
    assert.equal(readSmartShelves().shelves.length, 1);
    fire('#smart-shelf-delete');
    assert.equal(readSmartShelves().shelves.length, 0);
    assert.equal(el('#home-search').value, '');
});

test('automatic views and Random respect Vault, downloaded-only, category and current search', async (t) => {
    const { el, fire, ids, routes, type } = await stage(t, { downloadedOnly: true });
    assert.equal(el('#smart-shelf-row').hidden, true);
    fire('#smart-shelf-toggle');
    el('#smart-shelf-auto').checked = true;
    fire('#smart-shelf-auto', 'change');
    assert.deepEqual(readSmartShelves(), { autoOrganize: true, shelves: [] });
    assert.match(el('#smart-shelf-row').innerHTML, /Reading<\/span><span class="tnum">2</);
    fire('[data-smart-index="1"]');
    assert.deepEqual(ids(), ['1', '3']);
    el('#home-chip-row').closest = () => ({ dataset: { catId: '1' } });
    fire('#home-chip-row');
    assert.deepEqual(ids(), ['1']);
    fire('#smart-shelf-random');
    type('title:outside');
    fire('#smart-shelf-random');
    assert.deepEqual(routes, ['#manga/1']);
});

test('no saving while Vault is open, and locking clears private search before recomputing results', async (t) => {
    const saved = JSON.stringify({ autoOrganize: true, shelves: [] });
    const { el, fire, type, vault, backing, ids } = await stage(t, { unlocked: true, saved });
    type('title:private');
    assert.deepEqual(ids(), ['4']);
    fire('#smart-shelf-toggle');
    assert.match(el('#smart-shelf-editor').textContent, /Lock Vault/);
    assert.equal(el('#smart-shelf-form'), null);
    vaultBridge.getStatus.mock.mockImplementation(async () => ({ ok: true, vault: { ...vault, isUnlocked: false } }));
    window.dispatchEvent(new CustomEvent('tachimeowmi:vault-changed', { detail: { ...vault, isUnlocked: false } }));
    assert.doesNotMatch(el('root').innerHTML, /private/i);
    assert.deepEqual(ids(), ['1', '3', '2']);
    assert.equal(el('#smart-shelf-row').hidden, true);
    await new Promise((done) => setImmediate(done));
    assert.equal(el('#smart-shelf-row').hidden, false);
    assert.match(el('#smart-shelf-row').innerHTML, /Reading<\/span><span class="tnum">3</);
    assert.equal(backing.get(key), saved);
});

test('corrupt storage or a failed write cannot invent a saved shelf', async (t) => {
    const { el, fire, submit, errors } = await stage(t, { saved: '{', failWrite: true });
    fire('#smart-shelf-toggle');
    submit('Sky', 'title:sky');
    assert.match(errors.at(-1), /Could not save/);
    assert.equal(el('#smart-shelf-row').hidden, true);
});

test('pending Vault refresh hides private results and cannot undo a newer lock', async (t) => {
    const { el, ids, vault } = await stage(t, { unlocked: true });
    let resolve;
    const pending = new Promise((done) => { resolve = done; });
    let calls = 0;
    vaultBridge.getStatus.mock.mockImplementation(() => {
        calls += 1;
        return calls === 1
            ? pending
            : Promise.resolve({ ok: true, vault: { ...vault, isUnlocked: false } });
    });
    window.dispatchEvent(new Event('tachimeowmi:vault-changed'));
    assert.deepEqual(ids(), ['1', '3', '2']);
    assert.equal(el('#smart-shelf-row').hidden, true);
    window.dispatchEvent(new CustomEvent('tachimeowmi:vault-changed', { detail: { ...vault, isUnlocked: false } }));
    resolve({ ok: true, vault });
    await new Promise((done) => setImmediate(done));
    assert.deepEqual(ids(), ['1', '3', '2']);
    for (const invalid of [
        { ok: true, offline: true, vault },
        { ok: true, visibilityVerified: false, vault },
        { ok: true, vault: { ...vault, visibilityVerified: false } },
    ]) {
        vaultBridge.getStatus.mock.mockImplementation(async () => invalid);
        window.dispatchEvent(new Event('tachimeowmi:vault-changed'));
        assert.deepEqual(ids(), ['1', '3', '2']);
        assert.equal(el('#smart-shelf-row').hidden, true);
        await new Promise((done) => setImmediate(done));
        assert.deepEqual(ids(), ['1', '3', '2']);
        assert.equal(el('#smart-shelf-row').hidden, true);
    }
});
