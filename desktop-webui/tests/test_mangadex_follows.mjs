import test from 'node:test';
import assert from 'node:assert/strict';

import {
    MANGADEX_BROWSER_EXPORT_SCRIPT,
    MANGADEX_PACKAGE,
    MANGADEX_STATUSES,
    applyMangaDexDetails,
    chunkIds,
    filterMangaDexCards,
    followPageCount,
    idsNeedingDetails,
    importMangaDexTitles,
    isAdultRating,
    isSelectable,
    lacksEnglishChapters,
    mangaDexCoverUrl,
    mangaDexLibraryUrls,
    mangaDexMangaUrl,
    mangaDexProblemText,
    mangaDexSources,
    markMangaDexInLibrary,
    mergeMangaDexLibrary,
    parseMangaDexImportJson,
    parseMangaDexListId,
    pickDestinationShelves,
    pickMangaDexSource,
    pruneSelection,
    selectAllFiltered,
    shouldSendMangaDexAuth,
    withoutVaultTitles,
} from '../js/mangadex-follows.js';

// Made-up IDs. No real account, title list or token is used anywhere in this file.
const ID_A = '11111111-1111-4111-8111-111111111111';
const ID_B = '22222222-2222-4222-8222-222222222222';
const ID_C = '33333333-3333-4333-8333-333333333333';
const ID_D = '44444444-4444-4444-8444-444444444444';

function fakeId(n) {
    return `${String(n).padStart(8, '0')}-0000-4000-8000-000000000000`;
}

function follow(id, title, extra = {}) {
    return { id, title, coverFileName: 'cover.jpg', contentRating: 'safe', languages: ['en'], ...extra };
}

test('the six MangaDex reading statuses are the documented ones', () => {
    assert.deepEqual(
        [...MANGADEX_STATUSES].sort(),
        ['completed', 'dropped', 'on_hold', 'plan_to_read', 're_reading', 'reading'],
    );
});

test('library identity is /manga/<uuid> and nothing else', () => {
    assert.equal(mangaDexMangaUrl(ID_A), `/manga/${ID_A}`);
    assert.equal(mangaDexMangaUrl(ID_A.toUpperCase()), `/manga/${ID_A}`);
    for (const bad of ['', null, undefined, 'abc', `${ID_A}/../x`, `${ID_A}?x=1`, ` ${ID_A}`, `/manga/${ID_A}`]) {
        assert.equal(mangaDexMangaUrl(bad), null, `should reject ${JSON.stringify(bad)}`);
    }
});

test('cover address is the small thumbnail, and odd file names are refused', () => {
    assert.equal(
        mangaDexCoverUrl(ID_A, 'abc-123.jpg'),
        `https://uploads.mangadex.org/covers/${ID_A}/abc-123.jpg.256.jpg`,
    );
    assert.equal(mangaDexCoverUrl(ID_A, ''), null);
    assert.equal(mangaDexCoverUrl(ID_A, null), null);
    assert.equal(mangaDexCoverUrl(ID_A, '../secret.jpg'), null);
    assert.equal(mangaDexCoverUrl(ID_A, 'a/b.jpg'), null);
    assert.equal(mangaDexCoverUrl('not-an-id', 'abc.jpg'), null);
});

test('the sign-in token is only ever sent to the two MangaDex API hosts over https', () => {
    assert.equal(shouldSendMangaDexAuth('https://api.mangadex.org/user/follows/manga?limit=100'), true);
    assert.equal(shouldSendMangaDexAuth('https://auth.mangadex.org/realms/mangadex/protocol/openid-connect/token'), true);

    for (const url of [
        'https://uploads.mangadex.org/covers/x/y.jpg',
        'https://cdn.mangadex.network/data/x/y.png',
        'http://api.mangadex.org/user/follows/manga',
        'https://api.mangadex.org.evil.example/user/follows/manga',
        'https://evil.example/?u=https://api.mangadex.org/',
        'https://api.mangadex.org@evil.example/',
        'not a url',
        '',
        null,
    ]) {
        assert.equal(shouldSendMangaDexAuth(url), false, `must not send the token to ${JSON.stringify(url)}`);
    }
});

