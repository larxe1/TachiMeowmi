// TachiMeowmi Desktop v2 — Hash Router & App Shell Lifecycle

import { createNavigationHistory, routeLabelForHash, store } from './state.js';
import { api, vaultBridge } from './graphql.js';
import { completeTrackerOAuthCallback, parseTrackerOAuthCallback } from './tracker-oauth.js';
import { renderHomeView } from './views/home.js';
import { renderUpdatesView } from './views/updates.js';
import { renderBrowseView } from './views/browse.js';
import { renderDriveView } from './views/drive.js';
import { renderMangaView } from './views/manga.js';
import { renderReaderView } from './views/reader.js';
import { renderMoreView } from './views/more.js';
import { renderNhentaiFavoritesView } from './views/nhentai.js';
import { renderMangaDexFollowsView } from './views/mangadex.js';

let currentCleanup = null;
let renderToken = 0;
const navHistory = createNavigationHistory(80);
let navigatingBack = false;
let skipNextHistoryPush = false;
let pendingRestoreScrollY = null;
let lastWasReader = false;
let currentVaultState = {
    enabled: false,
    hasPin: false,
    isUnlocked: false,
    acceptedLocalDbCaveat: false,
    hiddenCategoryNames: [],
    hiddenMangaKeys: [],
};

