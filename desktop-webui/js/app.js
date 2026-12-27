// TachiMeowmi Desktop v2 — Hash Router & App Shell Lifecycle

import { store } from './state.js';
import { renderHomeView } from './views/home.js';
import { renderUpdatesView } from './views/updates.js';
import { renderBrowseView } from './views/browse.js';
import { renderDriveView } from './views/drive.js';
import { renderMangaView } from './views/manga.js';
import { renderReaderView } from './views/reader.js';
import { renderMoreView } from './views/more.js';

let currentCleanup = null;
let renderToken = 0;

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
        if (segments[1] === 'extensions') {
            return { name: 'browse', nav: 'browse', params: { tab: 'extensions' } };
        }
        if (segments[1] === 'migrate') {
            return { name: 'browse', nav: 'browse', params: { tab: 'migrate' } };
        }
        if (segments[1] === 'source' && segments[2]) {
            return { name: 'browse', nav: 'browse', params: { tab: 'sources', sourceId: segments[2] } };
        }
        return { name: 'browse', nav: 'browse', params: { tab: segments[1] || 'sources' } };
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
            return { name: 'drive', nav: 'drive', params: { folderId: segments[1] } };
        }
        return { name: 'drive', nav: 'drive', params: {} };
    }
    if (segments[0] === 'manga' && segments[1]) {
        return { name: 'manga', nav: 'home', params: { id: segments[1] } };
    }
    if (segments[0] === 'reader' && segments[1] && segments[2]) {
        const source = queryParams.get('source') || '';
        return {
            name: 'reader',
            nav: null,
            params: {
                mangaId: segments[1],
                chapterId: segments[2],
                ...(source ? { source } : {}),
            },
        };
    }
    if (segments[0] === 'more') {
        return { name: 'more', nav: 'more', params: { section: segments[1] || '' } };
    }

    return { name: 'home', nav: 'home', params: {} };
}

function updateActiveNav(navKey) {
    if (!navKey) return;
    document.querySelectorAll('.nav-item[data-nav]').forEach((el) => {
        const isActive = el.dataset.nav === navKey;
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

async function handleRoute() {
    const shell = document.getElementById('app-shell');
    const viewRoot = document.getElementById('view-root');
    const readerRoot = document.getElementById('reader-root');
    if (!shell || !viewRoot || !readerRoot) return;

    const token = ++renderToken;
    store.closeModal();

    if (typeof currentCleanup === 'function') {
        try {
            currentCleanup();
        } catch {
            // Do not block navigation if previous view cleanup throws.
        }
        currentCleanup = null;
    }

    const route = parseRoute(window.location.hash);
    const isReader = route.name === 'reader';

    shell.classList.toggle('is-reading', isReader);
    readerRoot.hidden = !isReader;

    if (isReader) {
        readerRoot.innerHTML = '';
    } else {
        readerRoot.innerHTML = '';
        updateActiveNav(route.nav);
        viewRoot.innerHTML = '';
        window.scrollTo(0, 0);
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
    } catch (error) {
        if (token !== renderToken) return;
        renderFatalError(target, error);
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

    const input = document.querySelector(
        '#view-root input[type="search"], #view-root .search-input, #view-root [data-search-input]',
    );
    if (!input) return;

    event.preventDefault();
    input.focus();
    if (typeof input.select === 'function') {
        input.select();
    }
}

function bootstrap() {
    store.setTheme(store.getTheme());
    if (!window.location.hash) {
        window.location.replace('#home');
    }
    window.addEventListener('hashchange', () => {
        void handleRoute();
    });
    document.addEventListener('keydown', handleGlobalSearchShortcut);
    void handleRoute();
}

bootstrap();
