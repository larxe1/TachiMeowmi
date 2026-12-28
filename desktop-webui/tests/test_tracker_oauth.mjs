import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { api } from '../js/graphql.js';
import {
    TRACKER_OAUTH_CLIENT,
    TRACKER_OAUTH_MAX_AGE_MS,
    TRACKER_OAUTH_META_KEY,
    buildTrackerOAuthUrl,
    completeTrackerOAuthCallback,
    createOAuthNonce,
    parsePendingRecord,
    parseTrackerOAuthCallback,
    readTrackerOAuthStatus,
    startTrackerOAuth,
} from '../js/tracker-oauth.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const webuiRoot = path.resolve(__dirname, '..');

const MAL_AUTH = 'https://myanimelist.net/v1/oauth2/authorize?client_id=abc&code_challenge=xyz&response_type=code';
const ANILIST_AUTH = 'https://anilist.co/api/v2/oauth/authorize?client_id=1&response_type=token';
const APP = 'http://127.0.0.1:4567/';

function stateOf(url) {
    return JSON.parse(new URL(url).searchParams.get('state'));
}

function fakeApi(initialMeta = null) {
    const calls = { set: [], login: [], deleted: 0, trackers: 0 };
    let meta = initialMeta;
    return {
        calls,
        get meta() { return meta; },
        async getGlobalMeta(key) {
            assert.equal(key, TRACKER_OAUTH_META_KEY);
            return meta;
        },
        async setGlobalMeta(key, value) {
            assert.equal(key, TRACKER_OAUTH_META_KEY);
            meta = value;
            calls.set.push(JSON.parse(value));
        },
        async deleteGlobalMeta() {
            meta = null;
            calls.deleted += 1;
        },
        async getTrackers() {
            calls.trackers += 1;
            return [
                { id: 1, name: 'MyAnimeList', isLoggedIn: false, authUrl: MAL_AUTH },
                { id: 2, name: 'AniList', isLoggedIn: false, authUrl: ANILIST_AUTH },
                { id: 3, name: 'Kitsu', isLoggedIn: false, authUrl: null },
            ];
        },
        async loginTrackerOAuth(trackerId, callbackUrl) {
            calls.login.push({ trackerId, callbackUrl });
            return { isLoggedIn: true, tracker: { id: trackerId, isLoggedIn: true } };
        },
    };
}

test('sign-in link carries the state suwayomi.org needs and keeps the tracker query intact', () => {
    const url = buildTrackerOAuthUrl(MAL_AUTH, {
        redirectUrl: APP, trackerId: 1, trackerName: 'MyAnimeList', nonce: 'n1',
    });
    const parsed = new URL(url);
    assert.equal(parsed.origin + parsed.pathname, 'https://myanimelist.net/v1/oauth2/authorize');
    assert.equal(parsed.searchParams.get('client_id'), 'abc');
    assert.equal(parsed.searchParams.get('code_challenge'), 'xyz');
    assert.deepEqual(stateOf(url), {
        redirectUrl: APP, clientName: TRACKER_OAUTH_CLIENT, trackerId: 1, trackerName: 'MyAnimeList', nonce: 'n1',
    });
});

test('sign-in link refuses a return address with its own query or a non-web tracker address', () => {
    // suwayomi.org appends "?code=..." to redirectUrl, so a query of our own would corrupt it.
    assert.throws(() => buildTrackerOAuthUrl(MAL_AUTH, { redirectUrl: APP + '?x=1', trackerId: 1, nonce: 'n' }));
    assert.throws(() => buildTrackerOAuthUrl(MAL_AUTH, { redirectUrl: APP + '#more', trackerId: 1, nonce: 'n' }));
    assert.throws(() => buildTrackerOAuthUrl('javascript:alert(1)', { redirectUrl: APP, trackerId: 1, nonce: 'n' }));
    assert.throws(() => buildTrackerOAuthUrl('', { redirectUrl: APP, trackerId: 1, nonce: 'n' }));
});

test('nonces are long, hex and different every time', () => {
    const a = createOAuthNonce();
    const b = createOAuthNonce();
    assert.match(a, /^[0-9a-f]{32}$/);
    assert.notEqual(a, b);
});

