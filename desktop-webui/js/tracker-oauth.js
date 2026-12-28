// Browser sign-in for trackers that use OAuth (MyAnimeList, AniList, Shikimori, Bangumi).
//
// How it works on the PC:
//   1. Settings asks the engine for a fresh tracker list and saves a short "pending" note in the
//      engine's global meta, then shows a link to the tracker's own sign-in page.
//   2. The link opens in the default web browser. After the user approves, the tracker sends the
//      browser to https://suwayomi.org/tracker-oauth, which forwards it to this app's address.
//   3. The app page that opens in the browser sees the reply, checks it against the pending note,
//      hands it to the engine (loginTrackerOAuth), and marks the note "done" or "failed".
//   4. The Settings window only watches that note. It must not ask the engine for the tracker list
//      while waiting: every such request makes the engine create a new MyAnimeList one-time code,
//      which would break the sign-in that is under way.
//
// Nothing here stores a password, code or token. The note holds a random number, the tracker id and
// a status only.

export const TRACKER_OAUTH_META_KEY = 'tachimeowmi_tracker_oauth';
export const TRACKER_OAUTH_CLIENT = 'TachiMeowmi';
export const TRACKER_OAUTH_MAX_AGE_MS = 15 * 60 * 1000;

const EXPIRED_MESSAGE = 'This sign-in link has expired or was already used. Go back to TachiMeowmi and choose Sign In again.';

export function createOAuthNonce() {
    const bytes = new Uint8Array(16);
    globalThis.crypto.getRandomValues(bytes);
    return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}

// The engine adds "Exception while fetching data (/x) : " and a Java stack trace to its errors.
function readableError(err, fallback) {
    const firstLine = String(err?.message ?? '').split(/\r?\n/)[0].trim();
    return firstLine.replace(/^Exception while fetching data \([^)]*\)\s*:\s*/i, '').trim() || fallback;
}

function parseWebUrl(raw) {
    try {
        const parsed = new URL(String(raw ?? '').trim());
        return parsed.protocol === 'https:' || parsed.protocol === 'http:' ? parsed : null;
    } catch {
        return null;
    }
}

export function buildTrackerOAuthUrl(authUrl, { redirectUrl, trackerId, trackerName = '', nonce } = {}) {
    const auth = parseWebUrl(authUrl);
    if (!auth) throw new Error('This tracker did not give a sign-in address.');
    const back = parseWebUrl(redirectUrl);
    // suwayomi.org glues the tracker's reply ("?code=...") straight onto this address.
    if (!back || back.search || back.hash) throw new Error('The return address must be a plain web address.');
    const id = Number(trackerId);
    if (!Number.isInteger(id)) throw new Error('Unknown tracker.');
    if (!nonce) throw new Error('Missing sign-in check value.');

    const state = {
        redirectUrl: String(redirectUrl),
        clientName: TRACKER_OAUTH_CLIENT,
        trackerId: id,
        trackerName: String(trackerName || ''),
        nonce: String(nonce),
    };
    const base = String(authUrl).trim();
    return `${base}${base.includes('?') ? '&' : '?'}state=${encodeURIComponent(JSON.stringify(state))}`;
}

/**
 * Returns the sign-in reply carried by [href], or null when this is a normal app address.
 */
