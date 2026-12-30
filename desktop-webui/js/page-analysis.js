// Work only on bounded thumbnails. Panel coordinates and gutter positions are fractions
// of the original page, never persisted or written back to the image.
export const PAGE = Object.freeze({ x: 0, y: 0, w: 1, h: 1 });
export const EDGE_PAGES = 3;

export function cropBox(from, to, area = PAGE) {
    const clamp = n => Math.max(0, Math.min(1, n));
    const x = Math.min(clamp(from.x), clamp(to.x));
    const y = Math.min(clamp(from.y), clamp(to.y));
    const w = Math.abs(clamp(from.x) - clamp(to.x));
    const h = Math.abs(clamp(from.y) - clamp(to.y));
    if (!(w >= .01 && h >= .01)) return null;
    return { x: area.x + x * area.w, y: area.y + y * area.h, w: w * area.w, h: h * area.h };
}

// A non-white sheet is credible only if all four margins agree. Full-bleed
// artwork and mixed borders keep the ordinary white-paper rule.
function paperLevel(gray, width, height) {
    const edges = [
        [0, 1, width], [gray.length - width, 1, width],
        [0, width, height], [width - 1, width, height],
    ];
    let sum = 0;
    for (const [start, stride, length] of edges) {
        for (let i = 0; i < length; i++) sum += gray[start + i * stride];
    }
    const level = Math.round(sum / (2 * (width + height)));
    if (level >= 236) return 255;
    for (const [start, stride, length] of edges) {
        let outliers = 0;
        for (let i = 0; i < length; i++) {
            if (Math.abs(gray[start + i * stride] - level) > 10) outliers++;
        }
        if (outliers > length * .02) return 255;
    }
    return level;
}

// Include margins in the neighbouring panel. Low-contrast texture can block a
// cut but cannot establish a panel: require strong content on both sides.
function cuts(profile, strong, span) {
    const boundaries = [];
    const minBand = Math.max(6, profile.length * .065);
    const speckles = Math.round(span * .012);
    let last = 0;
    let ink = 0;
    for (let i = 0; i < profile.length;) {
        if (profile[i] > speckles) {
            if (strong[i] >= span * .09) ink++;
            i++;
            continue;
        }
        const start = i;
        while (i < profile.length && profile[i] <= speckles) i++;
        if (i - start < 2 || ink < 4 || start - last < minBand || profile.length - i < minBand) continue;
        last = Math.floor((start + i) / 2);
        boundaries.push(last);
        ink = 0;
    }
    if (ink < 4) boundaries.pop();
    return boundaries;
}

function panelBands(mask, width, height, gutters) {
    const bands = [];
    let top = 0;
    for (const bottom of [...gutters, height]) {
        const cols = new Uint16Array(width);
        const strong = new Uint16Array(width);
        for (let y = top; y < bottom; y++) {
            for (let x = 0; x < width; x++) {
                const ink = mask[y * width + x];
                if (ink) cols[x]++;
                if (ink === 2) strong[x]++;
            }
        }
        let left = 0;
        const band = [];
        for (const right of [...cuts(cols, strong, bottom - top), width]) {
            band.push({ x: left / width, y: top / height, w: (right - left) / width, h: (bottom - top) / height });
            left = right;
        }
        bands.push(band);
        top = bottom;
    }
    return bands;
}

export function panelsFor(analysis, rtl) {
    const panels = analysis?.bands.flatMap(band => rtl ? [...band].reverse() : band);
    return panels?.length > 1 && panels.length <= 24 ? panels : [PAGE];
}

// 16 x 16 cell means + edge density. Reject sparse/flat pages (blank leaves,
// loading placeholders) instead of treating equal backgrounds as a match.
function fingerprint(gray, width, height, aspect) {
    const means = new Uint32Array(256);
    const edges = new Uint32Array(256);
    const counts = new Uint32Array(256);
    let totalEdges = 0;
    for (let y = 0; y < height; y++) {
        for (let x = 0; x < width; x++) {
            const i = y * width + x;
            const cell = Math.floor(y * 16 / height) * 16 + Math.floor(x * 16 / width);
            means[cell] += gray[i];
            counts[cell]++;
            if ((x && Math.abs(gray[i] - gray[i - 1]) >= 32) ||
                (y && Math.abs(gray[i] - gray[i - width]) >= 32)) {
                edges[cell]++;
                totalEdges++;
            }
        }
    }
    if (totalEdges < gray.length * .02) return null;
    const tone = Uint8Array.from(means, (m, i) => Math.round(m / counts[i]));
    const detail = Uint8Array.from(edges, (e, i) => Math.round(255 * e / counts[i]));
    if (Math.max(...tone) - Math.min(...tone) < 48 || detail.filter(v => v >= 12).length < 24) return null;
    return { tone, detail, aspect };
}