test('follows and reading statuses stay separate facts and never duplicate a title', () => {
    const cards = mergeMangaDexLibrary(
        [follow(ID_A, 'Alpha'), follow(ID_B, 'Beta')],
        { [ID_A]: 'reading', [ID_C]: 'plan_to_read' },
    );
    const byId = new Map(cards.map((c) => [c.id, c]));

    assert.equal(cards.length, 3);
    assert.deepEqual(
        { followed: byId.get(ID_A).followed, status: byId.get(ID_A).status, needsDetails: byId.get(ID_A).needsDetails },
        { followed: true, status: 'reading', needsDetails: false },
    );
    // Followed with no reading status: the status is unknown, not invented.
    assert.deepEqual(
        { followed: byId.get(ID_B).followed, status: byId.get(ID_B).status },
        { followed: true, status: null },
    );
    // Reading status with no follow: shown, but its details still have to be fetched.
    assert.deepEqual(
        { followed: byId.get(ID_C).followed, status: byId.get(ID_C).status, needsDetails: byId.get(ID_C).needsDetails },
        { followed: false, status: 'plan_to_read', needsDetails: true },
    );
});

test('an unknown status value or a malformed id from the server is dropped, not trusted', () => {
    const cards = mergeMangaDexLibrary(
        [follow(ID_A, 'Alpha'), follow('bogus', 'Broken')],
        { [ID_A]: 'devoured', 'also-bogus': 'reading' },
    );
    assert.equal(cards.length, 1);
    assert.equal(cards[0].id, ID_A);
    assert.equal(cards[0].status, null);
});

test('missing details are requested in batches of at most 100', () => {
    const statuses = {};
    for (let i = 0; i < 246; i += 1) statuses[fakeId(i)] = 'reading';
    const ids = idsNeedingDetails(mergeMangaDexLibrary([], statuses));

    assert.equal(ids.length, 246);
    assert.deepEqual(chunkIds(ids, 100).map((c) => c.length), [100, 100, 46]);
    assert.deepEqual(chunkIds([], 100), []);
    assert.throws(() => chunkIds(ids, 0));
    assert.throws(() => chunkIds(ids, 101), /100/);
});

test('250 follows plus 40 status-only titles is 290 cards from 3 follow pages and 1 detail batch', () => {
    const follows = [];
    const statuses = {};
    for (let i = 0; i < 250; i += 1) follows.push(follow(fakeId(i), `Title ${i}`));
    for (let i = 250; i < 290; i += 1) statuses[fakeId(i)] = 'completed';

    const cards = mergeMangaDexLibrary(follows, statuses);
    assert.equal(cards.length, 290);
    assert.equal(followPageCount(250, 100), 3);
    assert.equal(followPageCount(0, 100), 1);
    assert.equal(chunkIds(idsNeedingDetails(cards), 100).length, 1);
});

test('filters narrow by status, follow, title text, and hide library titles by default', () => {
    const cards = mergeMangaDexLibrary(
        [follow(ID_A, 'Blue Period'), follow(ID_B, 'Red Line'), follow(ID_D, 'Blue Lock')],
        { [ID_A]: 'reading', [ID_B]: 'dropped', [ID_C]: 'reading', [ID_D]: 'reading' },
    ).map((c) => (c.id === ID_D ? { ...c, inLibrary: true } : c));

    assert.deepEqual(filterMangaDexCards(cards, { status: 'reading' }).map((c) => c.id).sort(), [ID_A, ID_C].sort());
    assert.deepEqual(
        filterMangaDexCards(cards, { status: 'reading', hideInLibrary: false }).map((c) => c.id).sort(),
        [ID_A, ID_C, ID_D].sort(),
    );
    assert.deepEqual(filterMangaDexCards(cards, { followedOnly: true }).map((c) => c.id).sort(), [ID_A, ID_B].sort());
    assert.deepEqual(filterMangaDexCards(cards, { query: '  bLuE ' }).map((c) => c.id), [ID_A]);
    assert.deepEqual(filterMangaDexCards(cards, { status: 'not-a-status' }).map((c) => c.id), []);
    assert.equal(filterMangaDexCards(cards, {}).length, 3);
});

