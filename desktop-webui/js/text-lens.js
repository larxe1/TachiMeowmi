// Windows receives only the selected pixels. Never send an image URL or ask the server for OCR.
const maxSide = 2048;
const maxBytes = 8 * 1024 * 1024;
let busy = false;

async function cropPng(canvas) {
    const blob = await new Promise(resolve => canvas.toBlob(resolve, 'image/png')).catch(() => null);
    if (!blob?.size || blob.type !== 'image/png') throw new Error('Could not read this page. Try another selection.');
    if (blob.size > maxBytes) throw new Error('Select a smaller area for text recognition.');
    const reader = new FileReader();
    return new Promise((resolve, reject) => {
        reader.onload = () => resolve(reader.result.slice('data:image/png;base64,'.length));
        reader.onerror = reader.onabort = () => reject(new Error('Could not read the selection. Try again.'));
        reader.readAsDataURL(blob);
    });
}

function requestText(host, language, png) {
    const prefix = 'ocr:' + crypto.randomUUID().replaceAll('-', '') + ':';
    return new Promise((resolve, reject) => {
        const finish = (text, error) => {
            clearTimeout(timer);
            host.removeEventListener('message', receive);
            if (error) reject(new Error(error));
            else resolve(text);
        };
        const receive = ({ data }) => {
            if (typeof data !== 'string' || !data.startsWith(prefix)) return;
            const reply = data.slice(prefix.length);
            if (reply.startsWith('ok:')) {
                const text = reply.slice(3).trim();
                finish(text, text ? null : 'No text found. Select a clearer area.');
            } else if (reply.startsWith('error:')) {
                finish(null, reply.slice(6) || 'Could not recognize text. Try again.');
            }
        };
        const timer = setTimeout(() => finish(null, 'Text recognition timed out. Select a smaller area.'), 15000);
        host.addEventListener('message', receive);
        try {
            host.postMessage(prefix + language + ':' + png);
        } catch {
            finish(null, 'Could not reach Windows OCR. Reopen the reader.');
        }
    });
}

export async function recognizePage(canvas, language = '') {
    const host = globalThis.window?.chrome?.webview;
    if (!host?.postMessage || !host.addEventListener || !host.removeEventListener) {
        throw new Error('Open this page in the TachiMeowmi Windows app to recognize text.');
    }
    if (busy) throw new Error('Wait for text recognition to finish.');
    if (!(canvas instanceof HTMLCanvasElement) || !canvas.width || !canvas.height ||
        canvas.width > maxSide || canvas.height > maxSide) {
        throw new Error('Select an area up to 2048 pixels on each side.');
    }
    if (typeof language !== 'string' || language.length > 35 ||
        (language && !/^[a-z]{2,3}(?:-[a-z0-9]{2,8})*$/i.test(language))) {
        throw new Error('Choose a valid Windows OCR language.');
    }
    busy = true;
    try {
        return await requestText(host, language, await cropPng(canvas));
    } finally {
        busy = false;
    }
}