export function parseTrackerOAuthCallback(href) {
    let url;
    try {
        url = new URL(String(href ?? ''));
    } catch {
        return null;
    }
    let params = url.searchParams;
    if (!params.has('state')) {
        const fragment = new URLSearchParams(url.hash.replace(/^#/, ''));
        if (!fragment.has('state')) return null;
        params = fragment;
    }
    let state;
    try {
        state = JSON.parse(params.get('state'));
    } catch {
        return null;
    }
    if (!state || typeof state !== 'object' || state.clientName !== TRACKER_OAUTH_CLIENT) return null;
    const trackerId = Number(state.trackerId);
    if (!Number.isInteger(trackerId) || typeof state.nonce !== 'string' || !state.nonce) return null;
    return {
        trackerId,
        trackerName: typeof state.trackerName === 'string' ? state.trackerName : '',
        nonce: state.nonce,
        callbackUrl: String(href),
        error: params.get('error') || '',
    };
}

export function parsePendingRecord(raw) {
    if (typeof raw !== 'string' || !raw) return null;
    try {
        const record = JSON.parse(raw);
        if (!record || typeof record !== 'object' || Array.isArray(record)) return null;
        if (typeof record.nonce !== 'string' || !record.nonce) return null;
        return record;
    } catch {
        return null;
    }
}

export async function startTrackerOAuth(trackerId, { api, origin, now = Date.now } = {}) {
    const id = Number(trackerId);
    // Fresh list on purpose: the address shown must be the newest one the engine issued.
    const trackers = await api.getTrackers();
    const tracker = (Array.isArray(trackers) ? trackers : []).find((t) => Number(t?.id) === id);
    if (!tracker) throw new Error('Tracker not found on this PC.');
    if (!tracker.authUrl) throw new Error('This tracker does not use browser sign-in.');

    const trackerName = String(tracker.name || `Tracker #${id}`);
    const nonce = createOAuthNonce();
    const url = buildTrackerOAuthUrl(tracker.authUrl, {
        redirectUrl: `${String(origin).replace(/\/+$/, '')}/`,
        trackerId: id,
        trackerName,
        nonce,
    });
    await api.setGlobalMeta(TRACKER_OAUTH_META_KEY, JSON.stringify({
        nonce, trackerId: id, trackerName, status: 'pending', at: now(),
    }));
    return { url, nonce, trackerId: id, trackerName };
}

export async function cancelTrackerOAuth({ api } = {}) {
    try {
        await api.deleteGlobalMeta(TRACKER_OAUTH_META_KEY);
    } catch {
        // Nothing to clear, or the engine is offline. The note expires on its own.
    }
}

/**
 * What the waiting screen should show for the sign-in started with [nonce]. Reads the saved note
 * only, never the tracker list.
 */
export async function readTrackerOAuthStatus(nonce, { api } = {}) {
    let record = null;
    try {
        record = parsePendingRecord(await api.getGlobalMeta(TRACKER_OAUTH_META_KEY));
    } catch {
        return { status: 'pending', error: '' };
    }
    if (!record || record.nonce !== nonce) return { status: 'pending', error: '' };
    if (record.status === 'done') return { status: 'done', error: '' };
    if (record.status === 'failed') return { status: 'failed', error: String(record.error || '') };
    return { status: 'pending', error: '' };
}

export async function completeTrackerOAuthCallback(callback, { api, now = Date.now } = {}) {
    const trackerName = callback?.trackerName || 'the tracker';
    let record = null;
    try {
        record = parsePendingRecord(await api.getGlobalMeta(TRACKER_OAUTH_META_KEY));
    } catch (err) {
        return { ok: false, trackerName, message: readableError(err, 'Could not reach TachiMeowmi. Is the app still open?') };
    }
    const age = now() - Number(record?.at);
    const matches = record
        && record.status === 'pending'
        && record.nonce === callback?.nonce
        && Number(record.trackerId) === Number(callback?.trackerId)
        && Number.isFinite(age) && age >= 0 && age <= TRACKER_OAUTH_MAX_AGE_MS;
    if (!matches) return { ok: false, trackerName, message: EXPIRED_MESSAGE };

    const base = { nonce: record.nonce, trackerId: Number(record.trackerId), trackerName: record.trackerName || trackerName };
    const finish = async (status, error = '') => {
        try {
            await api.setGlobalMeta(TRACKER_OAUTH_META_KEY, JSON.stringify({
                ...base, status, ...(error ? { error } : {}), at: now(),
            }));
        } catch {
            // The waiting screen will time out and ask to try again.
        }
    };

    if (callback.error) {
        const message = callback.error === 'access_denied'
            ? `Sign-in was cancelled on the ${base.trackerName} page.`
            : `${base.trackerName} refused the sign-in (${callback.error}).`;
        await finish('failed', message);
        return { ok: false, trackerName: base.trackerName, message };
    }

    try {
        const res = await api.loginTrackerOAuth(base.trackerId, callback.callbackUrl);
        if (!res?.isLoggedIn) throw new Error('The sign-in was not accepted.');
    } catch (err) {
        const message = `${readableError(err, 'Sign-in failed.')} Please choose Sign In again.`;
        await finish('failed', message);
        return { ok: false, trackerName: base.trackerName, message };
    }
    await finish('done');
    return { ok: true, trackerName: base.trackerName, message: `Signed in to ${base.trackerName}.` };
}