test('nothing is selected until the user picks, and Select all only takes what is on screen', () => {
    const cards = mergeMangaDexLibrary(
        [follow(ID_A, 'Alpha'), follow(ID_B, 'Beta'), follow(ID_D, 'Delta')],
        { [ID_A]: 'reading', [ID_B]: 'dropped', [ID_D]: 'reading' },
    ).map((c) => (c.id === ID_D ? { ...c, inLibrary: true } : c));

    const visible = filterMangaDexCards(cards, { status: 'reading', hideInLibrary: false });
    const selected = selectAllFiltered(visible);

    // Beta is filtered out and Delta is already in the library: neither may be picked up.
    assert.deepEqual([...selected], [ID_A]);
    assert.deepEqual([...selectAllFiltered([])], []);
});

test('a title whose name and cover have not arrived yet cannot be picked', () => {
    const cards = mergeMangaDexLibrary([follow(ID_A, 'Alpha')], { [ID_A]: 'reading', [ID_C]: 'reading' });
    const statusOnly = cards.find((c) => c.id === ID_C);

    assert.equal(statusOnly.needsDetails, true);
    assert.equal(isSelectable(statusOnly), false);
    assert.equal(isSelectable(cards.find((c) => c.id === ID_A)), true);
    assert.equal(isSelectable(null), false);
    // Select all skips it too, so a nameless entry never lands in the library.
    assert.deepEqual([...selectAllFiltered(filterMangaDexCards(cards, { status: 'reading' }))], [ID_A]);
});

test('details fill in a status-only title, leave loaded titles alone and change nothing passed in', () => {
    const cards = mergeMangaDexLibrary([follow(ID_A, 'Alpha')], { [ID_A]: 'reading', [ID_C]: 'reading' });
    const cardsBefore = JSON.stringify(cards);
    const details = [follow(ID_C, 'Gamma'), follow(ID_A, 'Should not replace Alpha'), follow('bogus', 'Ignored')];

    const filled = applyMangaDexDetails(cards, details);

    const gamma = filled.find((c) => c.id === ID_C);
    assert.deepEqual(
        { title: gamma.title, needsDetails: gamma.needsDetails, status: gamma.status, followed: gamma.followed },
        { title: 'Gamma', needsDetails: false, status: 'reading', followed: false },
    );
    assert.equal(gamma.coverFileName, 'cover.jpg');
    // A card that already had its details keeps them.
    assert.equal(filled.find((c) => c.id === ID_A).title, 'Alpha');
    assert.equal(filled.length, 2);
    assert.deepEqual([...selectAllFiltered(filled)].sort(), [ID_A, ID_C].sort());
    // The original cards are untouched, so a failed details request cannot half-update the screen.
    assert.equal(JSON.stringify(cards), cardsBefore);
    assert.deepEqual(applyMangaDexDetails(cards, null), cards);
    assert.deepEqual(applyMangaDexDetails(null, details), []);
});

test('merging does not change the lists it was given', () => {
    const follows = [follow(ID_A, 'Alpha')];
    const statuses = { [ID_A]: 'reading' };
    const followsBefore = JSON.stringify(follows);
    const statusesBefore = JSON.stringify(statuses);

    mergeMangaDexLibrary(follows, statuses);

    assert.equal(JSON.stringify(follows), followsBefore);
    assert.equal(JSON.stringify(statuses), statusesBefore);
});

test('changing the filter drops ticks on titles that are no longer shown', () => {
    const cards = mergeMangaDexLibrary(
        [follow(ID_A, 'Alpha'), follow(ID_B, 'Beta'), follow(ID_D, 'Delta')],
        { [ID_A]: 'reading', [ID_B]: 'completed', [ID_C]: 'reading' },
    );
    const ticked = new Set([ID_A, ID_B, ID_D]);

    const readingOnly = filterMangaDexCards(cards, { status: 'reading' });
    // Beta and Delta are filtered out; the status-only title was never pickable.
    assert.deepEqual([...pruneSelection(new Set([...ticked, ID_C]), readingOnly)], [ID_A]);
    assert.deepEqual([...pruneSelection(ticked, filterMangaDexCards(cards, { query: '  ELT ' }))], [ID_D]);
    assert.deepEqual([...pruneSelection(new Set([ID_A]), filterMangaDexCards(cards))], [ID_A]);
    assert.deepEqual([...pruneSelection(new Set(), cards)], []);
    assert.deepEqual([...pruneSelection(null, cards)], []);
    // The set passed in is left alone.
    assert.equal(ticked.size, 3);
});

