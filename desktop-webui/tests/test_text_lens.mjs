import assert from 'node:assert/strict';
import { getEventListeners } from 'node:events';
import test from 'node:test';
import { recognizePage } from '../js/text-lens.js';

const nextTurn = () => new Promise(resolve => setImmediate(resolve));

function fixture(t) {
    const host = new EventTarget();
    const requests = [];
    host.postMessage = data => requests.push(data);
    host.send = data => host.dispatchEvent(new MessageEvent('message', { data }));
    class Canvas {
        width = 2048;
        height = 2048;
        toBlob(done, type) { done({ size: 8, type }); }
    }
    class Reader {
        readAsDataURL() {
            this.result = 'data:image/png;base64,iVBORw0KGgo=';
            this.onload();
        }
    }
    for (const [key, value] of Object.entries({
        window: { chrome: { webview: host } }, HTMLCanvasElement: Canvas, FileReader: Reader,
    })) {
        const descriptor = Object.getOwnPropertyDescriptor(globalThis, key);
        Object.defineProperty(globalThis, key, { value, configurable: true });
        t.after(() => {
            if (descriptor) Object.defineProperty(globalThis, key, descriptor);
            else delete globalThis[key];
        });
    }
    t.after(() => assert.equal(getEventListeners(host, 'message').length, 0));
    return { host, requests, canvas: new Canvas() };
}

test('plain browsers give a desktop hint without reading the canvas', async () => {
    await assert.rejects(recognizePage(null), /Windows app/);
});

test('only the active OCR id resolves; flush messages and other replies are ignored', async t => {
    const { host, canvas, requests } = fixture(t);
    const result = recognizePage(canvas, 'zh-Hans');
    await assert.rejects(recognizePage(canvas), /Wait/);
    await nextTurn();
    assert.equal(requests.length, 1);
    assert.match(requests[0], /^ocr:[a-f0-9]{32}:zh-Hans:iVBORw0KGgo=$/);
    const prefix = requests[0].slice(0, 37);
    for (const message of [null, {}, 'flush:' + 'a'.repeat(32), 'ocr:other:ok:no', prefix + 'unexpected']) {
        host.send(message);
    }
    host.send(prefix + 'ok:  Hello: world\n第二行  ');
    assert.equal(await result, 'Hello: world\n第二行');
    const second = recognizePage(canvas);
    await nextTurn();
    const retry = requests[1].slice(0, 37);
    assert.notEqual(retry, prefix);
    assert.equal(requests[1].slice(37), ':iVBORw0KGgo=');
    host.send(prefix + 'ok:late');
    host.send(retry + 'error:Install OCR for this language.');
    await assert.rejects(second, /Install OCR/);
});

test('invalid selections, oversized bytes, tainted pages and malformed language tags stay local', async t => {
    const { canvas, requests } = fixture(t);
    await assert.rejects(recognizePage('file:///page.png'), /Select/);
    for (const tag of ['en-US:abc', 'x', 'en_uk', 'a'.repeat(36), null]) {
        await assert.rejects(recognizePage(canvas, tag), /language/);
    }
    for (const [width, height] of [[0, 1], [1, 0], [2049, 1], [1, 2049]]) {
        await assert.rejects(recognizePage(Object.assign(canvas, { width, height })), /2048/);
    }
    canvas.height = 80;
    canvas.toBlob = done => done({ size: 8 * 1024 * 1024 + 1, type: 'image/png' });
    await assert.rejects(recognizePage(canvas), /smaller/);
    canvas.toBlob = () => { throw new Error('tainted'); };
    await assert.rejects(recognizePage(canvas), /Could not read/);
    assert.equal(requests.length, 0);
});

test('timeout releases the listener and allows retries after a host failure or empty result', async t => {
    const { host, canvas, requests } = fixture(t);
    const timers = t.mock.method(globalThis, 'setTimeout', () => 0);
    const result = recognizePage(canvas);
    await nextTurn();
    const [expire, delay] = timers.mock.calls[0].arguments;
    assert.equal(delay, 15000);
    expire();
    await assert.rejects(result, /timed out/);
    assert.equal(getEventListeners(host, 'message').length, 0);
    const post = host.postMessage;
    host.postMessage = () => { throw new Error('disposed'); };
    await assert.rejects(recognizePage(canvas), /Windows OCR/);
    host.postMessage = post;
    const empty = recognizePage(canvas);
    await nextTurn();
    host.send(requests[1].slice(0, 37) + 'ok:  ');
    await assert.rejects(empty, /No text found/);
});
