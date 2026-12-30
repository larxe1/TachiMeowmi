import { getMangaVaultKey, isMangaHiddenByVault } from './graphql.js';
import { store } from './state.js';

const STORAGE_KEY = 'tachimeowmi.notebook.v1';
const NOTE_LIMIT = 4000;
const NAME_LIMIT = 60;

function readNotebook() {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (raw === null) return { notes: {}, memberships: {} };
    const data = JSON.parse(raw);
    // Never replace an unreadable notebook with a new empty one.
    for (const [field, limit] of [['notes', NOTE_LIMIT], ['memberships', NAME_LIMIT]]) {
        const values = data?.[field];
        if (!values || typeof values !== 'object' || Array.isArray(values) ||
            Object.values(values).some((v) => typeof v !== 'string' || !v.trim() || v.length > limit)) {
            throw new Error('Invalid notebook');
        }
    }
    return data;
}

function updateNotebook(edit) {
    try {
        const data = readNotebook();
        edit(data);
        localStorage.setItem(STORAGE_KEY, JSON.stringify(data));
        return true;
    } catch {
        store.showToast('Could not save to this PC. Check local storage and try again.', 'error');
        return false;
    }
}

function chapterKey({ mangaId, chapterId, chapterUrl, mangaUrl, sourceId }) {
    const source = String(sourceId ?? '').trim();
    const title = String(mangaUrl ?? '').trim();
    const chapter = String(chapterUrl ?? '').trim();
    if (source && title && chapter) return JSON.stringify(['url', source, title, chapter]);
    if (![mangaId, chapterId].every((id) => Number.isSafeInteger(Number(id)) && Number(id) > 0)) return null;
    return JSON.stringify(['local', String(mangaId), String(chapterId)]);
}

// Called by the reader only after it has checked chapter ownership and Vault access.
export function openChapterNote(context) {
    if (store.getAppSettings().incognitoMode) return;
    const key = chapterKey(context);
    if (!key) return store.showToast('Could not identify this chapter.', 'error');
    let note;
    try {
        note = readNotebook().notes[key] || '';
    } catch {
        return store.showToast('Could not read notes on this PC.', 'error');
    }
    store.openModal(`
        <form id="chapter-note-form" class="notebook-editor" autocomplete="off">
          <h2 class="modal-title"><label for="chapter-note-text">Private chapter note</label></h2>
          <textarea class="input-field" id="chapter-note-text" maxlength="${NOTE_LIMIT}" required
              aria-describedby="chapter-note-scope" spellcheck="false"></textarea>
          <div id="chapter-note-scope">Stored on this PC only. Not encrypted.</div>
          <div class="notebook-actions">
            ${note ? '<button type="button" class="btn-ghost" id="chapter-note-delete">Delete note</button>' : ''}
            <button type="button" class="btn-secondary" id="chapter-note-cancel">Cancel</button>
            <button type="submit" class="btn-primary">Save</button>
          </div>
        </form>`, (modal, close) => {
        const text = modal.querySelector('#chapter-note-text');
        text.value = note;
        text.focus();
        let saving = false;
        async function save(value) {
            if (saving || modal.isConnected === false) return;
            saving = true;
            text.readOnly = true;
            let allowed = false;
            try {
                allowed = await context.canEdit();
            } catch {
                // A failed recheck must not persist a draft from a previously unlocked chapter.
            }
            if (modal.isConnected === false) return;
            if (allowed !== true || store.getAppSettings().incognitoMode) {
                close();
                store.showToast('Chapter access changed. Note not saved.', 'error');
                return;
            }
            if (updateNotebook(({ notes }) => {
                if (value) notes[key] = value;
                else delete notes[key];
            })) close();
            else {
                saving = false;
                text.readOnly = false;
            }
        }
        modal.querySelector('#chapter-note-cancel').addEventListener('click', close);
        modal.querySelector('#chapter-note-form').addEventListener('submit', (event) => {
            event.preventDefault();
            const value = text.value.trim();
            if (value && value.length <= NOTE_LIMIT) save(value);
            else store.showToast('Enter a note before saving.', 'error');
        });
        modal.querySelector('#chapter-note-delete')?.addEventListener('click', (event) => {
            const button = event.currentTarget;
            if (button.dataset.confirm) return save('');
            button.dataset.confirm = 'yes';
            button.textContent = 'Confirm delete';
        });
    });
}

function nonempty(value) {
    return typeof value === 'string' && value.trim() !== '';
}

export function needsBookmarkLibrary(vault) {
    if (typeof vault?.enabled !== 'boolean' || typeof vault.isUnlocked !== 'boolean' ||
        (vault.isUnlocked && !vault.enabled) ||
        ![vault.hiddenCategoryNames, vault.hiddenMangaKeys].every((list) => Array.isArray(list) && list.every(nonempty))) {
        throw new Error('Incomplete Vault status');
    }
    // A disabled Windows PIN still respects hidden lists received from another device.
    return !vault.isUnlocked && (vault.enabled || vault.hiddenCategoryNames.length > 0 || vault.hiddenMangaKeys.length > 0);
}