test('saved titles are marked by their library address, then hidden and unpickable', () => {
    const cards = mergeMangaDexLibrary([follow(ID_A, 'Alpha'), follow(ID_B, 'Beta')], {});
    const before = JSON.stringify(cards);

    const marked = markMangaDexInLibrary(cards, new Set([`/manga/${ID_B}`, '/manga/not-an-id', '/g/123/']));

    assert.deepEqual(marked.map((c) => [c.id, c.inLibrary]), [[ID_A, false], [ID_B, true]]);
    assert.deepEqual(filterMangaDexCards(marked).map((c) => c.id), [ID_A]);
    const shownWithSaved = filterMangaDexCards(marked, { hideInLibrary: false });
    assert.deepEqual(shownWithSaved.map((c) => c.id), [ID_A, ID_B]);
    assert.deepEqual([...selectAllFiltered(shownWithSaved)], [ID_A]);
    // Marking again with an empty library clears the flag instead of leaving a stale one.
    assert.ok(markMangaDexInLibrary(marked, new Set()).every((c) => !c.inLibrary));
    assert.equal(JSON.stringify(cards), before);
});

test('a title kept in a locked Vault shelf is left out entirely and comes back when unlocked', () => {
    const cards = markMangaDexInLibrary(
        mergeMangaDexLibrary([follow(ID_A, 'Alpha'), follow(ID_B, 'Beta')], {}),
        new Set([`/manga/${ID_B}`]),
    );

    const locked = withoutVaultTitles(cards, new Set([`/manga/${ID_B}`]));
    assert.deepEqual(locked.map((c) => c.id), [ID_A]);
    // Even with saved titles shown, the Vault title does not appear while locked.
    assert.deepEqual(filterMangaDexCards(locked, { hideInLibrary: false }).map((c) => c.id), [ID_A]);
    assert.deepEqual(
        withoutVaultTitles(cards, new Set()).map((c) => [c.id, c.inLibrary]),
        [[ID_A, false], [ID_B, true]],
    );
});

test('library addresses come only from MangaDex sources, and Vault ones are told apart', () => {
    const library = [
        { id: 1, sourceId: '900', url: `/manga/${ID_A}` },
        { id: 2, sourceId: '901', url: `/manga/${ID_B}` },
        { id: 3, sourceId: '555', url: `/manga/${ID_C}` }, // another source that happens to share the shape
        { id: 4, sourceId: '900' }, // no address
        null,
    ];
    // The Vault filter has removed title 2.
    const visible = [library[0], library[2], library[3]];

    const { libraryUrls, vaultUrls } = mangaDexLibraryUrls(library, visible, ['900', 901]);

    assert.deepEqual([...libraryUrls].sort(), [`/manga/${ID_A}`, `/manga/${ID_B}`].sort());
    assert.deepEqual([...vaultUrls], [`/manga/${ID_B}`]);
    // Vault unlocked: the filter removes nothing, so nothing is treated as hidden.
    assert.equal(mangaDexLibraryUrls(library, library, ['900', '901']).vaultUrls.size, 0);
    assert.equal(mangaDexLibraryUrls(null, null, null).libraryUrls.size, 0);
});

test('the source is English first, then all languages, and never another extension', () => {
    const source = (id, lang, pkgName = MANGADEX_PACKAGE) => ({ id: String(id), lang, pkgName, name: 'MangaDex' });
    const other = source(9, 'en', 'eu.kanade.tachiyomi.extension.all.nhentai');
    const lookalike = source(8, 'en', `${MANGADEX_PACKAGE}fake`);

    assert.equal(pickMangaDexSource([other, source(1, 'fr'), source(2, 'all'), source(3, 'en')]).id, '3');
    assert.equal(pickMangaDexSource([source(1, 'fr'), source(2, 'all'), other]).id, '2');
    assert.equal(pickMangaDexSource([source(5, 'ja'), source(4, 'fr'), source(1, 'fr')]).id, '1');
    assert.equal(pickMangaDexSource([other, lookalike]), null);
    assert.equal(pickMangaDexSource([]), null);
    assert.equal(pickMangaDexSource(null), null);
    assert.deepEqual(
        mangaDexSources([other, lookalike, source(1, 'fr'), source(3, 'en')]).map((s) => s.id),
        ['1', '3'],
    );
});

