// Dependency-free exercise of the actual embedded JS, with deterministic OPFS and Web Locks mocks.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const src = path.join(__dirname, '../shared/src/wasmJsMain/kotlin/com/leejlredstar/redefinencm/kmp');
function block(file, name) {
    const text = fs.readFileSync(path.join(src, file), 'utf8').split('private fun ' + name + '(')[1];
    const [sig, body] = text.split('"""');
    const params = sig.split('): Unit')[0].split('\n').map(line => line.match(/^    (\w+):/)?.[1]).filter(Boolean);
    return new Function(...params, body);
}
const download = block('util/WebDownloadStorage.kt', 'startWebDownload');
const scan = block('util/WebDownloadStorage.kt', 'scanWebDownloads');
const remove = block('util/WebDownloadStorage.kt', 'deleteWebDownloads');
const inspect = block('util/LocalMediaAssetStorage.wasm.kt', 'inspectWebAssets');
const decode = eval(fs.readFileSync(path.join(src, 'transition/WebTrackEndsDecoder.kt'), 'utf8').split('"""')[1]);
const [, modelDownloadJs, , , , modelRunJs] = fs.readFileSync(path.join(src, 'transition/WebBeatModelLoader.kt'), 'utf8').split('"""');
const modelDownload = eval(modelDownloadJs);
const modelRun = eval(modelRunJs);

const files = new Map();
const active = new Map();
let enumerateCount = 0;
let onWrite = async () => {};
const missing = () => new DOMException('missing', 'NotFoundError');
const directory = {
    async getFileHandle(name, {create} = {}) {
        if (!files.has(name)) {
            if (!create) throw missing();
            files.set(name, new Blob());
        }
        return {
            kind: 'file',
            async getFile() { return files.get(name); },
            async createWritable() {
                let data;
                return {
                    async write(value) { data = new Blob([data ?? '', value]); await onWrite(name); },
                    async close() { Object.defineProperty(data, 'lastModified', {value: 123}); files.set(name, data); },
                    async abort() {},
                };
            },
        };
    },
    async *entries() {
        enumerateCount++;
        for (const name of [...files.keys()]) yield [name, await this.getFileHandle(name)];
    },
    async removeEntry(name) { if (!files.delete(name)) throw missing(); },
};
Object.defineProperty(globalThis, 'navigator', {value: {
    storage: {async getDirectory() { return {async getDirectoryHandle() { return directory; }}; }},
    locks: {request(name, options, action = options) {
        const job = (active.get(name) || Promise.resolve()).catch(() => {}).then(() => {
            options.signal?.throwIfAborted();
            return action();
        });
        active.set(name, job);
        return job;
    }},
}});
globalThis.isSecureContext = true;
const prefix = 'opfs://RedefineNCM/';
const extensions = 'mp3|wav';
const deferred = () => Promise.withResolvers();
const error = reject => message => reject(new Error(message));
function save(token, url, expected, ready = () => true) {
    return new Promise((resolve, reject) => download(token, '42', url, '42.mp3', expected, ready, () => {}, resolve, error(reject)));
}

