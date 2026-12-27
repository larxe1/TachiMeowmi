import { api, resolveAssetUrl } from '../graphql.js';
import { store } from '../state.js';

const BACK_ICON = `
<svg viewBox="0 0 20 20" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d="M12.5 4.5L7 10l5.5 5.5"/>
</svg>`;

const SLIDERS_ICON = `
<svg viewBox="0 0 20 20" width="17" height="17" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true">
  <path d="M3 6h9M15 6h2M3 14h3M9 14h8"/>
  <circle cx="13.5" cy="6" r="1.6"/>
  <circle cx="7.5" cy="14" r="1.6"/>
</svg>`;

const LIST_ICON = `
<svg viewBox="0 0 20 20" width="17" height="17" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true">
  <path d="M4 5.5h12M4 10h12M4 14.5h12"/>
</svg>`;

const CLOSE_ICON = `
<svg viewBox="0 0 20 20" width="17" height="17" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" aria-hidden="true">
  <path d="M5 5l10 10M15 5L5 15"/>
</svg>`;

const PLAY_ICON = `
<svg viewBox="0 0 16 16" width="14" height="14" fill="currentColor" aria-hidden="true">
  <path d="M4.5 2.8l8.5 5.2-8.5 5.2V2.8z"/>
</svg>`;

const PAUSE_ICON = `
<svg viewBox="0 0 16 16" width="14" height="14" fill="currentColor" aria-hidden="true">
  <rect x="4" y="3" width="3" height="10" rx="0.8"/>
  <rect x="9" y="3" width="3" height="10" rx="0.8"/>
</svg>`;

function computeWarmTintColor(warmTintPct) {
    // Interpolate smoothly from pure white (#FFFFFF) toward warm amber-paper (#E09138)
    // Used with mix-blend-mode: multiply so white pages warm cleanly without turning gray.
    const t = Math.max(0, Math.min(55, Number(warmTintPct) || 0)) / 100;
    const r = Math.round(255 + (224 - 255) * t);
    const g = Math.round(255 + (145 - 255) * t);
    const b = Math.round(255 + (56 - 255) * t);
    return `rgb(${r}, ${g}, ${b})`;
}

