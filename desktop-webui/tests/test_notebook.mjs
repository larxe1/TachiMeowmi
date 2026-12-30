import assert from 'node:assert/strict';
import test from 'node:test';
import { api, bookmarksBridge, syncBridge, vaultBridge } from '../js/graphql.js';
import { openChapterNote, visibleBookmarks } from '../js/notebook.js';
import { store } from '../js/state.js';
import { renderMoreView } from '../js/views/more.js';

const key = 'tachimeowmi.notebook.v1';
const settle = () => new Promise((resolve) => setImmediate(resolve));
const locked = { enabled: true, isUnlocked: false, hiddenCategoryNames: ['Vault'], hiddenMangaKeys: ['3|/3'] };
const unlocked = { ...locked, isUnlocked: true };
const chapter = {
    mangaId: 1, chapterId: 2, sourceId: '0', mangaUrl: '/one', chapterUrl: '/two', canEdit: async () => true,
};
const library = [1, 2, 3, 4].map((id) => ({
    id, sourceId: id, url: '/' + id, categories: { nodes: [{ name: 'Public' }] },
}));
library[1].categories.nodes.push({ name: 'VAULT' });
delete library[3].categories;
const entries = library.map(({ id }) => ({
    id: 'b' + id, mangaKey: id + '|/' + id, mangaId: id, chapterId: 20, note: 'panel' + id,
}));
const imported = { ...entries[0], id: 'sync:a', mangaId: null, chapterId: null, note: 'imported' };

test('the Vault bridge rejects malformed raw status rather than normalizing it into public access', async (t) => {
    t.mock.method(syncBridge, 'loadConfig', async () => ({ apiBase: 'https://offline.invalid', token: 'fixture' }));
    let vault = locked;
    t.mock.method(globalThis, 'fetch', async () => Response.json({ ok: true, vault }));
    assert.equal((await vaultBridge.getStatus()).ok, true);
    for (const partial of [{}, { enabled: 1 }, { isUnlocked: 'false' }, { hiddenCategoryNames: null },
        { hiddenMangaKeys: undefined }, { hiddenMangaKeys: [null] }]) {
        vault = Object.keys(partial).length ? { ...locked, ...partial } : {};
        assert.equal((await vaultBridge.getStatus()).ok, false);
    }
});

test('locked visibility requires a complete canonical public library match, including synced bookmarks', () => {
    const list = [...entries, imported, { ...entries[0], mangaKey: '' }, { ...entries[0], mangaId: 3 },
        { ...entries[0], mangaKey: '5|/5' }];
    assert.deepEqual(visibleBookmarks(list, locked, library), [entries[0], imported]);
    assert.deepEqual(visibleBookmarks(list, { ...locked, enabled: false }, library), [entries[0], imported]);
    assert.deepEqual(visibleBookmarks(list, unlocked, []), list);
    assert.deepEqual(visibleBookmarks(list, locked, [...library, library[0]]), []);
    assert.deepEqual(visibleBookmarks(list, locked, [{ ...library[0], categories: [null] }]), []);
    assert.throws(() => visibleBookmarks(list, { ...locked, hiddenCategoryNames: undefined }, library));
});

function element() {
    return Object.assign(new EventTarget(), { dataset: {}, value: '', focus() {} });
}

// Isolated, replace-on-render controls. No browser, engine or real storage.
function surface() {
    const node = element();
    const controls = new Map();
    node.querySelector = (selector) => controls.get(selector) ?? null;
    node.querySelectorAll = (selector) => [...controls.values()].filter((el) => el.selector === selector);
    let html = '';
    Object.defineProperty(node, 'innerHTML', {
        get: () => html,
        set(value) {
            html = value;
            controls.clear();
            for (const [, id] of html.matchAll(/\bid="([a-z-]+)"/g)) controls.set('#' + id, element());
            for (const [, name, value] of html.matchAll(/data-(organize|delete-bookmark)="([^"]+)"/g)) {
                const el = element();
                el.selector = '[data-' + name + ']';
                el.dataset[name === 'organize' ? name : 'deleteBookmark'] = value;
                controls.set(name + value, el);
            }
        },
    });
    return node;
}