async function main() {
    const fetchStarted = deferred();
    globalThis.fetch = (url, {signal}) => {
        if (url !== 'old') return Promise.resolve(new Response('new'));
        fetchStarted.resolve();
        return new Promise((resolve, reject) => signal.addEventListener('abort', () => reject(signal.reason), {once: true}));
    };
    const old = save('a', 'old', '9');
    const oldRejected = assert.rejects(old, /download-cancelled/);
    await fetchStarted.promise;
    await save('b', 'new', '3');
    globalThis.__redefineNcmDownloadControllers.get('a').abort();
    await oldRejected;
    assert.equal(await files.get('42.mp3').text(), 'new');
    assert.deepEqual([...files.keys()], ['42.mp3']);

    // Cancellation after creation of the final name, but before its writer can close.
    await directory.removeEntry('42.mp3');
    const finalWrite = deferred();
    const resumeWrite = deferred();
    onWrite = async name => {
        if (name === '42.mp3' && !finalWrite.done) {
            finalWrite.done = true;
            finalWrite.resolve();
            await resumeWrite.promise;
        }
    };
    const aborted = save('c', 'new', '3');
    const abortedRejected = assert.rejects(aborted, /download-cancelled/);
    await finalWrite.promise;
    const next = save('d', 'new', '3');
    globalThis.__redefineNcmDownloadControllers.get('c').abort();
    resumeWrite.resolve();
    await abortedRejected;
    await next;
    assert.equal(await files.get('42.mp3').text(), 'new');
    assert.deepEqual([...files.keys()], ['42.mp3']);

    files.set('42.lyric.lrc', new Blob(['fake']));
    files.set('57.cover.png', new Blob(['fake']));
    files.set('42.txt', new Blob(['not audio']));
    files.set('9423372036854775807.mp3', new Blob(['not an ID']));
    assert.equal((await new Promise((ok, bad) => scan(extensions, ok, error(bad))) && enumerateCount), 1);
    const rows = JSON.parse(await new Promise((ok, bad) => scan(extensions, ok, error(bad))));
    assert.deepEqual(rows.map(row => row.fileName), ['42.mp3']);
    enumerateCount = 0;
    const names = JSON.parse(await new Promise((ok, bad) => inspect('42,57,20', ok, error(bad))));
    assert.equal(enumerateCount, 1);
    assert.deepEqual(names, ['42.lyric.lrc', '57.cover.png']);
    assert.equal(await new Promise((ok, bad) => remove('42', extensions, ok, error(bad))), true);
    assert.equal(files.has('42.txt'), true);
    assert.equal(files.has('42.lyric.lrc'), true);

    const liveUrls = new Set();
    const create = URL.createObjectURL;
    const revoke = URL.revokeObjectURL;
    URL.createObjectURL = value => { const url = create(value); liveUrls.add(url); return url; };
    URL.revokeObjectURL = url => { liveUrls.delete(url); revoke(url); };
    let decodeCount = 0;
    let duration = 6;
    globalThis.document = {createElement() { return {
        get duration() { return duration; },
        load() { queueMicrotask(() => this.onloadedmetadata?.()); },
        removeAttribute() {},
    }; }};
    globalThis.OfflineAudioContext = class { async decodeAudioData() {
        decodeCount++;
        return {length: 60, numberOfChannels: 1, getChannelData: () => new Float32Array(60).fill(0.25)};
    }};
    files.set('42.wav', new Blob(['synthetic test input']));
    let network = 0;
    globalThis.fetch = () => { network++; throw Error('unexpected fetch'); };
    const ends = await decode(prefix + '42.wav', prefix, 10, 20, 480_000).result;
    assert.equal(ends.tailStartMs, 4000);
    assert.equal(ends.tail[0], 0.25);
    assert.equal(network, 0);
    assert.equal(liveUrls.size, 0);
    duration = 481;
    await assert.rejects(decode(prefix + '42.wav', prefix, 10, 20, 480_000).result, /budget/);
    assert.equal(liveUrls.size, 0);
    assert.equal(decodeCount, 1);
    globalThis.fetch = async () => new Response(new ReadableStream({start(controller) {
        controller.enqueue(new Uint8Array(24 * 1024 * 1024 + 1)); controller.close();
    }}));
    await assert.rejects(decode('mock:', prefix, 10, 20, 480_000).result, /budget/);
    assert.equal(decodeCount, 1);

    const modelRequested = deferred();
    const modelAborted = deferred();
    globalThis.fetch = (_, {signal}) => {
        signal.addEventListener('abort', () => modelAborted.resolve(), {once: true});
        modelRequested.resolve();
        return new Promise((resolve, reject) => signal.addEventListener('abort', () => reject(signal.reason), {once: true}));
    };
    const modelOp = modelDownload('local-model:');
    const abortedModel = assert.rejects(modelOp.result, /abort/i);
    await modelRequested.promise;
    modelOp.cancel();
    await modelAborted.promise;
    await abortedModel;
    globalThis.fetch = async () => new Response(new ReadableStream({start(controller) {
        controller.enqueue(new Uint8Array(16 * 1024 * 1024 + 1)); controller.close();
    }}));
    await assert.rejects(modelDownload('local-model:').result, /Model size/);
    let tensorsDisposed = 0;
    const ort = {Tensor: class { dispose() { tensorsDisposed++; } }};
    const run = dims => modelRun(ort, {async run() {
        return {logits: {dims, type: 'float32', data: new Float32Array(1500), dispose() { tensorsDisposed++; }}};
    }}, new Float32Array(750 * 128));
    await assert.rejects(run([1, 2, 750]), /shape/);
    assert.equal((await run([1, 750, 2])).length, 1500);
    assert.equal(tensorsDisposed, 4);
    console.log('Web bridges: staging/rollback, managed scan/delete, one sidecar enumeration, offline decode, budgets, fetch abort, tensor shape/disposal passed');
}
main().catch(err => { console.error(err); process.exitCode = 1; });