export function analyzePixels({ data, width, height }, aspect = width / height) {
    if (![width, height].every(n => Number.isInteger(n) && n >= 16 && n <= 512) ||
        data?.length !== width * height * 4 || !(aspect > 0 && Number.isFinite(aspect))) return null;
    const gray = new Uint8Array(width * height);
    for (let i = 0; i < gray.length; i++) {
        const p = i * 4;
        const luma = (77 * data[p] + 150 * data[p + 1] + 29 * data[p + 2]) >> 8;
        gray[i] = 255 - Math.round((255 - luma) * data[p + 3] / 255);
    }
    const print = fingerprint(gray, width, height, aspect);
    const paper = paperLevel(gray, width, height);
    const rows = new Uint16Array(height);
    const strong = new Uint16Array(height);
    // Reuse the bounded luminance plane as a three-level segmentation mask.
    const mask = gray;
    for (let i = 0; i < gray.length; i++) {
        const difference = Math.abs(gray[i] - paper);
        const row = Math.floor(i / width);
        mask[i] = difference >= (paper === 255 ? 20 : 48) ? 2 : difference > 10 && paper !== 255 ? 1 : 0;
        if (mask[i]) rows[row]++;
        if (mask[i] === 2) strong[row]++;
    }
    const gutters = cuts(rows, strong, width);
    return {
        bands: panelBands(mask, width, height, gutters),
        gutters: gutters.map(y => y / height),
        density: Float32Array.from(rows, count => count / width),
        print,
    };
}

export function sameContent(a, b) {
    if (!a || !b || Math.max(a.aspect, b.aspect) > 1.03 * Math.min(a.aspect, b.aspect)) return false;
    let tone = 0;
    let detail = 0;
    for (let i = 0; i < 256; i++) {
        const diff = Math.abs(a.tone[i] - b.tone[i]);
        const edges = Math.abs(a.detail[i] - b.detail[i]);
        if (diff > 40 || edges > 80) return false;
        tone += diff;
        detail += edges;
    }
    return tone <= 7 * 256 && detail <= 12 * 256;
}

// Sparse arrays are expected: lazy images may not have loaded. Never treat
// missing entries as matches or splice non-contiguous repeated pages together.
export function skipSuggestion(previous, chapter, page, hasNext) {
    if (!previous || chapter.count < 2 || page < 0 || page >= chapter.count) return null;
    const limit = Math.min(EDGE_PAGES, previous.count, chapter.count - 1);
    const matches = (start, oldStart, n) => {
        for (let i = 0; i < n; i++) {
            if (!sameContent(chapter.pages.get(start + i), previous.pages.get(oldStart + i))) return false;
        }
        return true;
    };
    for (let n = limit; n > page; n--) {
        if (matches(0, previous.count - n, n)) return { label: 'Skip recap', page: n };
    }
    for (let n = limit; n > 0; n--) {
        if (page < n && matches(0, 0, n)) return { label: 'Skip repeated page', page: n };
        if (hasNext && page >= chapter.count - n && matches(chapter.count - n, previous.count - n, n)) {
            return { label: 'Skip to next chapter', next: true };
        }
    }
    return null;
}

export function adaptiveStep(height, direction, distances) {
    const target = direction * height * .85;
    let best = target;
    let gap = Infinity;
    for (const distance of distances) {
        const advance = distance * direction;
        if (advance < height * .55 || advance > height * .97) continue;
        const delta = Math.abs(distance - target);
        if (delta < gap) {
            best = distance;
            gap = delta;
        }
    }
    return best;
}

export function speedFactor(density, position) {
    if (!density?.length || !(position >= 0 && position <= 1)) return 1;
    const center = Math.floor(position * density.length);
    let sum = 0;
    const start = Math.max(0, center - 8);
    const end = Math.min(density.length, center + 9);
    for (let i = start; i < end; i++) sum += density[i];
    return 1.25 - .65 * sum / (end - start);
}