test('shelves offered are Default plus the visible ones, with Vault shelves labelled', () => {
    const visible = [
        { id: 0, name: 'Default' },
        { id: 3, name: 'Reading' },
        { id: 7, name: ' Private ' },
        { id: 'x', name: 'Broken' },
        null,
    ];

    const shelves = pickDestinationShelves(visible, ['private']);

    assert.deepEqual(shelves.map((s) => [s.id, s.name, s.isDefault, s.isVault]), [
        [0, 'Default', true, false],
        [3, 'Reading', false, false],
        [7, ' Private ', false, true],
    ]);
    // With nothing visible (or nothing known) only the built-in shelf is offered.
    assert.deepEqual(pickDestinationShelves(null, null).map((s) => s.id), [0]);
});

test('a missing English translation is flagged only for the English source and loaded titles', () => {
    const [alpha, beta, statusOnly] = mergeMangaDexLibrary(
        [follow(ID_A, 'Alpha'), follow(ID_B, 'Beta', { languages: ['ja', 'fr'] })],
        { [ID_C]: 'reading' },
    );

    assert.equal(lacksEnglishChapters(alpha, 'en'), false);
    assert.equal(lacksEnglishChapters(beta, 'en'), true);
    assert.equal(lacksEnglishChapters(beta, 'all'), false);
    assert.equal(lacksEnglishChapters(beta, 'fr'), false);
    // Unknown is not the same as missing: a title whose details have not arrived is not flagged.
    assert.equal(lacksEnglishChapters(statusOnly, 'en'), false);
    assert.equal(lacksEnglishChapters(null, 'en'), false);
    assert.deepEqual(
        ['safe', 'suggestive', 'erotica', 'pornographic', null].map(isAdultRating),
        [false, false, true, true, false],
    );
});

test('failure codes become plain words and never echo what they were given', () => {
    const codes = [
        'INVALID_CREDENTIALS', 'INVALID_LIST_ID', 'LIST_NOT_FOUND', 'RATE_LIMITED', 'SERVER_ERROR',
        'BAD_RESPONSE', 'NETWORK', 'STORE_FAILED', 'SIGN_IN_REQUIRED',
    ];
    const texts = codes.map((code) => mangaDexProblemText(code));
    assert.equal(new Set(texts).size, codes.length);
    assert.equal(mangaDexProblemText('INVALID_LIST_ID'), 'Enter a valid MangaDex list URL or list ID.');
    assert.equal(
        mangaDexProblemText('LIST_NOT_FOUND'),
        'That MangaDex list was not found or is private. Make sure the list is set to Public on MangaDex.',
    );
    assert.match(mangaDexProblemText('SERVER_ERROR', 503), /503/);
    assert.doesNotMatch(mangaDexProblemText('SERVER_ERROR', '<b>503</b>'), /</);
    assert.equal(
        mangaDexProblemText('SERVER_ERROR', 400, 'Invalid request payload'),
        'MangaDex returned an error (400): Invalid request payload',
    );
    const tokenSubMsg = mangaDexProblemText('SERVER_ERROR', 400, 'Invalid token sub format');
    assert.match(tokenSubMsg, /^MangaDex returned an error \(400\): Invalid token sub format/);
    assert.match(
        tokenSubMsg,
        /MangaDex personal API clients created after Dec 4, 2026 are currently affected by a MangaDex server bug \(missing account ID in token\)\. Use Import Public MDList or Import JSON File below instead\./,
    );
    assert.equal(
        mangaDexProblemText('SERVER_ERROR', 400, '  Bad\n\tinput  '),
        'MangaDex returned an error (400): Bad input',
    );
    assert.equal(
        mangaDexProblemText('SERVER_ERROR', null, 'should not appear'),
        'MangaDex returned an error.',
    );
    const unknown = mangaDexProblemText('<script>alert(1)</script>');
    assert.equal(unknown, mangaDexProblemText(undefined));
    assert.doesNotMatch(unknown, /script/);
});

