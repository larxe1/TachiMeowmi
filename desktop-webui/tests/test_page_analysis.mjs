import test from 'node:test';
import assert from 'node:assert/strict';
import {
    PAGE, adaptiveStep, analyzePixels, cropBox, panelsFor, sameContent, skipSuggestion, speedFactor,
} from '../js/page-analysis.js';

function page(pixel, alpha = 255, aspect = 1) {
    const data = new Uint8ClampedArray(128 * 128 * 4);
    for (let y = 0; y < 128; y++) for (let x = 0; x < 128; x++) {
        const offset = (y * 128 + x) * 4;
        data.fill(pixel(x, y), offset, offset + 3);
        data[offset + 3] = alpha;
    }
    return analyzePixels({ data, width: 128, height: 128 }, aspect);
}

const illustration = (x, y) => 12 + ((x + y) % 5 === 0 ? 40 : 0) + (x > 63 ? 105 : 0);

// The Windows launcher's 400 x 600 page.svg drawn onto inspectPage's bounded
// canvas. Area averaging preserves partially covered pixels at the rectangle edges.
function launcherPage(paper, art) {
    const width = 256;
    const height = 512;
    const data = new Uint8ClampedArray(width * height * 4);
    const rectangles = [[10, 10, 380, 230], [10, 250, 180, 340], [200, 250, 190, 340]];
    const sx = 400 / width;
    const sy = 600 / height;
    const overlap = (a, b, c, d) => Math.max(0, Math.min(b, d) - Math.max(a, c));
    for (let y = 0; y < height; y++) for (let x = 0; x < width; x++) {
        const offset = (y * width + x) * 4;
        let coverage = 0;
        for (const [left, top, w, h] of rectangles) {
            coverage += overlap(x * sx, (x + 1) * sx, left, left + w) *
                overlap(y * sy, (y + 1) * sy, top, top + h) / (sx * sy);
        }
        data.fill(paper + (art - paper) * coverage, offset, offset + 3);
        data[offset + 3] = 255;
    }
    return analyzePixels({ width, height, data }, 400 / 600);
}

test('Windows SVG fixture: flat #ccc paper and #505050 art give three panels in reading order', () => {
    const analysis = launcherPage(204, 80);
    const panels = panelsFor(analysis, false);
    assert.equal(panels.length, 3);
    assert.equal(panels[0].w, 1);
    assert.ok(Math.abs(panels[0].h - 245 / 600) < .005);
    assert.ok(Math.abs(panels[1].w - 195 / 400) < .005);
    assert.deepEqual(panelsFor(analysis, true), [panels[0], panels[2], panels[1]]);
});

test('black paper separates bright panels but faint dark-paper texture does not', () => {
    assert.equal(panelsFor(launcherPage(0, 192), false).length, 3);
    assert.deepEqual(panelsFor(launcherPage(12, 36), false), [PAGE]);
    assert.deepEqual(panelsFor(launcherPage(204, 178), false), [PAGE]);
});

test('continuous gutters split rows then columns; RTL reverses each row only', () => {
    const result = page((x, y) => (y < 60 || y >= 68) && (x < 60 || x >= 68) ? 45 : 255);
    assert.deepEqual(result.gutters, [.5]);
    const ltr = panelsFor(result, false);
    assert.equal(ltr.length, 4);
    assert.deepEqual(ltr[0], { x: 0, y: 0, w: .5, h: .5 });
    assert.deepEqual(ltr[3], { x: .5, y: .5, w: .5, h: .5 });
    assert.deepEqual(panelsFor(result, true), [ltr[1], ltr[0], ltr[3], ltr[2]]);
    assert.deepEqual(panelsFor(result, false), ltr);
});

test('staggered panels remain in their own band, margins do not create panels', () => {
    const result = page((x, y) => {
        if (x < 8 || x > 119 || y < 8 || y > 119 || (y >= 60 && y < 68)) return 255;
        if (y > 68 && x >= 60 && x < 68) return 255;
        return 62;
    });
    assert.deepEqual(result.bands.map(row => row.length), [1, 2]);
    assert.equal(panelsFor(result, true)[1].x, .5);
});

test('flat, transparent, noisy, missing and oversized images fall back without matches', () => {
    const transparent = page(illustration, 0);
    assert.equal(transparent.print, null);
    for (const input of [transparent, page(() => 255), page(() => 0), null, page(illustration)]) {
        assert.deepEqual(panelsFor(input, false), [PAGE]);
    }
    assert.equal(analyzePixels({ width: 16, height: 513, data: new Uint8Array(16 * 513 * 4) }), null);
    assert.equal(analyzePixels({ width: 20, height: 20, data: [] }), null);
    assert.equal(sameContent(null, null), false);
});

test('fingerprints tolerate small pixel noise, not changed art or aspect', () => {
    const a = page(illustration).print;
    assert.ok(a);
    assert.equal(sameContent(a, page((x, y) => illustration(x, y) + 3).print), true);
    assert.equal(sameContent(a, page((x, y) => illustration(y, x)).print), false);
    assert.equal(sameContent(a, page(illustration, 255, 1.08).print), false);
});

test('longest contiguous suffix-prefix overlap wins; missing pages are not a match', () => {
    const a = page(illustration).print;
    const b = page((x, y) => illustration(y, x)).print;
    const previous = { count: 8, pages: new Map([[6, a], [7, b]]) };
    const chapter = { count: 4, pages: new Map([[0, a], [1, b]]) };
    assert.deepEqual(skipSuggestion(previous, chapter, 0, true), { label: 'Skip recap', page: 2 });
    assert.equal(skipSuggestion(previous, chapter, 1, true).page, 2);
    assert.equal(skipSuggestion(previous, chapter, 2, true), null);
    chapter.pages.delete(1);
    assert.equal(skipSuggestion(previous, chapter, 0, true), null);
    assert.equal(skipSuggestion(previous, { count: 1, pages: new Map([[0, b]]) }, 0, true), null);
});

test('same-edge repeats offer a forward jump only when a destination exists', () => {
    const a = page(illustration).print;
    const b = page((x, y) => illustration(y, x)).print;
    const previous = { count: 6, pages: new Map([[0, a], [5, b]]) };
    const chapter = { count: 4, pages: new Map([[0, a], [3, b]]) };
    assert.deepEqual(skipSuggestion(previous, chapter, 0, true), { label: 'Skip repeated page', page: 1 });
    assert.equal(skipSuggestion(previous, chapter, 3, false), null);
    assert.equal(skipSuggestion(previous, chapter, 3, true).next, true);
    assert.equal(skipSuggestion(previous, chapter, 1, true), null);
});

test('manual steps preserve overlap; density slows reading and speeds up empty gutters', () => {
    assert.equal(adaptiveStep(100, 1, [-86, 21, 78, 89, 100]), 89);
    assert.equal(adaptiveStep(100, -1, [84, -97, -82, -30]), -82);
    assert.equal(adaptiveStep(100, -1, [-110, -20]), -85);
    const { density } = page((x, y) => y < 64 ? 25 : 255);
    assert.ok(speedFactor(density, .1) < 1);
    assert.ok(speedFactor(density, .9) > 1);
    assert.equal(speedFactor(undefined, .4), 1);
});

test('dragging in either direction stays inside the selected panel; ignore tiny taps', () => {
    const area = { x: .5, y: 0, w: .5, h: .5 };
    assert.deepEqual(cropBox({ x: 1.5, y: .75 }, { x: -.1, y: .25 }, area),
        { x: .5, y: .125, w: .5, h: .25 });
    assert.equal(cropBox({ x: .5, y: .5 }, { x: .505, y: .8 }), null);
});