function stage(t) {
    const state = { root: surface(), backing: new Map(), messages: [], modal: null, settings: {}, vault: unlocked };
    const storage = {
        getItem: (k) => state.backing.get(k) ?? null,
        setItem(k, value) {
            if (state.full) throw new Error('No space');
            state.backing.set(k, value);
        },
    };
    for (const [name, value] of Object.entries({ window: new EventTarget(), localStorage: storage })) {
        const before = Object.getOwnPropertyDescriptor(globalThis, name);
        Object.defineProperty(globalThis, name, { configurable: true, value });
        t.after(() => {
            if (before) Object.defineProperty(globalThis, name, before);
            else delete globalThis[name];
        });
    }
    t.mock.method(store, 'getAppSettings', () => state.settings);
    t.mock.method(store, 'showToast', (message) => state.messages.push(message));
    t.mock.method(store, 'closeModal', () => {
        if (state.modal) state.modal.isConnected = false;
        state.modal = null;
    });
    t.mock.method(store, 'openModal', (html, bind) => {
        store.closeModal();
        state.modal = surface();
        state.modal.innerHTML = html;
        state.modal.isConnected = true;
        bind(state.modal, store.closeModal);
    });
    t.mock.method(bookmarksBridge, 'list', async () => ({ ok: true, bookmarks: [...entries, imported] }));
    state.remove = t.mock.method(bookmarksBridge, 'remove', async () => ({ ok: true }));
    t.mock.method(vaultBridge, 'getStatus', async () => state.pending || { ok: true, vault: state.vault });
    t.mock.method(api, 'getLibrary', async () => {
        if (state.libraryDown) throw new Error('private exception details');
        return library;
    });
    state.get = (selector) => (state.modal || state.root).querySelector(selector);
    state.fire = (selector, type = 'click', value) => {
        const control = state.get(selector);
        assert.ok(control, selector);
        if (value !== undefined) control.value = value;
        control.dispatchEvent(new Event(type, { cancelable: true }));
    };
    state.changeVault = () => window.dispatchEvent(new Event('tachimeowmi:vault-changed'));
    state.open = async () => {
        const cleanup = await renderMoreView(state.root, { section: 'bookmarks' });
        t.after(cleanup);
        await settle();
        return cleanup;
    };
    return state;
}

test('chapter notes are explicit, local, isolated by title and chapter, editable and removable', async (t) => {
    const s = stage(t);
    const note = '</textarea><script>private</script>';
    openChapterNote(chapter);
    s.get('#chapter-note-text').value = '  ' + note + '  ';
    s.fire('#chapter-note-form', 'submit');
    await settle();
    assert.equal(s.modal, null);
    assert.deepEqual([...s.backing.keys()], [key]);
    for (const extra of [{ chapterUrl: '/other' }, { sourceId: '1' }, { mangaUrl: '/other' }]) {
        openChapterNote({ ...chapter, ...extra });
        assert.equal(s.get('#chapter-note-text').value, '');
        s.fire('#chapter-note-cancel');
    }
    openChapterNote({ ...chapter, mangaId: 30, chapterId: 90 });
    assert.equal(s.get('#chapter-note-text').value, note);
    assert.doesNotMatch(s.modal.innerHTML, /<script>/);
    s.get('#chapter-note-text').value = 'Changed';
    s.fire('#chapter-note-form', 'submit');
    await settle();
    await s.open();
    assert.doesNotMatch(s.root.innerHTML, /Changed/);
    openChapterNote(chapter);
    assert.equal(s.get('#chapter-note-text').value, 'Changed');
    s.fire('#chapter-note-delete');
    assert.match(s.backing.get(key), /Changed/);
    s.fire('#chapter-note-delete');
    await settle();
    assert.deepEqual(JSON.parse(s.backing.get(key)).notes, {});
});