export function visibleBookmarks(bookmarks, vault, library) {
    const entries = bookmarks.filter((b) => nonempty(b?.id));
    if (!needsBookmarkLibrary(vault)) return entries;
    const verified = new Map();
    for (const manga of library) {
        const key = getMangaVaultKey(manga);
        const categories = manga?.categories?.nodes ?? manga?.categories;
        const known = Array.isArray(categories) && categories.every((c) => nonempty(typeof c === 'string' ? c : c?.name));
        // A duplicate or incomplete identity cannot prove that a bookmark is public.
        const allowed = !verified.has(key) && /^[^|]+\|.+/.test(key) && known && !isMangaHiddenByVault(manga, vault);
        verified.set(key, allowed ? manga : null);
    }
    return entries.filter((b) => {
        // Imported bookmarks have a canonical key but no engine-local numeric ID.
        const manga = verified.get(b.mangaKey);
        return manga && (b.mangaId == null || String(b.mangaId) === String(manga.id));
    });
}

function membershipKey(bookmark) {
    return JSON.stringify([bookmark.mangaKey, bookmark.id]);
}

export function forgetMembership(bookmark) {
    updateNotebook(({ memberships }) => { delete memberships[membershipKey(bookmark)]; });
}

// Collections exist only through memberships. Derive every option and every bulk edit
// from the visible projection, never the full notebook (including hidden or stale IDs).
export function bookmarkCollections(bookmarks) {
    const { memberships } = readNotebook();
    const names = new Map();
    const groups = new Map();
    for (const bookmark of bookmarks) {
        const name = memberships[membershipKey(bookmark)];
        if (!name) continue;
        const folded = name.toLowerCase();
        if (!names.has(folded)) names.set(folded, name);
        groups.set(bookmark, names.get(folded));
    }
    return {
        names: [...names.values()].sort((a, b) => a.localeCompare(b)),
        group: (bookmark) => groups.get(bookmark) || '',
    };
}

export function collectionOptions(names, current) {
    return names.map((name) => {
        const safe = store.escapeHtml(name);
        return `<option value="${safe}"${name === current ? ' selected' : ''}>${safe}</option>`;
    }).join('');
}

export function editCollection({ action, targets, current, names, onSaved }) {
    const assign = action === 'assign';
    const remove = action === 'delete';
    const title = assign ? 'Organize bookmark' : remove ? 'Delete collection?' : 'Rename collection';
    store.openModal(`
        <form class="notebook-editor" id="collection-form" autocomplete="off">
          <h2 class="modal-title">${title}</h2>
          ${assign && names.length ? `
            <select id="collection-choice" class="settings-select" aria-label="Collection">
              <option value="">No collection</option>
              ${collectionOptions(names, current)}
            </select>` : ''}
          ${remove ? '<p>Bookmarks will be kept.</p>' : `
            <input class="input-field" id="collection-name" maxlength="${NAME_LIMIT}"
              placeholder="${assign && names.length ? 'Or create a new collection' : 'Collection name'}"
              aria-label="${assign ? 'New collection name' : 'Collection name'}"/>`}
          <div class="notebook-actions">
            <button type="button" class="btn-secondary" id="collection-cancel">Cancel</button>
            <button type="submit" class="${remove ? 'btn-danger' : 'btn-primary'}">${remove ? 'Delete collection' : 'Save'}</button>
          </div>
        </form>`, (modal, close) => {
        const choice = modal.querySelector('#collection-choice');
        const input = modal.querySelector('#collection-name');
        if (!assign && input) input.value = current;
        (choice || input || modal.querySelector('#collection-cancel')).focus();
        choice?.addEventListener('change', () => { input.value = ''; });
        modal.querySelector('#collection-cancel').addEventListener('click', close);
        modal.querySelector('#collection-form').addEventListener('submit', (event) => {
            event.preventDefault();
            if (modal.isConnected === false) return;
            const name = input?.value.trim() || choice?.value || '';
            if (!remove && ((!choice && !name) || name.length > NAME_LIMIT)) {
                return store.showToast('Enter a collection name.', 'error');
            }
            const same = names.find((n) => n.toLowerCase() === name.toLowerCase());
            if (!assign && same && same !== current) return store.showToast('Choose another collection name.', 'error');
            const next = assign && same ? same : name;
            if (updateNotebook(({ memberships }) => {
                for (const target of targets) {
                    const key = membershipKey(target);
                    if (next) memberships[key] = next;
                    else delete memberships[key];
                }
            })) {
                close();
                onSaved(next);
            }
        });
    });
}