function parseRoute(rawHash) {
    const cleaned = String(rawHash || '#home').replace(/^#\/?/, '').trim();
    const qIdx = cleaned.indexOf('?');
    const pathPart = qIdx >= 0 ? cleaned.slice(0, qIdx) : cleaned;
    const queryPart = qIdx >= 0 ? cleaned.slice(qIdx + 1) : '';
    const queryParams = new URLSearchParams(queryPart);
    const segments = pathPart
        .split('/')
        .filter(Boolean)
        .map((part) => {
            try {
                return decodeURIComponent(part);
            } catch {
                return part;
            }
        });

    if (segments.length === 0 || segments[0] === 'home') {
        return { name: 'home', nav: 'home', params: {} };
    }
    if (segments[0] === 'updates') {
        return { name: 'updates', nav: 'updates', params: {} };
    }
    if (segments[0] === 'browse') {
        if (segments[1] === 'mangadex') {
            return { name: 'mangadex', nav: 'browse', params: { fromBrowse: true, sourceId: segments[2] } };
        }
        if (segments[1] === 'extensions') {
            return { name: 'browse', nav: 'browse', params: { tab: 'extensions' } };
        }
        if (segments[1] === 'migrate') {
            return { name: 'browse', nav: 'browse', params: { tab: 'migrate' } };
        }
        if (segments[1] === 'source' && segments[2]) {
            return { name: 'browse', nav: 'browse', params: { tab: 'sources', sourceId: segments[2] } };
        }
        // "#browse?q=title" is how Home hands its search box to the sources.
        const query = (queryParams.get('q') || '').trim();
        return {
            name: 'browse',
            nav: 'browse',
            params: { tab: segments[1] || 'sources', ...(query ? { query } : {}) },
        };
    }
    if (segments[0] === 'drive') {
        if (segments[1] === 'read' && segments[2] && segments[3]) {
            return {
                name: 'reader',
                nav: null,
                params: { driveFolderId: segments[2], driveFileId: segments[3] },
            };
        }
        if (segments[1] === 'read' && segments[2]) {
            return {
                name: 'reader',
                nav: null,
                params: { driveFolderId: '', driveFileId: segments[2] },
            };
        }
        if (segments[1]) {
            return { name: 'drive', nav: 'more', params: { folderId: segments[1] } };
        }
        return { name: 'drive', nav: 'more', params: {} };
    }
    if (segments[0] === 'manga' && segments[1]) {
        return { name: 'manga', nav: 'home', params: { id: segments[1] } };
    }
    if (segments[0] === 'reader' && segments[1] && segments[2]) {
        const source = queryParams.get('source') || '';
        // "?work=<id>" names the title a chapter is read as part of, when the chapter is a copy from
        // one of that title's linked sources.
        const work = queryParams.get('work') || '';
        return {
            name: 'reader',
            nav: null,
            params: {
                mangaId: segments[1],
                chapterId: segments[2],
                ...(source ? { source } : {}),
                ...(work ? { work } : {}),
            },
        };
    }
    if (segments[0] === 'more') {
        if (segments[1] === 'vault' && segments[2] === 'nhentai') {
            // Lives inside the Vault, so the Vault entry stays highlighted.
            return { name: 'nhentai', nav: 'more', params: { section: 'vault' } };
        }
        if (segments[1] === 'mangadex') {
            return { name: 'mangadex', nav: 'more', params: { section: '' } };
        }
        return { name: 'more', nav: 'more', params: { section: segments[1] || '' } };
    }

    return { name: 'home', nav: 'home', params: {} };
}

function updateActiveNav(navKey, section) {
    if (!navKey) return;
    const railKey = navKey === 'more' && ['settings', 'stats', 'bookmarks', 'vault'].includes(section)
        ? section : navKey;
    document.querySelectorAll('.nav-item[data-nav]').forEach((el) => {
        const isActive = el.dataset.nav === (el.closest('.nav-rail') ? railKey : navKey);
        el.classList.toggle('active', isActive);
        if (isActive) {
            el.setAttribute('aria-current', 'page');
        } else {
            el.removeAttribute('aria-current');
        }
    });
}

function renderFatalError(container, error) {
    const message = store.escapeHtml(error?.message || 'Unexpected error while loading view.');
    container.innerHTML = `
        <div class="empty-state">
            <h2 class="empty-state-title">Could not load this view</h2>
            <p class="empty-state-body">${message}</p>
            <button type="button" class="btn-primary" data-retry-route>Retry</button>
        </div>
    `;
    container.querySelector('[data-retry-route]')?.addEventListener('click', () => {
        void handleRoute();
    });
}

function isVaultOnlyHash(hash) {
    const cleaned = String(hash || '').trim().toLowerCase().replace(/^#\/?/, '').split('?')[0];
    return cleaned === 'more/vault/nhentai' || cleaned.startsWith('more/vault/nhentai/');
}

function isVaultUnlocked() {
    return Boolean(currentVaultState?.enabled && currentVaultState?.isUnlocked);
}

function pruneLockedVaultHistory() {
    if (!isVaultUnlocked()) {
        navHistory.prune(isVaultOnlyHash);
    }
    updateBackButtons();
}

function peekSafeBack() {
    if (!isVaultUnlocked()) {
        navHistory.prune(isVaultOnlyHash);
    }
    const prev = navHistory.peekBack();
    if (prev && isVaultOnlyHash(prev.hash) && !isVaultUnlocked()) {
        return null;
    }
    return prev;
}

function canSafelyGoBack() {
    return Boolean(peekSafeBack());
}

function updateBackButtons() {
    if (!isVaultUnlocked()) {
        navHistory.prune(isVaultOnlyHash);
    }
    const prev = navHistory.peekBack();
    const canBack = Boolean(prev && (!isVaultOnlyHash(prev.hash) || isVaultUnlocked()));
    const label = canBack && prev ? `Back to ${routeLabelForHash(prev.hash)}` : 'Back';
    for (const id of ['nav-back-btn', 'nav-bottom-back-btn']) {
        const btn = document.getElementById(id);
        if (!btn) continue;
        btn.disabled = !canBack;
        btn.title = label;
        btn.setAttribute('aria-label', label);
    }
}

function isReaderHash(hash) {
    const cleaned = String(hash || '').trim().toLowerCase().replace(/^#\/?/, '').split('?')[0];
    return cleaned === 'reader' || cleaned.startsWith('reader/') || cleaned.startsWith('drive/read/');
}

function replaceUrlHash(hash) {
    if (typeof window !== 'undefined' && window.history && typeof window.history.replaceState === 'function') {
        try {
            window.history.replaceState(null, '', hash);
            return true;
        } catch {
            // Fall through to store.navigate.
        }
    }
    store.navigate(hash);
    return false;
}

function performGoBack(fallbackHash = '#home') {
    if (!isVaultUnlocked()) {
        navHistory.prune(isVaultOnlyHash);
    }
    let target = navHistory.back();
    while (target && isVaultOnlyHash(target.hash) && !isVaultUnlocked()) {
        target = navHistory.back();
    }
    updateBackButtons();
    if (!target) {
        const replaced = replaceUrlHash(fallbackHash);
        if (replaced) void handleRoute();
        return null;
    }
    const currentHash = window.location.hash || '#home';
    pendingRestoreScrollY = target.scrollY;
    navigatingBack = true;
    const replaced = replaceUrlHash(target.hash);
    if (replaced || target.hash === currentHash) {
        void handleRoute();
    }
    return target;
}

function performExitReaderTo(targetHash = '#home') {
    const normalizedTarget = String(targetHash || '#home').trim() || '#home';
    navHistory.popWhile(isReaderHash);
    if (!isVaultUnlocked()) {
        navHistory.prune(isVaultOnlyHash);
    }
    const top = navHistory.current();
    if (top && top.hash === normalizedTarget) {
        pendingRestoreScrollY = top.scrollY;
        navigatingBack = true;
    } else {
        navHistory.push(normalizedTarget, top ? top.scrollY : 0);
        pendingRestoreScrollY = 0;
        navigatingBack = false;
        skipNextHistoryPush = true;
    }
    updateBackButtons();
    const currentHash = window.location.hash || '#home';
    const replaced = replaceUrlHash(normalizedTarget);
    if (replaced || normalizedTarget === currentHash) {
        void handleRoute();
    }
    return navHistory.current();
}

async function handleRoute() {
    const shell = document.getElementById('app-shell');
    const viewRoot = document.getElementById('view-root');
    const readerRoot = document.getElementById('reader-root');
    if (!shell || !viewRoot || !readerRoot) return;

    const token = ++renderToken;
    let isBackNav = navigatingBack;
    const skipPush = skipNextHistoryPush;
    let restoreScrollY = isBackNav ? pendingRestoreScrollY : null;
    navigatingBack = false;
    skipNextHistoryPush = false;
    pendingRestoreScrollY = null;

    const outgoingScrollY = lastWasReader ? 0 : (Number(window.scrollY) || 0);
    const rawHash = window.location.hash || '#home';
    if (!isBackNav && !skipPush) {
        const prev = navHistory.peekBack();
        if (prev && prev.hash === rawHash && (!isVaultOnlyHash(rawHash) || isVaultUnlocked())) {
            const popped = navHistory.back();
            isBackNav = true;
            restoreScrollY = popped ? popped.scrollY : null;
        } else if (isReaderHash(rawHash) && navHistory.current() && isReaderHash(navHistory.current().hash)) {
            navHistory.replaceCurrent(rawHash, 0);
        } else if (!isVaultOnlyHash(rawHash) || isVaultUnlocked()) {
            navHistory.push(rawHash, outgoingScrollY);
        }
    }
    updateBackButtons();

    store.closeModal();

    if (typeof currentCleanup === 'function') {
        try {
            currentCleanup();
        } catch {
            // Do not block navigation if previous view cleanup throws.
        }
        currentCleanup = null;
    }

    const route = parseRoute(rawHash);
    const isReader = route.name === 'reader';
    lastWasReader = isReader;

    shell.classList.toggle('is-reading', isReader);
    readerRoot.hidden = !isReader;

    if (isReader) {
        readerRoot.innerHTML = '';
    } else {
        readerRoot.innerHTML = '';
        updateActiveNav(route.nav, route.params.section?.toLowerCase());
        viewRoot.innerHTML = '';
        if (!isBackNav) {
            window.scrollTo(0, 0);
        }
    }

    const target = isReader ? readerRoot : viewRoot;

    try {
        let cleanup;
        switch (route.name) {
            case 'updates':
                cleanup = await renderUpdatesView(target, route.params);
                break;
            case 'browse':
                cleanup = await renderBrowseView(target, route.params);
                break;
            case 'drive':
                cleanup = await renderDriveView(target, route.params);
                break;
            case 'manga':
                cleanup = await renderMangaView(target, route.params);
                break;
            case 'reader':
                cleanup = await renderReaderView(target, route.params);
                break;
            case 'more':
                cleanup = await renderMoreView(target, route.params);
                break;
            case 'nhentai':
                cleanup = await renderNhentaiFavoritesView(target, route.params);
                break;
            case 'mangadex':
                cleanup = await renderMangaDexFollowsView(target, route.params);
                break;
            case 'home':
            default:
                cleanup = await renderHomeView(target, route.params);
                break;
        }

        if (token !== renderToken) {
            if (typeof cleanup === 'function') cleanup();
            return;
        }
        if (typeof cleanup === 'function') {
            currentCleanup = cleanup;
        }
        if (!isReader && isBackNav && restoreScrollY !== null) {
            requestAnimationFrame(() => {
                if (token === renderToken) {
                    window.scrollTo(0, restoreScrollY);
                }
            });
        }
    } catch (error) {
        if (token !== renderToken) return;
        renderFatalError(target, error);
    }
}

function isBackNavigationBlocked(target) {
    const shell = document.getElementById('app-shell');
    if (!shell || shell.classList.contains('is-reading')) return true;
    if (document.querySelector('.modal-backdrop')) return true;
    if (
        target &&
        (target.tagName === 'INPUT' ||
            target.tagName === 'TEXTAREA' ||
            target.tagName === 'SELECT' ||
            target.isContentEditable)
    ) {
        return true;
    }
    return false;
}

function handleGlobalBackShortcut(event) {
    if (event.key !== 'ArrowLeft' || !event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
    if (isBackNavigationBlocked(event.target)) return;
    event.preventDefault();
    if (canSafelyGoBack()) {
        store.goBack('#home');
    }
}

function handleMouseBackPrevent(event) {
    if (event.button !== 3) return;
    if (isBackNavigationBlocked(event.target)) return;
    event.preventDefault();
}

function handleMouseBackButton(event) {
    if (event.button !== 3) return;
    if (isBackNavigationBlocked(event.target)) return;
    event.preventDefault();
    if (canSafelyGoBack()) {
        store.goBack('#home');
    }
}

function handleGlobalSearchShortcut(event) {
    const shell = document.getElementById('app-shell');
    if (!shell || shell.classList.contains('is-reading')) return;
    if (document.querySelector('.modal-backdrop')) return;

    const isCtrlK = (event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k';
    const target = event.target;
    const isTypingTarget =
        target &&
        (target.tagName === 'INPUT' ||
            target.tagName === 'TEXTAREA' ||
            target.tagName === 'SELECT' ||
            target.isContentEditable);
    const isSlash = event.key === '/' && !event.ctrlKey && !event.metaKey && !event.altKey && !isTypingTarget;

    if (!isCtrlK && !isSlash) return;

    const input = document.querySelector('#view-root input[type="search"], #view-root [data-search-input]');
    if (!input) return;

    event.preventDefault();
    input.focus();
    if (typeof input.select === 'function') {
        input.select();
    }
}

function renderModeBanner() {
    const vaultLink = document.getElementById('rail-vault');
    if (vaultLink) {
        const unlocked = currentVaultState?.enabled && currentVaultState?.isUnlocked;
        const label = currentVaultState?.enabled ? (unlocked ? 'Vault, unlocked' : 'Vault, locked') : 'Vault';
        vaultLink.title = label;
        vaultLink.setAttribute('aria-label', label);
        vaultLink.querySelector('use').setAttribute('href', unlocked ? '#vault-open' : '#vault-closed');
        vaultLink.classList.toggle('vault-open', Boolean(unlocked));
    }
    const root = document.getElementById('mode-banner-root');
    if (!root) return;

    const settings = store.getAppSettings();
    const pills = [];
    if (settings.incognitoMode) {
        pills.push(`
            <div class="mode-pill mode-pill-incognito" role="status">
                <span class="mode-pill-dot" aria-hidden="true"></span>
                <span class="mode-pill-label">Incognito mode is on — reading history is paused</span>
                <button type="button" class="mode-pill-btn" data-disable-mode="incognitoMode">Turn off</button>
            </div>
        `);
    }
    if (settings.downloadedOnly) {
        pills.push(`
            <div class="mode-pill mode-pill-downloaded" role="status">
                <span class="mode-pill-dot" aria-hidden="true"></span>
                <span class="mode-pill-label">Downloaded only — showing offline chapters</span>
                <button type="button" class="mode-pill-btn" data-disable-mode="downloadedOnly">Turn off</button>
            </div>
        `);
    }
    if (currentVaultState?.enabled && currentVaultState?.isUnlocked) {
        pills.push(`
            <div class="mode-pill is-vault" role="status">
                <span class="mode-pill-dot" aria-hidden="true"></span>
                <span class="mode-pill-label">Vault Unlocked</span>
                <button type="button" class="mode-pill-btn" data-lock-vault>Lock Vault</button>
            </div>
        `);
    }

    if (pills.length === 0) {
        root.hidden = true;
        root.innerHTML = '';
        return;
    }

    root.hidden = false;
    root.innerHTML = `<div class="mode-banner">${pills.join('')}</div>`;
    root.querySelectorAll('[data-disable-mode]').forEach((btn) => {
        btn.addEventListener('click', () => {
            const key = btn.getAttribute('data-disable-mode');
            if (key === 'incognitoMode' || key === 'downloadedOnly') {
                store.setAppSettings({ [key]: false });
            }
        });
    });
    root.querySelector('[data-lock-vault]')?.addEventListener('click', async (ev) => {
        const btn = ev.currentTarget;
        btn.disabled = true;
        try {
            const res = await vaultBridge.lock();
            if (res?.ok && res?.vault) {
                currentVaultState = res.vault;
                window.dispatchEvent(new CustomEvent('tachimeowmi:vault-changed', { detail: currentVaultState }));
                store.showToast('Vault locked.', 'info');
            } else {
                const statusRes = await vaultBridge.getStatus();
                currentVaultState = statusRes.vault;
                window.dispatchEvent(new CustomEvent('tachimeowmi:vault-changed', { detail: currentVaultState }));
                store.showToast(res?.error || 'Could not lock Vault.', 'error');
            }
        } catch (err) {
            store.showToast(err?.message || 'Could not lock Vault.', 'error');
        } finally {
            renderModeBanner();
        }
    });
}

let vaultRevision = 0;

async function refreshVaultStatus() {
    const revision = ++vaultRevision;
    try {
        const res = await vaultBridge.getStatus();
        if (revision !== vaultRevision) return;
        currentVaultState = res.vault;
    } catch {
        if (revision !== vaultRevision) return;
        currentVaultState = {
            enabled: false,
            hasPin: false,
            isUnlocked: false,
            acceptedLocalDbCaveat: false,
            hiddenCategoryNames: [],
            hiddenMangaKeys: [],
        };
    }
    pruneLockedVaultHistory();
    renderModeBanner();
}

function handleVaultChanged(event) {
    if (event?.detail && typeof event.detail === 'object') {
        vaultRevision++;
        currentVaultState = event.detail;
        pruneLockedVaultHistory();
        renderModeBanner();
    } else {
        void refreshVaultStatus();
    }
}

function renderTrackerOAuthPage(title, body, tone = 'info') {
    const color = tone === 'error' ? 'var(--error)' : tone === 'success' ? 'var(--tertiary)' : 'var(--ink-muted)';
    document.body.innerHTML = `
      <main style="min-height:100vh;display:flex;align-items:center;justify-content:center;padding:24px;">
        <section role="status" style="width:min(460px,100%);background:var(--surface-high);border:1px solid var(--outline-variant);border-radius:var(--radius-lg);padding:28px;text-align:center;">
          <img src="/icons/icon-192.png?v=2" width="56" height="56" alt="" aria-hidden="true" style="border-radius:14px;"/>
          <h1 style="margin:14px 0 8px;font-size:20px;font-weight:600;">${store.escapeHtml(title)}</h1>
          <p style="margin:0;font-size:14px;line-height:1.5;color:${color};">${store.escapeHtml(body)}</p>
        </section>
      </main>`;
}

// The tracker sends the web browser back to this address after a browser sign-in. This tab only
// finishes the sign-in; the app window the user started from shows the result.
async function runTrackerOAuthCallback(callback) {
    try {
        // Take the one-time code out of the address bar and the tab's history first.
        window.history.replaceState(null, '', `${window.location.origin}/`);
    } catch {
        // Older browsers: the code is single-use, so carry on.
    }
    store.setTheme(store.getTheme());
    renderTrackerOAuthPage('Finishing sign-in...', 'One moment.');
    const result = await completeTrackerOAuthCallback(callback, { api });
    if (result.ok) {
        renderTrackerOAuthPage(result.message, 'You can close this tab and go back to TachiMeowmi.', 'success');
    } else {
        renderTrackerOAuthPage('Sign-in did not finish', result.message, 'error');
    }
}

function bootstrap() {
    const oauthCallback = parseTrackerOAuthCallback(window.location.href);
    if (oauthCallback) {
        void runTrackerOAuthCallback(oauthCallback);
        return;
    }
    store.setTheme(store.getTheme());
    store.bindNavigationHistory({
        canGoBack: () => canSafelyGoBack(),
        peekBack: () => peekSafeBack(),
        goBack: (fallbackHash = '#home') => performGoBack(fallbackHash),
        exitReaderTo: (targetHash = '#home') => performExitReaderTo(targetHash),
    });
    for (const id of ['nav-back-btn', 'nav-bottom-back-btn']) {
        document.getElementById(id)?.addEventListener('click', () => {
            store.goBack('#home');
        });
    }
    updateBackButtons();
    renderModeBanner();
    window.addEventListener('tachimeowmi:settings-changed', renderModeBanner);
    window.addEventListener('tachimeowmi:vault-changed', handleVaultChanged);
    void refreshVaultStatus();
    if (!window.location.hash) {
        window.location.replace('#home');
    }
    window.addEventListener('hashchange', () => {
        void handleRoute();
    });
    document.addEventListener('keydown', handleGlobalSearchShortcut);
    document.addEventListener('keydown', handleGlobalBackShortcut);
    document.addEventListener('mousedown', handleMouseBackPrevent);
    document.addEventListener('auxclick', handleMouseBackPrevent);
    document.addEventListener('mouseup', handleMouseBackButton);
    void handleRoute();
}

bootstrap();
