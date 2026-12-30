import {
    PAGE, EDGE_PAGES, adaptiveStep, analyzePixels, cropBox, panelsFor, skipSuggestion, speedFactor,
} from './page-analysis.js';

const history = new Map();
let analyses = new WeakMap();
let driveCopies = new WeakMap();
let transfer = null;

export function forgetVision() {
    history.clear();
    analyses = new WeakMap();
    driveCopies = new WeakMap();
    transfer = null;
}

// A one-hop return ticket, not router state. Unrelated navigation consumes it.
export function sendReturn(title, target, position) {
    transfer = { title, target, position };
}

export function takeReturn(title, target) {
    const ticket = transfer;
    transfer = null;
    return ticket && ticket.title === title && ticket.target === target ? ticket.position : null;
}

export function chapterEdges(title, id, previousId, count) {
    if (!title || !id || !count) return null;
    const last = history.get(title);
    const previous = previousId && last?.id === previousId ? last : null;
    const chapter = { id, count, pages: new Map() };
    history.delete(title);
    history.set(title, chapter);
    if (history.size > 12) history.delete(history.keys().next().value);
    return {
        reset(pageCount) {
            chapter.count = pageCount;
            chapter.pages.clear();
        },
        add(index, print) {
            if (index >= 0 && index < chapter.count &&
                (index < EDGE_PAGES || index >= chapter.count - EDGE_PAGES) && print) {
                chapter.pages.set(index, print);
            }
        },
        suggestion: (page, hasNext) => skipSuggestion(previous, chapter, page, hasNext),
    };
}

