import { api, driveBridge, resolveAssetUrl, syncBridge } from '../graphql.js';
import { store } from '../state.js';

const PLAY_ICON = `
<svg viewBox="0 0 16 16" width="14" height="14" fill="currentColor" aria-hidden="true">
  <path d="M4.5 2.8l8.5 5.2-8.5 5.2V2.8z"/>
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

function toEpochMs(value) {
    if (!value) return 0;
    const n = Number(value);
    if (!Number.isFinite(n) || n <= 0) return 0;
    return n < 1e12 ? n * 1000 : n;
}

function getChapters(manga) {
    const raw = manga?.chapters?.nodes || manga?.chapters || [];
    return Array.isArray(raw) ? [...raw] : [];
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
    let descExpanded = false;
    let chapterFilter = 'all';
    let sortNewestFirst = true;
    let syncStatus = null;
    let driveBackupMap = new Map();

    async function refreshDriveBackups() {
        if (!manga || destroyed) return;
        const mangaKey = `${manga.sourceId || ''}|${manga.url || ''}`;
        const [sRes, dRes] = await Promise.all([
            syncBridge.getStatus().catch(() => null),
            driveBridge.getMangaBackups(mangaKey, manga.title || '').catch(() => null),
        ]);
        if (destroyed) return;
        if (sRes) syncStatus = sRes;
        if (dRes?.ok && Array.isArray(dRes.chapters)) {
            const nextMap = await buildDriveBackupMap(manga, dRes.chapters);
            if (destroyed) return;
            driveBackupMap = nextMap;
        } else {
            driveBackupMap = new Map();
        }
        renderChapterList();
    }

    container.innerHTML = `<div class="section-card" style="padding:36px;text-align:center;color:var(--ink-muted);">Loading series...</div>`;

    try {
        const [mRes, cRes] = await Promise.all([
            api.getManga(mangaId),
            api.getCategories().catch(() => []),
        ]);
        if (destroyed) return () => {};
        manga = mRes;
        categories = Array.isArray(cRes) ? cRes : (cRes?.nodes || []);

        if (manga && (manga.initialized === false || getChapters(manga).length === 0)) {
            try {
                const refreshed = await api.refreshManga(mangaId);
                if (!destroyed && refreshed) manga = refreshed;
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

    function getFilteredChapters() {
        const list = getChapters(manga).filter((ch) => {
            if (chapterFilter === 'unread') return !ch.isRead;
            if (chapterFilter === 'downloaded') return Boolean(ch.isDownloaded);
            if (chapterFilter === 'bookmarked') return Boolean(ch.isBookmarked);
            if (chapterFilter === 'drive') return driveBackupMap.has(Number(ch.id));
            return true;
        });
        list.sort((a, b) => {
            const diff = (Number(b.sourceOrder) || 0) - (Number(a.sourceOrder) || 0);
            return sortNewestFirst ? diff : -diff;
        });
        return list;
    }

    function getPrimaryStartChapter() {
        const all = getChapters(manga).sort((a, b) => (Number(a.sourceOrder) || 0) - (Number(b.sourceOrder) || 0));
        const firstUnread = all.find((c) => !c.isRead);
        return firstUnread || all[0] || null;
    }

    function renderChapterList() {
        const listEl = container.querySelector('#manga-chapter-list');
        if (!listEl) return;
        const list = getFilteredChapters();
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
            if (ch.scanlator) metaParts.push(ch.scanlator);
            if (dateStr) metaParts.push(dateStr);
            const pageProgress = (!ch.isRead && Number(ch.lastPageRead) > 0)
                ? `Page ${Number(ch.lastPageRead) + 1}${ch.pageCount > 0 ? ` / ${ch.pageCount}` : ''}`
                : '';
            const driveEntry = driveBackupMap.get(Number(ch.id)) || null;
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
                    ${ch.isDownloaded ? `<span style="color:var(--tertiary);display:inline-flex;flex:0 0 auto;" title="Downloaded" aria-label="Downloaded">${CHECK_ICON}</span>` : ''}
                    ${driveEntry ? `<span class="badge-drive-inline" data-drive-badge="${ch.id}">In Drive</span>` : ''}
                  </div>
                  <div class="tnum" style="font-size:12px;color:var(--ink-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">
                    ${store.escapeHtml(metaParts.join(' · '))}${pageProgress ? `${metaParts.length ? ' · ' : ''}${store.escapeHtml(pageProgress)}` : ''}
                  </div>
                </div>
                <div style="flex:0 0 auto;display:flex;align-items:center;gap:4px;" data-stop-row="1">
                  ${driveEntry ? `<button type="button" class="btn-secondary chapter-drive-btn" data-read-drive="${ch.id}" title="Read from Google Drive">Read from Drive</button>` : ''}
                  ${canBackupToDrive ? `<button type="button" class="btn-ghost chapter-drive-btn" data-backup-drive="${ch.id}" title="Back up chapter to Google Drive">Back up to Drive</button>` : ''}
                  <button type="button" class="btn-ghost" data-toggle-read="${ch.id}" title="${ch.isRead ? 'Mark unread' : 'Mark read'}" aria-label="${ch.isRead ? 'Mark unread' : 'Mark read'}" style="width:34px;height:34px;padding:0;display:inline-flex;align-items:center;justify-content:center;color:${ch.isRead ? 'var(--primary)' : 'inherit'};">${CHECK_ICON}</button>
                  <button type="button" class="btn-ghost" data-toggle-bookmark="${ch.id}" title="${ch.isBookmarked ? 'Remove bookmark' : 'Bookmark'}" aria-label="${ch.isBookmarked ? 'Remove bookmark' : 'Bookmark'}" style="width:34px;height:34px;padding:0;display:inline-flex;align-items:center;justify-content:center;color:${ch.isBookmarked ? 'var(--primary)' : 'inherit'};">${ch.isBookmarked ? BOOKMARK_FILLED_ICON : BOOKMARK_ICON}</button>
                  <button type="button" class="btn-ghost" data-toggle-dl="${ch.id}" title="${ch.isDownloaded ? 'Delete download' : 'Download'}" aria-label="${ch.isDownloaded ? 'Delete download' : 'Download'}" style="width:34px;height:34px;padding:0;display:inline-flex;align-items:center;justify-content:center;color:${ch.isDownloaded ? 'var(--tertiary)' : 'inherit'};">${ch.isDownloaded ? TRASH_ICON : DOWNLOAD_ICON}</button>
                </div>
              </div>`;
        }).join('');

        const driveChip = container.querySelector('#manga-ch-filters [data-cf="drive"]');
        if (driveChip) {
            driveChip.textContent = driveBackupMap.size > 0
                ? `In Drive (${driveBackupMap.size})`
                : 'In Drive';
        }

        listEl.querySelectorAll('[data-chapter-row]').forEach((row) => {
            row.addEventListener('click', (e) => {
                if (e.target.closest('[data-stop-row]')) return;
                store.navigate(`#reader/${mangaId}/${row.dataset.chapterRow}`);
            });
        });

        listEl.querySelectorAll('[data-read-drive]').forEach((btn) => {
            btn.addEventListener('click', () => {
                store.navigate(`#reader/${mangaId}/${btn.dataset.readDrive}?source=drive`);
            });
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
                const ch = getChapters(manga).find((c) => Number(c.id) === chId);
                if (!ch) return;
                try {
                    await api.updateChapter(chId, { isRead: !ch.isRead });
                    ch.isRead = !ch.isRead;
                    renderChapterList();
                } catch (err) {
                    store.showToast(err?.message || 'Could not update chapter.', 'error');
                }
            });
        });

        listEl.querySelectorAll('[data-toggle-bookmark]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                const chId = Number(btn.dataset.toggleBookmark);
                const ch = getChapters(manga).find((c) => Number(c.id) === chId);
                if (!ch) return;
                try {
                    await api.updateChapter(chId, { isBookmarked: !ch.isBookmarked });
                    ch.isBookmarked = !ch.isBookmarked;
                    renderChapterList();
                } catch (err) {
                    store.showToast(err?.message || 'Could not update bookmark.', 'error');
                }
            });
        });

        listEl.querySelectorAll('[data-toggle-dl]').forEach((btn) => {
            btn.addEventListener('click', async () => {
                const chId = Number(btn.dataset.toggleDl);
                const ch = getChapters(manga).find((c) => Number(c.id) === chId);
                if (!ch) return;
                btn.disabled = true;
                try {
                    if (ch.isDownloaded) {
                        await api.deleteDownloads([chId]);
                        ch.isDownloaded = false;
                        const driveEntry = driveBackupMap.get(chId);
                        if (
                            driveEntry
                            && syncStatus?.backupDownloadedChapters
                            && syncStatus?.deleteDriveBackupOnLocalDelete
                        ) {
                            const delRes = await driveBridge.deleteChapterBackup({ fileId: driveEntry.id }).catch(() => null);
                            if (delRes?.ok) {
                                driveBackupMap.delete(chId);
                                store.showToast('Download and Google Drive backup deleted.', 'info');
                            } else {
                                store.showToast('Download deleted, but could not remove Google Drive backup.', 'warning');
                            }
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

    function openCategoriesModal() {
        const assigned = new Set((manga.categories?.nodes || manga.categories || []).map((c) => Number(c.id)));
        const customCats = categories.filter((c) => Number(c.id) !== 0);
        store.openModal(`
          <h2 style="margin:0 0 12px;font-size:18px;font-weight:600;">Set Categories</h2>
          ${customCats.length === 0
              ? `<p style="margin:0 0 16px;font-size:14px;color:var(--ink-muted);">No custom shelves yet. Create them under More.</p>
                 <div style="display:flex;justify-content:flex-end;"><button type="button" class="btn-secondary" id="cat-modal-close">Close</button></div>`
              : `<form id="cat-assign-form" style="display:flex;flex-direction:column;gap:10px;">
                  ${customCats.map((c) => `
                    <label style="display:flex;align-items:center;gap:10px;padding:6px 4px;cursor:pointer;font-size:14px;">
                      <input type="checkbox" name="catIds" value="${c.id}"${assigned.has(Number(c.id)) ? ' checked' : ''}/>
                      <span>${store.escapeHtml(c.name || 'Shelf')}</span>
                    </label>`).join('')}
                  <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:8px;">
                    <button type="button" class="btn-secondary" id="cat-modal-close">Cancel</button>
                    <button type="submit" class="btn-primary">Save</button>
                  </div>
                </form>`}
        `, (modal) => {
            modal.querySelector('#cat-modal-close')?.addEventListener('click', () => store.closeModal());
            modal.querySelector('#cat-assign-form')?.addEventListener('submit', async (ev) => {
                ev.preventDefault();
                const ids = Array.from(modal.querySelectorAll('input[name="catIds"]:checked')).map((el) => Number(el.value));
                try {
                    const updated = await api.setMangaCategories(mangaId, ids);
                    if (updated?.categories) manga.categories = updated.categories;
                    store.closeModal();
                    store.showToast('Shelves updated.', 'success');
                } catch (err) {
                    store.showToast(err?.message || 'Could not update shelves.', 'error');
                }
            });
        });
    }

    function render() {
        if (destroyed || !manga) return;
        const cover = resolveAssetUrl(manga.thumbnailUrl);
        const title = store.escapeHtml(manga.title || 'Untitled');
        const authors = [manga.author, manga.artist && manga.artist !== manga.author ? manga.artist : null].filter(Boolean).join(' · ');
        const sourceName = manga.source?.displayName || '';
        const status = manga.status ? manga.status.replace(/_/g, ' ') : '';
        const genres = Array.isArray(manga.genre) ? manga.genre : [];
        const description = (manga.description || '').trim();
        const isLongDesc = description.length > 260;
        const visibleDesc = (!isLongDesc || descExpanded) ? description : `${description.slice(0, 260)}...`;
        const allChapters = getChapters(manga);
        const unreadCount = allChapters.filter((c) => !c.isRead).length;
        const startChapter = getPrimaryStartChapter();
        const hasReadAny = allChapters.some((c) => c.isRead || Number(c.lastPageRead) > 0);

        container.innerHTML = `
          <div class="detail-hero">
            ${cover
                ? `<img class="detail-cover" src="${store.escapeHtml(cover)}" alt="${title}"/>`
                : `<div class="detail-cover"></div>`}
            <div class="detail-meta" style="min-width:0;display:flex;flex-direction:column;gap:10px;">
              <h1 style="margin:0;font-size:26px;font-weight:600;line-height:1.2;">${title}</h1>
              ${authors ? `<div style="font-size:14px;color:var(--ink-muted);">${store.escapeHtml(authors)}</div>` : ''}
              <div style="display:flex;flex-wrap:wrap;gap:8px;align-items:center;">
                ${sourceName ? `<span class="chip" style="pointer-events:none;">${store.escapeHtml(sourceName)}</span>` : ''}
                ${status ? `<span class="chip" style="pointer-events:none;">${store.escapeHtml(status)}</span>` : ''}
              </div>
              ${genres.length > 0 ? `
                <div class="chip-row" style="margin-top:2px;">
                  ${genres.slice(0, 12).map((g) => `<span class="chip" style="pointer-events:none;font-size:12px;">${store.escapeHtml(g)}</span>`).join('')}
                </div>` : ''}
              ${description ? `
                <div style="font-size:14px;line-height:1.55;color:var(--ink-muted);white-space:pre-line;max-width:72ch;">${store.escapeHtml(visibleDesc)}</div>
                ${isLongDesc ? `<button type="button" class="btn-ghost" id="desc-toggle-btn" style="align-self:flex-start;padding:4px 8px;">${descExpanded ? 'Show less' : 'Read more'}</button>` : ''}` : ''}

              <div style="display:flex;flex-wrap:wrap;gap:10px;margin-top:8px;">
                ${startChapter ? `
                  <button type="button" class="btn-primary" id="manga-start-btn" style="display:inline-flex;align-items:center;gap:6px;">
                    ${PLAY_ICON}<span>${hasReadAny ? 'Resume Reading' : 'Start Reading'}</span>
                  </button>` : ''}
                <button type="button" class="${manga.inLibrary ? 'btn-secondary' : 'btn-primary'}" id="manga-library-btn">
                  ${manga.inLibrary ? 'In Library' : 'Add to Library'}
                </button>
                <button type="button" class="btn-secondary" id="manga-categories-btn">Categories</button>
                <button type="button" class="btn-secondary" id="manga-refresh-btn">Refresh</button>
                <button type="button" class="btn-secondary" id="manga-dl-unread-btn"${unreadCount === 0 ? ' disabled' : ''}>Download Unread (${unreadCount})</button>
              </div>
            </div>
          </div>

          <section class="section-card" style="margin-top:22px;padding:12px 0 6px;">
            <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;padding:0 16px 12px;">
              <div style="display:flex;align-items:center;gap:12px;flex-wrap:wrap;">
                <h2 class="tnum" style="margin:0;font-size:16px;font-weight:600;">Chapters (${allChapters.length})</h2>
                <div class="chip-row" id="manga-ch-filters">
                  <button type="button" class="chip${chapterFilter === 'all' ? ' active' : ''}" data-cf="all">All</button>
                  <button type="button" class="chip${chapterFilter === 'unread' ? ' active' : ''}" data-cf="unread">Unread</button>
                  <button type="button" class="chip${chapterFilter === 'downloaded' ? ' active' : ''}" data-cf="downloaded">Downloaded</button>
                  <button type="button" class="chip${chapterFilter === 'bookmarked' ? ' active' : ''}" data-cf="bookmarked">Bookmarked</button>
                  <button type="button" class="chip${chapterFilter === 'drive' ? ' active' : ''}" data-cf="drive">${driveBackupMap.size > 0 ? `In Drive (${driveBackupMap.size})` : 'In Drive'}</button>
                </div>
              </div>
              <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
                <button type="button" class="btn-ghost" id="manga-sort-btn">${sortNewestFirst ? 'Newest First' : 'Oldest First'}</button>
                <button type="button" class="btn-secondary" id="manga-mark-all-btn"${unreadCount === 0 ? ' disabled' : ''}>Mark All Read</button>
              </div>
            </div>
            <div class="divider"></div>
            <div class="chapter-list" id="manga-chapter-list"></div>
          </section>
        `;

        container.querySelector('#desc-toggle-btn')?.addEventListener('click', () => {
            descExpanded = !descExpanded;
            render();
        });

        container.querySelector('#manga-start-btn')?.addEventListener('click', () => {
            if (startChapter) store.navigate(`#reader/${mangaId}/${startChapter.id}`);
        });

        container.querySelector('#manga-library-btn')?.addEventListener('click', async (e) => {
            const btn = e.currentTarget;
            btn.disabled = true;
            try {
                const next = !manga.inLibrary;
                await api.updateManga(mangaId, { inLibrary: next });
                manga.inLibrary = next;
                store.showToast(next ? 'Added to library.' : 'Removed from library.', 'success');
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
                if (updated) manga = updated;
                store.showToast('Series refreshed.', 'success');
                render();
            } catch (err) {
                store.showToast(err?.message || 'Refresh failed.', 'error');
                btn.disabled = false;
                btn.textContent = 'Refresh';
            }
        });

        container.querySelector('#manga-dl-unread-btn')?.addEventListener('click', async () => {
            const ids = getChapters(manga).filter((c) => !c.isRead && !c.isDownloaded).map((c) => Number(c.id));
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
            const chip = e.target.closest('[data-cf]');
            if (!chip) return;
            chapterFilter = chip.dataset.cf;
            container.querySelectorAll('#manga-ch-filters .chip').forEach((c) => {
                c.classList.toggle('active', c === chip);
            });
            renderChapterList();
        });

        container.querySelector('#manga-sort-btn')?.addEventListener('click', (e) => {
            sortNewestFirst = !sortNewestFirst;
            e.currentTarget.textContent = sortNewestFirst ? 'Newest First' : 'Oldest First';
            renderChapterList();
        });

        container.querySelector('#manga-mark-all-btn')?.addEventListener('click', async () => {
            const ids = getChapters(manga).filter((c) => !c.isRead).map((c) => Number(c.id));
            if (ids.length === 0) return;
            try {
                await api.updateChapters(ids, { isRead: true });
                for (const c of getChapters(manga)) {
                    c.isRead = true;
                }
                store.showToast('Marked all chapters read.', 'success');
                render();
            } catch (err) {
                store.showToast(err?.message || 'Could not update chapters.', 'error');
            }
        });

        renderChapterList();
    }

    render();
    void refreshDriveBackups();

    return () => {
        destroyed = true;
    };
}