test('callback is recognised for code and token replies and ignored for normal app addresses', () => {
    const state = encodeURIComponent(JSON.stringify({
        redirectUrl: APP, clientName: TRACKER_OAUTH_CLIENT, trackerId: 1, trackerName: 'MyAnimeList', nonce: 'n1',
    }));
    const code = parseTrackerOAuthCallback(`${APP}?code=abc123&state=${state}`);
    assert.equal(code.trackerId, 1);
    assert.equal(code.trackerName, 'MyAnimeList');
    assert.equal(code.nonce, 'n1');
    assert.equal(code.callbackUrl, `${APP}?code=abc123&state=${state}`);
    assert.equal(code.error, '');

    // AniList answers in the fragment; suwayomi.org normally rewrites it, but accept it directly too.
    const token = parseTrackerOAuthCallback(`${APP}#access_token=tok&token_type=Bearer&state=${state}`);
    assert.equal(token.trackerId, 1);

    const denied = parseTrackerOAuthCallback(`${APP}?error=access_denied&state=${state}`);
    assert.equal(denied.error, 'access_denied');

    for (const normal of [APP, `${APP}#home`, `${APP}#more/settings`, `${APP}#reader/1/2?source=x`, `${APP}?state=notjson`]) {
        assert.equal(parseTrackerOAuthCallback(normal), null, normal);
    }
    const foreign = encodeURIComponent(JSON.stringify({ redirectUrl: APP, clientName: 'Suwayomi-WebUI', trackerId: 1 }));
    assert.equal(parseTrackerOAuthCallback(`${APP}?code=abc&state=${foreign}`), null);
});

test('starting a sign-in reads a fresh tracker list once, saves a pending record, and returns the link', async () => {
    const fake = fakeApi();
    const started = await startTrackerOAuth(2, { api: fake, origin: 'http://127.0.0.1:4567', now: () => 1000 });
    assert.equal(fake.calls.trackers, 1);
    assert.equal(started.trackerName, 'AniList');
    assert.ok(started.url.startsWith(ANILIST_AUTH + '&state='));
    const state = stateOf(started.url);
    assert.equal(state.redirectUrl, APP);
    assert.equal(state.nonce, started.nonce);
    assert.deepEqual(fake.calls.set, [{
        nonce: started.nonce, trackerId: 2, trackerName: 'AniList', status: 'pending', at: 1000,
    }]);

    await assert.rejects(() => startTrackerOAuth(3, { api: fake, origin: 'http://127.0.0.1:4567' }), /browser sign-in/i);
    await assert.rejects(() => startTrackerOAuth(99, { api: fake, origin: 'http://127.0.0.1:4567' }), /not found/i);
});

test('callback signs in only when it matches the pending record, then marks it done', async () => {
    const pending = JSON.stringify({ nonce: 'n1', trackerId: 1, trackerName: 'MyAnimeList', status: 'pending', at: 1000 });
    const callback = { trackerId: 1, trackerName: 'MyAnimeList', nonce: 'n1', callbackUrl: `${APP}?code=abc`, error: '' };

    const ok = fakeApi(pending);
    const result = await completeTrackerOAuthCallback(callback, { api: ok, now: () => 2000 });
    assert.equal(result.ok, true);
    assert.deepEqual(ok.calls.login, [{ trackerId: 1, callbackUrl: `${APP}?code=abc` }]);
    assert.equal(ok.calls.set.at(-1).status, 'done');
    assert.equal(ok.calls.set.at(-1).nonce, 'n1');
    // The saved record never holds the code or token.
    assert.equal(ok.meta.includes('abc'), false);

    for (const [label, record, cb, now] of [
        ['wrong nonce', pending, { ...callback, nonce: 'other' }, 2000],
        ['wrong tracker', pending, { ...callback, trackerId: 2 }, 2000],
        ['no pending record', null, callback, 2000],
        ['already used', JSON.stringify({ ...JSON.parse(pending), status: 'done' }), callback, 2000],
        ['too old', pending, callback, 1000 + TRACKER_OAUTH_MAX_AGE_MS + 1],
        ['garbage record', '{not json', callback, 2000],
    ]) {
        const fake = fakeApi(record);
        const res = await completeTrackerOAuthCallback(cb, { api: fake, now: () => now });
        assert.equal(res.ok, false, label);
        assert.equal(fake.calls.login.length, 0, label);
        assert.equal(fake.calls.set.length, 0, label);
    }
});

