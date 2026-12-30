export const READING_ANCHOR_KEY = 'tachimeowmi.readingAnchor';
export const SLEEP_MINUTES = [0, 15, 30, 60];

const PPM = 1_000_000;

export function parseReadingAnchor(raw, chapterUrl, page, pageCount) {
    if (typeof raw !== 'string' || raw.length > 8192 || new TextEncoder().encode(raw).length > 8192) return null;
    if (typeof chapterUrl !== 'string' || !chapterUrl.trim()) return null;
    try {
        const a = JSON.parse(raw);
        if (a?.chapterUrl !== chapterUrl || a.page !== page || a.pageCount !== pageCount ||
            !Number.isSafeInteger(a.page) || a.page < 0 || a.page >= a.pageCount ||
            !Number.isSafeInteger(a.pageCount) || a.pageCount > 2_147_483_647 ||
            !Number.isInteger(a.offsetPpm) || a.offsetPpm < 0 || a.offsetPpm > PPM ||
            !Number.isSafeInteger(a.updatedAt) || a.updatedAt <= 0) return null;
        return a;
    } catch {
        return null;
    }
}

export function encodeReadingAnchor(chapterUrl, page, pageCount, offsetPpm) {
    const raw = JSON.stringify({ chapterUrl, page, pageCount, offsetPpm, updatedAt: Date.now() });
    return parseReadingAnchor(raw, chapterUrl, page, pageCount) ? raw : null;
}

// Chromium can stop at a fractional scroll position just before the rounded scrollHeight.
// Use the same tolerance for auto-scroll and chapter completion.
export function atWebtoonEnd(stage) {
    return stage.scrollTop + stage.clientHeight >= stage.scrollHeight - 2;
}

// Webtoon pages are ordered, non-overlapping flex items. A visibility ratio cannot locate
// a reading position in a strip several viewports tall. Use the viewport's top edge instead.
export function webtoonPosition(stage, images) {
    if (!images.length || !stage.clientHeight) return null;
    const top = stage.getBoundingClientRect().top;
    let lo = 0;
    let hi = images.length - 1;
    while (lo < hi) {
        const mid = (lo + hi) >>> 1;
        if (images[mid].getBoundingClientRect().bottom <= top + 0.5) lo = mid + 1;
        else hi = mid;
    }
    // A short last page may never reach the top, but reaching the end still finishes it.
    const atEnd = stage.scrollTop > 0 && atWebtoonEnd(stage);
    if (atEnd) lo = images.length - 1;
    const img = images[lo];
    const rect = img.getBoundingClientRect();
    const loaded = img.complete && img.naturalHeight > 0 && rect.height > 0;
    const fraction = Math.max(0, Math.min(1, (top - rect.top) / rect.height));
    return { page: lo, offsetPpm: loaded ? Math.round(fraction * PPM) : null, finished: atEnd && loaded };
}

// Lazy images above the target can resize after it loads. Re-align on those loads until
// the reader moves, without eagerly downloading all the preceding pages.
export function alignWebtoon(stage, target, offsetPpm) {
    if (!target) return null;
    let active = true;
    let alignedTop;
    // Do not let browser scroll anchoring and our image-load correction fight each other.
    const previous = stage.style.overflowAnchor;
    stage.style.overflowAnchor = 'none';
    const align = () => {
        if (!active) return;
        const rect = target.getBoundingClientRect();
        const ready = target.complete && target.naturalHeight > 0 && rect.height > 0;
        const within = ready ? Math.min(Math.max(0, rect.height - 1), rect.height * offsetPpm / PPM) : 0;
        stage.scrollTop += rect.top - stage.getBoundingClientRect().top + within;
        alignedTop = stage.scrollTop;
    };
    stage.addEventListener('load', align, true);
    stage.addEventListener('error', align, true);
    target.loading = 'eager';
    align();
    return {
        atTarget: () => stage.scrollTop === alignedTop,
        cancel() {
            active = false;
            stage.style.overflowAnchor = previous;
            stage.removeEventListener('load', align, true);
            stage.removeEventListener('error', align, true);
        },
    };
}