test('import looks each title up by ID, sets the shelf before saving, and leaves saved titles alone', async () => {
    const calls = [];
    const engine = {
        [`id:${ID_A}`]: [{ id: 11, url: `/manga/${ID_A}`, sourceId: '900', inLibrary: false }],
        [`id:${ID_B}`]: [{ id: 12, url: `/manga/${ID_B}`, sourceId: '900', inLibrary: true }],
        // The engine answers with a different title: it must not be saved in its place.
        [`id:${ID_C}`]: [{ id: 13, url: `/manga/${ID_A}`, sourceId: '900', inLibrary: false }],
        // Right address, but from another source.
        [`id:${fakeId(5)}`]: [{ id: 15, url: `/manga/${fakeId(5)}`, sourceId: '901', inLibrary: false }],
    };
    const api = {
        async fetchSourceManga(sourceId, type, page, query) {
            calls.push(['search', sourceId, type, page, query]);
            if (query === `id:${ID_D}`) throw new Error('engine offline');
            return { mangas: engine[query] || [] };
        },
        async setMangaCategories(id, ids) { calls.push(['shelf', id, ids]); },
        async updateManga(id, patch) { calls.push(['save', id, patch]); },
    };
    const cards = mergeMangaDexLibrary(
        [
            follow(ID_A, 'Alpha'), follow(ID_B, 'Beta'), follow(ID_C, 'Gamma'), follow(ID_D, 'Delta'),
            follow(fakeId(5), 'Five'),
        ],
        { [fakeId(6)]: 'reading' },
    );
    const statusOnly = cards.find((c) => c.id === fakeId(6));
    const chosen = [...cards.filter((c) => !c.needsDetails), statusOnly, { id: 'bogus' }];

    const result = await importMangaDexTitles(chosen, { id: 7 }, { api, sourceId: '900' });

    assert.deepEqual(result, { added: [ID_A], alreadyInLibrary: 1, failed: 5 });
    // Only the one clean match was written, shelf first and then the library flag.
    assert.deepEqual(
        calls.filter((c) => c[0] !== 'search'),
        [['shelf', 11, [7]], ['save', 11, { inLibrary: true }]],
    );
    // A title that cannot be picked is never even looked up.
    assert.equal(calls.filter((c) => c[0] === 'search').length, 5);
    assert.deepEqual(calls[0], ['search', '900', 'SEARCH', 1, `id:${ID_A}`]);
});

test('import into the Default shelf clears the shelves, and a missing shelf is refused', async () => {
    const calls = [];
    const api = {
        async fetchSourceManga() {
            return { mangas: [{ id: 11, url: `/manga/${ID_A}`, sourceId: '900', inLibrary: false }] };
        },
        async setMangaCategories(id, ids) { calls.push(['shelf', id, ids]); },
        async updateManga(id, patch) { calls.push(['save', id, patch]); },
    };
    const [alpha] = mergeMangaDexLibrary([follow(ID_A, 'Alpha')], {});

    const result = await importMangaDexTitles([alpha], { id: 0, isDefault: true }, { api, sourceId: '900' });
    assert.deepEqual(result.added, [ID_A]);
    assert.deepEqual(calls, [['shelf', 11, []], ['save', 11, { inLibrary: true }]]);

    await assert.rejects(() => importMangaDexTitles([alpha], null, { api, sourceId: '900' }));
    await assert.rejects(() => importMangaDexTitles([alpha], { id: -1 }, { api, sourceId: '900' }));
    assert.equal(calls.length, 2);

    // A save that fails after the shelf was set is counted as failed, not as added.
    const failing = { ...api, async updateManga() { throw new Error('nope'); } };
    assert.deepEqual(
        await importMangaDexTitles([alpha], { id: 3 }, { api: failing, sourceId: '900' }),
        { added: [], alreadyInLibrary: 0, failed: 1 },
    );
});