test('incognito, denied access, cancelled async submit and failed storage never persist drafts', async (t) => {
    const s = stage(t);
    s.settings.incognitoMode = true;
    openChapterNote(chapter);
    assert.equal(s.modal, null);
    s.settings.incognitoMode = false;
    for (const mode of ['denied', 'cancelled', 'full']) {
        openChapterNote({ ...chapter, canEdit: async () => mode !== 'denied' });
        s.full = mode === 'full';
        s.get('#chapter-note-text').value = 'draft';
        s.fire('#chapter-note-form', 'submit');
        if (mode === 'cancelled') s.fire('#chapter-note-cancel');
        await settle();
        assert.equal(s.backing.size, 0);
    }
    assert.equal(s.get('#chapter-note-text').value, 'draft');
    assert.match(s.messages.at(-1), /local storage/);
    store.closeModal();
    s.backing.set(key, '{');
    openChapterNote(chapter);
    assert.equal(s.modal, null);
    assert.equal(s.backing.get(key), '{');
});

test('create, assign, filter, remove, rename and delete preserve all underlying bookmarks', async (t) => {
    const s = stage(t);
    await s.open();
    const name = '<img src=x>';
    s.fire('organize0');
    s.get('#collection-name').value = ' ' + name + ' ';
    s.fire('#collection-form', 'submit');
    assert.match(s.root.innerHTML, /&lt;img/);
    assert.doesNotMatch(s.root.innerHTML, /<img src=x>/);
    s.fire('organize1');
    s.fire('#collection-choice', 'change', name);
    s.fire('#collection-form', 'submit');
    s.fire('#collection-filter', 'change', name);
    assert.match(s.root.innerHTML, /panel1[\s\S]+panel2/);
    assert.doesNotMatch(s.root.innerHTML, /panel3/);
    s.fire('organize0');
    s.fire('#collection-choice', 'change', '');
    s.fire('#collection-form', 'submit');
    assert.doesNotMatch(s.root.innerHTML, /panel1/);
    s.fire('#collection-rename');
    s.get('#collection-name').value = 'New name';
    s.fire('#collection-form', 'submit');
    assert.match(s.root.innerHTML, /New name/);
    s.fire('#collection-delete');
    s.fire('#collection-form', 'submit');
    assert.equal(s.remove.mock.callCount(), 0);
    assert.deepEqual(JSON.parse(s.backing.get(key)).memberships, {});
    assert.equal(s.root.querySelectorAll('[data-organize]').length, 5);
});

test('locking clears stale cards and editors synchronously; late unlocks, errors and route changes stay closed', async (t) => {
    const s = stage(t);
    const cleanup = await s.open();
    s.fire('organize1');
    s.get('#collection-name').value = 'Private collection';
    s.fire('#collection-form', 'submit');
    s.fire('organize2');
    assert.match(s.modal.innerHTML, /Private collection/);
    let finish;
    s.pending = new Promise((resolve) => { finish = resolve; });
    s.changeVault();
    assert.equal(s.modal, null);
    assert.doesNotMatch(s.root.innerHTML, /panel2|Private collection/);
    await settle();
    s.vault = locked;
    s.pending = null;
    s.changeVault();
    await settle();
    finish({ ok: true, vault: unlocked });
    await settle();
    assert.match(s.root.innerHTML, /panel1/);
    assert.doesNotMatch(s.root.innerHTML, /panel[234]|Private collection/);
    s.fire('organize0');
    assert.doesNotMatch(s.modal.innerHTML, /Private collection/);
    s.libraryDown = true;
    s.changeVault();
    await settle();
    assert.doesNotMatch(s.root.innerHTML, /panel1|private exception/);
    assert.match(s.root.innerHTML, /Retry/);
    s.pending = { ok: false, vault: unlocked };
    s.fire('#bookmarks-retry');
    await settle();
    assert.doesNotMatch(s.root.innerHTML, /panel[1234]/);
    s.changeVault();
    cleanup();
    s.root.innerHTML = 'Another route';
    await settle();
    assert.equal(s.root.innerHTML, 'Another route');
});