test('callback records a failure the waiting screen can show', async () => {
    const pending = JSON.stringify({ nonce: 'n1', trackerId: 1, trackerName: 'MyAnimeList', status: 'pending', at: 1000 });
    const callback = { trackerId: 1, trackerName: 'MyAnimeList', nonce: 'n1', callbackUrl: `${APP}?code=abc`, error: '' };

    const throwing = fakeApi(pending);
    throwing.loginTrackerOAuth = async () => {
        throw new Error('Exception while fetching data (/loginTrackerOAuth) : Bad Request\n\njava.io.IOException: Bad Request\n\tat a.b(Unknown Source)');
    };
    const failed = await completeTrackerOAuthCallback(callback, { api: throwing, now: () => 2000 });
    assert.equal(failed.ok, false);
    assert.equal(throwing.calls.set.at(-1).status, 'failed');
    // Only the readable part of the engine's error is kept, not its Java stack trace.
    assert.equal(throwing.calls.set.at(-1).error, 'Bad Request Please choose Sign In again.');

    const refused = fakeApi(pending);
    refused.loginTrackerOAuth = async () => ({ isLoggedIn: false });
    assert.equal((await completeTrackerOAuthCallback(callback, { api: refused, now: () => 2000 })).ok, false);
    assert.equal(refused.calls.set.at(-1).status, 'failed');

    const denied = fakeApi(pending);
    const res = await completeTrackerOAuthCallback({ ...callback, error: 'access_denied' }, { api: denied, now: () => 2000 });
    assert.equal(res.ok, false);
    assert.equal(denied.calls.login.length, 0);
    assert.equal(denied.calls.set.at(-1).status, 'failed');
});

test('waiting screen status comes from the saved record and never from the tracker list', async () => {
    const fake = fakeApi(JSON.stringify({ nonce: 'n1', trackerId: 1, status: 'pending', at: 1000 }));
    assert.equal((await readTrackerOAuthStatus('n1', { api: fake })).status, 'pending');
    await fake.setGlobalMeta(TRACKER_OAUTH_META_KEY, JSON.stringify({ nonce: 'n1', trackerId: 1, status: 'done', at: 2 }));
    assert.equal((await readTrackerOAuthStatus('n1', { api: fake })).status, 'done');
    assert.equal((await readTrackerOAuthStatus('someone-else', { api: fake })).status, 'pending');
    fake.getGlobalMeta = async () => { throw new Error('offline'); };
    assert.equal((await readTrackerOAuthStatus('n1', { api: fake })).status, 'pending');
    // Asking the engine for trackers would reset MyAnimeList's one-time code.
    assert.equal(fake.calls.trackers, 0);
    assert.equal(parsePendingRecord('[]'), null);
    assert.equal(parsePendingRecord(''), null);
});

test('api talks to the engine with the documented sign-in and meta calls', async (t) => {
    const bodies = [];
    t.mock.method(globalThis, 'fetch', async (_url, init) => {
        const body = JSON.parse(init.body);
        bodies.push(body);
        let data = {};
        if (body.query.includes('loginTrackerOAuth')) data = { loginTrackerOAuth: { isLoggedIn: true, tracker: { id: 1, name: 'MyAnimeList', isLoggedIn: true } } };
        else if (body.query.includes('metas')) data = { metas: { nodes: bodies.length === 2 ? [{ key: 'k', value: 'v' }] : [] } };
        else if (body.query.includes('setGlobalMeta')) data = { setGlobalMeta: { meta: { key: 'k', value: 'v' } } };
        else if (body.query.includes('deleteGlobalMeta')) data = { deleteGlobalMeta: { meta: null } };
        return { ok: true, json: async () => ({ data }) };
    });

    const res = await api.loginTrackerOAuth('1', 'http://127.0.0.1:4567/?code=abc');
    assert.equal(res.isLoggedIn, true);
    assert.deepEqual(bodies[0].variables, { input: { trackerId: 1, callbackUrl: 'http://127.0.0.1:4567/?code=abc' } });

    assert.equal(await api.getGlobalMeta('k'), 'v');
    assert.deepEqual(bodies[1].variables, { key: 'k' });
    // A key that was never written comes back as null, not as an error.
    assert.equal(await api.getGlobalMeta('k'), null);

    await api.setGlobalMeta('k', 'v');
    assert.deepEqual(bodies[3].variables, { input: { meta: { key: 'k', value: 'v' } } });
    await api.deleteGlobalMeta('k');
    assert.deepEqual(bodies[4].variables, { input: { key: 'k' } });
});