test('parseMangaDexListId accepts bare UUIDs and mangadex.org/list URLs only', () => {
    assert.equal(parseMangaDexListId(ID_A), ID_A);
    assert.equal(parseMangaDexListId(`  ${ID_A.toUpperCase()}  `), ID_A);
    assert.equal(parseMangaDexListId(`https://mangadex.org/list/${ID_B}`), ID_B);
    assert.equal(parseMangaDexListId(`https://www.mangadex.org/list/${ID_B.toUpperCase()}/my-reading-list/`), ID_B);
    assert.equal(parseMangaDexListId(`http://mangadex.org/list/${ID_C}?tab=titles#top`), ID_C);

    for (const bad of [
        '',
        '   ',
        null,
        undefined,
        42,
        'not-a-uuid',
        `https://evil.example/list/${ID_A}`,
        `https://mangadex.org.evil.example/list/${ID_A}`,
        `https://user:pass@mangadex.org/list/${ID_A}`,
        `https://mangadex.org:8443/list/${ID_A}`,
        `https://mangadex.org/title/${ID_A}`,
        `https://mangadex.org/list/${ID_A}/slug/extra`,
        'https://mangadex.org/list/not-a-uuid',
    ]) {
        assert.equal(parseMangaDexListId(bad), null, `should reject ${JSON.stringify(bad)}`);
    }
});

test('parseMangaDexImportJson supports all 5 formats safely and rejects invalid input', () => {
    // Format 1: TachiMeowmi export (normalized + raw manga object + invalid entries dropped)
    const fmt1 = parseMangaDexImportJson(JSON.stringify({
        format: 'tachimeowmi-mangadex-export-v1',
        exportedAt: '2026-12-30T00:00:00.000Z',
        follows: [
            { id: ID_A.toUpperCase(), title: 'Alpha', coverFileName: 'a.jpg', contentRating: 'safe', languages: ['en'] },
            {
                id: ID_B,
                type: 'manga',
                attributes: {
                    title: { 'ja-ro': 'Beta Ro', en: 'Beta EN' },
                    contentRating: 'suggestive',
                    availableTranslatedLanguages: ['en', 'ja'],
                },
                relationships: [{ id: ID_D, type: 'cover_art', attributes: { fileName: 'b.png' } }],
            },
            { id: 'bad-id', title: 'Ignored' },
        ],
        statuses: { [ID_A]: 'reading', [ID_C]: 'plan_to_read', [ID_D]: 'unknown_status', nope: 'reading' },
    }));
    assert.equal(fmt1.follows.length, 2);
    assert.deepEqual(fmt1.follows[1], {
        id: ID_B,
        title: 'Beta EN',
        coverFileName: 'b.png',
        contentRating: 'suggestive',
        languages: ['en', 'ja'],
    });
    assert.deepEqual(fmt1.statuses, { [ID_A]: 'reading', [ID_C]: 'plan_to_read' });
    assert.deepEqual(fmt1.ids.sort(), [ID_A, ID_B, ID_C].sort());

    // Format 2: Raw GET /manga/status
    const fmt2 = parseMangaDexImportJson(JSON.stringify({
        result: 'ok',
        statuses: { [ID_A.toUpperCase()]: 'completed', [ID_B]: 'bogus', bad: 'reading' },
    }));
    assert.deepEqual(fmt2.follows, []);
    assert.deepEqual(fmt2.statuses, { [ID_A]: 'completed' });
    assert.deepEqual(fmt2.ids, [ID_A]);

    // Format 3: Raw GET /user/follows/manga or GET /manga
    const fmt3 = parseMangaDexImportJson(JSON.stringify({
        result: 'ok',
        data: [
            {
                id: ID_C,
                type: 'manga',
                attributes: {
                    title: { ja: 'Gamma JP' },
                    contentRating: 'erotica',
                    availableTranslatedLanguages: ['ja'],
                },
                relationships: [{ type: 'cover_art', attributes: { fileName: '../bad.jpg' } }],
            },
            { id: ID_D, type: 'author', attributes: {} },
        ],
    }));
    assert.equal(fmt3.follows.length, 1);
    assert.equal(fmt3.follows[0].id, ID_C);
    assert.equal(fmt3.follows[0].title, 'Gamma JP');
    assert.equal(fmt3.follows[0].coverFileName, null);
    assert.deepEqual(fmt3.ids, [ID_C]);

    // Format 4: Raw GET /list/{id}
    const fmt4 = parseMangaDexImportJson(JSON.stringify({
        result: 'ok',
        data: {
            id: ID_D,
            type: 'custom_list',
            attributes: { name: '  Favorites Shelf  ' },
            relationships: [
                { id: ID_A, type: 'manga' },
                { id: ID_A.toUpperCase(), type: 'manga' },
                { id: ID_B, type: 'user' },
                { id: 'invalid', type: 'manga' },
                { id: ID_C, type: 'manga' },
            ],
        },
    }));
    assert.equal(fmt4.label, 'Favorites Shelf');
    assert.deepEqual(fmt4.follows, []);
    assert.deepEqual(fmt4.statuses, {});
    assert.deepEqual(fmt4.ids, [ID_A, ID_C]);

    // Format 5: Plain array of UUIDs and objects with id, mangaId, or url
    const fmt5 = parseMangaDexImportJson(JSON.stringify([
        ID_A.toUpperCase(),
        { mangaId: ID_B, status: 'on_hold' },
        { url: `https://mangadex.org/title/${ID_C}/some-slug`, status: 're_reading' },
        { url: `/manga/${ID_D}`, status: 'invalid' },
        { url: `https://evil.example/manga/${fakeId(9)}` },
        { id: 'not-a-uuid' },
    ]));
    assert.deepEqual(fmt5.ids, [ID_A, ID_B, ID_C, ID_D]);
    assert.deepEqual(fmt5.statuses, { [ID_B]: 'on_hold', [ID_C]: 're_reading' });

    // Invalid inputs
    assert.throws(() => parseMangaDexImportJson(''), /empty/i);
    assert.throws(() => parseMangaDexImportJson('{bad json'), /valid \.json/i);
    assert.throws(() => parseMangaDexImportJson('"hello"'), /supported MangaDex format/i);
    assert.throws(() => parseMangaDexImportJson('{"foo":"bar"}'), /supported MangaDex format/i);
    assert.throws(() => parseMangaDexImportJson('{"statuses":{"bad":"reading","11111111-1111-4111-8111-111111111111":"nope"}}'), /No valid MangaDex manga IDs/i);
    assert.throws(() => parseMangaDexImportJson('[]'), /No valid MangaDex manga IDs/i);
});