// The Drive bridge is on a second loopback port. Never change the displayed
// image's loading mode or fetch pages that the stage has not already decoded.
// Only explicit guided, lens or adaptive use reaches this path.
export function driveImage(image) {
    if (!image?.complete || !image.naturalWidth || !image.naturalHeight) return image;
    let copy = driveCopies.get(image);
    if (!copy) {
        const src = image.currentSrc || image.src;
        if (!/^https?:\/\/(127\.0\.0\.1|localhost)(:\d+)?\/drive\/chapter\/page\//i.test(src)) return image;
        copy = document.createElement('img');
        copy.crossOrigin = 'anonymous';
        copy.referrerPolicy = 'no-referrer';
        driveCopies.set(image, copy);
        copy.src = src;
    }
    // With no CORS support display the original; inspectPage and Text lens
    // already handle a non-readable canvas without exposing the source URL.
    return copy.complete && !copy.naturalWidth ? image : copy;
}

function draw(canvas, image, area, limit) {
    const { naturalWidth: w, naturalHeight: h } = image;
    const scale = Math.min(1, limit / Math.max(area.w * w, area.h * h));
    canvas.width = Math.max(1, Math.round(area.w * w * scale));
    canvas.height = Math.max(1, Math.round(area.h * h * scale));
    const ctx = canvas.getContext('2d');
    ctx.drawImage(image, area.x * w, area.y * h, area.w * w, area.h * h, 0, 0, canvas.width, canvas.height);
    return ctx;
}

export function inspectPage(image) {
    if (!image?.complete || !image.naturalWidth || !image.naturalHeight) return null;
    if (analyses.has(image)) return analyses.get(image);
    let result = null;
    try {
        const canvas = document.createElement('canvas');
        // Independent limits retain useful horizontal resolution on long strips.
        canvas.width = Math.min(256, image.naturalWidth);
        canvas.height = Math.min(512, image.naturalHeight);
        const ctx = canvas.getContext('2d', { willReadFrequently: true });
        ctx.drawImage(image, 0, 0, canvas.width, canvas.height);
        result = analyzePixels(ctx.getImageData(0, 0, canvas.width, canvas.height),
            image.naturalWidth / image.naturalHeight);
    } catch {
        // A cross-origin page can still be displayed, just not inspected.
    }
    analyses.set(image, result);
    return result;
}

export function stepDistance(stage, images, page, direction, drive = false) {
    const top = stage.getBoundingClientRect().top;
    const distances = [];
    for (let i = page; images[i] && Math.abs(i - page) < 5; i += direction) {
        const rect = images[i].getBoundingClientRect();
        if (rect.top > top + stage.clientHeight || rect.bottom < top - stage.clientHeight) break;
        const image = drive ? driveImage(images[i]) : images[i];
        for (const y of inspectPage(image)?.gutters || []) distances.push(rect.top - top + y * rect.height);
    }
    return adaptiveStep(stage.clientHeight, direction, distances);
}

export function scrollFactor(stage, images, page, drive = false) {
    const focus = stage.getBoundingClientRect().top + stage.clientHeight * .45;
    for (let i = page; images[i] && i < page + 5; i++) {
        const rect = images[i].getBoundingClientRect();
        if (rect.bottom > focus) {
            const image = drive ? driveImage(images[i]) : images[i];
            return speedFactor(inspectPage(image)?.density, (focus - rect.top) / rect.height);
        }
    }
    return 1;
}

export function guidedStep(page, panel, panelCount, pageCount, delta) {
    const index = panel + delta;
    if (index >= 0 && index < panelCount) return { page, panel: index };
    if (page + delta < 0 || page + delta >= pageCount) return null;
    return { page: page + delta, panel: delta < 0 ? -1 : 0 };
}

// Native modal focus containment keeps stage taps and page shortcuts out of the lens.
export function openVision({ shell, page, count, rtl, lens, getImage, turn, onClose, viewport, drive = false }) {
    const dialog = document.createElement('dialog');
    dialog.className = 'vision-view';
    dialog.setAttribute('aria-labelledby', 'vision-title');
    dialog.innerHTML = `
        <header>
          <h2 id="vision-title"></h2>
          <span class="tnum" aria-live="polite" data-counter></span>
          <button type="button" class="btn-ghost" data-close>Close</button>
        </header>
        <div class="vision-art">
          <canvas role="img"></canvas>
        </div>
        <div class="vision-nav">
          <button type="button" class="btn-secondary" data-prev>Previous</button>
          <button type="button" class="btn-ghost" data-direction></button>
          <button type="button" class="btn-secondary" data-next>Next</button>
          <button type="button" class="btn-ghost" data-toggle></button>
        </div>
        <div class="vision-lens" hidden>
          <div class="vision-actions">
            <button type="button" class="btn-ghost" data-reset>Whole page</button>
            <select aria-label="Text language" class="settings-select" data-language>
              <option value="">Windows default</option>
              <option value="en">English</option>
              <option value="ja">Japanese</option>
              <option value="ko">Korean</option>
              <option value="zh-Hans">Simplified Chinese</option>
              <option value="zh-Hant">Traditional Chinese</option>
            </select>
            <button type="button" class="btn-primary" data-read>Read text</button>
            <button type="button" class="btn-secondary" data-copy disabled>Copy</button>
          </div>
          <textarea class="input-field" aria-label="Recognized text" dir="auto"
                    autocomplete="off" spellcheck="false" readonly hidden></textarea>
        </div>
        <p role="status"></p>`;
    const find = selector => dialog.querySelector(selector);
    const canvas = find('canvas');
    const status = find('p');
    const output = find('textarea');
    const copy = find('[data-copy]');
    const read = find('[data-read]');
    const prev = find('[data-prev]');
    const next = find('[data-next]');
    const toggle = find('[data-toggle]');
    const direction = find('[data-direction]');
    let panel = 0;
    let panels = [PAGE];
    let area = PAGE;
    let origin;
    let revision = 0;
    let busy = false;
    let cancelLoad;
    const sourceImage = () => drive ? driveImage(getImage(page)) : getImage(page);
    const move = delta => guidedStep(page, panel, panels.length, count, delta);

    function paint() {
        revision++;
        origin = null;
        output.value = '';
        output.hidden = true;
        copy.disabled = true;
        read.disabled = true;
        canvas.hidden = true;
        const img = sourceImage();
        const ready = img?.complete && img.naturalWidth > 0 && img.naturalHeight > 0;
        find('h2').textContent = lens ? 'Text lens' : 'Guided view';
        find('.vision-lens').hidden = !lens;
        canvas.classList.toggle('can-crop', lens);
        direction.hidden = lens;
        direction.textContent = rtl ? 'RTL' : 'LTR';
        direction.setAttribute('aria-label', rtl ? 'Switch to left to right' : 'Switch to right to left');
        toggle.textContent = lens ? 'Guided view' : 'Text lens';
        prev.disabled = lens ? page === 0 : !move(-1);
        next.disabled = lens ? page === count - 1 : !move(1);
        const part = !lens && panels.length > 1 ? 'Panel ' + (panel + 1) + ' / ' + panels.length : '';
        const label = 'Page ' + (page + 1) + (part ? ' · ' + part : '');
        find('[data-counter]').textContent = label;
        canvas.setAttribute('aria-label', label);
        if (!ready) {
            status.textContent = img?.complete ? 'Page unavailable. Try another page.' : 'Loading page…';
            return;
        }
        try {
            draw(canvas, img, area, 2048);
            canvas.style.setProperty('--page-ratio', String(canvas.width / canvas.height));
            canvas.hidden = false;
            if (lens) {
                canvas.getContext('2d').getImageData(0, 0, 1, 1);
                read.disabled = busy;
                status.textContent = 'Drag to crop or read the current view.';
            } else {
                status.textContent = panels.length === 1 ? 'No clear gutters. Showing the whole page.' : '';
            }
        } catch {
            status.textContent = 'Cannot inspect this page. Try a local copy or another source.';
        }
    }

    function showPage(index, initial = false) {
        cancelLoad?.();
        const image = sourceImage();
        panels = panelsFor(inspectPage(image), rtl);
        panel = index === -1 ? panels.length - 1 : Math.min(index, panels.length - 1);
        area = lens ? PAGE : panels[panel];
        if (initial && viewport && image?.complete) {
            // Open on the part of a long strip being read, not a tiny overview of it.
            const rect = getImage(page).getBoundingClientRect();
            const y = Math.max(0, (viewport.top - rect.top) / rect.height);
            const end = Math.min(1, (viewport.bottom - rect.top) / rect.height);
            if (end > y && rect.height > viewport.height) {
                panel = Math.max(0, panels.findIndex(p => p.y + p.h > y + (end - y) * .25));
                area = lens ? { x: 0, y, w: 1, h: end - y } : panels[panel];
            }
        }
        paint();
        if (image && !image.complete) {
            const loaded = () => {
                if (dialog.open) showPage(index, initial);
            };
            cancelLoad = () => {
                image.removeEventListener('load', loaded);
                image.removeEventListener('error', loaded);
                cancelLoad = null;
            };
            image.addEventListener('load', loaded, { once: true });
            image.addEventListener('error', loaded, { once: true });
        }
    }

    function step(delta) {
        const target = lens ? guidedStep(page, 0, 1, count, delta) : move(delta);
        if (!target) return;
        if (target.page !== page) {
            page = target.page;
            turn(page);
        }
        showPage(target.panel);
    }
    prev.onclick = () => step(-1);
    next.onclick = () => step(1);
    direction.onclick = () => {
        rtl = !rtl;
        showPage(0);
    };
    toggle.onclick = () => {
        lens = !lens;
        area = panels[panel];
        paint();
    };
    find('[data-reset]').onclick = () => {
        area = PAGE;
        paint();
    };
    const point = e => {
        const rect = canvas.getBoundingClientRect();
        return { x: (e.clientX - rect.left) / rect.width, y: (e.clientY - rect.top) / rect.height };
    };
    canvas.onpointerdown = e => {
        if (!lens || e.button !== 0 || !e.isPrimary || busy) return;
        canvas.setPointerCapture(e.pointerId);
        origin = point(e);
    };
    canvas.onpointermove = e => {
        if (!origin || !canvas.hasPointerCapture(e.pointerId)) return;
        const end = point(e);
        const ctx = canvas.getContext('2d');
        const img = sourceImage();
        const { width: w, height: h } = canvas;
        ctx.drawImage(img, area.x * img.naturalWidth, area.y * img.naturalHeight,
            area.w * img.naturalWidth, area.h * img.naturalHeight, 0, 0, w, h);
        ctx.strokeStyle = getComputedStyle(dialog).getPropertyValue('--primary');
        ctx.lineWidth = Math.max(2, w / canvas.clientWidth * 2);
        ctx.strokeRect(origin.x * w, origin.y * h, (end.x - origin.x) * w, (end.y - origin.y) * h);
    };
    canvas.onpointerup = e => {
        if (!origin || !canvas.hasPointerCapture(e.pointerId)) return;
        area = cropBox(origin, point(e), area) || area;
        paint();
    };
    canvas.onpointercancel = () => { if (origin) paint(); };
    read.onclick = async () => {
        if (busy || origin || read.disabled) return;
        const current = revision;
        const language = find('[data-language]').value;
        read.disabled = busy = true;
        output.hidden = copy.disabled = true;
        status.textContent = 'Reading text…';
        try {
            const { recognizePage } = await import('./text-lens.js');
            if (current !== revision || !dialog.open) return;
            const text = await recognizePage(canvas, language);
            if (current !== revision || !dialog.open) return;
            output.value = text;
            output.hidden = copy.disabled = false;
            status.textContent = '';
            output.focus();
        } catch (error) {
            if (current === revision && dialog.open) status.textContent = error.message || 'Try a smaller crop.';
        } finally {
            busy = false;
            if (dialog.open && current === revision) read.disabled = false;
            else if (dialog.open && lens) paint();
        }
    };
    copy.onclick = async () => {
        output.select();
        const current = revision;
        try {
            await navigator.clipboard.writeText(output.value);
            if (current === revision) status.textContent = 'Copied.';
        } catch {
            if (current === revision) status.textContent = 'Press Ctrl+C to copy the selection.';
        }
    };
    dialog.onkeydown = e => {
        e.stopPropagation();
        if (e.target.matches('textarea,select') || e.altKey || e.ctrlKey || e.metaKey) return;
        if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') {
            e.preventDefault();
            step((e.key === 'ArrowLeft') === rtl ? 1 : -1);
        }
    };
    find('[data-close]').onclick = () => dialog.close();
    dialog.onclose = () => {
        cancelLoad?.();
        revision++;
        output.value = '';
        canvas.width = 1;
        dialog.remove();
        onClose();
    };
    shell.append(dialog);
    dialog.showModal();
    showPage(0, true);
    return dialog;
}