export async function renderReaderView(container, params = {}) {
    const mangaId = Number(params?.mangaId);
    const chapterId = Number(params?.chapterId);

    if (!Number.isFinite(mangaId) || !Number.isFinite(chapterId) || mangaId <= 0 || chapterId <= 0) {
        container.innerHTML = `<div class="empty-state"><h2>Invalid chapter</h2><a class="btn-secondary" href="#home" style="text-decoration:none;margin-top:12px;">Back to Home</a></div>`;
        return () => {};
    }

    let destroyed = false;
    let manga = null;
    let chaptersAsc = [];
    let currentChapter = null;
    let pages = [];
    let currentPage = 0;
    let hudVisible = true;
    let openDrawer = null; // 'controls' | 'chapters' | null
    let persistTimer = null;
    let scrollRafId = null;
    let lastRafTime = 0;
    let autoScrolling = false;
    let intersectionObserver = null;

    let prefs = {
        mode: 'webtoon',
        fit: 'width',
        brightness: 100,
        warmTint: 0,
        autoScrollSpeed: 0,
        ...store.getReaderPrefs(),
    };

    function stopAutoScroll(updateUi = true) {
        if (scrollRafId) {
            cancelAnimationFrame(scrollRafId);
            scrollRafId = null;
        }
        autoScrolling = false;
        lastRafTime = 0;
        if (updateUi) updateHudAndPill();
    }

    function startAutoScroll() {
        stopAutoScroll(false);
        if (prefs.mode !== 'webtoon' || (Number(prefs.autoScrollSpeed) || 0) <= 0 || destroyed) return;
        autoScrolling = true;
        hudVisible = false;
        updateHudAndPill();
        const step = (now) => {
            if (destroyed || !autoScrolling || prefs.mode !== 'webtoon') {
                stopAutoScroll();
                return;
            }
            const stage = container.querySelector('#reader-stage');
            if (!stage) {
                stopAutoScroll();
                return;
            }
            if (!lastRafTime) lastRafTime = now;
            const dt = Math.min(64, now - lastRafTime) / 1000;
            lastRafTime = now;
            const pxPerSec = 28 + (Number(prefs.autoScrollSpeed) || 1) * 26;
            stage.scrollTop += pxPerSec * dt;
            if (stage.scrollTop + stage.clientHeight >= stage.scrollHeight - 2) {
                stopAutoScroll();
                return;
            }
            scrollRafId = requestAnimationFrame(step);
        };
        scrollRafId = requestAnimationFrame(step);
    }

    function clearPersistTimer() {
        if (persistTimer) {
            clearTimeout(persistTimer);
            persistTimer = null;
        }
    }

    function disconnectObserver() {
        if (intersectionObserver) {
            intersectionObserver.disconnect();
            intersectionObserver = null;
        }
    }

    function getEffectivePage(pageIdx) {
        if (pages.length === 0) return 0;
        const raw = prefs.mode === 'double'
            ? (pageIdx % 2 === 0 ? pageIdx : pageIdx - 1) + 1
            : pageIdx;
        return Math.max(0, Math.min(pages.length - 1, raw));
    }

    async function persistProgress(pageIdx, forceRead = false) {
        if (!currentChapter || pages.length === 0) return;
        const effectivePage = getEffectivePage(pageIdx);
        const patch = { lastPageRead: effectivePage };
        if (forceRead || effectivePage >= pages.length - 1) {
            patch.isRead = true;
        }
        try {
            await api.updateChapter(chapterId, patch);
        } catch {
            // Silent during background save.
        }
    }

    function schedulePersist(pageIdx) {
        clearPersistTimer();
        persistTimer = setTimeout(() => {
            persistTimer = null;
            if (destroyed) return;
            void persistProgress(pageIdx);
        }, 450);
    }

    function getAdjacentChapters() {
        const idx = chaptersAsc.findIndex((c) => Number(c.id) === chapterId);
        return {
            prev: idx > 0 ? chaptersAsc[idx - 1] : null,
            next: idx >= 0 && idx < chaptersAsc.length - 1 ? chaptersAsc[idx + 1] : null,
        };
    }

    function applyVisualFilters() {
        const stage = container.querySelector('#reader-stage');
        const tint = container.querySelector('#reader-warm-tint');
        if (stage) {
            const b = Math.max(60, Math.min(120, Number(prefs.brightness) || 100));
            stage.style.filter = `brightness(${b}%)`;
        }
        if (tint) {
            const t = Number(prefs.warmTint) || 0;
            tint.style.backgroundColor = computeWarmTintColor(t);
            tint.style.opacity = t > 0 ? '1' : '0';
        }
    }

    function updateHudAndPill() {
        const shell = container.querySelector('.reader-shell');
        const pill = container.querySelector('#reader-page-pill');
        const scrubber = container.querySelector('#reader-scrubber');
        const counter = container.querySelector('#reader-page-counter');
        const autoBtn = container.querySelector('#reader-autoscroll-toggle');

        const showHud = hudVisible && !autoScrolling;
        if (shell) shell.classList.toggle('hud-hidden', !showHud);

        const displayNum = pages.length > 0 ? Math.min(pages.length, currentPage + 1) : 0;
        const label = `${displayNum} / ${pages.length}`;
        if (counter) counter.textContent = label;
        if (pill) {
            pill.textContent = label;
            pill.style.opacity = (!autoScrolling && !showHud && pages.length > 0) ? '0.9' : '0';
        }
        if (scrubber) {
            scrubber.max = String(Math.max(1, pages.length));
            scrubber.value = String(Math.max(1, displayNum));
        }
        if (autoBtn) {
            autoBtn.innerHTML = autoScrolling ? `${PAUSE_ICON}<span>Pause</span>` : `${PLAY_ICON}<span>Auto-Scroll</span>`;
        }
    }

    function getImageFitStyle() {
        if (prefs.fit === 'height') return 'max-height:100vh;width:auto;max-width:100%;object-fit:contain;';
        if (prefs.fit === 'original') return 'max-width:none;width:auto;height:auto;';
        return 'width:100%;max-width:960px;height:auto;';
    }

    function renderStagePages() {
        const stage = container.querySelector('#reader-stage');
        if (!stage) return;
        disconnectObserver();

        if (pages.length === 0) {
            stage.innerHTML = `<div class="empty-state" style="color:#F5F0E6;"><h2>No pages available</h2></div>`;
            return;
        }

        const fitStyle = getImageFitStyle();

        if (prefs.mode === 'webtoon') {
            stage.style.display = 'flex';
            stage.style.flexDirection = 'column';
            stage.style.alignItems = 'center';
            stage.style.justifyContent = 'flex-start';
            stage.style.overflowY = 'auto';
            stage.innerHTML = pages.map((url, idx) => `
              <img src="${store.escapeHtml(resolveAssetUrl(url))}" alt="Page ${idx + 1}" data-page-idx="${idx}" loading="${idx < 3 ? 'eager' : 'lazy'}" style="display:block;${fitStyle}margin:0 auto;user-select:none;"/>
            `).join('');

            if (typeof IntersectionObserver !== 'undefined') {
                intersectionObserver = new IntersectionObserver((entries) => {
                    let bestIdx = -1;
                    let bestRatio = 0;
                    for (const entry of entries) {
                        if (entry.isIntersecting && entry.intersectionRatio > bestRatio) {
                            bestRatio = entry.intersectionRatio;
                            bestIdx = Number(entry.target.dataset.pageIdx);
                        }
                    }
                    if (bestIdx >= 0 && bestIdx !== currentPage) {
                        currentPage = bestIdx;
                        updateHudAndPill();
                        schedulePersist(currentPage);
                    }
                }, { root: stage, threshold: [0.2, 0.5, 0.8] });
                stage.querySelectorAll('img[data-page-idx]').forEach((img) => intersectionObserver.observe(img));
            }
            const targetImg = stage.querySelector(`img[data-page-idx="${currentPage}"]`);
            if (targetImg && currentPage > 0) targetImg.scrollIntoView({ behavior: 'auto', block: 'start' });
        } else if (prefs.mode === 'double') {
            const leftIdx = currentPage % 2 === 0 ? currentPage : currentPage - 1;
            const rightIdx = leftIdx + 1;
            const pair = [leftIdx, rightIdx].filter((i) => i >= 0 && i < pages.length);
            stage.style.display = 'flex';
            stage.style.flexDirection = 'row';
            stage.style.alignItems = 'center';
            stage.style.justifyContent = 'center';
            stage.style.overflowY = 'auto';
            stage.style.gap = '4px';
            stage.innerHTML = pair.map((i) => `
              <img src="${store.escapeHtml(resolveAssetUrl(pages[i]))}" alt="Page ${i + 1}" style="display:block;max-height:100vh;max-width:${pair.length === 2 ? '49.5%' : '100%'};width:auto;height:auto;object-fit:contain;user-select:none;"/>
            `).join('');
        } else {
            // paged-ltr or paged-rtl
            stage.style.display = 'flex';
            stage.style.flexDirection = 'column';
            stage.style.alignItems = 'center';
            stage.style.justifyContent = 'center';
            stage.style.overflowY = 'auto';
            const imgUrl = resolveAssetUrl(pages[currentPage]);
            stage.innerHTML = `<img src="${store.escapeHtml(imgUrl)}" alt="Page ${currentPage + 1}" style="display:block;${prefs.fit === 'height' ? 'max-height:100vh;width:auto;max-width:100%;' : fitStyle}margin:auto;user-select:none;"/>`;
        }

        applyVisualFilters();
        updateHudAndPill();
    }

    function goToPage(nextIdx) {
        if (pages.length === 0) return;
        const clamped = Math.max(0, Math.min(pages.length - 1, nextIdx));
        currentPage = clamped;
        if (prefs.mode === 'webtoon') {
            const img = container.querySelector(`#reader-stage img[data-page-idx="${clamped}"]`);
            if (img) img.scrollIntoView({ behavior: 'smooth', block: 'start' });
        } else {
            renderStagePages();
        }
        updateHudAndPill();
        schedulePersist(currentPage);
    }

    function stepPage(delta) {
        if (prefs.mode === 'webtoon') {
            const stage = container.querySelector('#reader-stage');
            if (stage) stage.scrollBy({ top: delta * stage.clientHeight * 0.85, behavior: 'smooth' });
            return;
        }
        const stride = prefs.mode === 'double' ? 2 : 1;
        const target = currentPage + delta * stride;
        const { prev, next } = getAdjacentChapters();
        if (target < 0 && prev) {
            if (persistTimer) {
                clearPersistTimer();
                void persistProgress(currentPage);
            }
            store.navigate(`#reader/${mangaId}/${prev.id}`);
            return;
        }
        if (target >= pages.length && next) {
            clearPersistTimer();
            void persistProgress(pages.length - 1, true).finally(() => {
                if (!destroyed) store.navigate(`#reader/${mangaId}/${next.id}`);
            });
            return;
        }
        goToPage(target);
    }

    function renderDrawer() {
        const slot = container.querySelector('#reader-drawer-slot');
        if (!slot) return;
        if (!openDrawer) {
            slot.innerHTML = '';
            return;
        }

        if (openDrawer === 'controls') {
            const modes = [
                { id: 'webtoon', label: 'Webtoon' },
                { id: 'paged-rtl', label: 'RTL' },
                { id: 'paged-ltr', label: 'LTR' },
                { id: 'double', label: 'Double' },
            ];
            const fits = [
                { id: 'width', label: 'Width' },
                { id: 'height', label: 'Height' },
                { id: 'original', label: 'Original' },
            ];
            slot.innerHTML = `
              <aside class="reader-drawer" aria-label="Quick reader controls">
                <div style="display:flex;align-items:center;justify-content:space-between;margin-bottom:16px;">
                  <h2 style="margin:0;font-size:17px;font-weight:600;">Quick Controls</h2>
                  <button type="button" class="btn-ghost" id="drawer-close-btn" aria-label="Close" style="width:32px;height:32px;padding:0;display:inline-flex;align-items:center;justify-content:center;">${CLOSE_ICON}</button>
                </div>

                <div style="margin-bottom:16px;">
                  <div style="font-size:12px;font-weight:600;color:var(--ink-muted);margin-bottom:8px;">Reading Mode</div>
                  <div class="chip-row">
                    ${modes.map((m) => `<button type="button" class="chip${prefs.mode === m.id ? ' active' : ''}" data-mode="${m.id}">${m.label}</button>`).join('')}
                  </div>
                </div>

                <div style="margin-bottom:16px;">
                  <div style="font-size:12px;font-weight:600;color:var(--ink-muted);margin-bottom:8px;">Fit Mode</div>
                  <div class="chip-row">
                    ${fits.map((f) => `<button type="button" class="chip${prefs.fit === f.id ? ' active' : ''}" data-fit="${f.id}">${f.label}</button>`).join('')}
                  </div>
                </div>

                <label style="display:flex;flex-direction:column;gap:6px;margin-bottom:16px;">
                  <span style="display:flex;justify-content:space-between;font-size:12px;font-weight:600;color:var(--ink-muted);">
                    <span>Brightness</span><span class="tnum" id="lbl-brightness">${prefs.brightness}%</span>
                  </span>
                  <input id="ctrl-brightness" type="range" min="60" max="120" step="1" value="${prefs.brightness}"/>
                </label>

                <label style="display:flex;flex-direction:column;gap:6px;margin-bottom:16px;">
                  <span style="display:flex;justify-content:space-between;font-size:12px;font-weight:600;color:var(--ink-muted);">
                    <span>Warm Night-Paper Tint</span><span class="tnum" id="lbl-tint">${prefs.warmTint}%</span>
                  </span>
                  <input id="ctrl-tint" type="range" min="0" max="55" step="1" value="${prefs.warmTint}"/>
                </label>

                <label style="display:flex;flex-direction:column;gap:6px;margin-bottom:12px;">
                  <span style="display:flex;justify-content:space-between;font-size:12px;font-weight:600;color:var(--ink-muted);">
                    <span>Webtoon Auto-Scroll</span><span class="tnum" id="lbl-autoscroll">${prefs.autoScrollSpeed === 0 ? 'Off' : `Speed ${prefs.autoScrollSpeed}`}</span>
                  </span>
                  <input id="ctrl-autoscroll" type="range" min="0" max="10" step="1" value="${prefs.autoScrollSpeed}"/>
                </label>

                ${prefs.mode === 'webtoon' ? `
                  <button type="button" class="btn-primary" id="reader-autoscroll-toggle" style="width:100%;display:inline-flex;align-items:center;justify-content:center;gap:6px;">
                    ${autoScrolling ? `${PAUSE_ICON}<span>Pause</span>` : `${PLAY_ICON}<span>Auto-Scroll</span>`}
                  </button>` : ''}
              </aside>`;

            slot.querySelector('#drawer-close-btn')?.addEventListener('click', () => { openDrawer = null; renderDrawer(); });
            slot.querySelectorAll('[data-mode]').forEach((btn) => {
                btn.addEventListener('click', () => {
                    prefs.mode = btn.dataset.mode;
                    if (prefs.mode !== 'webtoon') stopAutoScroll(false);
                    store.setReaderPrefs({ mode: prefs.mode });
                    renderStagePages();
                    renderDrawer();
                });
            });
            slot.querySelectorAll('[data-fit]').forEach((btn) => {
                btn.addEventListener('click', () => {
                    prefs.fit = btn.dataset.fit;
                    store.setReaderPrefs({ fit: prefs.fit });
                    renderStagePages();
                    renderDrawer();
                });
            });
            slot.querySelector('#ctrl-brightness')?.addEventListener('input', (e) => {
                prefs.brightness = Number(e.target.value);
                store.setReaderPrefs({ brightness: prefs.brightness });
                const lbl = slot.querySelector('#lbl-brightness');
                if (lbl) lbl.textContent = `${prefs.brightness}%`;
                applyVisualFilters();
            });
            slot.querySelector('#ctrl-tint')?.addEventListener('input', (e) => {
                prefs.warmTint = Number(e.target.value);
                store.setReaderPrefs({ warmTint: prefs.warmTint });
                const lbl = slot.querySelector('#lbl-tint');
                if (lbl) lbl.textContent = `${prefs.warmTint}%`;
                applyVisualFilters();
            });
            slot.querySelector('#ctrl-autoscroll')?.addEventListener('input', (e) => {
                prefs.autoScrollSpeed = Number(e.target.value);
                store.setReaderPrefs({ autoScrollSpeed: prefs.autoScrollSpeed });
                const lbl = slot.querySelector('#lbl-autoscroll');
                if (lbl) lbl.textContent = prefs.autoScrollSpeed === 0 ? 'Off' : `Speed ${prefs.autoScrollSpeed}`;
                if (prefs.autoScrollSpeed === 0 && autoScrolling) stopAutoScroll();
            });
            slot.querySelector('#reader-autoscroll-toggle')?.addEventListener('click', () => {
                if (autoScrolling) {
                    stopAutoScroll();
                } else {
                    if (prefs.autoScrollSpeed <= 0) {
                        prefs.autoScrollSpeed = 3;
                        store.setReaderPrefs({ autoScrollSpeed: 3 });
                    }
                    openDrawer = null;
                    renderDrawer();
                    startAutoScroll();
                }
            });
        } else if (openDrawer === 'chapters') {
            const listDesc = [...chaptersAsc].reverse();
            slot.innerHTML = `
              <aside class="reader-drawer" aria-label="Chapters drawer">
                <div style="display:flex;align-items:center;justify-content:space-between;margin-bottom:12px;">
                  <h2 class="tnum" style="margin:0;font-size:17px;font-weight:600;">Chapters (${listDesc.length})</h2>
                  <button type="button" class="btn-ghost" id="drawer-close-btn" aria-label="Close" style="width:32px;height:32px;padding:0;display:inline-flex;align-items:center;justify-content:center;">${CLOSE_ICON}</button>
                </div>
                <div style="overflow-y:auto;max-height:calc(100vh - 100px);display:flex;flex-direction:column;gap:2px;">
                  ${listDesc.map((ch) => {
                      const active = Number(ch.id) === chapterId;
                      const label = ch.name || (ch.chapterNumber > 0 ? `Chapter ${store.formatChapterNum(ch.chapterNumber)}` : 'Chapter');
                      return `
                        <button type="button" data-jump-chapter="${ch.id}" style="display:flex;align-items:center;justify-content:space-between;gap:8px;padding:10px 12px;border-radius:10px;border:none;text-align:left;cursor:pointer;background:${active ? 'var(--primary-container)' : 'transparent'};color:${active ? 'var(--on-primary-container)' : 'inherit'};opacity:${ch.isRead && !active ? '0.6' : '1'};">
                          <span style="font-size:13px;font-weight:${active ? '600' : '500'};overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${store.escapeHtml(label)}</span>
                          ${ch.isDownloaded ? `<span style="font-size:11px;color:var(--tertiary);flex:0 0 auto;">DL</span>` : ''}
                        </button>`;
                  }).join('')}
                </div>
              </aside>`;
            slot.querySelector('#drawer-close-btn')?.addEventListener('click', () => { openDrawer = null; renderDrawer(); });
            slot.querySelectorAll('[data-jump-chapter]').forEach((btn) => {
                btn.addEventListener('click', () => {
                    const nextId = btn.dataset.jumpChapter;
                    openDrawer = null;
                    store.navigate(`#reader/${mangaId}/${nextId}`);
                });
            });
        }
    }

    function onKeyDown(e) {
        if (destroyed) return;
        const tag = e.target?.tagName;
        if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;

        if (e.key === 'Escape') {
            if (openDrawer) {
                openDrawer = null;
                renderDrawer();
            } else if (document.fullscreenElement) {
                document.exitFullscreen().catch(() => {});
            } else {
                store.navigate(`#manga/${mangaId}`);
            }
            return;
        }
        if (e.key === 'f' || e.key === 'F') {
            e.preventDefault();
            if (document.fullscreenElement) {
                document.exitFullscreen().catch(() => {});
            } else {
                container.querySelector('.reader-shell')?.requestFullscreen?.().catch(() => {});
            }
            return;
        }
        if (e.key === ' ') {
            e.preventDefault();
            if (autoScrolling) {
                stopAutoScroll();
                return;
            }
            stepPage(e.shiftKey ? -1 : 1);
            return;
        }
        if (e.key === 'ArrowLeft') {
            e.preventDefault();
            stepPage(prefs.mode === 'paged-rtl' ? 1 : -1);
            return;
        }
        if (e.key === 'ArrowRight') {
            e.preventDefault();
            stepPage(prefs.mode === 'paged-rtl' ? -1 : 1);
        }
    }

    container.innerHTML = `
      <div class="reader-shell" style="display:flex;align-items:center;justify-content:center;">
        <div style="font-size:14px;color:var(--ink-muted);">Loading chapter...</div>
      </div>`;

    try {
        const [mRes, pRes] = await Promise.all([
            api.getManga(mangaId),
            api.fetchChapterPages(chapterId),
        ]);
        if (destroyed) return () => {};
        manga = mRes;
        const rawChapters = manga?.chapters?.nodes || manga?.chapters || [];
        chaptersAsc = [...rawChapters].sort((a, b) => (Number(a.sourceOrder) || 0) - (Number(b.sourceOrder) || 0));
        currentChapter = chaptersAsc.find((c) => Number(c.id) === chapterId) || pRes?.chapter || null;
        pages = Array.isArray(pRes?.pages) ? pRes.pages : [];
        const savedPage = Number(currentChapter?.lastPageRead) || 0;
        currentPage = pages.length > 0 ? Math.max(0, Math.min(pages.length - 1, savedPage)) : 0;
    } catch (err) {
        if (destroyed) return () => {};
        container.innerHTML = `
          <div class="reader-shell" style="display:flex;flex-direction:column;align-items:center;justify-content:center;gap:12px;">
            <h2 style="margin:0;">Could not load chapter</h2>
            <p style="margin:0;color:var(--ink-muted);">${store.escapeHtml(err?.message || 'Unable to load pages.')}</p>
            <button type="button" class="btn-secondary" id="reader-error-back">Back to Series</button>
          </div>`;
        container.querySelector('#reader-error-back')?.addEventListener('click', () => store.navigate(`#manga/${mangaId}`));
        return () => { destroyed = true; };
    }

    const { prev, next } = getAdjacentChapters();
    const mangaTitle = store.escapeHtml(manga?.title || 'Reader');
    const chapterTitle = store.escapeHtml(currentChapter?.name || (currentChapter?.chapterNumber > 0 ? `Chapter ${store.formatChapterNum(currentChapter.chapterNumber)}` : 'Chapter'));

    container.innerHTML = `
      <div class="reader-shell">
        <div class="reader-stage" id="reader-stage"></div>
        <div class="reader-warm-tint" id="reader-warm-tint"></div>

        <header class="reader-hud-top" id="reader-hud-top">
          <div style="display:flex;align-items:center;gap:10px;min-width:0;flex:1;">
            <button type="button" class="btn-ghost" id="reader-back-btn" aria-label="Back to series" style="width:36px;height:36px;padding:0;display:inline-flex;align-items:center;justify-content:center;flex:0 0 auto;">${BACK_ICON}</button>
            <div style="min-width:0;">
              <div style="font-size:14px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${mangaTitle}</div>
              <div style="font-size:12px;color:var(--ink-muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${chapterTitle}</div>
            </div>
          </div>
          <div style="display:flex;align-items:center;gap:6px;flex:0 0 auto;">
            <button type="button" class="btn-ghost" id="reader-chapters-btn" aria-label="Chapters" title="Chapters" style="width:36px;height:36px;padding:0;display:inline-flex;align-items:center;justify-content:center;">${LIST_ICON}</button>
            <button type="button" class="btn-ghost" id="reader-controls-btn" aria-label="Quick controls" title="Quick controls" style="width:36px;height:36px;padding:0;display:inline-flex;align-items:center;justify-content:center;">${SLIDERS_ICON}</button>
          </div>
        </header>

        <footer class="reader-hud-bottom" id="reader-hud-bottom">
          <button type="button" class="btn-secondary" id="reader-prev-ch"${prev ? '' : ' disabled'} style="padding:6px 12px;flex:0 0 auto;">Prev Ch</button>
          <input id="reader-scrubber" type="range" min="1" max="${Math.max(1, pages.length)}" value="${Math.max(1, currentPage + 1)}" style="flex:1;min-width:120px;" aria-label="Page scrubber"/>
          <span class="tnum" id="reader-page-counter" style="font-size:12px;font-weight:600;min-width:54px;text-align:center;flex:0 0 auto;"></span>
          <button type="button" class="btn-secondary" id="reader-next-ch"${next ? '' : ' disabled'} style="padding:6px 12px;flex:0 0 auto;">Next Ch</button>
        </footer>

        <div id="reader-page-pill" class="tnum" style="position:fixed;right:18px;bottom:18px;padding:6px 12px;border-radius:999px;background:var(--hud-bg);color:var(--ink);border:1px solid var(--outline-variant);font-size:12px;font-weight:600;pointer-events:none;z-index:68;transition:opacity 180ms;"></div>
        <div id="reader-drawer-slot"></div>
      </div>
    `;

    const stage = container.querySelector('#reader-stage');
    stage?.addEventListener('wheel', () => {
        if (autoScrolling) stopAutoScroll();
    }, { passive: true });

    stage?.addEventListener('click', (e) => {
        if (autoScrolling) {
            stopAutoScroll();
            return;
        }
        if (openDrawer) {
            openDrawer = null;
            renderDrawer();
            return;
        }
        const rect = stage.getBoundingClientRect();
        const xRatio = (e.clientX - rect.left) / Math.max(1, rect.width);
        if (prefs.mode !== 'webtoon' && xRatio < 0.25) {
            stepPage(prefs.mode === 'paged-rtl' ? 1 : -1);
        } else if (prefs.mode !== 'webtoon' && xRatio > 0.75) {
            stepPage(prefs.mode === 'paged-rtl' ? -1 : 1);
        } else {
            hudVisible = !hudVisible;
            updateHudAndPill();
        }
    });

    container.querySelector('#reader-back-btn')?.addEventListener('click', () => store.navigate(`#manga/${mangaId}`));
    container.querySelector('#reader-prev-ch')?.addEventListener('click', () => {
        if (prev) store.navigate(`#reader/${mangaId}/${prev.id}`);
    });
    container.querySelector('#reader-next-ch')?.addEventListener('click', () => {
        if (next) store.navigate(`#reader/${mangaId}/${next.id}`);
    });
    container.querySelector('#reader-scrubber')?.addEventListener('input', (e) => {
        goToPage(Number(e.target.value) - 1);
    });
    container.querySelector('#reader-controls-btn')?.addEventListener('click', () => {
        openDrawer = openDrawer === 'controls' ? null : 'controls';
        renderDrawer();
    });
    container.querySelector('#reader-chapters-btn')?.addEventListener('click', () => {
        openDrawer = openDrawer === 'chapters' ? null : 'chapters';
        renderDrawer();
    });

    window.addEventListener('keydown', onKeyDown);
    renderStagePages();

    return () => {
        destroyed = true;
        window.removeEventListener('keydown', onKeyDown);
        stopAutoScroll(false);
        clearPersistTimer();
        disconnectObserver();
    };
}