test('app handles the browser return before starting, and Settings offers browser sign-in', () => {
    const app = fs.readFileSync(path.join(webuiRoot, 'js', 'app.js'), 'utf8');
    const bootstrap = app.slice(app.indexOf('function bootstrap()'));
    assert.ok(bootstrap.indexOf('parseTrackerOAuthCallback(') > 0);
    assert.ok(bootstrap.indexOf('parseTrackerOAuthCallback(') < bootstrap.indexOf('handleRoute()'));
    // The one-time code must leave the address bar before anything else happens.
    assert.match(app, /history\.replaceState\(/);

    const more = fs.readFileSync(path.join(webuiRoot, 'js', 'views', 'more.js'), 'utf8');
    assert.match(more, /startTrackerOAuth\(/);
    assert.match(more, /readTrackerOAuthStatus\(/);
    // The old bare link skipped the return address, so the sign-in could never finish.
    assert.equal(more.includes('Open authorization page'), false);
});

test('the browser tab that returns from the tracker finishes the sign-in and never starts the app', async (t) => {
    const state = encodeURIComponent(JSON.stringify({
        redirectUrl: APP, clientName: TRACKER_OAUTH_CLIENT, trackerId: 1, trackerName: 'MyAnimeList', nonce: 'n1',
    }));
    const href = `${APP}?code=one-time-code&state=${state}`;
    const replaced = [];
    const lookups = [];
    const body = { innerHTML: '' };
    const saved = { window: globalThis.window, document: globalThis.document };
    globalThis.window = {
        location: { href, origin: 'http://127.0.0.1:4567', hash: '' },
        history: { replaceState: (...args) => { replaced.push(args); } },
        addEventListener: () => {},
        removeEventListener: () => {},
    };
    globalThis.document = {
        body,
        documentElement: { setAttribute: () => {}, dataset: {}, style: { setProperty: () => {} }, classList: { add: () => {}, remove: () => {}, toggle: () => {} } },
        getElementById: (id) => { lookups.push(id); return null; },
        querySelector: () => null,
        querySelectorAll: () => [],
        addEventListener: () => {},
    };
    t.after(() => { globalThis.window = saved.window; globalThis.document = saved.document; });

    let meta = JSON.stringify({ nonce: 'n1', trackerId: 1, trackerName: 'MyAnimeList', status: 'pending', at: Date.now() });
    const logins = [];
    t.mock.method(globalThis, 'fetch', async (_url, init) => {
        const sent = JSON.parse(init.body);
        let data = {};
        if (sent.query.includes('metas')) data = { metas: { nodes: [{ key: TRACKER_OAUTH_META_KEY, value: meta }] } };
        else if (sent.query.includes('setGlobalMeta')) { meta = sent.variables.input.meta.value; data = { setGlobalMeta: { meta: sent.variables.input.meta } }; }
        else if (sent.query.includes('loginTrackerOAuth')) { logins.push(sent.variables.input); data = { loginTrackerOAuth: { isLoggedIn: true, tracker: { id: 1 } } }; }
        return { ok: true, json: async () => ({ data }) };
    });

    await import('../js/app.js');
    for (let i = 0; i < 20; i += 1) await new Promise((resolve) => setImmediate(resolve));

    // The code left the address bar before anything else, and went to the engine exactly once.
    assert.deepEqual(replaced, [[null, '', 'http://127.0.0.1:4567/']]);
    assert.deepEqual(logins, [{ trackerId: 1, callbackUrl: href }]);
    assert.equal(JSON.parse(meta).status, 'done');
    assert.ok(body.innerHTML.includes('Signed in to MyAnimeList.'));
    assert.ok(body.innerHTML.includes('close this tab'));
    assert.equal(body.innerHTML.includes('one-time-code'), false);
    // The normal app (router, Vault status) was not started in this tab.
    assert.equal(lookups.includes('app-shell'), false);
});