test('MANGADEX_BROWSER_EXPORT_SCRIPT is valid JS and exports no credentials in payload', () => {
    assert.doesNotThrow(() => new Function(MANGADEX_BROWSER_EXPORT_SCRIPT));
    assert.match(MANGADEX_BROWSER_EXPORT_SCRIPT, /localStorage/);
    assert.match(MANGADEX_BROWSER_EXPORT_SCRIPT, /sessionStorage/);
    assert.match(MANGADEX_BROWSER_EXPORT_SCRIPT, /oidc\.user/);
    assert.match(MANGADEX_BROWSER_EXPORT_SCRIPT, /mangadex/i);
    assert.match(MANGADEX_BROWSER_EXPORT_SCRIPT, /access_token/);
    assert.match(MANGADEX_BROWSER_EXPORT_SCRIPT, /api\.mangadex\.org\/manga\/status/);
    assert.match(MANGADEX_BROWSER_EXPORT_SCRIPT, /api\.mangadex\.org\/user\/follows\/manga/);
    assert.match(MANGADEX_BROWSER_EXPORT_SCRIPT, /Math\.min\(100,\s*10000\s*-\s*offset\)/);
    assert.match(MANGADEX_BROWSER_EXPORT_SCRIPT, /wait\(250\)/);
    assert.match(MANGADEX_BROWSER_EXPORT_SCRIPT, /mangadex-library-export\.json/);
    assert.match(MANGADEX_BROWSER_EXPORT_SCRIPT, /tachimeowmi-mangadex-export-v1/);

    const payloadMatch = MANGADEX_BROWSER_EXPORT_SCRIPT.match(/const payload = \{([\s\S]*?)\};/);
    assert.ok(payloadMatch, 'export payload object must exist');
    assert.doesNotMatch(payloadMatch[1], /token|cookie|email|password|secret|authorization/i);
});
